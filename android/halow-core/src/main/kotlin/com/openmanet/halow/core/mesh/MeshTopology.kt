// SPDX-License-Identifier: GPL-2.0-or-later
package com.openmanet.halow.core.mesh

import com.openmanet.halow.core.batman.BatmanNode.OriginatorInfo
import com.openmanet.halow.core.openmanet.GeoPosition
import com.openmanet.halow.core.openmanet.NeighborReport
import com.openmanet.halow.core.openmanet.NodeRecord

/** How good a node's link is, in the three states a person acts on, plus "not heard recently". */
enum class LinkHealth { GOOD, FAIR, POOR, LOST }

/** The link to a directly heard neighbour as the radio measures it. */
data class LinkInfo(
    /** The rate it is best at (0 to 7). */
    val mcs: Int,
    /** That rate's nominal air speed in kbit/s (not what a file transfer gets). */
    val airKbps: Int,
    /** The chance, in percent, that one try at that rate is acknowledged; null until enough frames have gone to say. */
    val deliveryPercent: Int?,
)

/** One node on the mesh as the Network screens show it. */
data class MeshNode(
    /** A name a person recognises: the node's published hostname, else the tail of its radio address. */
    val name: String,
    /** Its address on the mesh (from its published record), if it has published one. */
    val address: String?,
    /** Its radio-side address (what the mesh software knows it by). */
    val radioMac: String,
    /** 1 when heard directly, 2 when the traffic goes through another node (more hops are not told apart). */
    val hops: Int,
    /** The measured link, for a node heard directly that has had traffic; null otherwise. */
    val link: LinkInfo?,
    val health: LinkHealth,
    val silentMs: Long,
    val isGateway: Boolean,
    val position: GeoPosition?,
    /** The radio address of the neighbour its traffic goes through, when the mesh software has one. */
    val via: String? = null,
    /** The client addresses it announced (how its own published records are matched to it). */
    val clients: List<String> = emptyList(),
)

/** Where a link in the picture comes from: what this node measured, what the other node said, or only the next hop. */
enum class LinkSource { MEASURED, REPORTED, INFERRED }

/**
 * A link between two nodes on the Network graph. Each end is a node's radio address, or [MeshTopology.SELF] for this node.
 * [kbps] is the speed when one is known (the measured air speed, or the other node's own estimate for a link it reported).
 */
data class MeshLink(val a: String, val b: String, val kbps: Int?, val health: LinkHealth, val source: LinkSource) {
    fun touches(id: String) = a == id || b == id
    fun other(id: String) = if (a == id) b else a
}

/**
 * Joins what the mesh software knows (who is reachable) and what the radio measures (the link to each neighbour) with what
 * the nodes publish about themselves (name, address, position) into the list the Network screens show. Pure, so every case
 * is tested.
 *
 * The sources are keyed differently: the mesh software knows a node by its radio address and the addresses of the clients
 * behind it, while a node's published record is keyed by the client address, so that join goes through the client addresses
 * the node announced.
 */
object MeshTopology {
    /** Heard within this long counts as present; longer is "lost" (nodes send every second, purge comes at 200 s). */
    const val LOST_AFTER_MS = 10_000L

    /** A direct link is good when at least this share of tries get through at a rate of MCS 2 or better, and poor below the second. */
    const val GOOD_DELIVERY = 80
    const val POOR_DELIVERY = 45
    const val GOOD_MIN_MCS = 2

    /**
     * Health follows silence first. A node heard directly is judged by its measured link; a node reached through another
     * is "fair": it is reachable, but nothing measures that path here.
     */
    fun health(silentMs: Long, direct: Boolean, link: LinkInfo?): LinkHealth = when {
        silentMs > LOST_AFTER_MS -> LinkHealth.LOST
        !direct -> LinkHealth.FAIR
        link == null -> LinkHealth.GOOD // heard directly just now, nothing sent to it yet to measure
        else -> {
            val d = link.deliveryPercent ?: 100
            when {
                d < POOR_DELIVERY -> LinkHealth.POOR
                d >= GOOD_DELIVERY && link.mcs >= GOOD_MIN_MCS -> LinkHealth.GOOD
                else -> LinkHealth.FAIR
            }
        }
    }

    /**
     * @param radios the mesh software's view ([com.openmanet.halow.core.batman.BatmanNode.snapshot])
     * @param records the nodes' published records
     * @param linkOf the measured link to a neighbour, by radio address (null when not known)
     */
    fun build(
        radios: List<OriginatorInfo>,
        records: List<NodeRecord>,
        linkOf: (String) -> LinkInfo? = { null },
    ): List<MeshNode> {
        val byClient = HashMap<String, NodeRecord>()
        for (r in records) byClient[r.mac.lowercase()] = r
        return radios.map { o ->
            val rec = o.clients.firstNotNullOfOrNull { byClient[it.lowercase()] }
            val link = if (o.direct) linkOf(o.mac) else null
            MeshNode(
                name = rec?.hostname?.takeIf { it.isNotBlank() } ?: ("node " + o.mac.takeLast(5).replace(":", "")),
                address = rec?.ipaddr?.takeIf { it.isNotBlank() },
                radioMac = o.mac,
                hops = if (o.direct) 1 else 2,
                link = link,
                health = health(o.silentMs, o.direct, link),
                silentMs = o.silentMs,
                isGateway = o.isGateway,
                position = rec?.position,
                via = o.via?.takeIf { !o.direct },
                clients = o.clients,
            )
        }.sortedWith(compareBy({ it.health == LinkHealth.LOST }, { it.hops }, { it.name.lowercase() }))
    }

