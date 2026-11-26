// SPDX-License-Identifier: GPL-2.0-or-later
package com.openmanet.halow.core.mesh

import com.openmanet.halow.core.batman.BatmanNode.OriginatorInfo
import com.openmanet.halow.core.openmanet.GeoPosition
import com.openmanet.halow.core.openmanet.NodeRecord

/** How good a node's link is, in the three states a person acts on. */
enum class LinkHealth { GOOD, FAIR, POOR, LOST }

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
    /** Throughput estimate of the best path, kbit/s (0 when there is none). */
    val throughputKbps: Int,
    /** The rate its neighbour link is using (e.g. "MCS7"), when known. */
    val rate: String?,
    val health: LinkHealth,
    val silentMs: Long,
    val isGateway: Boolean,
    val position: GeoPosition?,
)

/**
 * Joins what the mesh software knows (who is reachable and how well) with what the nodes publish about themselves (name,
 * address, position) into the list the Network screens show. Pure, so every case is tested.
 *
 * The two sources are keyed differently: the mesh software knows a node by its radio address and the addresses of the
 * clients behind it, while a node's published record is keyed by the client address, so the join goes through the
 * client addresses the node announced.
 */
object MeshTopology {
    /** Heard within this long counts as present; longer is "lost" (nodes send every second, purge comes at 200 s). */
    const val LOST_AFTER_MS = 10_000L

    /** Throughput estimates (kbit/s) below which a link is called fair, then poor. */
    const val GOOD_KBPS = 2_000
    const val FAIR_KBPS = 800

    fun health(silentMs: Long, throughputKbps: Int): LinkHealth = when {
        silentMs > LOST_AFTER_MS || throughputKbps <= 0 -> LinkHealth.LOST
        throughputKbps >= GOOD_KBPS -> LinkHealth.GOOD
        throughputKbps >= FAIR_KBPS -> LinkHealth.FAIR
        else -> LinkHealth.POOR
    }

    /**
     * @param radios the mesh software's view ([com.openmanet.halow.core.batman.BatmanNode.snapshot])
     * @param records the nodes' published records
     * @param rateOf the rate in use to a neighbour, by radio address (null when not known)
     */
    fun build(
        radios: List<OriginatorInfo>,
        records: List<NodeRecord>,
        rateOf: (String) -> String? = { null },
    ): List<MeshNode> {
        val byClient = HashMap<String, NodeRecord>()
        for (r in records) byClient[r.mac.lowercase()] = r
        return radios.map { o ->
            val rec = o.clients.firstNotNullOfOrNull { byClient[it.lowercase()] }
            MeshNode(
                name = rec?.hostname?.takeIf { it.isNotBlank() } ?: ("node " + o.mac.takeLast(5).replace(":", "")),
                address = rec?.ipaddr?.takeIf { it.isNotBlank() },
                radioMac = o.mac,
                hops = if (o.direct) 1 else 2,
                throughputKbps = o.throughputKbps,
                rate = if (o.direct) rateOf(o.mac) else null,
                health = health(o.silentMs, o.throughputKbps),
                silentMs = o.silentMs,
                isGateway = o.isGateway,
                position = rec?.position,
            )
        }.sortedWith(compareBy({ it.health == LinkHealth.LOST }, { it.hops }, { it.name.lowercase() }))
    }

    /** "1.2 Mbit/s" or "640 kbit/s" for a throughput estimate. */
    fun speedText(kbps: Int): String =
        if (kbps >= 1000) "%.1f Mbit/s".format(java.util.Locale.US, kbps / 1000.0) else "$kbps kbit/s"

    /** "now", "12 s", "3 min": how long ago a node was last heard. */
    fun agoText(ms: Long): String = when {
        ms < 3_000 -> "now"
        ms < 60_000 -> "${ms / 1000} s"
        else -> "${ms / 60_000} min"
    }
}
