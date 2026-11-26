// SPDX-License-Identifier: GPL-2.0-or-later
package com.openmanet.halow.core

import com.openmanet.halow.core.batman.BatmanNode.OriginatorInfo
import com.openmanet.halow.core.mesh.LinkHealth
import com.openmanet.halow.core.mesh.MeshTopology
import com.openmanet.halow.core.openmanet.GeoPosition
import com.openmanet.halow.core.openmanet.NodeRecord
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MeshTopologyTest {
    private fun orig(mac: String, direct: Boolean = true, kbps: Int = 3000, silent: Long = 500, clients: List<String> = emptyList(), gw: Boolean = false) =
        OriginatorInfo(mac, direct, kbps, silent, clients, gw)

    @Test
    fun `health follows silence first, then the throughput estimate`() {
        assertEquals(LinkHealth.GOOD, MeshTopology.health(500, 3000))
        assertEquals(LinkHealth.GOOD, MeshTopology.health(500, MeshTopology.GOOD_KBPS))
        assertEquals(LinkHealth.FAIR, MeshTopology.health(500, MeshTopology.GOOD_KBPS - 1))
        assertEquals(LinkHealth.FAIR, MeshTopology.health(500, MeshTopology.FAIR_KBPS))
        assertEquals(LinkHealth.POOR, MeshTopology.health(500, MeshTopology.FAIR_KBPS - 1))
        assertEquals(LinkHealth.LOST, MeshTopology.health(500, 0), "no usable path")
        assertEquals(LinkHealth.LOST, MeshTopology.health(MeshTopology.LOST_AFTER_MS + 1, 5000), "silent too long, whatever the last estimate was")
        assertEquals(LinkHealth.GOOD, MeshTopology.health(MeshTopology.LOST_AFTER_MS, 5000), "right at the limit is still present")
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
    fun `hops, rate and ordering`() {
        val radios = listOf(
            orig("aa:00:00:00:00:03", direct = false, kbps = 900, clients = listOf("c3")),
            orig("aa:00:00:00:00:01", direct = true, kbps = 3500, clients = listOf("c1")),
            orig("aa:00:00:00:00:02", direct = true, kbps = 0, silent = 120_000, clients = listOf("c2")),
            orig("aa:00:00:00:00:04", direct = true, kbps = 1000, clients = listOf("c4")),
        )
        val recs = listOf("c1" to "zulu", "c2" to "alpha", "c3" to "bravo", "c4" to "charlie").map { (m, h) -> NodeRecord(m, h, "10.41.1.${m.last()}") }
        val out = MeshTopology.build(radios, recs) { if (it.endsWith("01")) "MCS7" else "MCS2" }
        // present nodes first, nearest first, then by name; the lost one goes last
        assertEquals(listOf("charlie", "zulu", "bravo", "alpha"), out.map { it.name })
        assertEquals(1, out.first { it.name == "zulu" }.hops); assertEquals(2, out.first { it.name == "bravo" }.hops)
        assertEquals("MCS7", out.first { it.name == "zulu" }.rate); assertEquals("MCS2", out.first { it.name == "charlie" }.rate)
        assertNull(out.first { it.name == "bravo" }.rate, "a rate belongs to a direct link only")
        assertEquals(LinkHealth.LOST, out.last().health)
    }

    @Test
    fun `text helpers`() {
        assertEquals("640 kbit/s", MeshTopology.speedText(640))
        assertEquals("1.2 Mbit/s", MeshTopology.speedText(1200))
        assertEquals("now", MeshTopology.agoText(900)); assertEquals("12 s", MeshTopology.agoText(12_400)); assertEquals("3 min", MeshTopology.agoText(190_000))
    }
}
