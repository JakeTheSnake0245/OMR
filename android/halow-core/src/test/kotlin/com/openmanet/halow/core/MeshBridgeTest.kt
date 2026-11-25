// SPDX-License-Identifier: GPL-2.0-or-later
package com.openmanet.halow.core

import com.openmanet.halow.core.TestProfiles.hex
import com.openmanet.halow.core.chip.BcfImage
import com.openmanet.halow.core.chip.FakeClock
import com.openmanet.halow.core.chip.FirmwareImage
import com.openmanet.halow.core.chip.Mm81xx
import com.openmanet.halow.core.chip.MorseHw
import com.openmanet.halow.core.fake.FakeMm8108
import com.openmanet.halow.core.fake.FakeMorseDevice
import com.openmanet.halow.core.hostif.Cmd
import com.openmanet.halow.core.hostif.CmdIds
import com.openmanet.halow.core.mesh.Bridge
import com.openmanet.halow.core.mesh.BridgeCodec
import com.openmanet.halow.core.mesh.BridgeFrame
import com.openmanet.halow.core.mesh.BridgeRequest
import com.openmanet.halow.core.mesh.Ccmp
import com.openmanet.halow.core.mesh.Hwmp
import com.openmanet.halow.core.mesh.MeshBeacon
import com.openmanet.halow.core.mesh.MeshBeaconParams
import com.openmanet.halow.core.mesh.MeshConfigIe
import com.openmanet.halow.core.mesh.MeshData
import com.openmanet.halow.core.mesh.MeshVif
import com.openmanet.halow.core.mesh.WpasBridgeServer
import com.openmanet.halow.core.profile.MeshProfile
import com.openmanet.halow.core.profile.TxPower
import com.openmanet.halow.core.s1g.S1gCapabilities
import com.openmanet.halow.core.usb.EndpointMapResult
import com.openmanet.halow.core.usb.EndpointMapper
import com.openmanet.halow.core.usb.MorseBus
import com.openmanet.halow.core.usb.MorseUsbCommand
import com.openmanet.halow.core.yaps.SkbChan
import com.openmanet.halow.core.yaps.SkbHeader
import com.openmanet.halow.core.yaps.Yaps
import java.io.ByteArrayOutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MeshBridgeTest {

    private fun le32(v: Int) = ByteArray(4) { (v ushr (8 * it)).toByte() }

    // The RSN element wpa_supplicant handed the driver in the real run (CCMP, SAE, PMF required).
    private val rsn = hex("3014" + "0100000fac040100000fac040100000fac08c000")

    private class Rig(profile: MeshProfile = TestProfiles.hd01()) {
        val resolved = profile.resolve()
        val map = (EndpointMapper.map(FakeMorseDevice.observedInterface().endpoints) as EndpointMapResult.Ok).map
        val dev = FakeMorseDevice(map, Mm81xx.MM8108B2_ID)
        val chip = FakeMm8108(dev, Mm81xx.MM8108B2_ID)
        val hw = MorseHw(MorseBus(dev, map), FakeClock(), MorseHw.Config()) {}
        var now = 1_000_000L
        val vif = MeshVif(hw, resolved, log = {}, nowUs = { now * 1000 }, nowMs = { now })
        init {
            hw.boot(FirmwareImage.parse(TestElf.firmware()), BcfImage.parse(TestElf.bcf()))
            hw.commands!!.onDataFrame = vif::onRx
        }
    }

    /** A bridge peer: plays wpa_supplicant's driver against a running [WpasBridgeServer]. */
    private class Supplicant(vif: MeshVif) {
        private val toServer = PipedOutputStream()
        private val serverIn = PipedInputStream(toServer, 1 shl 16)
        private val serverOut = PipedOutputStream()
        private val fromServer = PipedInputStream(serverOut, 1 shl 16)
        val frames = LinkedBlockingQueue<BridgeFrame>()
        private var nextId = 0

        init {
            Thread { WpasBridgeServer(vif).serve(serverIn, serverOut) }.apply { isDaemon = true }.start()
            Thread {
                try {
                    while (true) frames.add(BridgeCodec.read(fromServer) ?: break)
                } catch (_: Exception) {
                }
            }.apply { isDaemon = true }.start()
        }

        fun request(type: Int, payload: ByteArray = ByteArray(0)): Pair<Int, ByteArray> {
            val id = ++nextId
            toServer.write(BridgeCodec.encode(BridgeFrame(type, id, payload))); toServer.flush()
            while (true) {
                val f = frames.poll(5, TimeUnit.SECONDS) ?: error("no response to 0x%04x".format(type))
                if (f.type == Bridge.RESP && f.id == id) {
                    val b = ByteBuffer.wrap(f.payload).order(ByteOrder.LITTLE_ENDIAN)
                    return b.int to f.payload.copyOfRange(4, f.payload.size)
                }
                pending.add(f)
            }
        }

        val pending = ArrayList<BridgeFrame>()
        fun event(type: Int, timeoutMs: Long = 2000): BridgeFrame? {
            pending.firstOrNull { it.type == type }?.let { pending.remove(it); return it }
            val deadline = System.currentTimeMillis() + timeoutMs
            while (true) {
                val left = deadline - System.currentTimeMillis()
                if (left <= 0) return null
                val f = frames.poll(left, TimeUnit.MILLISECONDS) ?: return null
                if (f.type == type) return f
                pending.add(f)
            }
        }

        fun close() { toServer.close() }
    }

    private fun le(vararg parts: Any): ByteArray {
        val o = ByteArrayOutputStream()
        for (p in parts) when (p) {
            is Byte -> o.write(p.toInt())
            is Int -> o.write(le32(p))
            is Short -> { o.write(p.toInt() and 0xFF); o.write((p.toInt() shr 8) and 0xFF) }
            is ByteArray -> o.write(p)
            else -> error("bad part")
        }
        return o.toByteArray()
    }

    /** The join_mesh request exactly as wpa_supplicant's driver backend encodes it (driver_halow.c layout). */
    private fun joinPayload(p: MeshProfile): ByteArray = le(
        Bridge.MESH_FLAG_USER_MPM or Bridge.MESH_FLAG_SAE_AUTH or Bridge.MESH_FLAG_AMPE,
        p.beaconIntervalTu.toShort(), p.dtimPeriod.toShort(), 0x38,
        0, 300, 20, -80, 0, 0, // auto_plinks, peer_link_timeout, max_peer_links, rssi_threshold, forwarding, nolearn
        0.toShort(), 0, 0, // ht_opmode, rootmode, gate announcements
        p.meshId.length.toByte(), p.meshId.toByteArray(), rsn.size.toShort(), rsn, 0.toByte(),
    )

    /** The calls wpa_supplicant makes while setting up the mesh, with values derived from the profile like it derives them. */
    private fun startMesh(rig: Rig, sup: Supplicant) {
        val c = rig.resolved.channel
        assertEquals(0, sup.request(Bridge.REQ_SET_S1G_CHANNEL, le(c.freqKhz, c.opBwMhz, c.primBwMhz.toByte(), c.prim1MhzIdx.toByte())).first)
        assertEquals(0, sup.request(Bridge.REQ_SET_S1G_OP_CLASS, byteArrayOf(c.opClass.toByte(), c.primaryGlobalOpClass.toByte())).first)
        assertEquals(0, sup.request(Bridge.REQ_SET_BSS_COLOR, byteArrayOf(0)).first)
        assertEquals(0, sup.request(Bridge.REQ_JOIN_MESH, joinPayload(rig.resolved.profile)).first)
        // after join_mesh wpa_supplicant sends the MBCA and dynamic-peering settings, then set_mesh_config starts the mesh
        assertEquals(0, sup.request(Bridge.REQ_MBCA_CONF, le(1.toByte(), 25.toByte(), 60.toByte(), 10.toByte(), 2048.toShort())).first)
        assertEquals(0, sup.request(Bridge.REQ_SET_MESH_DYNAMIC_PEERING, le(0.toByte(), 5.toByte(), 60)).first)
        val id = rig.resolved.profile.meshId
        assertEquals(0, sup.request(Bridge.REQ_SET_MESH_CONFIG, le(id.length.toByte(), id.toByteArray(), 0.toByte(), 20.toByte())).first)
    }

    /** A TX status packet as the chip sends it: a header and an array of 32-byte entries (flags, pkt_id, tid, channel, 2 bytes, 4 x (rate code, tries)). */
    private fun txStatusPacket(entries: List<Triple<Int, Int, List<Pair<Int, Int>>>>): Pair<SkbHeader, ByteArray> {
        val payload = ByteArray(32 * entries.size)
        entries.forEachIndexed { i, (flags, pktId, rates) ->
            val o = 32 * i
            MorseUsbCommand.putLe32(payload, o, flags)
            MorseUsbCommand.putLe32(payload, o + 4, pktId)
            payload[o + 9] = SkbChan.DATA.toByte()
            rates.forEachIndexed { r, (mcs, tries) ->
                MorseUsbCommand.putLe32(payload, o + 12 + 5 * r, (mcs shl 4) or (1 shl 11) or 1) // 2 MHz, short preamble
                payload[o + 16 + 5 * r] = tries.toByte()
            }
        }
        val header = SkbHeader(SkbHeader.SYNC, SkbChan.TX_STATUS, payload.size, 0, 0, ByteArray(32))
        return header to (header.encode() + payload)
    }

    @Test
    fun `a TX status packet teaches the rate control, however many entries it holds`() {
        val rig = Rig(); val sup = Supplicant(rig.vif)
        startMesh(rig, sup)
        assertEquals(0, setKey(sup, 3, bcast, 1, flagGroupTxDefault, ownGtk))
        assertEquals(0, setKey(sup, 3, peer, 0, flagPairwise, peerPtk))
        assertEquals(0, setKey(sup, 3, peer, 1, flagGroupRx, peerGtk))
        assertEquals("", rig.vif.rateSummary(), "nothing sent to anyone yet")
        fun sentId(): Int = MorseUsbCommand.getLe32(SkbHeader.parse(rig.chip.packetsReceived.last { it.first == Yaps.TX_Q }.second).union, 4)
        assertTrue(rig.vif.sendData(peer, 0x4305, byteArrayOf(1)))
        val a = sentId()
        assertTrue(rig.vif.sendData(peer, 0x4305, byteArrayOf(2)))
        val b = sentId()
        assertTrue(a != 0 && b != 0 && a != b)
        // one packet, two entries: the first frame got through on its first rate, the second never did
        val (h, skb) = txStatusPacket(listOf(Triple(0, a, listOf(7 to 1)), Triple(1, b, listOf(7 to 2, 0 to 4))))
        rig.vif.onRx(Yaps.TX_STATUS_Q, h, skb)
        assertEquals(1L, rig.vif.stats.txStatus.get(), "one status packet")
        assertTrue(rig.vif.rateSummary().contains("50%ok"), "one acknowledged, one not: ${rig.vif.rateSummary()}")
        // an entry for a management frame (channel not data) and one for an id we never sent are ignored without harm
        val mgmt = ByteArray(32).also { MorseUsbCommand.putLe32(it, 4, a + 1000); it[9] = SkbChan.MGMT.toByte() }
        rig.vif.onRx(Yaps.TX_STATUS_Q, SkbHeader(SkbHeader.SYNC, SkbChan.TX_STATUS, 32, 0, 0, ByteArray(32)), SkbHeader(SkbHeader.SYNC, SkbChan.TX_STATUS, 32, 0, 0, ByteArray(32)).encode() + mgmt)
        assertTrue(rig.vif.rateSummary().contains("50%ok"))
        sup.close()
    }

    // The S21 case: a test at 10 dBm left the firmware at 10, SET_CHANNEL kept answering 10, and the app took that for the
    // radio's limit and offered nothing above it, on both phones, until the limit was read from what the firmware applies.
    @Test
    fun `the radio's limit is what the firmware applies for the chip's rating, not what it said to the channel`() {
        val rig = Rig(); val sup = Supplicant(rig.vif)
        rig.chip.txPowerQdbm = 40    // 10 dBm, left over from an earlier setting
        rig.chip.maxTxPowerQdbm = 96 // the board's limit here: 24.0 dBm
        var learned: Double? = null
        rig.vif.onChannelPower = { learned = it }
        startMesh(rig, sup)
        assertEquals(24.0, learned, "the limit the app learns")
        assertEquals(96, rig.chip.txPowerQdbm, "no setting in the profile means the maximum, so the leftover 10 dBm is undone")
    }

    @Test
    fun `a power in the profile goes on after the limit is read, and the limit stays the radio's`() {
        val rig = Rig(TestProfiles.hd01().copy(txPowerDbm = 18)); val sup = Supplicant(rig.vif)
        rig.chip.maxTxPowerQdbm = 96
        var learned: Double? = null
        rig.vif.onChannelPower = { learned = it }
        startMesh(rig, sup)
        assertEquals(24.0, learned)
        assertEquals(72, rig.chip.txPowerQdbm, "18 dBm applied")
        val power = rig.chip.commandsSeen.filter { it.messageId == Cmd.SET_TXPOWER }.map { MorseUsbCommand.getLe32(it.body, 0) }
        assertEquals(listOf(TxPower.CHIP_MAX_DBM * 4, 72), power, "the rating is asked for first, then the profile's power, before the mesh starts")
        val cmds = rig.chip.commandsSeen.map { it.messageId }
        assertTrue(cmds.lastIndexOf(Cmd.SET_TXPOWER) < cmds.indexOf(CmdIds.BSS_BEACON_CONFIG), "nothing is beaconed at the probe power")
    }

    @Test
    fun `a power above what the radio does is cut to the limit`() {
        val rig = Rig(TestProfiles.hd01().copy(txPowerDbm = 26)); val sup = Supplicant(rig.vif)
        rig.chip.maxTxPowerQdbm = 96
        startMesh(rig, sup)
        assertEquals(96, rig.chip.txPowerQdbm, "26 asked, 24 applied")
    }

    @Test
    fun `a real join_mesh payload decodes`() {
        val req = BridgeRequest.parse(BridgeFrame(Bridge.REQ_JOIN_MESH, 1, joinPayload(TestProfiles.hd01()))) as BridgeRequest.JoinMesh
        assertEquals(0xd, req.flags)
        assertEquals(1000, req.beaconIntTu)
        assertEquals(1, req.dtimPeriod)
        assertEquals(20, req.maxPeerLinks)
        assertEquals(-80, req.rssiThreshold)
        assertEquals("openmanet", String(req.meshId))
        assertContentEquals(rsn, req.ies)
    }

    @Test
    fun `hello returns the chip mac and a wrong protocol version is refused`() {
        val rig = Rig(); val sup = Supplicant(rig.vif)
        val (r, mac) = sup.request(Bridge.REQ_HELLO, le(Bridge.VERSION.toShort(), "halow0".toByteArray()))
        assertEquals(0, r)
        assertContentEquals(rig.chip.macAddress, mac)
        assertEquals(-71, sup.request(Bridge.REQ_HELLO, le(99.toShort(), "x".toByteArray())).first)
        sup.close()
    }

    @Test
    fun `join_mesh programs the chip the way the Linux driver does`() {
        val rig = Rig(); val sup = Supplicant(rig.vif)
        startMesh(rig, sup)
        val cmds = rig.chip.commandsSeen.map { it.messageId }
        assertTrue(Cmd.GET_CAPABILITIES in cmds && CmdIds.GET_SET_GENERIC_PARAM in cmds && Cmd.ADD_INTERFACE in cmds &&
            Cmd.SET_CHANNEL in cmds && Cmd.BSS_CONFIG in cmds && CmdIds.BSS_BEACON_CONFIG in cmds && CmdIds.MESH_CONFIG in cmds, "commands: $cmds")
        // the Linux order: add_interface, channel, BSS_CONFIG, beacon timer, and only then (set_mesh_config) the mesh start
        assertTrue(cmds.indexOf(Cmd.ADD_INTERFACE) < cmds.indexOf(Cmd.GET_CAPABILITIES), "capabilities are asked for the new vif")
        assertEquals(rig.chip.nextVif, rig.chip.commandsSeen.first { it.messageId == Cmd.GET_CAPABILITIES }.vifId)
        assertTrue(cmds.indexOf(Cmd.ADD_INTERFACE) < cmds.indexOf(Cmd.SET_CHANNEL))
        assertTrue(cmds.indexOf(Cmd.SET_CHANNEL) < cmds.indexOf(Cmd.BSS_CONFIG))
        assertTrue(cmds.indexOf(Cmd.BSS_CONFIG) < cmds.indexOf(CmdIds.BSS_BEACON_CONFIG))
        assertTrue(cmds.indexOf(CmdIds.BSS_BEACON_CONFIG) < cmds.indexOf(CmdIds.MESH_CONFIG))
        assertEquals(1, rig.chip.commandsSeen.first { it.messageId == CmdIds.BSS_BEACON_CONFIG }.body[0].toInt()) // enabled

        // the hardware-wide start-up, as morse_mac_ops_start sends it: slow clock AUTO, crypto in host, 100 ms PS timeout
        val params = rig.chip.commandsSeen.filter { it.messageId == CmdIds.GET_SET_GENERIC_PARAM }.map { it.body }
        assertEquals(
            listOf(le(20, 0, 0, 0), le(30, 0, 0, 1), le(18, 0, 0, 100)).map { it.toList() },
            params.map { it.toList() },
        )
        val add = rig.chip.commandsSeen.first { it.messageId == Cmd.ADD_INTERFACE }
        assertContentEquals(rig.chip.macAddress + le32(5), add.body) // MORSE_CMD_INTERFACE_TYPE_MESH
        val ch = rig.chip.commandsSeen.first { it.messageId == Cmd.SET_CHANNEL }
        assertContentEquals(le32(925_000_000) + byteArrayOf(2, 1, 0, 0, 1, 0), ch.body) // 2 MHz op, 1 MHz primary idx 0
        val bss = rig.chip.commandsSeen.first { it.messageId == Cmd.BSS_CONFIG }
        assertContentEquals(hex("e803" + "0100" + "00000000"), bss.body) // 1000 TU, dtim 1, cssid 0
        val mesh = rig.chip.commandsSeen.first { it.messageId == CmdIds.MESH_CONFIG }
        // START, beaconing on, MBCA TBTT selection on (the firmware halts without it), min gap 25 ms, scan 2048 ms,
        // TBTT adjust 60 000 ms
        assertContentEquals(hex("00" + "01" + "01" + "19" + "0008" + "60ea"), mesh.body)
        assertEquals(rig.chip.nextVif, mesh.vifId)
        sup.close()
    }

    @Test
    fun `nothing is started in the firmware until set_mesh_config`() {
        val rig = Rig(); val sup = Supplicant(rig.vif)
        val c = rig.resolved.channel
        sup.request(Bridge.REQ_SET_S1G_CHANNEL, le(c.freqKhz, c.opBwMhz, c.primBwMhz.toByte(), c.prim1MhzIdx.toByte()))
        sup.request(Bridge.REQ_SET_S1G_OP_CLASS, byteArrayOf(c.opClass.toByte(), c.primaryGlobalOpClass.toByte()))
        assertEquals(0, sup.request(Bridge.REQ_JOIN_MESH, joinPayload(rig.resolved.profile)).first)
        assertTrue(rig.chip.commandsSeen.none { it.messageId == CmdIds.MESH_CONFIG }, "MESH_CONFIG must wait for set_mesh_config")
        assertTrue(!rig.vif.isRunning)
        sup.close()
    }

    @Test
    fun `a second network is programmed from its own profile`() {
        val rig = Rig(TestProfiles.fourMhz()); val sup = Supplicant(rig.vif)
        startMesh(rig, sup)
        val ch = rig.chip.commandsSeen.first { it.messageId == Cmd.SET_CHANNEL }
        assertContentEquals(le32(922_000_000) + byteArrayOf(4, 2, 2, 0, 1, 0), ch.body) // 4 MHz, 2 MHz primary, idx 2
        val bss = rig.chip.commandsSeen.first { it.messageId == Cmd.BSS_CONFIG }
        assertContentEquals(hex("f401" + "0100" + "00000000"), bss.body) // 500 TU

        rig.chip.raiseIrq(1 shl (MorseHw.BEACON_IRQ_BASE + rig.vif.vif)); rig.hw.irqHandle()
        val skb = rig.chip.packetsReceived.last { it.first == Yaps.BEACON_Q }.second
        val h = SkbHeader.parse(skb)
        val beacon = skb.copyOfRange(h.payloadOffset, h.payloadOffset + h.len)
        assertTrue(String(beacon, Charsets.ISO_8859_1).contains("wide-mesh"))
        assertEquals(0x1800, ((beacon[1].toInt() and 0xFF) shl 8) and 0x3800) // 2 MHz primary in a 4 MHz BSS
        // tx_info: BW index 1 (2 MHz primary) with the short preamble, not the 1 MHz one
        val txi = ByteBuffer.wrap(h.union).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(1 /* S1G_SHORT */ or (1 shl 11), txi.getInt(12))
        sup.close()
    }

    @Test
    fun `a supplicant that disagrees with the profile is refused and nothing is programmed`() {
        val rig = Rig(); val sup = Supplicant(rig.vif)
        // wrong centre frequency (channel 44 instead of 46)
        assertEquals(-5, sup.request(Bridge.REQ_SET_S1G_CHANNEL, le(924_000, 2, 1.toByte(), 0.toByte())).first)
        // wrong op class
        assertEquals(-5, sup.request(Bridge.REQ_SET_S1G_OP_CLASS, byteArrayOf(4, 71)).first)
        // wrong mesh ID
        assertEquals(-5, sup.request(Bridge.REQ_JOIN_MESH, joinPayload(TestProfiles.hd01().copy(meshId = "someone-else"))).first)
        assertEquals(-5, sup.request(Bridge.REQ_JOIN_MESH, joinPayload(TestProfiles.hd01().copy(beaconIntervalTu = 100))).first)
        // MBCA setting different from the profile's
        assertEquals(-5, sup.request(Bridge.REQ_MBCA_CONF, le(0.toByte(), 25.toByte(), 60.toByte(), 10.toByte(), 2048.toShort())).first)
        assertTrue(rig.chip.commandsSeen.none { it.messageId == Cmd.ADD_INTERFACE }, "the radio must not be touched")
        assertTrue(!rig.vif.isRunning)
        sup.close()
    }

    @Test
    fun `the beacon interrupt makes the mesh point send a beacon on the beacon queue`() {
        val rig = Rig(); val sup = Supplicant(rig.vif)
        startMesh(rig, sup)
        val vif = rig.vif.vif
        rig.now += 5
        rig.chip.raiseIrq(1 shl (MorseHw.BEACON_IRQ_BASE + vif))
        rig.hw.irqHandle()

        val (queue, skb) = rig.chip.packetsReceived.last { it.first == Yaps.BEACON_Q }
        assertEquals(Yaps.BEACON_Q, queue)
        val h = SkbHeader.parse(skb)
        assertEquals(SkbChan.BEACON, h.channel)
        val beacon = skb.copyOfRange(h.payloadOffset, h.payloadOffset + h.len)
        // identical to what the builder produces for the same inputs (timestamp aside), capabilities from the chip
        val expected = MeshBeacon.build(
            MeshBeaconParams(
                sa = rig.chip.macAddress, meshId = "openmanet".toByteArray(), beaconIntervalTu = 1000, dtimPeriod = 1,
                channel = rig.resolved.channel, rsnElement = rsn, meshConfig = MeshConfigIe(mbcaEnabled = true),
                s1gCapabilities = S1gCapabilities.build(rig.chip.capabilities),
            ),
            timestampUs = 5_000,
        )
        assertContentEquals(expected, beacon)

        // tx_info: this vif, completion reported at once, MCS0 at 1 MHz with the 1 MHz preamble, one attempt
        val txi = ByteBuffer.wrap(h.union).order(ByteOrder.LITTLE_ENDIAN)
        val flags = txi.getInt(0)
        assertEquals(vif, (flags ushr 4) and 0xFF)
        assertTrue(flags and (1 shl 31) != 0)
        assertEquals(2 /* S1G_1M */ or (0 shl 4) or (0 shl 8) or (0 shl 11), txi.getInt(12))
        assertEquals(1, h.union[16].toInt())
        assertEquals(0, h.union[21].toInt()) // no second rate
        sup.close()
    }

    @Test
    fun `a Beacon Timing element is reserved once a neighbour with our beacon interval is heard`() {
        val rig = Rig(); val sup = Supplicant(rig.vif)
        startMesh(rig, sup)
        fun nextBeaconIes(): ByteArray {
            rig.chip.raiseIrq(1 shl (MorseHw.BEACON_IRQ_BASE + rig.vif.vif)); rig.hw.irqHandle()
            val skb = rig.chip.packetsReceived.last { it.first == Yaps.BEACON_Q }.second
            val h = SkbHeader.parse(skb)
            return skb.copyOfRange(h.payloadOffset, h.payloadOffset + h.len)
        }
        fun timingLength(beacon: ByteArray): Int? =
            com.openmanet.halow.core.capture.S1gFrames.ies(beacon, MeshBeacon.HEADER_SIZE).firstOrNull { it.first == 120 }?.second?.size

        assertNull(timingLength(nextBeaconIes()), "no neighbours known yet")

        // hear one HD01-style beacon (1000 TU); the next report beacon carries room for one neighbour
        rig.chip.queueFromChip(Yaps.RX_Q, rxSkb(peerBeacon("ecb50aff8c22", "openmanet", rig)))
        rig.hw.irqHandle()
        repeat(9) { nextBeaconIes() } // report interval is 10: beacons 2..10 are not report beacons
        val withTiming = nextBeaconIes()
        assertEquals(1 + MeshBeacon.BEACON_TIMING_ENTRY, timingLength(withTiming)) // control octet + 1 neighbour
        sup.close()
    }

    @Test
    fun `a neighbour with a different beacon interval is not counted for MBCA`() {
        val rig = Rig(); val sup = Supplicant(rig.vif)
        startMesh(rig, sup)
        val odd = MeshBeacon.build(
            MeshBeaconParams(
                sa = hex("ecb50aff8c22"), meshId = "openmanet".toByteArray(), beaconIntervalTu = 500, dtimPeriod = 1,
                channel = rig.resolved.channel, rsnElement = rsn, meshConfig = MeshConfigIe(), s1gCapabilities = TestProfiles.hd01CapsBytes,
            ),
            timestampUs = 1,
        )
        rig.chip.queueFromChip(Yaps.RX_Q, rxSkb(odd)); rig.hw.irqHandle()
        repeat(10) {
            rig.chip.raiseIrq(1 shl (MorseHw.BEACON_IRQ_BASE + rig.vif.vif)); rig.hw.irqHandle()
        }
        val beacons = rig.chip.packetsReceived.filter { it.first == Yaps.BEACON_Q }
        assertEquals(10, beacons.size)
        assertTrue(beacons.all { (_, skb) ->
            val h = SkbHeader.parse(skb)
            com.openmanet.halow.core.capture.S1gFrames.ies(skb.copyOfRange(h.payloadOffset, h.payloadOffset + h.len), MeshBeacon.HEADER_SIZE).none { it.first == 120 }
        })
        sup.close()
    }

    private fun rxSkb(frame: ByteArray, rssi: Int = -55, fcs: Boolean = true): ByteArray {
        val body = if (fcs) frame + byteArrayOf(1, 2, 3, 4) else frame
        val u = ByteArray(32)
        u[0] = if (fcs) 4 else 0 // flags: FCS included
        u[8] = rssi.toByte(); u[9] = 0xFF.toByte()
        u[10] = 0x22; u[11] = 0x24 // 9250 (100 kHz units) = 925.0 MHz
        return SkbHeader.withChecksum(SkbHeader(SkbHeader.SYNC, SkbChan.DATA, body.size, 0, 0, u).encode() + body)
    }

    private fun peerBeacon(sa: String, meshId: String, rig: Rig) = MeshBeacon.build(
        MeshBeaconParams(
            sa = hex(sa), meshId = meshId.toByteArray(), beaconIntervalTu = 1000, dtimPeriod = 1,
            channel = rig.resolved.channel, rsnElement = rsn, meshConfig = MeshConfigIe(connectedToMeshGate = true),
            s1gCapabilities = TestProfiles.hd01CapsBytes,
        ),
        timestampUs = 99,
    )

    @Test
    fun `a beacon from a mesh peer becomes a new peer candidate once`() {
        val rig = Rig(); val sup = Supplicant(rig.vif)
        startMesh(rig, sup)

        rig.chip.queueFromChip(Yaps.RX_Q, rxSkb(peerBeacon("ecb50aff8c22", "openmanet", rig)))
        rig.hw.irqHandle()
        val ev = assertNotNull(sup.event(Bridge.EVT_NEW_PEER))
        val b = ByteBuffer.wrap(ev.payload).order(ByteOrder.LITTLE_ENDIAN)
        val addr = ByteArray(6).also { b.get(it) }
        assertContentEquals(hex("ecb50aff8c22"), addr)
        assertEquals(-55, b.int)
        val ies = ByteArray(b.short.toInt() and 0xFFFF).also { b.get(it) }
        // wpa_supplicant needs supported rates, Mesh ID, Mesh Config and the RSN element
        assertTrue(ies.toList().windowed(2).any { it == listOf(1.toByte(), 8.toByte()) })
        assertTrue(String(ies, Charsets.ISO_8859_1).contains("openmanet"))
        assertContentEquals(rsn, MeshVif.findElement(ies, 48))

        // the same peer again within the renotify window: no second event
        rig.now += 1000
        rig.chip.queueFromChip(Yaps.RX_Q, rxSkb(peerBeacon("ecb50aff8c22", "openmanet", rig)))
        rig.hw.irqHandle()
        assertNull(sup.event(Bridge.EVT_NEW_PEER, 300))
        // ...but after it, yes
        rig.now += 11_000
        rig.chip.queueFromChip(Yaps.RX_Q, rxSkb(peerBeacon("ecb50aff8c22", "openmanet", rig)))
        rig.hw.irqHandle()
        assertNotNull(sup.event(Bridge.EVT_NEW_PEER))
        sup.close()
    }

    @Test
    fun `beacons from another mesh or from ourselves are ignored`() {
        val rig = Rig(); val sup = Supplicant(rig.vif)
        startMesh(rig, sup)
        rig.chip.queueFromChip(Yaps.RX_Q, rxSkb(peerBeacon("ecb50aff8c22", "other-mesh", rig)))
        rig.chip.queueFromChip(Yaps.RX_Q, rxSkb(peerBeacon("0cbf74112233", "openmanet", rig))) // our own address
        rig.hw.irqHandle()
        assertNull(sup.event(Bridge.EVT_NEW_PEER, 300))
        assertEquals(2, rig.vif.stats.beaconsHeard.get())
        assertEquals(1, rig.vif.stats.meshBeaconsHeard.get())
        sup.close()
    }

    private fun authFrame(da: ByteArray, sa: ByteArray) =
        byteArrayOf(0xb0.toByte(), 0) + byteArrayOf(0, 0) + da + sa + sa + byteArrayOf(0, 0) + byteArrayOf(3, 0, 1, 0, 0, 0)

    @Test
    fun `management frames for us reach the supplicant, frames for others do not`() {
        val rig = Rig(); val sup = Supplicant(rig.vif)
        startMesh(rig, sup)
        val peer = hex("ecb50aff8c22")
        rig.chip.queueFromChip(Yaps.RX_Q, rxSkb(authFrame(rig.chip.macAddress, peer)))
        rig.chip.queueFromChip(Yaps.RX_Q, rxSkb(authFrame(hex("020000000001"), peer))) // someone else's
        rig.hw.irqHandle()
        val ev = assertNotNull(sup.event(Bridge.EVT_RX_MGMT))
        val b = ByteBuffer.wrap(ev.payload).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(925_000, b.int)
        assertEquals(-55, b.int)
        val frame = ByteArray(b.short.toInt() and 0xFFFF).also { b.get(it) }
        assertEquals(0xb0, frame[0].toInt() and 0xFF)
        assertEquals(24 + 6, frame.size) // the 4 FCS bytes were stripped
        assertNull(sup.event(Bridge.EVT_RX_MGMT, 300))
        sup.close()
    }

    @Test
    fun `send_mlme puts a numbered management frame on the mgmt queue`() {
        val rig = Rig(); val sup = Supplicant(rig.vif)
        startMesh(rig, sup)
        val frame = authFrame(hex("ecb50aff8c22"), rig.chip.macAddress)
        assertEquals(0, sup.request(Bridge.REQ_SEND_MLME, le(925, 0.toByte(), 0, frame.size.toShort(), frame)).first)
        assertEquals(0, sup.request(Bridge.REQ_SEND_MLME, le(925, 0.toByte(), 0, frame.size.toShort(), frame)).first)

        val sent = rig.chip.packetsReceived.filter { it.first == Yaps.MGMT_Q }
        assertEquals(2, sent.size)
        val h = SkbHeader.parse(sent[0].second)
        assertEquals(SkbChan.MGMT, h.channel)
        val f0 = sent[0].second.copyOfRange(h.payloadOffset, h.payloadOffset + h.len)
        val f1 = sent[1].second.let { s -> val hh = SkbHeader.parse(s); s.copyOfRange(hh.payloadOffset, hh.payloadOffset + hh.len) }
        fun seq(f: ByteArray) = ((f[22].toInt() and 0xFF) or ((f[23].toInt() and 0xFF) shl 8)) shr 4
        assertEquals(1, seq(f0)); assertEquals(2, seq(f1))
        assertContentEquals(frame.copyOfRange(0, 22), f0.copyOfRange(0, 22)) // everything else untouched
        val txi = ByteBuffer.wrap(h.union).order(ByteOrder.LITTLE_ENDIAN)
        assertTrue(txi.getInt(0) and (1 shl 18) != 0) // NO_PS_BUFFER
        assertEquals(7, h.union[8].toInt()) // highest TID
        assertEquals(4, h.union[16].toInt()) // unicast: several attempts
        sup.close()
    }

    @Test
    fun `leaving stops the mesh and removes the interface, and a closed bridge leaves too`() {
        val rig = Rig(); val sup = Supplicant(rig.vif)
        startMesh(rig, sup)
        assertTrue(rig.vif.isRunning)
        assertEquals(0, sup.request(Bridge.REQ_LEAVE_MESH).first)
        assertTrue(!rig.vif.isRunning)
        val stop = rig.chip.commandsSeen.last { it.messageId == CmdIds.MESH_CONFIG }
        assertEquals(1, stop.body[0].toInt()) // STOP
        assertTrue(rig.chip.commandsSeen.any { it.messageId == Cmd.REMOVE_INTERFACE })

        startMesh(rig, sup)
        assertTrue(rig.vif.isRunning)
        sup.close()
        Thread.sleep(300)
        assertTrue(!rig.vif.isRunning, "supplicant went away: mesh must be torn down")
    }

    @Test
    fun `generic parameter requests are answered as unsupported, not accepted`() {
        val rig = Rig(); val sup = Supplicant(rig.vif)
        assertEquals(-95, sup.request(Bridge.REQ_PARAM_GET_SET, le(7, 0, 1)).first)
        sup.close()
    }

    // --- keys, stations and data ---------------------------------------------------------------------------

    private val peer = hex("ecb50aff8c22")
    private val bcast = hex("ffffffffffff")
    private val peerGtk = ByteArray(16) { (0x10 + it).toByte() }
    private val peerPtk = ByteArray(16) { (0x20 + it).toByte() }
    private val ownGtk = ByteArray(16) { (0x30 + it).toByte() }

    // enum key_flag: GROUP 0x10, PAIRWISE 0x20, RX 0x04, TX 0x08, DEFAULT 0x02
    private val flagPairwise = 0x2C
    private val flagGroupRx = 0x14
    private val flagGroupTxDefault = 0x1A

    private fun setKey(sup: Supplicant, alg: Int, addr: ByteArray?, idx: Int, flag: Int, key: ByteArray, rsc: ByteArray = ByteArray(6)) =
        sup.request(
            Bridge.REQ_SET_KEY,
            le(alg.toByte(), (if (addr != null) 1 else 0).toByte(), addr ?: ByteArray(6), idx, 0, flag, rsc.size.toByte(), rsc, key.size.toByte(), key),
        ).first

    private fun staAdd(sup: Supplicant, plink: Int) =
        sup.request(
            Bridge.REQ_STA_ADD,
            le(peer, 0.toShort(), 0.toShort(), 0.toShort(), 0, 0, plink.toByte(), 0.toShort(), 1.toByte(), 0.toByte()),
        ).first

    /** The frame as a peer on the air sends it: protected group data from the HD01. */
    private fun peerGroupFrame(pn: Long, key: ByteArray = peerGtk, payload: ByteArray = ByteArray(20) { it.toByte() }): ByteArray {
        val built = MeshData.build(bcast, peer, bcast, peer, 0, 0x123, 7, 31, 0x4305, payload)
        return Ccmp.encrypt(key, built.header, built.body, pn, 1)
    }

    /** What the chip handed the host with this frame as the last thing on the TX queue. */
    private fun lastDataTx(rig: Rig): ByteArray? =
        rig.chip.packetsReceived.lastOrNull { it.first == Yaps.TX_Q }?.second?.let { s ->
            val h = SkbHeader.parse(s); s.copyOfRange(h.payloadOffset, h.payloadOffset + h.len)
        }

    @Test
    fun `group data from an established peer is decrypted, replay protected and delivered`() {
        val rig = Rig(); val sup = Supplicant(rig.vif)
        startMesh(rig, sup)
        val got = ArrayList<MeshData.Frame>()
        rig.vif.dataSink = { f, _ -> got += f }

        // before the keys exist the frame cannot be read
        rig.chip.queueFromChip(Yaps.RX_Q, rxSkb(peerGroupFrame(5))); rig.hw.irqHandle()
        assertEquals(1, rig.vif.stats.dataNoKey.get())

        assertEquals(0, setKey(sup, 3, peer, 1, flagGroupRx, peerGtk, rsc = byteArrayOf(4, 0, 0, 0, 0, 0)))
        rig.chip.queueFromChip(Yaps.RX_Q, rxSkb(peerGroupFrame(5))); rig.hw.irqHandle()
        assertEquals(1, got.size)
        val f = got[0]
        assertContentEquals(peer, f.ta); assertContentEquals(peer, f.sa); assertContentEquals(bcast, f.da)
        assertEquals(0x4305, f.etherType); assertEquals(31, f.ttl); assertEquals(7, f.meshSeq)
        assertContentEquals(ByteArray(20) { it.toByte() }, f.payload)

        // the same PN again is a replay; an older one too; a newer one is fine
        rig.chip.queueFromChip(Yaps.RX_Q, rxSkb(peerGroupFrame(5))); rig.hw.irqHandle()
        rig.chip.queueFromChip(Yaps.RX_Q, rxSkb(peerGroupFrame(4))); rig.hw.irqHandle()
        assertEquals(2, rig.vif.stats.dataReplay.get())
        rig.chip.queueFromChip(Yaps.RX_Q, rxSkb(peerGroupFrame(6))); rig.hw.irqHandle()
        assertEquals(2, got.size)

        // a frame protected with some other key is rejected, and counted
        rig.chip.queueFromChip(Yaps.RX_Q, rxSkb(peerGroupFrame(9, key = ByteArray(16)))); rig.hw.irqHandle()
        assertEquals(1, rig.vif.stats.dataBadMic.get())
        assertEquals(2, got.size)
        sup.close()
    }

    @Test
    fun `the group key RSC from the peering sets where replay protection starts`() {
        val rig = Rig(); val sup = Supplicant(rig.vif)
        startMesh(rig, sup)
        val got = ArrayList<MeshData.Frame>(); rig.vif.dataSink = { f, _ -> got += f }
        assertEquals(0, setKey(sup, 3, peer, 1, flagGroupRx, peerGtk, rsc = byteArrayOf(0xAE.toByte(), 0x47, 0, 0, 0, 0)))
        rig.chip.queueFromChip(Yaps.RX_Q, rxSkb(peerGroupFrame(0x47ae))); rig.hw.irqHandle() // equal to the RSC: stale
        rig.chip.queueFromChip(Yaps.RX_Q, rxSkb(peerGroupFrame(0x47af))); rig.hw.irqHandle()
        assertEquals(1, rig.vif.stats.dataReplay.get())
        assertEquals(1, got.size)
        sup.close()
    }

    @Test
    fun `an established peer is announced to the firmware step by step, and dropped when its link closes`() {
        val rig = Rig(); val sup = Supplicant(rig.vif)
        startMesh(rig, sup)
        fun states() = rig.chip.commandsSeen.filter { it.messageId == CmdIds.SET_STA_STATE }.map { (it.body[8].toInt() and 0xFF) }
        assertEquals(0, staAdd(sup, plink = 2)) // OPN_SNT
        assertEquals(emptyList(), states())
        assertEquals(0, staAdd(sup, plink = 5)) // ESTAB
        assertEquals(listOf(2, 3, 4), states()) // AUTH, ASSOC, AUTHORIZED
        assertEquals(0, staAdd(sup, plink = 5)) // repeated: nothing new
        assertEquals(listOf(2, 3, 4), states())
        assertEquals(listOf("ec:b5:0a:ff:8c:22"), rig.vif.establishedPeers().map { it.joinToString(":") { b -> "%02x".format(b) } })
        assertEquals(0, staAdd(sup, plink = 6)) // HOLDING
        assertEquals(listOf(2, 3, 4, 1), states()) // back to NONE
        assertEquals(emptyList(), rig.vif.establishedPeers())
        sup.close()
    }

    @Test
    fun `sending data protects it with our group key for everyone and the pairwise key for a neighbour`() {
        val rig = Rig(); val sup = Supplicant(rig.vif)
        startMesh(rig, sup)
        // without keys nothing is sent
        assertTrue(!rig.vif.sendData(bcast, 0x4305, byteArrayOf(1, 2, 3)))
        assertEquals(0, rig.chip.packetsReceived.count { it.first == Yaps.TX_Q })

        assertEquals(0, setKey(sup, 3, bcast, 1, flagGroupTxDefault, ownGtk))
        assertEquals(0, setKey(sup, 3, peer, 0, flagPairwise, peerPtk))
        assertEquals(0, setKey(sup, 3, peer, 1, flagGroupRx, peerGtk))

        assertTrue(rig.vif.sendData(bcast, 0x4305, byteArrayOf(9, 8, 7)))
        val g = lastDataTx(rig)!!
        // what a receiver holding our group key (key id 1, PN 1) makes of it
        val d = assertNotNull(Ccmp.decrypt(ownGtk, g))
        assertEquals(1, d.pn); assertEquals(1, d.keyId)
        val m = assertNotNull(MeshData.parse(d.header, d.body))
        assertContentEquals(rig.chip.macAddress, m.sa); assertContentEquals(bcast, m.da)
        assertEquals(0x4305, m.etherType); assertContentEquals(byteArrayOf(9, 8, 7), m.payload)
        assertEquals(0x4288, (g[0].toInt() and 0xFF) or ((g[1].toInt() and 0xFF) shl 8)) // QoS data, FromDS, protected
        val tx = SkbHeader.parse(rig.chip.packetsReceived.last { it.first == Yaps.TX_Q }.second)
        assertEquals(SkbChan.DATA, tx.channel)
        assertEquals(1, tx.union[16].toInt()) // group: one attempt

        // the next frame uses the next PN
        assertTrue(rig.vif.sendData(bcast, 0x4305, byteArrayOf(1)))
        assertEquals(2, Ccmp.decrypt(ownGtk, lastDataTx(rig)!!)!!.pn)

        // unicast to the neighbour: four addresses, pairwise key, several attempts
        assertTrue(rig.vif.sendData(peer, 0x4305, byteArrayOf(5, 5)))
        val u = lastDataTx(rig)!!
        val du = assertNotNull(Ccmp.decrypt(peerPtk, u))
        assertEquals(0, du.keyId)
        assertEquals(0x4388, (u[0].toInt() and 0xFF) or ((u[1].toInt() and 0xFF) shl 8)) // QoS data, ToDS+FromDS, protected
        val mu = assertNotNull(MeshData.parse(du.header, du.body))
        assertContentEquals(peer, mu.da); assertContentEquals(peer, mu.ra); assertContentEquals(rig.chip.macAddress, mu.sa)
        // a unicast frame carries a chain of rates (rate control) and an id for its status; the way out is MCS0
        val ut = SkbHeader.parse(rig.chip.packetsReceived.last { it.first == Yaps.TX_Q }.second).union
        assertTrue(MorseUsbCommand.getLe32(ut, 4) != 0, "a packet id, so the TX status can be matched")
        val chain = (0 until 4).map { i -> MorseUsbCommand.getLe32(ut, 12 + 5 * i) to (ut[16 + 5 * i].toInt() and 0xFF) }
            .filter { it.second > 0 }
        assertTrue(chain.size in 1..4 && chain.all { it.second in 1..8 })
        assertTrue(chain.any { ((it.first ushr 4) and 0xF) == 0 }, "MCS0 is in the chain: $chain")

        // a neighbour we hold no pairwise key for gets nothing
        assertTrue(!rig.vif.sendData(hex("020000000001"), 0x4305, byteArrayOf(1)))
        sup.close()
    }

    /** A protected unicast action frame from the peer to us, as the HD01 sends its path requests. */
    private fun peerAction(rig: Rig, body: ByteArray, pn: Long): ByteArray {
        val h = hex("d0000000") + rig.chip.macAddress + peer + peer + hex("1230")
        return Ccmp.encrypt(peerPtk, h, body, pn, 0)
    }

    @Test
    fun `a path request naming us is answered with a protected path reply to the neighbour`() {
        val rig = Rig(); val sup = Supplicant(rig.vif)
        startMesh(rig, sup)
        // the request the HD01 really sent, with our address as the target
        val preq = hex("0d01822500001f54010000").plus(peer).plus(hex("5b010000bcbe0000000000000101")).plus(rig.chip.macAddress).plus(hex("00000000"))
        assertEquals(41, preq.size)

        // no pairwise key yet: counted, nothing sent
        rig.chip.queueFromChip(Yaps.RX_Q, rxSkb(peerAction(rig, preq, 1))); rig.hw.irqHandle()
        assertEquals(1, rig.vif.stats.protectedNoKey.get())
        assertEquals(0, rig.chip.packetsReceived.count { it.first == Yaps.MGMT_Q })

        assertEquals(0, setKey(sup, 3, peer, 0, flagPairwise, peerPtk))
        rig.chip.queueFromChip(Yaps.RX_Q, rxSkb(peerAction(rig, preq, 2))); rig.hw.irqHandle()
        assertEquals(1, rig.vif.stats.hwmpPreq.get())
        assertEquals(1, rig.vif.stats.hwmpPrep.get())
        val s = rig.chip.packetsReceived.last { it.first == Yaps.MGMT_Q }.second
        val h = SkbHeader.parse(s)
        assertEquals(SkbChan.MGMT, h.channel)
        val reply = s.copyOfRange(h.payloadOffset, h.payloadOffset + h.len)
        assertEquals(0x40d0, (reply[0].toInt() and 0xFF) or ((reply[1].toInt() and 0xFF) shl 8)) // action, protected
        assertContentEquals(peer, reply.copyOfRange(4, 10)) // to the neighbour
        assertContentEquals(rig.chip.macAddress, reply.copyOfRange(10, 16))
        assertContentEquals(rig.chip.macAddress, reply.copyOfRange(16, 22))
        val d = assertNotNull(Ccmp.decrypt(peerPtk, reply))
        val prep = Hwmp.elements(d.body).single()
        assertEquals(Hwmp.EID_PREP, prep.first)
        // flags 0, no hops, TTL 31 | us as target, our first sequence number | the lifetime asked for, metric 0 |
        // the originator and its sequence number from the request
        assertContentEquals(
            hex("00001f") + rig.chip.macAddress + hex("01000000") + hex("bcbe0000") + hex("00000000") + peer + hex("5b010000"),
            prep.second,
        )

        // the same request again is a replay and gets no answer; one for somebody else gets none either
        rig.chip.queueFromChip(Yaps.RX_Q, rxSkb(peerAction(rig, preq, 2))); rig.hw.irqHandle()
        assertEquals(1, rig.vif.stats.hwmpPrep.get())
        val other = preq.copyOf().also { hex("020000000009").copyInto(it, 31) }
        rig.chip.queueFromChip(Yaps.RX_Q, rxSkb(peerAction(rig, other, 3))); rig.hw.irqHandle()
        assertEquals(2, rig.vif.stats.hwmpPreq.get())
        assertEquals(1, rig.vif.stats.hwmpPrep.get())
        sup.close()
    }

    @Test
    fun `wpa_supplicant reads our group key counter and the RSC is where the next frame continues`() {
        val rig = Rig(); val sup = Supplicant(rig.vif)
        startMesh(rig, sup)
        assertEquals(0, setKey(sup, 3, bcast, 1, flagGroupTxDefault, ownGtk))
        repeat(3) { rig.vif.sendData(bcast, 0x4305, byteArrayOf(1)) }
        val (code, seq) = sup.request(Bridge.REQ_GET_SEQNUM, le(0.toByte(), ByteArray(6), 1))
        assertEquals(0, code)
        assertContentEquals(byteArrayOf(3, 0, 0, 0, 0, 0), seq)
        sup.close()
    }

    @Test
    fun `key removal and peer removal take the keys away`() {
        val rig = Rig(); val sup = Supplicant(rig.vif)
        startMesh(rig, sup)
        assertEquals(0, setKey(sup, 3, peer, 0, flagPairwise, peerPtk))
        assertNotNull(rig.vif.keys.pairwise(peer))
        assertEquals(0, setKey(sup, 0, peer, 0, flagPairwise, ByteArray(0))) // WPA_ALG_NONE
        assertNull(rig.vif.keys.pairwise(peer))
        assertEquals(0, setKey(sup, 3, peer, 0, flagPairwise, peerPtk))
        assertEquals(0, setKey(sup, 3, peer, 1, flagGroupRx, peerGtk))
        assertEquals(0, sup.request(Bridge.REQ_STA_REMOVE, peer).first)
        assertNull(rig.vif.keys.pairwise(peer)); assertNull(rig.vif.keys.peerGroup(peer, 1))
        sup.close()
    }

    @Test
    fun `an unsupported cipher is refused rather than silently ignored`() {
        val rig = Rig(); val sup = Supplicant(rig.vif)
        startMesh(rig, sup)
        assertTrue(setKey(sup, 2 /* TKIP */, peer, 0, flagPairwise, ByteArray(32)) != 0)
        sup.close()
    }
}
