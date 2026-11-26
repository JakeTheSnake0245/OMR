// SPDX-License-Identifier: GPL-2.0-or-later
//
// A userspace batman-adv node speaking BATMAN_V (compatibility 15) over one mesh interface, ported from batman-adv
// 2025.4 (the version OpenMANET ships):
//
//   neighbours      ELP broadcast every 500 ms                          bat_v_elp.c (periodic_work, packet_recv, neigh_update)
//   originators     OGM2 broadcast every 1000 ms, throughput metric     bat_v_ogm.c (send_meshif, process, metric_update)
//   clients         translation table sync over UNICAST_TVLV           translation-table.c  -> TranslationTable.kt
//   data            BCAST for group frames, UNICAST towards the         soft-interface TX, routing.c recv_*
//                   best neighbour for an originator
//   diagnostics     answers ICMP echo (batctl ping)                     routing.c (batadv_recv_my_icmp_packet)
//
// This is a *leaf*: it never forwards. OGMs are not re-broadcast, broadcasts are not re-flooded and unicasts for other
// originators are dropped, so traffic that has to cross more than one hop relies on the other nodes. Not implemented,
// by choice: fragmentation (frames are kept under the mesh MTU instead), DAT, BLA, multicast optimisation, network
// coding. The node does not advertise those capabilities, so peers fall back to plain flooding for it.
//
// Gateways: the node is a gateway *client* in the one way that matters on a mesh with more than one DHCP server. It
// reads the gateway announcements in OGMs (BATADV_TVLV_GW), and sends its DHCP requests as a unicast to the best
// gateway server instead of broadcasting them (soft-interface.c, batadv_gw_dhcp_recipient_get), so the lease, with the
// router and DNS in it, comes from the node that has the uplink and not from whichever answers first.
//
// Time is injected and all work happens in [tick], [onFrame] and [sendEthernet], so the node is deterministic in
// tests. All public methods are synchronized.
package com.openmanet.halow.core.batman

import com.openmanet.halow.core.batman.Bat.TtChange
import com.openmanet.halow.core.batman.Bat.TtData
import com.openmanet.halow.core.mesh.MeshData

/** What the node needs from the radio: its address, and a way to put a batman-adv packet on the air. */
interface BatTransport {
    /** This mesh point's MAC; it is also the originator address. */
    val mac: ByteArray

    /** Sends [packet] as the payload of a mesh data frame to [da] (a neighbour, or [Bat.BROADCAST]). */
    fun send(da: ByteArray, packet: ByteArray): Boolean
}

