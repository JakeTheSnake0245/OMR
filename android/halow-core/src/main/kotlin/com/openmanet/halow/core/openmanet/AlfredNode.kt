// SPDX-License-Identifier: GPL-2.0-or-later
package com.openmanet.halow.core.openmanet

import com.openmanet.halow.core.net.Ipv6Host
import com.openmanet.halow.core.net.UdpTransport

/**
 * A phone's side of OpenMANET's alfred: it takes part in the mesh's data sharing the way alfred's "secondary" mode does, which
 * is all a node needs to be seen and to see the others.
 *
 *  - It listens for the primaries (every OpenMANET node runs one) announcing themselves on ff02::1, every 10 s; a primary
 *    is known by its link-local address, and forgotten after 60 s of silence.
 *  - To be seen, it pushes its own records to one primary every 10 s (alfred's interval; the primary keeps data for 600 s
 *    and passes it to all the other primaries). Nothing is pushed until [publishing] is turned on and there is a primary to push to.
 *  - To see the others, it asks that primary for the node records (type 102), the gateway record (type 100) and the
 *    neighbour records (type 103, who each node hears) every [REQUEST_INTERVAL_MS], and keeps what comes back. The
 *    neighbour records are what let the Network tab draw the links between the other nodes without sending a thing to them. Answers are accepted only for requests it made.
 *
 * It never announces itself as a primary and so never receives anyone's sync traffic. Everything it learns is available as
 * [peers] and [gateways], and [peerNodes] in the form [NodeAddressing] wants. Drive it with [tick] about once a second.
 */
