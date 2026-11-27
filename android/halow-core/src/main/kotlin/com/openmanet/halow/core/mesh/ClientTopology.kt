// SPDX-License-Identifier: GPL-2.0-or-later
package com.openmanet.halow.core.mesh

import com.openmanet.halow.core.openmanet.GatewayRecord
import com.openmanet.halow.core.openmanet.NodeRecord

/**
 * The Network screens' picture for a phone that is a client of one OpenMANET node over Wi-Fi or Ethernet (a Heltec HD01, a
 * Raspberry Pi): the phone has no radio of its own to measure or list originators from, so the picture is built from what the
 * nodes publish (names, addresses, positions) and from whether each answers a ping.
 *
 * It shows what is true and no more: the phone is attached to one node (the hub, the node at the link's gateway address), and
 * the other nodes are reached through it, by routes the phone cannot see, so those links are drawn as inferred.
 * Pure, so every case is tested.
 */
object ClientTopology {
    /** How a node answers pings: [rttMs] of its last answer, and how long ago that was ([silentMs], large when never). */
    data class Reach(val rttMs: Long?, val silentMs: Long)

    /** An answer within this long ago is current: the node is up. Pings go out every 15 s. */
    const val CURRENT_MS = 20_000L

    /** Not answering for longer than this: the node is gone (greyed, no links). Between the two it is poor. */
    const val LOST_MS = 60_000L

    /** A round trip over this long is fair, not good (one Wi-Fi hop plus the radio hops behind it is normally well below). */
    const val SLOW_RTT_MS = 300L

    fun health(reach: Reach?): LinkHealth = when {
        reach == null || reach.rttMs == null && reach.silentMs <= CURRENT_MS -> LinkHealth.FAIR // not asked yet
        reach.silentMs <= CURRENT_MS -> if ((reach.rttMs ?: 0L) <= SLOW_RTT_MS) LinkHealth.GOOD else LinkHealth.FAIR
        reach.silentMs <= LOST_MS -> LinkHealth.POOR
        else -> LinkHealth.LOST
    }

    /**
     * @param records the nodes' published records (this phone is not among them)
     * @param gateways the mesh gateway records
     * @param reach ping results by node address
     * @param hubAddress the address of the node this phone is attached to (the link's gateway), if known
     */
    fun build(
        records: List<NodeRecord>,
        gateways: List<GatewayRecord>,
        reach: Map<String, Reach>,
        hubAddress: String?,
    ): Pair<List<MeshNode>, List<MeshLink>> {
        val gatewayMacs = gateways.map { it.mac.lowercase() }.toSet()
        val gatewayIps = gateways.map { it.ipaddr }.filter { it.isNotBlank() }.toSet()
        val hubMac = hubAddress?.let { h -> records.firstOrNull { it.ipaddr == h }?.mac?.lowercase() }
        val nodes = records.map { r ->
            val mac = r.mac.lowercase()
            val isHub = mac == hubMac
            val rc = r.ipaddr.takeIf { it.isNotBlank() }?.let { reach[it] }
            MeshNode(
                name = r.hostname.takeIf { it.isNotBlank() } ?: ("node " + mac.takeLast(5).replace(":", "")),
                address = r.ipaddr.takeIf { it.isNotBlank() },
                radioMac = mac,
                hops = if (isHub) 1 else 2,
                link = null,
                health = health(rc),
                silentMs = rc?.silentMs?.coerceAtMost(Int.MAX_VALUE.toLong()) ?: 0L,
                isGateway = mac in gatewayMacs || r.ipaddr in gatewayIps,
                position = r.position,
                via = if (isHub || hubMac == null) null else hubMac,
                clients = listOf(mac),
            )
        }.sortedWith(compareBy({ it.health == LinkHealth.LOST }, { it.hops }, { it.name.lowercase() }))

        val present = nodes.filter { it.health != LinkHealth.LOST }
        val hub = present.firstOrNull { it.radioMac == hubMac }
        val links = ArrayList<MeshLink>()
        if (hub != null) {
            links += MeshLink(MeshTopology.SELF, hub.radioMac, null, hub.health, LinkSource.INFERRED)
            for (n in present) if (n !== hub) links += MeshLink(hub.radioMac, n.radioMac, null, n.health, LinkSource.INFERRED)
        } else {
            for (n in present) links += MeshLink(MeshTopology.SELF, n.radioMac, null, n.health, LinkSource.INFERRED)
        }
        return nodes to links
    }
}