class BatmanNode(
    private val transport: BatTransport,
    /** The MAC of this node's own soft interface: the client that is announced and that sends and receives traffic. */
    val clientMac: ByteArray,
    private val nowMs: () -> Long = { System.currentTimeMillis() },
    private val random: java.util.Random = java.util.Random(),
    private val log: (String) -> Unit = {},
    /** Our estimate of the throughput to a neighbour, in units of 100 kbit/s (BATADV_THROUGHPUT_DEFAULT_VALUE = 10). */
    private val linkThroughput: (neighbour: ByteArray) -> Int = { DEFAULT_THROUGHPUT },
) {
    class Neighbour(val mac: ByteArray) {
        var lastSeen = 0L
        var elpSeqno = 0L
        var elpIntervalMs = 0L
        var throughput = DEFAULT_THROUGHPUT
        var seenElp = false
    }

    class Path(var throughput: Long, var seqno: Long, var lastSeen: Long)

    class Originator(val mac: ByteArray) {
        var lastSeen = 0L
        var lastSeqno = 0L
        var haveSeqno = false
        val paths = HashMap<String, Path>()
        var ttvn = 0
        var ttInitialised = false
        val clients = RemoteClients()
        var lastTtRequestMs = Long.MIN_VALUE / 2 // never requested
        var bcastLastSeqno = 0L
        var bcastBits = 0L // bit i set: seqno (bcastLastSeqno - i) was seen
        var haveBcast = false

        /** What this originator announces as a gateway server (gw_mode server), and when we last heard it. */
        var gw: Bat.GwData? = null
        var gwSeen = 0L
    }

    /** Where Ethernet frames for this node's client go (what bat0 would deliver upwards). */
    @Volatile var ethernetSink: ((ByteArray) -> Unit)? = null

    val counters = java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.atomic.AtomicLong>()

    private fun count(name: String) = counters.computeIfAbsent(name) { java.util.concurrent.atomic.AtomicLong() }.incrementAndGet()

    val local = LocalTranslationTable()
    private val neighbours = LinkedHashMap<String, Neighbour>()
    private val originators = LinkedHashMap<String, Originator>()
    private val tempClients = HashMap<ClientKey, Pair<String, Long>>() // client -> (originator, expiry)

    private var elpSeqno = 0L
    private var ogmSeqno = random.nextInt().toLong() and 0xFFFFFFFFL
    private var bcastSeqno = random.nextInt().toLong() and 0xFFFFFFFFL
    private var nextElp = 0L
    private var nextOgm = 0L
    private var nextPurge = 0L
    private var started = false
    private var startMs = 0L
    private var pendingDhcp: ByteArray? = null
    private val repeats = ArrayDeque<Pair<Long, ByteArray>>()

    init {
        local.add(clientMac)
    }

    private val ownMac get() = transport.mac

    // --- clock -----------------------------------------------------------------------------------------------

    /** Drives all timers; call at least every ~50 ms. */
    @Synchronized
    fun tick() {
        val now = nowMs()
        if (!started) {
            started = true
            startMs = now
            nextElp = now
            nextOgm = now + FIRST_OGM_DELAY_MS // let our ELP reach the neighbours first: they ignore OGMs from unknown neighbours
            nextPurge = now + 1000
        }
        if (now >= nextElp) {
            transport.send(Bat.BROADCAST, Bat.Elp(ownMac, elpSeqno++ and 0xFFFFFFFFL, ELP_INTERVAL_MS).encode())
            count("elp.tx")
            nextElp = now + ELP_INTERVAL_MS - JITTER_MS + random.nextInt(2 * JITTER_MS)
        }
        if (now >= nextOgm) {
            sendOgm()
            nextOgm = now + OGM_INTERVAL_MS - JITTER_MS + random.nextInt(2 * JITTER_MS)
        }
        while (repeats.isNotEmpty() && repeats.first().first <= now) {
            transport.send(Bat.BROADCAST, repeats.removeFirst().second)
            count("bcast.tx.repeat")
        }
        if (now >= nextPurge) {
            purge(now)
            nextPurge = now + 1000
        }
        releasePendingDhcp(now)
    }

    /** A DHCP request held at start-up goes to the gateway once one is known, or out as a broadcast when the wait ends. */
    private fun releasePendingDhcp(now: Long) {
        val f = pendingDhcp ?: return
        val gw = selectedGateway()
        if (gw != null && sendTo(gw.mac, Bat.unicastPacket(Bat.TTL, gw.ttvn, gw.mac, f))) {
            pendingDhcp = null
            count("dhcp.gw.tx")
        } else if (now - startMs >= GW_WAIT_MS) {
            pendingDhcp = null
            sendFrame(f)
        }
    }

    private fun sendOgm() {
        local.commit()
        val tvlv = Bat.Tvlv.encodeAll(listOf(Bat.Tvlv(Bat.TVLV_TT, 1, local.announcement().encode())))
        val ogm = Bat.Ogm2(Bat.TTL, 0, ogmSeqno++ and 0xFFFFFFFFL, ownMac, Bat.THROUGHPUT_MAX, tvlv)
        transport.send(Bat.BROADCAST, ogm.encode())
        count("ogm.tx")
    }

    private fun purge(now: Long) {
        neighbours.values.removeIf { now - it.lastSeen > PURGE_TIMEOUT_MS }
        originators.values.removeIf { o ->
            o.paths.values.removeIf { now - it.lastSeen > PURGE_TIMEOUT_MS }
            (now - o.lastSeen > PURGE_TIMEOUT_MS).also { if (it) log("batman: originator ${Bat.macString(o.mac)} timed out") }
        }
        tempClients.values.removeIf { it.second < now }
    }

    // --- receive ---------------------------------------------------------------------------------------------

    /** A decrypted mesh data frame; anything that is not batman-adv is ignored. */
    @Synchronized
    fun onFrame(m: MeshData.Frame) {
        if (m.etherType != Bat.ETHERTYPE) return
        val p = m.payload
        if (p.size < 2 || Bat.u8(p, 1) != Bat.COMPAT_VERSION) { count("rx.badversion"); return }
        // the Ethernet source batman-adv sees is the mesh-level source address
        val src = m.sa
        if (src.contentEquals(ownMac)) return
        when (Bat.u8(p, 0)) {
            Bat.ELP -> if (m.group) onElp(p, src) else count("elp.rx.unicast.ignored")
            Bat.OGM2 -> if (m.group) onOgm2(p, src) else count("ogm.rx.unicast.ignored")
            Bat.BCAST -> if (m.group) onBcast(p, src) else count("bcast.rx.unicast.ignored")
            Bat.UNICAST, Bat.UNICAST_4ADDR, Bat.UNICAST_TVLV, Bat.ICMP ->
                if (!m.group && m.da.contentEquals(ownMac)) onUnicastClass(p, src) else count("unicast.rx.notforus")
            Bat.UNICAST_FRAG -> count("frag.rx.dropped")
            else -> count("rx.type.${Bat.u8(p, 0)}")
        }
    }

    private fun orig(mac: ByteArray) = originators.getOrPut(Bat.macString(mac)) { Originator(mac.copyOf()) }

    private fun onElp(p: ByteArray, src: ByteArray) {
        val elp = Bat.Elp.parse(p) ?: return
        val now = nowMs()
        val key = Bat.macString(src)
        val n = neighbours.getOrPut(key) { Neighbour(src.copyOf()).also { log("batman: neighbour $key (ELP)") } }
        orig(elp.orig) // the neighbour is an originator too
        val diff = (elp.seqno - n.elpSeqno).toInt()
        if (n.seenElp && diff < 1 && diff > -ELP_MAX_AGE) return // older or repeated; a jump back far enough means a restart
        n.seenElp = true
        n.lastSeen = now
        n.elpSeqno = elp.seqno
        n.elpIntervalMs = elp.intervalMs
        n.throughput = linkThroughput(n.mac)
        count("elp.rx")
    }

    private fun onOgm2(p: ByteArray, src: ByteArray) {
        val neigh = neighbours[Bat.macString(src)]
        if (neigh == null) { count("ogm.rx.unknownneighbour"); return } // batadv_v_ogm_process: needs an ELP first
        val now = nowMs()
        for (ogm in Bat.Ogm2.parseAggregated(p)) {
            if (ogm.orig.contentEquals(ownMac) || ogm.throughput == 0L) continue
            count("ogm.rx")
            val o = orig(ogm.orig)
            val diff = (ogm.seqno - o.lastSeqno).toInt()
            if (o.haveSeqno && o.paths.isNotEmpty() && diff < 0 && diff > -OGM_MAX_AGE) continue // an older OGM
            val pathTp = minOf(neigh.throughput.toLong(), ogm.throughput)
            o.paths[Bat.macString(src)] = Path(forwardPenalty(pathTp), ogm.seqno, now)
            o.lastSeen = now
            if (diff > 0 || !o.haveSeqno || diff <= -OGM_MAX_AGE) {
                o.lastSeqno = ogm.seqno
                o.haveSeqno = true
                var gw: Bat.GwData? = null
                for (t in Bat.Tvlv.parseAll(ogm.tvlv)) {
                    if (t.type == Bat.TVLV_TT && t.version == 1) Bat.TtData.parse(t.value)?.let { updateOrigTt(o, it) }
                    if (t.type == Bat.TVLV_GW && t.version == 1) gw = Bat.GwData.parse(t.value)
                }
                if ((gw == null) != (o.gw == null)) {
                    log("batman: ${Bat.macString(o.mac)} ${if (gw != null) "is a gateway (${gw.down / 10.0}/${gw.up / 10.0} Mbit)" else "is no longer a gateway"}")
                }
                o.gw = gw
                if (gw != null) o.gwSeen = now
            }
        }
    }

    /** batadv_v_forward_penalty: halve for half-duplex radios, then apply the hop penalty (30/255). */
    private fun forwardPenalty(throughput: Long): Long = (throughput / 2) * (255 - HOP_PENALTY) / 255

    /** batadv_tt_update_orig. */
    private fun updateOrigTt(o: Originator, tt: TtData) {
        val adv = tt.ttvn
        val oneAhead = ((adv - o.ttvn) and 0xFF) == 1
        if ((!o.ttInitialised && adv == 1) || oneAhead) {
            if (tt.changes.isEmpty()) {
                requestTt(o, adv, tt, fullTable = false)
                return
            }
            o.clients.apply(tt.changes)
            o.ttvn = adv
            o.ttInitialised = true
            if (!o.clients.matches(tt.vlans)) requestTt(o, adv, tt, fullTable = true)
        } else if (!o.ttInitialised || adv != o.ttvn || !o.clients.matches(tt.vlans)) {
            requestTt(o, adv, tt, fullTable = true)
        }
    }

    private fun requestTt(o: Originator, ttvn: Int, announced: TtData, fullTable: Boolean) {
        val now = nowMs()
        if (now - o.lastTtRequestMs < TT_REQUEST_TIMEOUT_MS) return // one outstanding request per originator
        val req = TtData(Bat.TT_REQUEST or (if (fullTable) Bat.TT_FULL_TABLE else 0), ttvn, announced.vlans, emptyList())
        if (sendTvlvTo(o.mac, req)) {
            o.lastTtRequestMs = now
            count("tt.request.tx")
        }
    }

    private fun sendTvlvTo(dst: ByteArray, tt: TtData): Boolean {
        val tvlv = Bat.Tvlv.encodeAll(listOf(Bat.Tvlv(Bat.TVLV_TT, 1, tt.encode())))
        return sendTo(dst, Bat.unicastTvlvPacket(Bat.TTL, dst, ownMac, tvlv))
    }

    private fun onBcast(p: ByteArray, src: ByteArray) {
        if (p.size < Bat.BCAST_HLEN + 14) return
        val ttl = Bat.u8(p, 2)
        val seqno = Bat.u32(p, 4)
        val origMac = Bat.mac(p, 8)
        if (origMac.contentEquals(ownMac) || ttl < 2) return
        val o = originators[Bat.macString(origMac)]
        if (o == null) { count("bcast.rx.unknownorig"); return }
        if (isDuplicateBcast(o, seqno)) { count("bcast.rx.dup"); return }
        o.lastSeen = nowMs()
        val frame = p.copyOfRange(Bat.BCAST_HLEN, p.size)
        learn(o, frame)
        count("bcast.rx")
        ethernetSink?.invoke(frame)
    }

    /** Per-originator window of the last 64 broadcast sequence numbers. */
    private fun isDuplicateBcast(o: Originator, seqno: Long): Boolean {
        if (!o.haveBcast) { o.haveBcast = true; o.bcastLastSeqno = seqno; o.bcastBits = 1L; return false }
        val diff = (seqno - o.bcastLastSeqno).toInt()
        when {
            diff > 0 -> { o.bcastBits = if (diff >= 64) 1L else (o.bcastBits shl diff) or 1L; o.bcastLastSeqno = seqno }
            diff == 0 -> return true
            diff > -64 -> { val bit = 1L shl -diff; if (o.bcastBits and bit != 0L) return true; o.bcastBits = o.bcastBits or bit }
            else -> { o.bcastBits = 1L; o.bcastLastSeqno = seqno } // a restart
        }
        return false
    }

    private fun onUnicastClass(p: ByteArray, src: ByteArray) {
        when (Bat.u8(p, 0)) {
            Bat.UNICAST -> {
                if (p.size < Bat.UNICAST_HLEN + 14 || !Bat.mac(p, 4).contentEquals(ownMac)) { count("unicast.rx.notforus"); return }
                count("unicast.rx")
                ethernetSink?.invoke(p.copyOfRange(Bat.UNICAST_HLEN, p.size))
            }
            Bat.UNICAST_4ADDR -> {
                if (p.size < Bat.UNICAST_4ADDR_HLEN + 14 || !Bat.mac(p, 4).contentEquals(ownMac)) return
                val subtype = Bat.u8(p, 16)
                val frame = p.copyOfRange(Bat.UNICAST_4ADDR_HLEN, p.size)
                // P_DATA and a DAT cache reply (an ARP answer handed to us by a node that had it cached) are traffic for
                // us; the other DAT subtypes are queries for a table we do not hold
                if (subtype == SUBTYPE_DATA || subtype == SUBTYPE_DAT_CACHE_REPLY) {
                    originators[Bat.macString(Bat.mac(p, 10))]?.let { learn(it, frame) }
                    count("unicast4addr.rx")
                    ethernetSink?.invoke(frame)
                } else count("unicast4addr.rx.ignored")
            }
            Bat.ICMP -> onIcmp(p)
            Bat.UNICAST_TVLV -> onUnicastTvlv(p)
        }
    }

    private fun onIcmp(p: ByteArray) {
        if (p.size < Bat.ICMP_HLEN || !Bat.mac(p, 4).contentEquals(ownMac)) return
        if (Bat.u8(p, 3) != Bat.ICMP_ECHO_REQUEST) return
        val requester = Bat.mac(p, 10)
        val reply = p.copyOf()
        reply[2] = Bat.TTL.toByte()
        reply[3] = Bat.ICMP_ECHO_REPLY.toByte()
        requester.copyInto(reply, 4) // dst
        ownMac.copyInto(reply, 10) // orig
        count("icmp.echo")
        sendTo(requester, reply)
    }

    private fun onUnicastTvlv(p: ByteArray) {
        if (p.size < Bat.UNICAST_TVLV_HLEN || !Bat.mac(p, 4).contentEquals(ownMac)) return
        val src = Bat.mac(p, 10)
        val len = Bat.u16(p, 16)
        if (Bat.UNICAST_TVLV_HLEN + len > p.size) return
        for (t in Bat.Tvlv.parseAll(p, Bat.UNICAST_TVLV_HLEN, len)) {
            if (t.type != Bat.TVLV_TT || t.version != 1) continue
            val tt = TtData.parse(t.value) ?: continue
            when (tt.flags and Bat.TT_DATA_TYPE_MASK) {
                Bat.TT_REQUEST -> answerTtRequest(src)
                Bat.TT_RESPONSE -> applyTtResponse(src, tt)
            }
        }
    }

    /** batadv_send_my_tt_response, always with the full table (a requester must accept that whatever it asked for). */
    private fun answerTtRequest(requester: ByteArray) {
        count("tt.request.rx")
        val resp = TtData(Bat.TT_RESPONSE or Bat.TT_FULL_TABLE, local.ttvn, local.vlans(), local.fullTable())
        if (sendTvlvTo(requester, resp)) count("tt.response.tx")
    }

    private fun applyTtResponse(src: ByteArray, tt: TtData) {
        val o = originators[Bat.macString(src)] ?: return
        count("tt.response.rx")
        if (tt.flags and Bat.TT_FULL_TABLE != 0) o.clients.clear()
        o.clients.apply(tt.changes)
        o.ttvn = tt.ttvn
        o.ttInitialised = true
        log("batman: ${Bat.macString(src)} announced ${o.clients.size} client(s), ttvn ${o.ttvn}")
    }

    /** A source address seen behind [o] before its table reached us (batadv_tt_add_temporary_global_entry). */
    private fun learn(o: Originator, ethernetFrame: ByteArray) {
        if (ethernetFrame.size < 14) return
        val key = ClientKey(Bat.macString(ethernetFrame.copyOfRange(6, 12)))
        if (o.clients.has(key)) return
        tempClients[key] = Bat.macString(o.mac) to nowMs() + TEMP_CLIENT_TIMEOUT_MS
    }

    // --- send ------------------------------------------------------------------------------------------------

    /** The originator that has [clientMac] behind it, if we know one. */
    private fun originatorFor(client: ByteArray): Originator? {
        val key = ClientKey(Bat.macString(client))
        originators.values.firstOrNull { it.clients.has(key) }?.let { return it }
        tempClients[key]?.let { (origMac, expiry) -> if (expiry >= nowMs()) originators[origMac]?.let { return it } }
        return originators[Bat.macString(client)] // the address of a node itself (batctl ping, TT requests)
    }

    /** batadv_orig_router_get: among the neighbours with a recent OGM, the one with the best path throughput. */
    private fun bestNeighbour(o: Originator): ByteArray? {
        val newest = o.paths.values.maxOfOrNull { it.seqno } ?: return null
        val best = o.paths.entries
            .filter { ((newest - it.value.seqno).toInt()) < OGM_MAX_ORIGDIFF && neighbours.containsKey(it.key) }
            .maxByOrNull { it.value.throughput } ?: return null
        return neighbours[best.key]?.mac
    }

    private fun sendTo(origMac: ByteArray, packet: ByteArray): Boolean {
        val o = originators[Bat.macString(origMac)]
        val nh = (o?.let { bestNeighbour(it) }) ?: neighbours[Bat.macString(origMac)]?.mac
        if (nh == null) { count("tx.noroute"); return false }
        return transport.send(nh, packet)
    }

    /**
     * An Ethernet frame from the host stack (what bat0 would transmit). Group addressed frames are flooded as BCAST;
     * unicast ones are encapsulated towards the originator that has the destination behind it.
     */
    @Synchronized
    fun sendEthernet(frame: ByteArray): Boolean {
        if (frame.size < 14) return false
        val src = frame.copyOfRange(6, 12)
        if (!local.has(src)) local.add(src) // like batadv_tt_local_add on every frame from the soft interface
        if (isDhcpToServer(frame)) {
            val gw = selectedGateway()
            if (gw != null) {
                if (sendTo(gw.mac, Bat.unicastPacket(Bat.TTL, gw.ttvn, gw.mac, frame))) {
                    count("dhcp.gw.tx")
                    return true
                }
                // no route to it at the moment: broadcast like a node that knows no gateway
            } else if (nowMs() - startMs < GW_WAIT_MS) {
                // Just started: the gateway's first announcement is usually a few seconds away (an OGM is only
                // accepted after the neighbour's ELP), and a broadcast now would be answered by whichever DHCP
                // server is nearest, which may be a node with no uplink. Keep the request and send it as soon as a
                // gateway is known, or as a broadcast once the wait is over (see tick).
                pendingDhcp = frame.copyOf()
                count("dhcp.gw.wait")
                return true
            }
        }
        return sendFrame(frame)
    }

    /** What [sendEthernet] does with a frame once the gateway question is settled. */
    private fun sendFrame(frame: ByteArray): Boolean {
        val dst = frame.copyOfRange(0, 6)
        if ((dst[0].toInt() and 1) != 0) {
            val pkt = Bat.bcastPacket(Bat.TTL, bcastSeqno++ and 0xFFFFFFFFL, ownMac, frame)
            if (!transport.send(Bat.BROADCAST, pkt)) return false
            count("bcast.tx")
            repeats.addLast(nowMs() + BCAST_REPEAT_MS to pkt) // a second copy: group frames are not acknowledged
            return true
        }
        if (local.has(dst)) { ethernetSink?.invoke(frame); return true }
        val o = originatorFor(dst)
        if (o == null) { count("tx.noclient"); return false }
        val ok = sendTo(o.mac, Bat.unicastPacket(Bat.TTL, o.ttvn, o.mac, frame))
        if (ok) count("unicast.tx")
        return ok
    }

    // --- gateways --------------------------------------------------------------------------------------------

    /**
     * The gateway server to use: among the originators that announced one recently and that we have a route to, the
     * one offering the most bandwidth, then the one with the better path.
     */
    private fun selectedGateway(): Originator? {
        val now = nowMs()
        return originators.values
            .filter { it.gw != null && now - it.gwSeen <= GW_STALE_MS && bestNeighbour(it) != null }
            .maxWithOrNull(compareBy<Originator>({ it.gw!!.down }, { o -> o.paths.values.maxOfOrNull { it.throughput } ?: 0L }))
    }

    /** A DHCP request from a client (BOOTP op 1, UDP to port 67), the traffic that goes to the gateway when there is one. */
    private fun isDhcpToServer(f: ByteArray): Boolean {
        if (f.size < 14 + 20 + 8 + 1 || Bat.u16(f, 12) != 0x0800) return false
        val ihl = (f[14].toInt() and 0x0f) * 4
        if (ihl < 20 || f.size < 14 + ihl + 8 + 1) return false
        if ((f[14 + 9].toInt() and 0xFF) != 17 || Bat.u16(f, 14 + ihl + 2) != 67) return false
        return f[14 + ihl + 8].toInt() == 1
    }

    /** The originator address of the gateway DHCP requests go to, if one has announced itself. */
    @Synchronized fun gatewayMac(): ByteArray? = selectedGateway()?.mac?.copyOf()

    // --- introspection ---------------------------------------------------------------------------------------

    @Synchronized fun neighbourMacs(): List<String> = neighbours.keys.toList()

    @Synchronized fun originatorMacs(): List<String> = originators.keys.toList()

    @Synchronized
    fun clientsOf(origMac: String): List<String> = originators[origMac]?.clients?.clientMacs() ?: emptyList()

    /** What this node knows about one other node on the mesh, read at one moment (see [snapshot]). */
    class OriginatorInfo(
        /** The node's radio-side address (its originator MAC). */
        val mac: String,
        /** A radio neighbour we hear directly (otherwise the traffic goes through another node). */
        val direct: Boolean,
        /** The best path's throughput estimate in kbit/s (0 if there is no usable path now). */
        val throughputKbps: Int,
        /** Milliseconds since this node was last heard from (its originator messages come every second). */
        val silentMs: Long,
        /** The client (bat0) addresses it has announced: its own address on the mesh is behind one of these. */
        val clients: List<String>,
        val isGateway: Boolean,
        /** The neighbour the best path goes through (the radio address of the next hop), when there is one. */
        val via: String? = null,
    )

    /** Every other node we know of, for the Network screens. Read-only and safe to call from any thread. */
    @Synchronized
    fun snapshot(): List<OriginatorInfo> {
        val now = nowMs()
        val gw = selectedGateway()?.let { Bat.macString(it.mac) }
        return originators.values.map { o ->
            val mac = Bat.macString(o.mac)
            val best = bestNeighbour(o)
            val direct = neighbours[mac]?.let { it.seenElp && now - it.lastSeen <= DIRECT_FRESH_MS } == true
            val tp = best?.let { o.paths[Bat.macString(it)]?.throughput } ?: 0L
            OriginatorInfo(
                mac = mac,
                direct = direct,
                throughputKbps = (tp * 100).coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
                silentMs = (now - o.lastSeen).coerceAtLeast(0),
                clients = o.clients.clientMacs(),
                isGateway = mac == gw,
                via = best?.let(Bat::macString),
            )
        }
    }

    @Synchronized
    fun describe(): String =
        "batman[nbr=${neighbours.keys.joinToString(",").ifEmpty { "-" }} orig=${originators.size} " +
            "clients=${originators.values.sumOf { it.clients.size }} ttvn=${local.ttvn} " +
            counters.entries.sortedBy { it.key }.joinToString(" ") { "${it.key}=${it.value.get()}" } + "]"

    companion object {
        const val DEFAULT_THROUGHPUT = 10

        /** A neighbour's link messages came within this long ago: it counts as heard directly. */
        const val DIRECT_FRESH_MS = 5_000L
        const val ELP_INTERVAL_MS = 500L
        const val OGM_INTERVAL_MS = 1000L
        const val JITTER_MS = 20
        const val FIRST_OGM_DELAY_MS = 1200L
        const val PURGE_TIMEOUT_MS = 200_000L
        const val TEMP_CLIENT_TIMEOUT_MS = 600_000L
        const val TT_REQUEST_TIMEOUT_MS = 3_000L

        /** A gateway announcement counts for this long (OGMs come every second). */
        const val GW_STALE_MS = 30_000L

        /**
         * Right after the node starts, a DHCP request waits at most this long for a gateway to announce itself
         * (it is sent to the gateway the moment one does) before it is broadcast. Seen on the air: the first
         * announcement arrives 5 to 7 s after start.
         */
        const val GW_WAIT_MS = 8_000L
        const val BCAST_REPEAT_MS = 30L
        const val ELP_MAX_AGE = 64
        const val OGM_MAX_AGE = 64
        const val OGM_MAX_ORIGDIFF = 5
        const val HOP_PENALTY = 30
        const val SUBTYPE_DATA = 0x01
        const val SUBTYPE_DAT_CACHE_REPLY = 0x04
    }
}
