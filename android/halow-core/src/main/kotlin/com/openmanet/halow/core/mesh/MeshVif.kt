// SPDX-License-Identifier: GPL-2.0-or-later
//
// The chip side of an 802.11s mesh point: "the mac80211 half" that wpa_supplicant (which owns SAE, AMPE and the
// peer-link state machine) expects underneath it. Ported from morse_driver tag mm8108-2.2.3:
//   interface/channel/bss/mesh start   morse_mac_ops_add_interface (mac.c:3607), morse_cmd_add_if (command.c:909),
//                                      morse_cmd_set_channel (:749), morse_cmd_cfg_bss (:998),
//                                      morse_cmd_set_mesh_config / morse_cmd_cfg_mesh_bss (mesh.c:163/:137)
//   beacons (host generated for mesh)  morse_hw_beacon_can_offload (hw_beacon.c:461, false for mesh),
//                                      morse_beacon_irq_handle / morse_beacon_tasklet (beacon.c:538/:440)
//   management TX                      morse_mac_tx_mgmt_frame (mac.c:6410)
//   RX                                 morse_mac_skb_recv (mac.c:7070)
//
// The [ResolvedMeshProfile] is the single source of truth for the network: channel, widths, mesh ID, beacon interval.
// What wpa_supplicant asks the driver to do is checked against it rather than trusted blindly.
package com.openmanet.halow.core.mesh

import com.openmanet.halow.core.capture.S1gFrames
import com.openmanet.halow.core.chip.MorseHw
import com.openmanet.halow.core.hostif.IfType
import com.openmanet.halow.core.hostif.QosDefaults
import com.openmanet.halow.core.hostif.StaState
import com.openmanet.halow.core.hostif.addInterface
import com.openmanet.halow.core.hostif.configBeaconTimer
import com.openmanet.halow.core.hostif.configBss
import com.openmanet.halow.core.hostif.meshConfig
import com.openmanet.halow.core.hostif.removeInterface
import com.openmanet.halow.core.hostif.setBssid
import com.openmanet.halow.core.hostif.setChannel
import com.openmanet.halow.core.hostif.setQosParams
import com.openmanet.halow.core.hostif.setStaState
import com.openmanet.halow.core.hostif.setTxPower
import com.openmanet.halow.core.hostif.softMacStart
import com.openmanet.halow.core.profile.ResolvedMeshProfile
import com.openmanet.halow.core.profile.TxPower
import com.openmanet.halow.core.s1g.S1gCapabilities
import com.openmanet.halow.core.s1g.S1gCapabilityOptions
import com.openmanet.halow.core.s1g.S1gOperation
import com.openmanet.halow.core.s1g.getCapabilities
import com.openmanet.halow.core.yaps.SkbChan
import com.openmanet.halow.core.yaps.SkbHeader
import com.openmanet.halow.core.yaps.Yaps
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