    /** The id of this node in [MeshLink]s. */
    const val SELF = "self"

    /** A speed another node reports for a link: at or above this is good, below [REPORTED_POOR_KBPS] poor. */
    const val REPORTED_GOOD_KBPS = 2_000
    const val REPORTED_POOR_KBPS = 1_000

    fun reportedHealth(kbps: Int): LinkHealth = when {
        kbps >= REPORTED_GOOD_KBPS -> LinkHealth.GOOD
        kbps < REPORTED_POOR_KBPS -> LinkHealth.POOR
        else -> LinkHealth.FAIR
    }

    /**
     * Every link worth drawing, so the graph shows where this node sits and what it reaches, not just a spoke to each node:
     *
     *  1. the links this node measures to the nodes it hears directly;
     *  2. the links the other nodes report (what each says it hears), which is how the picture shows node to node links
     *     without this node sending anything to find them;
     *  3. for a node that still has no link, the neighbour its traffic goes through (the mesh software's next hop), else a
     *     link to this node.
     *
     * A node not heard recently has no links (it is drawn, greyed, with nothing joining it), and a report is only believed
     * between nodes that are present. Each pair appears once, the first source that knows it winning.
     *
     * @param selfRadio this node's own radio address, as the other nodes list it among their neighbours
     * @param reports what the nodes say they hear, by the client address each publishes under
     */
    fun links(selfRadio: String, nodes: List<MeshNode>, reports: Map<String, NeighborReport>): List<MeshLink> {
        val me = selfRadio.lowercase()
        val present = nodes.filter { it.health != LinkHealth.LOST }
        val byRadio = present.associateBy { it.radioMac.lowercase() }
        val byClient = HashMap<String, MeshNode>()
        for (n in present) for (c in n.clients) byClient[c.lowercase()] = n
        val out = ArrayList<MeshLink>()
        val seen = HashSet<String>()
        fun add(a: String, b: String, kbps: Int?, health: LinkHealth, source: LinkSource) {
            if (a == b) return
            val key = if (a < b) "$a|$b" else "$b|$a"
            if (seen.add(key)) out += MeshLink(a, b, kbps, health, source)
        }
        for (n in present.filter { it.hops == 1 }) add(SELF, n.radioMac, n.link?.airKbps, n.health, LinkSource.MEASURED)
        for ((client, rep) in reports.entries.sortedBy { it.key }) {
            val from = byClient[client.lowercase()] ?: continue
            val heard = LinkedHashMap<String, Pair<Int, Long>>() // neighbour -> (kbit/s, ms since heard)
            for (r in rep.radio) heard[r.mac.lowercase()] = r.rateKbps.toInt() to r.inactiveMs
            for (b in rep.batman) {
                val old = heard[b.mac.lowercase()]
                heard[b.mac.lowercase()] = b.throughputKbps.toInt() to (old?.second ?: 0L)
            }
            for ((mac, v) in heard) {
                val (kbps, silent) = v
                if (silent > LOST_AFTER_MS) continue // that node has not heard it for a while: no link now
                val to = if (mac == me) SELF else byRadio[mac]?.radioMac ?: continue
                add(from.radioMac, to, kbps.takeIf { it > 0 }, if (kbps > 0) reportedHealth(kbps) else LinkHealth.FAIR, LinkSource.REPORTED)
            }
        }
        val joined = HashSet<String>()
        for (l in out) { joined += l.a; joined += l.b }
        for (n in present) {
            if (n.radioMac in joined) continue
            val hop = n.via?.lowercase()?.let { byRadio[it] }
            add(hop?.radioMac ?: SELF, n.radioMac, null, LinkHealth.FAIR, LinkSource.INFERRED)
        }
        return out
    }

    /** "6.5 Mbit/s" or "300 kbit/s" for a speed in kbit/s. */
    fun speedText(kbps: Int): String =
        if (kbps >= 1000) "%.1f Mbit/s".format(java.util.Locale.US, kbps / 1000.0) else "$kbps kbit/s"

    /** "MCS7 · 6.5 Mbit/s": the rate and its air speed. */
    fun linkText(l: LinkInfo): String = "MCS${l.mcs} · ${speedText(l.airKbps)}"

    /** "now", "12 s", "3 min": how long ago a node was last heard. */
    fun agoText(ms: Long): String = when {
        ms < 3_000 -> "now"
        ms < 60_000 -> "${ms / 1000} s"
        else -> "${ms / 60_000} min"
    }
}
