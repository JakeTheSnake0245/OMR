// SPDX-License-Identifier: GPL-2.0-or-later
package com.openmanet.halow.core

import com.openmanet.halow.core.mesh.ClientTopology
import com.openmanet.halow.core.mesh.ClientTopology.Reach
import com.openmanet.halow.core.mesh.LinkHealth
import com.openmanet.halow.core.mesh.LinkSource
import com.openmanet.halow.core.mesh.MeshTopology
import com.openmanet.halow.core.openmanet.GatewayRecord
import com.openmanet.halow.core.openmanet.NodeRecord
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ClientTopologyTest {
    private fun rec(mac: String, name: String, ip: String) = NodeRecord(mac, name, ip)

    private val base = rec("AA:00:00:00:00:01", "base", "10.41.0.1")
    private val other = rec("aa:00:00:00:00:02", "phone-b", "10.41.0.146")
    private val ok = Reach(rttMs = 40, silentMs = 3_000)

    @Test
    fun `health follows the answers`() {
        assertEquals(LinkHealth.GOOD, ClientTopology.health(Reach(40, 1_000)))
        assertEquals(LinkHealth.FAIR, ClientTopology.health(Reach(ClientTopology.SLOW_RTT_MS + 1, 1_000)))
        assertEquals(LinkHealth.POOR, ClientTopology.health(Reach(null, ClientTopology.CURRENT_MS + 1)))
        assertEquals(LinkHealth.LOST, ClientTopology.health(Reach(null, ClientTopology.LOST_MS + 1)))
        assertEquals(LinkHealth.FAIR, ClientTopology.health(null)) // not asked yet
    }

    @Test
    fun `the node at the gateway address is the hub and the others are reached through it`() {
        val (nodes, links) = ClientTopology.build(
            listOf(other, base), emptyList(),
            mapOf("10.41.0.1" to ok, "10.41.0.146" to ok), hubAddress = "10.41.0.1",
        )
        val b = nodes.first { it.name == "base" }
        val o = nodes.first { it.name == "phone-b" }
        assertEquals(1, b.hops); assertNull(b.via)
        assertEquals(2, o.hops); assertEquals(b.radioMac, o.via)
        assertEquals(b.radioMac, nodes.first().radioMac, "the hub sorts first")
        assertEquals(2, links.size)
        assertTrue(links.all { it.source == LinkSource.INFERRED })
        assertTrue(links.any { it.a == MeshTopology.SELF && it.b == b.radioMac })
        assertTrue(links.any { it.a == b.radioMac && it.b == o.radioMac })
    }

    @Test
    fun `without a known hub each node links to this phone`() {
        val (nodes, links) = ClientTopology.build(listOf(base, other), emptyList(), mapOf("10.41.0.1" to ok), hubAddress = null)
        assertTrue(nodes.all { it.via == null })
        assertEquals(2, links.size)
        assertTrue(links.all { it.a == MeshTopology.SELF })
    }

    @Test
    fun `a node that stopped answering is greyed and has no links`() {
        val gone = Reach(null, ClientTopology.LOST_MS + 5_000)
        val (nodes, links) = ClientTopology.build(
            listOf(base, other), emptyList(), mapOf("10.41.0.1" to ok, "10.41.0.146" to gone), hubAddress = "10.41.0.1",
        )
        assertEquals(LinkHealth.LOST, nodes.last().health)
        assertEquals(listOf(nodes.first().radioMac), links.map { it.b })
    }

    @Test
    fun `gateways are marked and a missing hostname gets a name from the address`() {
        val (nodes, _) = ClientTopology.build(
            listOf(rec("aa:00:00:00:00:0c", "", "10.41.0.9"), base),
            listOf(GatewayRecord("aa:00:00:00:00:01", "base", "10.41.0.1")), emptyMap(), hubAddress = null,
        )
        assertTrue(nodes.first { it.name == "base" }.isGateway)
        assertEquals("node 000c", nodes.first { !it.isGateway }.name)
    }
}