class MeshVif(
    private val hw: MorseHw,
    private val profile: ResolvedMeshProfile,
    private val log: (String) -> Unit = {},
    private val nowUs: () -> Long = { System.nanoTime() / 1000 },
    private val nowMs: () -> Long = { System.currentTimeMillis() },
    /** Log the head of every action frame in both directions (frame bodies are encrypted past the fixed fields). */
    private val trace: Boolean = false,
) {
    interface Listener {
        /** A beacon from a mesh point we have no station for that matches our mesh (EVENT_NEW_PEER_CANDIDATE). */
        fun onPeerCandidate(addr: ByteArray, rssiDbm: Int, ies: ByteArray)

        /** A management frame addressed to us or to everyone, for wpa_supplicant (EVENT_RX_MGMT). */
        fun onMgmtFrame(freqKhz: Int, rssiDbm: Int, frame: ByteArray)
    }

    class Stats {
        val rxFrames = AtomicLong()
        val rxErrors = AtomicLong()
        val beaconsHeard = AtomicLong()
        val meshBeaconsHeard = AtomicLong()
        val mgmtDelivered = AtomicLong()
        val beaconsSent = AtomicLong()
        val mgmtSent = AtomicLong()
        val txStatus = AtomicLong()

        /** Data frames from peers: delivered, MIC failures, no key installed, replays, unprotected, not understood. */
        val dataOk = AtomicLong()
        val dataBadMic = AtomicLong()
        val dataNoKey = AtomicLong()
        val dataReplay = AtomicLong()
        val dataClear = AtomicLong()
        val dataUnparsed = AtomicLong()
        val dataSent = AtomicLong()

        /** Protected management frames from peers: no key installed, MIC failures, replays; and the ones that verified. */
        val protectedNoKey = AtomicLong()
        val protectedBadMic = AtomicLong()
        val protectedReplay = AtomicLong()
        val protectedKinds = ConcurrentHashMap<String, AtomicLong>()

        /** HWMP Path Requests received, and Path Replies we sent for those that named us. */
        val hwmpPreq = AtomicLong()
        val hwmpPrep = AtomicLong()

        /** Management frames delivered to wpa_supplicant, by subtype name. */
        val mgmtKinds = ConcurrentHashMap<String, AtomicLong>()

        /** Every received frame by "type/subtype". */
        val rxKinds = ConcurrentHashMap<String, AtomicLong>()

        /** Management frames we sent, by subtype name. */
        val mgmtSentKinds = ConcurrentHashMap<String, AtomicLong>()
        override fun toString() =
            "rx=${rxFrames.get()} err=${rxErrors.get()} beaconsHeard=${beaconsHeard.get()} " +
                "meshBeaconsHeard=${meshBeaconsHeard.get()} " +
                "${rxKinds.entries.sortedBy { it.key }.joinToString(prefix = "{", postfix = "}") { "${it.key}=${it.value.get()}" }} " +
                "mgmtToSupplicant=${mgmtDelivered.get()} " +
                "${mgmtKinds.entries.sortedBy { it.key }.joinToString(prefix = "[", postfix = "]") { "${it.key}=${it.value.get()}" }} " +
                "data[ok=${dataOk.get()} badMic=${dataBadMic.get()} noKey=${dataNoKey.get()} replay=${dataReplay.get()} " +
                "clear=${dataClear.get()} unparsed=${dataUnparsed.get()} sent=${dataSent.get()}] " +
                "protectedMgmt[noKey=${protectedNoKey.get()} badMic=${protectedBadMic.get()} replay=${protectedReplay.get()} " +
                "${protectedKinds.entries.sortedBy { it.key }.joinToString(prefix = "{", postfix = "}") { "${it.key}=${it.value.get()}" }}] " +
                "hwmp[preq=${hwmpPreq.get()} prep=${hwmpPrep.get()}] " +
                "beaconsSent=${beaconsSent.get()} mgmtSent=${mgmtSent.get()} " +
                "${mgmtSentKinds.entries.sortedBy { it.key }.joinToString(prefix = "[", postfix = "]") { "${it.key}=${it.value.get()}" }} " +
                "txStatus=${txStatus.get()}"
    }

    class ProfileMismatch(message: String) : IllegalStateException(message)

    @Volatile var listener: Listener? = null
    val stats = Stats()

    /** Where decrypted mesh data frames from peers go (batman-adv, once it is running), with the RSSI in dBm. */
    @Volatile var dataSink: ((MeshData.Frame, Int) -> Unit)? = null

    /**
     * Called with the transmit power the firmware applied when the channel was set, which is the most it allows for this
     * country, channel and bandwidth, before any override of ours. The app keeps it so its power list can stop there.
     */
    @Volatile var onChannelPower: ((Double) -> Unit)? = null

    /** The power the radio runs at once the mesh is joined, in dBm: the profile's setting as the firmware applied it, else the limit. */
    @Volatile var onPowerApplied: ((Double) -> Unit)? = null

    /** Keys wpa_supplicant installed: per-peer pairwise and group keys, our own group key. */
    val keys = MeshKeys()

    private class Station(val addr: ByteArray, val aid: Int) {
        /** The state the firmware has been told about (enum ieee80211_sta_state). */
        var chipState = StaState.NOTEXIST
    }

    private val stations = ConcurrentHashMap<String, Station>()

    /** The chip's MAC address (OTP/host table); this is our mesh point address. */
    val macAddress: ByteArray
        get() = hw.extendedHostTable?.macAddress ?: error("firmware not booted")

    private val channel get() = profile.channel

    // --- what wpa_supplicant tells the driver before join_mesh; each is verified against the profile -----------
    fun setChannel(freqKhz: Int, opBwMhz: Int, primBwMhz: Int, prim1MhzIdx: Int) {
        val c = channel
        if (freqKhz != c.freqKhz || opBwMhz != c.opBwMhz || primBwMhz != c.primBwMhz || prim1MhzIdx != c.prim1MhzIdx) {
            throw ProfileMismatch(
                "supplicant tuned $freqKhz kHz bw=$opBwMhz primary=${primBwMhz}MHz idx=$prim1MhzIdx but the profile says $c",
            )
        }
    }

    fun setOpClass(opClass: Int, primaryGlobalOpClass: Int) {
        val c = channel
        if (opClass != c.opClass || primaryGlobalOpClass != c.primaryGlobalOpClass) {
            throw ProfileMismatch(
                "supplicant op class $opClass/$primaryGlobalOpClass but the profile derives ${c.opClass}/${c.primaryGlobalOpClass}",
            )
        }
    }

    /**
     * set_mesh_config (morse_cmd_set_mesh_config, mesh.c:163): wpa_supplicant calls it *after* join_mesh, once the mesh
     * ID and MBCA settings are known, and this is where the firmware is told to start the mesh
     * (morse_cmd_cfg_mesh_bss -> MESH_CONFIG START).
     */
    fun setMeshConfig(meshId: ByteArray, @Suppress("UNUSED_PARAMETER") maxPlinks: Int) {
        if (!meshId.contentEquals(profile.meshIdBytes)) throw ProfileMismatch("supplicant mesh ID differs from the profile")
        check(joined) { "set_mesh_config before join_mesh" }
        if (started) return
        val m = profile.profile.mbca
        val cmds = hw.commands ?: error("no command channel")
        // The firmware schedules our host-generated beacons through MBCA TBTT selection and halts without it.
        cmds.meshConfig(
            vifId, start = true, beaconing = true, mbcaConfig = m.config,
            minBeaconGapMs = m.minBeaconGapMs,
            mbssStartScanDurationMs = m.mbssStartScanDurationMs,
            tbttAdjIntervalMs = (m.tbttAdjIntervalSec * 1000).coerceAtMost(0xFFFF),
        )
        started = true
        log("mesh: '${profile.profile.meshId}' started, beaconing every ${profile.profile.beaconIntervalTu} TU")
    }

    fun setMbca(conf: BridgeRequest.MbcaConf) {
        if (conf.config != profile.profile.mbca.config) {
            throw ProfileMismatch("supplicant MBCA config ${conf.config} but the profile says ${profile.profile.mbca.config}")
        }
    }

    // --- running state ------------------------------------------------------------------------------------
    @Volatile private var vifId = -1
    @Volatile private var beaconParams: MeshBeaconParams? = null
    @Volatile private var epochUs = 0L
    @Volatile private var joined = false
    @Volatile private var started = false
    private var mgmtSeq = 0
    private var beaconCount = 0
    private val lastCandidateMs = ConcurrentHashMap<String, Long>()

    /** Mesh points whose beacons (same beacon interval) we have heard recently: address -> last heard (ms). */
    private val neighbours = ConcurrentHashMap<String, Long>()

    /** morse_dot11ah_find_no_of_mesh_neighbors: neighbours seen within the entry validity window. */
    private fun neighbourCount(): Int {
        val horizon = nowMs() - NEIGHBOUR_VALIDITY_MS
        neighbours.entries.removeIf { it.value < horizon }
        return neighbours.size
    }

    /** True once the mesh has been started in the firmware (beacons are being requested). */
    val isRunning: Boolean get() = started
    val vif: Int get() = vifId

    /**
     * join_mesh: create the firmware interface, tune, configure the BSS and arm the beacon timer, in the order the Linux
     * driver does (add_interface -> channel -> bss_info_changed: BSS_CONFIG then BSS_BEACON_CONFIG). The mesh itself is
     * started by [setMeshConfig]; the firmware then raises the per-vif beacon interrupt before every TBTT and
     * [onBeaconIrq] supplies the beacon.
     */
    fun join(req: BridgeRequest.JoinMesh) {
        check(!joined) { "mesh already joined" }
        val cmds = hw.commands ?: error("no command channel")
        val p = profile.profile
        if (!req.meshId.contentEquals(profile.meshIdBytes)) throw ProfileMismatch("supplicant joined a different mesh ID than the profile")
        if (req.beaconIntTu != p.beaconIntervalTu) throw ProfileMismatch("supplicant beacon interval ${req.beaconIntTu} != profile ${p.beaconIntervalTu}")
        val rsn = findElement(req.ies, Eid.RSN)

        // morse_mac_ops_start: slow clock, host-side crypto (key slots and PN hand-off are then not our problem) and the
        // hardware-wide dynamic power-save timeout
        cmds.softMacStart(cryptoInHost = true)
        val id = cmds.addInterface(macAddress, IfType.MESH)
        vifId = id

        // morse_mac_vif_init_common: ask *this vif* what the chip can do. The S1G capabilities element is built from
        // that answer (morse_mac_set_s1g_capab), not from a constant.
        val caps = cmds.getCapabilities(id)
        val s1gCaps = S1gCapabilities.build(caps, S1gCapabilityOptions())
        log("mesh: $caps")
        beaconParams = MeshBeaconParams(
            sa = macAddress, meshId = profile.meshIdBytes, beaconIntervalTu = p.beaconIntervalTu, dtimPeriod = p.dtimPeriod,
            channel = channel, rsnElement = rsn, s1gCapabilities = s1gCaps,
            meshConfig = MeshConfigIe(
                authenticationProtocol = if (req.flags and Bridge.MESH_FLAG_SAE_AUTH != 0) 1 else 0,
                acceptingPeerings = true,
                forwarding = p.forwarding,
                mbcaEnabled = p.mbca.config != 0, // morse_enable_mbca_capability (beacon.c, mesh.h:171)
            ),
        )
        epochUs = nowUs()
        // mac80211 programs the four EDCA queues (conf_tx) when it brings an interface up; the firmware needs them
        // before it will time beacons or transmit
        for (e in QosDefaults.MESH) cmds.setQosParams(id, e)
        hw.onBeaconIrq = { v -> if (v == vifId) onBeaconIrq() }
        hw.beaconIrqEnable(id, true) // morse_beacon_init at add_interface
        val set = cmds.setChannel(channel.freqKhz * 1000, channel.opBwMhz, channel.primBwMhz, channel.prim1MhzIdx)
        // The SET_CHANNEL answer is the power the firmware has *now*, and the firmware keeps the last SET_TXPOWER it was
        // given across a mesh restart: after a test at 10 dBm it answers 10 for every channel until the dongle is power
        // cycled. That is not the radio's limit, so it is only logged. The limit is what the firmware applies when asked
        // for the chip's rating: it takes the request down to what the calibration file and the country allow for this
        // channel (24.0 on US channel 46 at 2 MHz, whatever was asked). Nothing has been transmitted yet, and the
        // profile's own setting goes on straight after, so the probe never reaches the air. With no setting in the
        // profile ("maximum") the radio is left at the limit, which also undoes a leftover lower power.
        val limit = runCatching { cmds.setTxPower(TxPower.CHIP_MAX_DBM) }.getOrNull()
        log("mesh: vif $id on $channel, tx power was ${set.txPowerDbm} dBm, this radio allows up to ${limit ?: "an unknown"} dBm here")
        limit?.let { runCatching { onChannelPower?.invoke(it) } }
        val running = p.txPowerDbm?.let { dbm ->
            val applied = cmds.setTxPower(dbm) // morse_mac_set_txpower
            log("mesh: tx power set to $applied dBm (profile asked for $dbm)")
            applied
        } ?: limit
        running?.let { runCatching { onPowerApplied?.invoke(it) } }
        runCatching { cmds.setBssid(id, macAddress) }
            .onFailure { log("mesh: BSSID_SET refused (${it.message}); continuing") }
        cmds.configBss(id, p.beaconIntervalTu, p.dtimPeriod, 0)
        // morse_process_beaconing_mode_change. The softMAC firmware on a mesh vif has been seen to answer this with a
        // status Linux has no name for (0xffff8000); the mesh start below is what actually gates beaconing, so a
        // refusal is reported but not fatal.
        runCatching { cmds.configBeaconTimer(id, true) }
            .onFailure { log("mesh: BSS_BEACON_CONFIG refused (${it.message}); continuing") }
        joined = true
        log("mesh: interface up, waiting for set_mesh_config")
    }

    fun leave() {
        if (!joined) return
        val wasStarted = started
        started = false
        joined = false
        val cmds = hw.commands
        val id = vifId
        runCatching { hw.beaconIrqEnable(id, false) }
        hw.onBeaconIrq = null
        if (cmds != null) {
            if (wasStarted) runCatching { cmds.meshConfig(id, start = false, beaconing = false) } // morse_cmd_cfg_mesh_bss(stop)
            runCatching { cmds.configBeaconTimer(id, false) }
            runCatching { cmds.removeInterface(id) }
        }
        vifId = -1
        lastCandidateMs.clear()
        neighbours.clear()
        stations.clear()
        keys.clear()
        beaconCount = 0
        log("mesh: left")
    }

    // --- beacons ------------------------------------------------------------------------------------------

    /** morse_beacon_tasklet: build the next beacon and hand it to the chip on the beacon queue. */
    private fun onBeaconIrq() {
        val p = beaconParams ?: return
        val yaps = hw.yaps ?: return
        val ts = (nowUs() - epochUs) and 0xFFFFFFFFL
        // morse_beacon_insert_ies: every report-interval beacons, if mesh neighbours are known, reserve a Beacon Timing
        // element for the firmware to fill
        val mbca = profile.profile.mbca
        var timing = 0
        if (mbca.config != 0) {
            val addTiming = beaconCount % maxOf(1, mbca.beaconTimingReportInterval) == 0
            if (addTiming) {
                beaconCount = 0
                timing = minOf(neighbourCount(), MAX_BEACON_TIMING_ENTRIES)
            }
            beaconCount++
        }
        val frame = MeshBeacon.build(p, ts, beaconTimingNeighbors = timing)
        // Beacons go out at the primary bandwidth when sub-bands are enabled (the default), like mgmt frames.
        yaps.enqueue(Yaps.BEACON_Q, SkbHeader.txPacket(SkbChan.BEACON, frame, TxInfo.beacon(vifId, channel.primBwMhz)))
        stats.beaconsSent.incrementAndGet()
        yaps.service() // the queue is only drained when the YAPS engine runs; this is the TBTT deadline
    }

    // --- management TX ------------------------------------------------------------------------------------

    /**
     * A management frame built by wpa_supplicant (SAE auth, peering action) goes out on the management queue
     * (morse_mac_tx_mgmt_frame, mac.c:6410): mac80211 numbers management frames, so we do too.
     */
    fun sendMgmt(frame: ByteArray) {
        val yaps = hw.yaps ?: error("no chip interface")
        check(joined) { "mesh not joined" }
        require(frame.size >= 24) { "short management frame" }
        // Peering Open/Confirm go out in S1G form (HT elements replaced by S1G capabilities and operation)
        val params = beaconParams
        val converted =
            params?.let { MpmFrames.toS1g(frame, it.s1gCapabilities, S1gOperation.of(channel).toBytes()) }
        if (trace) log("tx mgmt ${hex(frame, 40)}${if (converted != null) " -> s1g ${hex(converted, 40)}" else ""}")
        val out = (converted ?: frame).copyOf()
        val seq = synchronized(this) { mgmtSeq = (mgmtSeq + 1) and 0xFFF; mgmtSeq }
        out[22] = ((seq shl 4) and 0xF0).toByte() // sequence control: seq number in bits 4-15, fragment 0
        out[23] = (seq shr 4).toByte()
        val group = (out[4].toInt() and 1) != 0
        yaps.enqueue(Yaps.MGMT_Q, SkbHeader.txPacket(SkbChan.MGMT, out, TxInfo.mgmt(vifId, channel.primBwMhz, group)))
        stats.mgmtSent.incrementAndGet()
        stats.mgmtSentKinds.computeIfAbsent(mgmtName(out)) { AtomicLong() }.incrementAndGet()
        yaps.service()
    }

    // --- stations and keys (wpa_supplicant's sta_add / sta_remove / set_key) ------------------------------------

    /**
     * A peer-link state change. When the link is established the firmware is told the peer is an authorized
     * station, stepping through the states mac80211 would (morse_mac_ops_sta_state, mac.c:5101); when it is
     * not (closing, holding, blocked) the peer drops back to "none".
     */
    fun stationUpdate(addr: ByteArray, plinkState: Int) {
        val mac = MeshKeys.mac(addr)
        val st = stations.computeIfAbsent(mac) { Station(addr.copyOf(), allocAid()) }
        val cmds = hw.commands ?: return
        val id = vifId
        if (id < 0) return
        try {
            when {
                plinkState == PLINK_ESTAB && st.chipState < StaState.AUTHORIZED -> {
                    // NOTEXIST -> NONE is not sent to the firmware (mac.c:5126); every later step is
                    if (st.chipState == StaState.NOTEXIST) st.chipState = StaState.NONE
                    for (s in intArrayOf(StaState.AUTH, StaState.ASSOC, StaState.AUTHORIZED)) {
                        if (s > st.chipState) { cmds.setStaState(id, st.addr, st.aid, s); st.chipState = s }
                    }
                    log("mesh: peer $mac established (aid ${st.aid})")
                }
                plinkState >= PLINK_HOLDING && st.chipState > StaState.NONE -> {
                    cmds.setStaState(id, st.addr, st.aid, StaState.NONE)
                    st.chipState = StaState.NONE
                    log("mesh: peer $mac link closed")
                }
            }
        } catch (e: Exception) {
            log("mesh: firmware refused station state for $mac: ${e.message}")
        }
    }

    fun stationRemove(addr: ByteArray) {
        val mac = MeshKeys.mac(addr)
        val st = stations.remove(mac)
        keys.removePeer(addr)
        val cmds = hw.commands
        if (st != null && st.chipState > StaState.NONE && cmds != null && vifId >= 0) {
            runCatching { cmds.setStaState(vifId, st.addr, st.aid, StaState.NONE) }
        }
    }

    private fun allocAid(): Int {
        val used = stations.values.map { it.aid }.toSet()
        return (1..MAX_AID).first { it !in used }
    }

    fun installKey(alg: Int, addr: ByteArray?, keyIdx: Int, flags: Int, seq: ByteArray, key: ByteArray): String =
        keys.install(alg, addr, keyIdx, flags, seq, key)

    // --- data ---------------------------------------------------------------------------------------------

    @Volatile private var dataSeq = 0
    @Volatile private var meshSeq = 0L
    private val txLock = Any()
    @Volatile private var dataLogged = 0

    /**
     * Sends [payload] as a mesh data frame to [da] (a neighbour's address, or a group address for everyone),
     * protected with the matching key. Returns false, sending nothing, if the mesh is not up or there is no key
     * for the destination — frames are only ever sent to peers we have an established link with.
     */
    fun sendData(da: ByteArray, etherType: Int, payload: ByteArray, tid: Int = 0): Boolean {
        val yaps = hw.yaps ?: return false
        if (!joined || vifId < 0) return false
        val group = (da[0].toInt() and 1) != 0
        val key = (if (group) keys.ownGroup() else keys.pairwise(da)) ?: return false
        val ta = macAddress
        // PN allocation and queueing stay together so frames reach the chip in PN order. The chip is serviced after
        // the lock is released: the receive thread holds the YAPS lock and takes txLock to answer path requests, so
        // waiting for the YAPS lock while holding txLock would deadlock.
        synchronized(txLock) {
            dataSeq = (dataSeq + 1) and 0xFFF
            meshSeq++
            val built = MeshData.build(da, ta, da, ta, tid, dataSeq, meshSeq, MeshData.DEFAULT_TTL, etherType, payload)
            val frame = Ccmp.encrypt(key.tk, built.header, built.body, key.nextTxPn(), key.keyId)
            // A unicast frame goes out with a chain of rates the neighbour is known to carry (see RateControl); a group
            // frame, which nobody acknowledges, stays at the robust rate.
            val plan = if (group) null else rates.plan(da)
            yaps.enqueue(
                Yaps.TX_Q,
                SkbHeader.txPacket(SkbChan.DATA, frame, TxInfo.data(vifId, channel.opBwMhz, group, tid, plan?.rates, plan?.pktId ?: 0)),
            )
        }
        yaps.service()
        stats.dataSent.incrementAndGet()
        return true
    }

    /**
     * Sends a protected (CCMP) unicast action frame with [body] to the peer [da]. Only queues: it is called while
     * received frames are being dispatched, from inside the YAPS service pass that sends the queue afterwards.
     */
    private fun sendProtectedAction(da: ByteArray, body: ByteArray, name: String): Boolean {
        val yaps = hw.yaps ?: return false
        if (!joined || vifId < 0) return false
        val key = keys.pairwise(da) ?: return false
        val seq = synchronized(this) { mgmtSeq = (mgmtSeq + 1) and 0xFFF; mgmtSeq }
        val h = ByteArray(24)
        h[0] = 0xD0.toByte() // action; the Protected bit is set by the encryption
        da.copyInto(h, 4)
        macAddress.copyInto(h, 10)
        macAddress.copyInto(h, 16) // BSSID of a mesh is the sender's address
        h[22] = ((seq shl 4) and 0xF0).toByte()
        h[23] = (seq shr 4).toByte()
        synchronized(txLock) {
            val frame = Ccmp.encrypt(key.tk, h, body, key.nextTxPn(), key.keyId)
            yaps.enqueue(Yaps.MGMT_Q, SkbHeader.txPacket(SkbChan.MGMT, frame, TxInfo.mgmt(vifId, channel.primBwMhz, false)))
        }
        stats.mgmtSent.incrementAndGet()
        stats.mgmtSentKinds.computeIfAbsent(name) { AtomicLong() }.incrementAndGet()
        return true
    }

    /** HWMP sequence number of this node (mesh_hwmp.c ifmsh->sn). */
    @Volatile private var hwmpSn = 0L

    /** A Path Request naming us as target gets a Path Reply back to the neighbour that sent it. */
    private fun onHwmp(ta: ByteArray, body: ByteArray) {
        for ((id, v) in Hwmp.elements(body)) {
            if (id != Hwmp.EID_PREQ) continue
            val q = Hwmp.parsePreq(v) ?: continue
            stats.hwmpPreq.incrementAndGet()
            if (q.targets.none { it.addr.contentEquals(macAddress) }) continue
            val sn = synchronized(this) { ++hwmpSn }
            val prep = Hwmp.prepBody(macAddress, sn, q.lifetime, 0, q.orig, q.origSn)
            if (sendProtectedAction(ta, prep, "action/13:1(prep)")) stats.hwmpPrep.incrementAndGet()
        }
    }

    /** Peers with an established link, as the firmware knows them. */
    fun establishedPeers(): List<ByteArray> =
        stations.values.filter { it.chipState == StaState.AUTHORIZED }.map { it.addr }

    private fun onData(f: ByteArray, rssi: Int) {
        val c = (f[0].toInt() and 0xFF) or ((f[1].toInt() and 0xFF) shl 8)
        if ((c shr 4) and 0xF != 8) return // QoS data only; QoS-null and the rest carry nothing for us
        if (c and Ccmp.FC_PROTECTED == 0) { stats.dataClear.incrementAndGet(); return }
        val ra = f.copyOfRange(4, 10)
        val ta = f.copyOfRange(10, 16)
        if (ta.contentEquals(macAddress)) return
        val group = (ra[0].toInt() and 1) != 0
        if (!group && !ra.contentEquals(macAddress)) return
        val (_, keyId) = Ccmp.peek(f) ?: run { stats.dataUnparsed.incrementAndGet(); return }
        val key = (if (group) keys.peerGroup(ta, keyId) else keys.pairwise(ta))
            ?: run { stats.dataNoKey.incrementAndGet(); return }
        val d = Ccmp.decrypt(key.tk, f) ?: run { stats.dataBadMic.incrementAndGet(); return }
        val qcOff = if (c and 0x0300 == 0x0300) 30 else 24
        if (!key.acceptRx(d.header[qcOff].toInt() and 0xF, d.pn)) { stats.dataReplay.incrementAndGet(); return }
        val m = MeshData.parse(d.header, d.body) ?: run { stats.dataUnparsed.incrementAndGet(); return }
        stats.dataOk.incrementAndGet()
        if (trace && dataLogged < DATA_TRACE_LIMIT) {
            dataLogged++
            log("rx data from ${MeshKeys.mac(m.ta)} ${if (m.group) "group" else "unicast"} ethertype=0x%04x ttl=${m.ttl} len=${m.payload.size} ${hex(m.payload, 28)}".format(m.etherType))
        }
        dataSink?.invoke(m, rssi)
    }

    /** Rate control for the unicast data frames (see [RateControl]); one per operating width. */
    private val rates by lazy { RateControl(channel.opBwMhz) }
    @Volatile private var statusLogged = 0
    @Volatile private var lastRateLogMs = 0L

    /** What each neighbour's rate is at now, for the diagnostics line. */
    fun rateSummary(): String = rates.describe()

    /** The link to one neighbour, by its radio address: rate, air speed and delivery chance, if any frame has gone to it. */
    fun linkOf(neighbourMac: String): LinkInfo? = rates.linkOf(neighbourMac)

    /**
     * `struct morse_skb_tx_status` (skb_header.h): flags u32, pkt_id u32, tid, channel, per-attempt A-MPDU and
     * missing-block-ack bitmaps (u8 each), then four (rate code u32, tries u8) pairs, packed. Not acknowledged when
     * the NO_ACK flag is set. The first few are logged so the reading can be checked against the air.
     */
    private fun onTxStatus(header: SkbHeader, skb: ByteArray) {
        // the status packet's payload is an array of 32-byte entries (skbq.c morse_skbq_tx_status_process: count = len / 32)
        var o = header.payloadOffset
        val end = minOf(o + header.len, skb.size)
        while (o + TX_STATUS_SIZE <= end) {
            onTxStatusEntry(skb, o)
            o += TX_STATUS_SIZE
        }
    }

    private fun onTxStatusEntry(b: ByteArray, o: Int) {
        fun le32(p: Int) = (b[o + p].toInt() and 0xFF) or ((b[o + p + 1].toInt() and 0xFF) shl 8) or ((b[o + p + 2].toInt() and 0xFF) shl 16) or ((b[o + p + 3].toInt() and 0xFF) shl 24)
        val flags = le32(0)
        val pktId = le32(4)
        val chan = b[o + 9].toInt() and 0xFF
        val used = ArrayList<RateControl.Used>(4)
        for (i in 0 until 4) {
            val code = le32(12 + 5 * i)
            val tries = b[o + 16 + 5 * i].toInt() and 0xFF
            if (tries > 0) used += RateControl.Used(RateControl.mcsOf(code), tries)
        }
        if (pktId == 0 || chan != SkbChan.DATA) return // a beacon, a management frame or a group frame: not one to adapt on
        if (statusLogged < 24) {
            statusLogged++
            log("mesh: tx status pkt=$pktId flags=0x%x rates=${used.joinToString(",") { "MCS${it.mcs}x${it.tries}" }}".format(flags))
        }
        val now = nowMs()
        if (now - lastRateLogMs >= RATE_LOG_EVERY_MS) {
            lastRateLogMs = now
            log("mesh: rates ${rates.describe()}")
        }
        // a frame the chip dropped without sending (page invalid, duty cycle) or bounced for power save says nothing about the rate
        if (flags and (TX_STATUS_PS_FILTERED or TX_STATUS_PAGE_INVALID or TX_STATUS_DUTY_CYCLE_CANT_SEND) != 0) return
        rates.onStatus(pktId, flags and TxFlags.NO_ACK == 0, used)
    }

    // --- RX -----------------------------------------------------------------------------------------------

    /** Plug into `CommandChannel.onDataFrame`. */
    fun onRx(queue: Int, header: SkbHeader, skb: ByteArray) {
        if (queue == Yaps.TX_STATUS_Q) { stats.txStatus.incrementAndGet(); onTxStatus(header, skb); return }
        if (queue != Yaps.RX_Q) return
        if (header.channel != SkbChan.DATA && header.channel != SkbChan.NDP_FRAMES && header.channel != SkbChan.MGMT) return
        val end = header.payloadOffset + header.len
        if (end > skb.size) return
        stats.rxFrames.incrementAndGet()
        val rx = header.rxStatus()
        if (rx.error || rx.crcError) { stats.rxErrors.incrementAndGet(); return }
        var frame = skb.copyOfRange(header.payloadOffset, end)
        if (rx.fcsIncluded && frame.size > 4) frame = frame.copyOf(frame.size - 4)
        if (frame.size < 2) return
        val fc = (frame[0].toInt() and 0xFF) or ((frame[1].toInt() and 0xFF) shl 8)
        val type = (fc shr 2) and 3
        val subtype = (fc shr 4) and 0xF
        val freqKhz = rx.freq100kHz * 100
        stats.rxKinds.computeIfAbsent("${KIND_NAMES[type]}/$subtype") { AtomicLong() }.incrementAndGet()
        when {
            type == 3 && subtype == 1 -> onS1gBeacon(frame, rx.rssi) // extension frame, S1G beacon
            type == 0 -> onMgmt(frame, freqKhz, rx.rssi)
            type == 2 -> onData(frame, rx.rssi)
            else -> Unit // control frames are handled by the radio
        }
    }

    private fun onS1gBeacon(f: ByteArray, rssi: Int) {
        stats.beaconsHeard.incrementAndGet()
        if (f.size < MeshBeacon.HEADER_SIZE) return
        val fc = (f[0].toInt() and 0xFF) or ((f[1].toInt() and 0xFF) shl 8)
        var o = MeshBeacon.HEADER_SIZE
        if (fc and 0x0100 != 0) o += 3 // next TBTT
        if (fc and 0x0200 != 0) o += 4 // compressed SSID
        if (fc and 0x0400 != 0) o += 1 // access network options
        if (o > f.size) return
        val ies = S1gFrames.ies(f, o)
        val meshIdIe = ies.firstOrNull { it.first == Eid.MESH_ID }?.second ?: return
        val meshCfg = ies.firstOrNull { it.first == Eid.MESH_CONFIG }?.second ?: return
        if (!meshIdIe.contentEquals(profile.meshIdBytes) || meshCfg.size < 7) return
        stats.meshBeaconsHeard.incrementAndGet()
        val sa = f.copyOfRange(4, 10)
        if (sa.contentEquals(macAddress)) return
        val key = sa.joinToString(":") { "%02x".format(it) }
        val now = nowMs()
        // MBCA neighbour table: only beacons with our interval count (mesh.h / dot11ah_main.c:449)
        val theirInterval = ies.firstOrNull { it.first == Eid.S1G_BEACON_COMPAT }?.second
            ?.takeIf { it.size >= 4 }?.let { (it[2].toInt() and 0xFF) or ((it[3].toInt() and 0xFF) shl 8) }
        if (theirInterval == profile.profile.beaconIntervalTu * profile.profile.dtimPeriod) neighbours[key] = now
        // Peers wpa_supplicant already knows are ignored by it, but do not flood it with every beacon.
        val last = lastCandidateMs[key]
        if (last != null && now - last < CANDIDATE_RENOTIFY_MS) return
        lastCandidateMs[key] = now

        // wpa_supplicant parses 802.11n-style elements: give it what a Linux mesh beacon would have carried.
        val out = java.io.ByteArrayOutputStream()
        out.write(SUPPORTED_RATES)
        for ((id, body) in ies) if (id == Eid.MESH_ID || id == Eid.MESH_CONFIG || id == Eid.RSN) {
            out.write(id); out.write(body.size); out.write(body)
        }
        listener?.onPeerCandidate(sa, rssi, out.toByteArray())
    }

    private fun onMgmt(f: ByteArray, freqKhz: Int, rssi: Int) {
        if (f.size < 24) return
        val da = f.copyOfRange(4, 10)
        val forUs = da.contentEquals(macAddress) || (da[0].toInt() and 1) != 0
        if (!forUs) return
        if (f[1].toInt() and 0x40 != 0) { // protected: a robust action frame sent to us under the pairwise key
            onProtectedMgmt(f)
            return
        }
        stats.mgmtDelivered.incrementAndGet()
        stats.mgmtKinds.computeIfAbsent(mgmtName(f)) { AtomicLong() }.incrementAndGet()
        // Peering Open/Confirm arrive in S1G form; wpa_supplicant wants the 11n form it would see on Linux
        val converted = MpmFrames.toDot11(f)
        if (trace && (f[0].toInt() and 0xFC) == 0xD0) log("rx mgmt ${hex(f, 48)}${if (converted != null) " -> 11n ${hex(converted, 48)}" else ""}")
        listener?.onMgmtFrame(freqKhz, rssi, converted ?: f)
    }

    private fun onProtectedMgmt(f: ByteArray) {
        val ta = f.copyOfRange(10, 16)
        val group = (f[4].toInt() and 1) != 0
        val keyId = Ccmp.peek(f)?.second ?: 0
        val key = (if (group) keys.peerGroup(ta, keyId) else keys.pairwise(ta))
            ?: run { stats.protectedNoKey.incrementAndGet(); return }
        val d = Ccmp.decrypt(key.tk, f) ?: run {
            stats.protectedBadMic.incrementAndGet()
            if (trace && protectedLogged < DATA_TRACE_LIMIT) {
                protectedLogged++
                log("rx protected mgmt BAD MIC ${if (group) "group" else "unicast"} keyId=$keyId ${hex(f, 64)}")
            }
            return
        }
        if (!key.acceptRx(MeshKeys.MGMT_COUNTER, d.pn)) { stats.protectedReplay.incrementAndGet(); return }
        val name = if (d.body.size >= 2) "action/${d.body[0].toInt() and 0xFF}:${d.body[1].toInt() and 0xFF}" else "short"
        stats.protectedKinds.computeIfAbsent(name) { AtomicLong() }.incrementAndGet()
        if (d.body.size >= 2 && d.body[0].toInt() == Hwmp.CATEGORY_MESH && d.body[1].toInt() == Hwmp.ACTION_PATH_SELECTION) {
            onHwmp(ta, d.body)
        }
        if (trace && protectedLogged < DATA_TRACE_LIMIT) {
            protectedLogged++
            log("rx protected mgmt from ${MeshKeys.mac(ta)} $name len=${d.body.size} ${hex(d.body, 96)}")
        }
    }

    @Volatile private var protectedLogged = 0

    /** "auth", "action/15:1" (category:action code) and so on, for the statistics. */
    private fun mgmtName(f: ByteArray): String {
        val subtype = (f[0].toInt() shr 4) and 0xF
        return when (subtype) {
            0 -> "assoc-req"; 1 -> "assoc-resp"; 4 -> "probe-req"; 5 -> "probe-resp"; 10 -> "disassoc"
            11 -> "auth"; 12 -> "deauth"
            13 -> if (f.size > 25) "action/${f[24].toInt() and 0xFF}:${f[25].toInt() and 0xFF}" else "action"
            else -> "subtype$subtype"
        }
    }

    private fun hex(b: ByteArray, max: Int) =
        b.take(max).joinToString("") { "%02x".format(it) } + if (b.size > max) "…(${b.size}B)" else ""

    companion object {
        private val KIND_NAMES = arrayOf("mgmt", "ctl", "data", "ext")
        private const val DATA_TRACE_LIMIT = 12

        /** sizeof(struct morse_skb_tx_status), and the status flags that say the frame never reached the air (skb_header.h). */
        private const val TX_STATUS_SIZE = 32
        private const val RATE_LOG_EVERY_MS = 20_000L
        private const val TX_STATUS_PS_FILTERED = 1 shl 15
        private const val TX_STATUS_PAGE_INVALID = 1 shl 17
        private const val TX_STATUS_DUTY_CYCLE_CANT_SEND = 1 shl 19
        private const val MAX_AID = 2007

        // wpa_supplicant's enum mesh_plink_state (common/defs.h)
        const val PLINK_ESTAB = 5
        const val PLINK_HOLDING = 6
        private const val CANDIDATE_RENOTIFY_MS = 10_000L

        /** MESH_CONFIG_NEIGHBOR_ENTRY_VALIDITY_IN_TU (mesh.h) = 524288 TU of 1.024 ms. */
        private const val NEIGHBOUR_VALIDITY_MS = 524_288L * 1024 / 1000

        /** MORSE_MESH_MAX_BEACON_INFO_ENTRIES (mesh.h) */
        private const val MAX_BEACON_TIMING_ENTRIES = 20

        /** 802.11a rates 6(B) 9 12(B) 18 24(B) 36 48 54 — S1G beacons carry none, wpa_supplicant insists on some. */
        private val SUPPORTED_RATES = byteArrayOf(
            Eid.SUPPORTED_RATES.toByte(), 8, 0x8c.toByte(), 0x12, 0x98.toByte(), 0x24, 0xb0.toByte(), 0x48, 0x60, 0x6c,
        )

        fun findElement(ies: ByteArray, id: Int): ByteArray? {
            var o = 0
            while (o + 2 <= ies.size) {
                val len = ies[o + 1].toInt() and 0xFF
                if (o + 2 + len > ies.size) return null
                if ((ies[o].toInt() and 0xFF) == id) return ies.copyOfRange(o, o + 2 + len)
                o += 2 + len
            }
            return null
        }
    }
}