class AlfredNode(
    private val ipv6: UdpTransport,
    private val mac: ByteArray,
    private val nowMs: () -> Long = System::currentTimeMillis,
    private val log: (String) -> Unit = {},
    private val random: java.util.Random = java.util.Random(),
) {
    init { require(mac.size == 6) { "a MAC is six bytes" } }

    /** What this node publishes as itself (type 102), or null while it has nothing to say yet (no address, no name). */
    @Volatile var identity: (() -> NodeRecord?)? = null

    /** Who this node hears (type 103), published in the same push as [identity]; null while there is nothing to say. */
    @Volatile var neighbours: (() -> NeighborReport?)? = null

    /** Off: only listen and ask (nothing is pushed). On: also publish [identity] every 10 s. */
    @Volatile var publishing = false

    private class Primary(val address: ByteArray, val mac: ByteArray, var heardMs: Long)

    private class Pending(val type: Int, val sentMs: Long)

    private class Seen<T>(val value: T, val updatedMs: Long)

    private val primaries = LinkedHashMap<String, Primary>()
    private val pending = HashMap<Int, Pending>()
    private val nodes = HashMap<String, Seen<NodeRecord>>()
    private val gateways = HashMap<String, Seen<GatewayRecord>>()
    private val reports = HashMap<String, Seen<NeighborReport>>()
    private var lastPushMs = 0L
    private var lastRequestMs = 0L
    private var lastPrimary: String? = null
    private val rawLogged = HashSet<String>()
    private val counters = java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.atomic.AtomicLong>()

    fun counter(name: String): Long = counters[name]?.get() ?: 0L

    private fun count(name: String) = counters.computeIfAbsent(name) { java.util.concurrent.atomic.AtomicLong() }.incrementAndGet()

    /** One line of what is known and what has been exchanged, for the status line and the log. */
    @Synchronized
    fun describe(): String =
        "alfred[primaries=${primaries.size} nodes=${nodes.size} gateways=${gateways.size} publishing=$publishing " +
            counters.entries.sortedBy { it.key }.joinToString(" ") { "${it.key}=${it.value.get()}" } + "]"

    /** A line per other node, for the log: name, MAC, address, DHCP pool and position. */
    @Synchronized
    fun dump(): List<String> =
        nodes.values.map { it.value }.sortedBy { it.hostname }.map { n ->
            "alfred: node ${n.hostname.ifEmpty { "?" }} mac=${n.mac} ip=${n.ipaddr}" +
                (if (n.dhcpLimit.isNotEmpty()) " pool=${n.dhcpStart}+${n.dhcpLimit}" else "") +
                (n.position?.let { " pos=%.5f,%.5f alt=%.0f".format(it.latitude, it.longitude, it.altitude) } ?: "")
        } + gateways.values.map { "alfred: gateway ${it.value.hostname} mac=${it.value.mac} ip=${it.value.ipaddr}" }

    /** Starts listening on alfred's port. */
    fun start() = ipv6.listen(Alfred.PORT) { src, _, _, _, payload -> onDatagram(src, payload) }

    // --- what is known --------------------------------------------------------------------------------------

    /** The other nodes' records, oldest information dropped (see [EXPIRY_MS]). Our own is never in it. */
    @Synchronized
    fun peers(): List<NodeRecord> = nodes.values.map { it.value }.sortedBy { it.hostname + it.mac }

    @Synchronized
    fun gateways(): List<GatewayRecord> = gateways.values.map { it.value }

    /** What the other nodes say they hear, by the address each publishes under (the same as its node record's MAC). */
    @Synchronized
    fun reports(): Map<String, NeighborReport> = reports.mapValues { it.value.value }

    @Synchronized
    fun peerNodes(): List<PeerNode> = nodes.values.map { it.value.toPeer() }

    @Synchronized
    fun primaryCount(): Int = primaries.size

    /** The address of the primary used for pushes and requests, or null if none has been heard. */
    @Synchronized
    fun primaryAddress(): ByteArray? = chosen()?.address

    // --- receive --------------------------------------------------------------------------------------------

    @Synchronized
    private fun onDatagram(src: ByteArray, payload: ByteArray) {
        val m = Ipv6Host.macOfLinkLocal(src)
        when (val p = Alfred.parse(payload) ?: run { count("rx.bad"); return }) {
            is AlfredPacket.AnnouncePrimary -> {
                if (m == null) { count("rx.announce.unknownsource"); return }
                val key = Ipv6Host.hex(src)
                val known = primaries[key]
                if (known == null) log("alfred: primary ${NodeAddressing.macText(m)} announced itself")
                primaries[key] = Primary(src, m, nowMs())
                count("rx.announce")
            }
            is AlfredPacket.Push -> {
                val req = pending[p.txId] ?: run { count("rx.push.unrequested"); return }
                count("rx.push")
                for (r in p.records) accept(r, req.type)
            }
            is AlfredPacket.TxEnd -> {
                if (pending.remove(p.txId) != null) count("rx.txend")
            }
            is AlfredPacket.Request -> count("rx.request") // only a primary answers these; we hold nothing to give
            is AlfredPacket.Other -> count("rx.other")
        }
    }

    private fun accept(r: AlfredRecord, askedType: Int) {
        if (r.type != askedType || r.version != OpenManetRecords.VERSION) { count("rx.record.skipped"); return }
        val key = NodeAddressing.macText(r.source)
        if (rawLogged.add("${r.type}/$key")) {
            // the first record of each kind from each node, as it came: lets a person compare it with what this client would send
            val again = when (r.type) {
                OpenManetRecords.TYPE_NODE -> OpenManetRecords.decodeNode(r.payload)?.let(OpenManetRecords::encodeNode)
                OpenManetRecords.TYPE_GATEWAY -> OpenManetRecords.decodeGateway(r.payload)?.let(OpenManetRecords::encodeGateway)
                else -> r.payload
            }
            log("alfred: first record type ${r.type} from $key raw=${Ipv6Host.hex(r.payload)} " +
                if (again == null) "(does not decode)" else if (again.contentEquals(r.payload)) "(re-encodes identically)" else "(re-encodes differently: ${Ipv6Host.hex(again)})")
        }
        when (r.type) {
            OpenManetRecords.TYPE_NODE -> {
                val n = OpenManetRecords.decodeNode(r.payload) ?: run { count("rx.record.bad"); return }
                if (n.mac.equals(NodeAddressing.macText(mac), ignoreCase = true) || r.source.contentEquals(mac)) return // ourselves
                nodes[key] = Seen(n, nowMs())
            }
            OpenManetRecords.TYPE_GATEWAY -> {
                val g = OpenManetRecords.decodeGateway(r.payload) ?: run { count("rx.record.bad"); return }
                gateways[key] = Seen(g, nowMs())
            }
            OpenManetRecords.TYPE_MESH_NEIGHBORS -> {
                val n = OpenManetRecords.decodeNeighbors(r.payload) ?: run { count("rx.record.bad"); return }
                if (r.source.contentEquals(mac)) return // ourselves
                reports[key] = Seen(n, nowMs())
            }
        }
    }

    // --- clock ----------------------------------------------------------------------------------------------

    /** Call about once a second: expires what is stale, pushes our record, asks for the others'. */
    @Synchronized
    fun tick() {
        val now = nowMs()
        primaries.values.removeAll { now - it.heardMs > Alfred.SERVER_TIMEOUT_MS }
        pending.values.removeAll { now - it.sentMs > REQUEST_TIMEOUT_MS }
        nodes.values.removeAll { now - it.updatedMs > EXPIRY_MS }
        gateways.values.removeAll { now - it.updatedMs > EXPIRY_MS }
        reports.values.removeAll { now - it.updatedMs > EXPIRY_MS }
        val primary = chosen()
        val key = primary?.let { Ipv6Host.hex(it.address) }
        if (key != lastPrimary) {
            lastPrimary = key
            log(if (primary == null) "alfred: no primary in reach" else "alfred: using primary ${NodeAddressing.macText(primary.mac)}")
        }
        if (primary == null) return
        if (publishing && now - lastPushMs >= Alfred.INTERVAL_MS) {
            lastPushMs = now
            push(primary)
        }
        if (now - lastRequestMs >= REQUEST_INTERVAL_MS) {
            lastRequestMs = now
            for (type in intArrayOf(OpenManetRecords.TYPE_NODE, OpenManetRecords.TYPE_GATEWAY, OpenManetRecords.TYPE_MESH_NEIGHBORS)) request(primary, type)
        }
    }

    /** The primary to talk to: the one with the lowest MAC among those heard, so every phone picks the same and it is stable. */
    private fun chosen(): Primary? = primaries.values.minWithOrNull(compareBy { NodeAddressing.macText(it.mac) })

    private fun push(to: Primary) {
        val me = identity?.invoke() ?: return
        val records = ArrayList<AlfredRecord>()
        records += AlfredRecord(mac, OpenManetRecords.TYPE_NODE, OpenManetRecords.VERSION, OpenManetRecords.encodeNode(me))
        // who we hear goes in the same push, so it costs no extra packet
        neighbours?.invoke()?.let {
            records += AlfredRecord(mac, OpenManetRecords.TYPE_MESH_NEIGHBORS, OpenManetRecords.VERSION, OpenManetRecords.encodeNeighbors(it))
        }
        for (datagram in Alfred.encodePush(random.nextInt(0x10000), records)) {
            if (!ipv6.sendUdp(to.address, Alfred.PORT, Alfred.PORT, datagram)) { count("tx.push.notsent"); return }
        }
        count("tx.push")
    }

    private fun request(to: Primary, type: Int) {
        val id = random.nextInt(0x10000)
        if (ipv6.sendUdp(to.address, Alfred.PORT, Alfred.PORT, Alfred.encodeRequest(type, id))) {
            pending[id] = Pending(type, nowMs())
            count("tx.request")
        } else {
            count("tx.request.notsent")
        }
    }

    companion object {
        /** How often the other nodes' records are asked for. They change once a minute at most. */
        const val REQUEST_INTERVAL_MS = 30_000L

        /** An answer is waited for this long. */
        const val REQUEST_TIMEOUT_MS = 10_000L

        /** A node not heard of for this long is dropped (nodes republish every 60 s). */
        const val EXPIRY_MS = 600_000L
    }
}
