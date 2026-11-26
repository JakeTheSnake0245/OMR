// SPDX-License-Identifier: GPL-2.0-or-later
package com.openmanet.halow.core

import com.openmanet.halow.core.batman.BatmanNode.OriginatorInfo
import com.openmanet.halow.core.mesh.LinkHealth
import com.openmanet.halow.core.mesh.LinkInfo
import com.openmanet.halow.core.mesh.LinkSource
import com.openmanet.halow.core.mesh.MeshLink
import com.openmanet.halow.core.mesh.MeshTopology
import com.openmanet.halow.core.openmanet.BatmanNeighbor
import com.openmanet.halow.core.openmanet.GeoPosition
import com.openmanet.halow.core.openmanet.NeighborReport
import com.openmanet.halow.core.openmanet.NodeRecord
import com.openmanet.halow.core.openmanet.RadioNeighbor
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MeshTopologyTest {
    private fun orig(mac: String, direct: Boolean = true, silent: Long = 500, clients: List<String> = emptyList(), gw: Boolean = false) =
        OriginatorInfo(mac, direct, 400, silent, clients, gw)

    private fun link(mcs: Int = 7, ok: Int? = 95) = LinkInfo(mcs, 6500, ok)

    @Test
    fun `a direct link is judged by delivery and rate`() {
        assertEquals(LinkHealth.GOOD, MeshTopology.health(500, true, link(7, 95)))
        assertEquals(LinkHealth.GOOD, MeshTopology.health(500, true, link(MeshTopology.GOOD_MIN_MCS, MeshTopology.GOOD_DELIVERY)))
        assertEquals(LinkHealth.FAIR, MeshTopology.health(500, true, link(7, MeshTopology.GOOD_DELIVERY - 1)))
        assertEquals(LinkHealth.FAIR, MeshTopology.health(500, true, link(MeshTopology.GOOD_MIN_MCS - 1, 99)), "works, but only at a slow rate")
        assertEquals(LinkHealth.FAIR, MeshTopology.health(500, true, link(3, MeshTopology.POOR_DELIVERY)))
        assertEquals(LinkHealth.POOR, MeshTopology.health(500, true, link(3, MeshTopology.POOR_DELIVERY - 1)))
    }

    @Test
    fun `a neighbour with nothing measured yet counts as good, and one not enough tried too`() {
        assertEquals(LinkHealth.GOOD, MeshTopology.health(500, true, null))
        assertEquals(LinkHealth.GOOD, MeshTopology.health(500, true, link(7, null)))
    }

    @Test
    fun `a node reached through another is fair, and silence beats everything`() {
        assertEquals(LinkHealth.FAIR, MeshTopology.health(500, false, null))
        assertEquals(LinkHealth.LOST, MeshTopology.health(MeshTopology.LOST_AFTER_MS + 1, true, link()))
        assertEquals(LinkHealth.LOST, MeshTopology.health(MeshTopology.LOST_AFTER_MS + 1, false, null))
        assertEquals(LinkHealth.GOOD, MeshTopology.health(MeshTopology.LOST_AFTER_MS, true, link()), "right at the limit is still present")
    }

    @Test
    fun `a published record is joined to its radio through the client address it announced`() {
        val radios = listOf(orig("ec:b5:0a:ff:8c:22", clients = listOf("f2:10:f9:28:84:01"), gw = true))
        val records = listOf(NodeRecord("F2:10:F9:28:84:01", "Base", "10.41.0.1", GeoPosition(35.0, -97.0, 300f)))
        val n = MeshTopology.build(radios, records).single()
        assertEquals("Base", n.name); assertEquals("10.41.0.1", n.address); assertTrue(n.isGateway)
        assertEquals(35.0, n.position!!.latitude); assertEquals("ec:b5:0a:ff:8c:22", n.radioMac)
    }

    @Test
    fun `a node that has published nothing still shows, named by its radio address`() {
        val n = MeshTopology.build(listOf(orig("0c:bf:74:00:28:e4")), emptyList()).single()
        assertEquals("node 28e4", n.name); assertNull(n.address); assertNull(n.position)
    }

    @Test
    fun `blank names and addresses in a record are treated as missing`() {
        val radios = listOf(orig("aa:aa:aa:aa:aa:01", clients = listOf("bb:bb:bb:bb:bb:01")))
        val n = MeshTopology.build(radios, listOf(NodeRecord("bb:bb:bb:bb:bb:01", "", ""))).single()
        assertEquals("node aa01", n.name); assertNull(n.address)
    }

    @Test
    fun `hops, link and ordering`() {
        val radios = listOf(
            orig("aa:00:00:00:00:03", direct = false, clients = listOf("c3")),
            orig("aa:00:00:00:00:01", direct = true, clients = listOf("c1")),
            orig("aa:00:00:00:00:02", direct = true, silent = 120_000, clients = listOf("c2")),
            orig("aa:00:00:00:00:04", direct = true, clients = listOf("c4")),
        )
        val recs = listOf("c1" to "zulu", "c2" to "alpha", "c3" to "bravo", "c4" to "charlie").map { (m, h) -> NodeRecord(m, h, "10.41.1.${m.last()}") }
        val out = MeshTopology.build(radios, recs) { if (it.endsWith("01")) link(7, 95) else link(1, 60) }
        // present nodes first, nearest first, then by name; the lost one goes last
        assertEquals(listOf("charlie", "zulu", "bravo", "alpha"), out.map { it.name })
        assertEquals(1, out.first { it.name == "zulu" }.hops); assertEquals(2, out.first { it.name == "bravo" }.hops)
        assertEquals(7, out.first { it.name == "zulu" }.link!!.mcs); assertEquals(1, out.first { it.name == "charlie" }.link!!.mcs)
        assertNull(out.first { it.name == "bravo" }.link, "a measured link belongs to a direct neighbour only")
        assertEquals(LinkHealth.LOST, out.last().health)
    }

    // --- links ---------------------------------------------------------------------------------------------

    private val me = "0c:bf:74:00:aa:01"
    private val self = MeshTopology.SELF

    private fun node(mac: String, direct: Boolean = true, silent: Long = 500, client: String = "c-$mac", via: String? = null) =
        MeshTopology.build(listOf(OriginatorInfo(mac, direct, 400, silent, listOf(client), false, via)), emptyList()) { link() }.single()

    private fun report(vararg heard: Pair<String, Long>, inactive: Long = 200) =
        NeighborReport("x", "n", heard.map { RadioNeighbor(it.first, "wlh0", inactive, it.second) }, heard.map { BatmanNeighbor(it.first, "wlh0", it.second) })

    private fun pairs(l: List<MeshLink>) = l.map { setOf(it.a, it.b) }.toSet()

    @Test
    fun `a node heard directly has a measured link to this one`() {
        val a = node("aa:00:00:00:00:01")
        val l = MeshTopology.links(me, listOf(a), emptyMap()).single()
        assertEquals(setOf(self, a.radioMac), setOf(l.a, l.b)); assertEquals(LinkSource.MEASURED, l.source)
        assertEquals(6500, l.kbps); assertEquals(LinkHealth.GOOD, l.health)
    }

    @Test
    fun `what a node says it hears adds the links between the other nodes`() {
        val base = node("aa:00:00:00:00:01"); val other = node("aa:00:00:00:00:02")
        val reports = mapOf("c-aa:00:00:00:00:01" to report("aa:00:00:00:00:02" to 7100L, me to 6000L))
        val links = MeshTopology.links(me, listOf(base, other), reports)
        assertEquals(setOf(setOf(self, base.radioMac), setOf(self, other.radioMac), setOf(base.radioMac, other.radioMac)), pairs(links))
        val reported = links.first { it.source == LinkSource.REPORTED }
        assertEquals(7100, reported.kbps); assertEquals(LinkHealth.GOOD, reported.health)
    }

    @Test
    fun `each pair is drawn once, the measured link winning over a report of the same one`() {
        val base = node("aa:00:00:00:00:01")
        val links = MeshTopology.links(me, listOf(base), mapOf("c-aa:00:00:00:00:01" to report(me to 100L)))
        assertEquals(1, links.size); assertEquals(LinkSource.MEASURED, links.single().source)
    }

    @Test
    fun `a node behind another with nothing published is joined to the one its traffic goes through`() {
        val a = node("aa:00:00:00:00:01"); val far = node("aa:00:00:00:00:09", direct = false, via = "aa:00:00:00:00:01")
        val links = MeshTopology.links(me, listOf(a, far), emptyMap())
        assertEquals(setOf(setOf(self, a.radioMac), setOf(a.radioMac, far.radioMac)), pairs(links))
        assertEquals(LinkSource.INFERRED, links.first { far.radioMac in setOf(it.a, it.b) }.source)
    }

    @Test
    fun `a node with no next hop known is joined to this one rather than left floating`() {
        val far = node("aa:00:00:00:00:09", direct = false)
        assertEquals(setOf(setOf(self, far.radioMac)), pairs(MeshTopology.links(me, listOf(far), emptyMap())))
    }

    @Test
    fun `a node not heard lately has no links, and a report about it is not believed`() {
        val base = node("aa:00:00:00:00:01"); val gone = node("aa:00:00:00:00:02", silent = 60_000)
        val links = MeshTopology.links(me, listOf(base, gone), mapOf("c-aa:00:00:00:00:01" to report(gone.radioMac to 5000L)))
        assertEquals(setOf(setOf(self, base.radioMac)), pairs(links))
    }

    @Test
    fun `a neighbour the reporting node has not heard for a while is not linked`() {
        val base = node("aa:00:00:00:00:01"); val other = node("aa:00:00:00:00:02")
        val stale = mapOf("c-aa:00:00:00:00:01" to report(other.radioMac to 5000L, inactive = MeshTopology.LOST_AFTER_MS + 1))
        assertEquals(false, MeshTopology.links(me, listOf(base, other), stale).any { setOf(it.a, it.b) == setOf(base.radioMac, other.radioMac) })
    }

    @Test
    fun `reports from nodes we do not know and neighbours we do not know are ignored`() {
        val base = node("aa:00:00:00:00:01")
        val reports = mapOf("c-unknown" to report(base.radioMac to 5000L), "c-aa:00:00:00:00:01" to report("ee:ee:ee:ee:ee:ee" to 5000L))
        assertEquals(setOf(setOf(self, base.radioMac)), pairs(MeshTopology.links(me, listOf(base), reports)))
    }

    @Test
    fun `a reported speed is judged good, fair or poor`() {
        assertEquals(LinkHealth.GOOD, MeshTopology.reportedHealth(MeshTopology.REPORTED_GOOD_KBPS))
        assertEquals(LinkHealth.FAIR, MeshTopology.reportedHealth(MeshTopology.REPORTED_GOOD_KBPS - 1))
        assertEquals(LinkHealth.FAIR, MeshTopology.reportedHealth(MeshTopology.REPORTED_POOR_KBPS))
        assertEquals(LinkHealth.POOR, MeshTopology.reportedHealth(MeshTopology.REPORTED_POOR_KBPS - 1))
    }

    @Test
    fun `text helpers`() {
        assertEquals("640 kbit/s", MeshTopology.speedText(640))
        assertEquals("1.2 Mbit/s", MeshTopology.speedText(1200))
        assertEquals("MCS7 · 6.5 Mbit/s", MeshTopology.linkText(link()))
        assertEquals("now", MeshTopology.agoText(900)); assertEquals("12 s", MeshTopology.agoText(12_400)); assertEquals("3 min", MeshTopology.agoText(190_000))
    }
}
