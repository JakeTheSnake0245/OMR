// SPDX-License-Identifier: GPL-2.0-or-later
package com.openmanet.halow.core

import com.openmanet.halow.core.TestProfiles.hex
import com.openmanet.halow.core.net.Inet
import com.openmanet.halow.core.net.Ipv6Host
import com.openmanet.halow.core.openmanet.Alfred
import com.openmanet.halow.core.openmanet.AlfredNode
import com.openmanet.halow.core.openmanet.AlfredPacket
import com.openmanet.halow.core.openmanet.AlfredRecord
import com.openmanet.halow.core.openmanet.BatmanNeighbor
import com.openmanet.halow.core.openmanet.GatewayRecord
import com.openmanet.halow.core.openmanet.NeighborReport
import com.openmanet.halow.core.openmanet.RadioNeighbor
import com.openmanet.halow.core.openmanet.GeoPosition
import com.openmanet.halow.core.openmanet.NodeAddressing
import com.openmanet.halow.core.openmanet.NodeRecord
import com.openmanet.halow.core.openmanet.OpenManetRecords
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AlfredNodeTest {
    private val us = hex("2e395be46c76")
    private val baseMac = hex("ecb50aff8c22")
    private val otherMac = hex("ecb50aff839d")

    private class Rig(mac: ByteArray) {
        var now = 1_000_000L
        val sent = ArrayList<ByteArray>()
        val ipv6 = Ipv6Host(mac, { sent += it; true }, { now })
        val node = AlfredNode(ipv6, mac, { now }, random = java.util.Random(1))
        init { node.start() }
    }

    private fun udp(src: ByteArray, dst: ByteArray, data: ByteArray): ByteArray {
        val u = ByteArray(8 + data.size)
        Inet.put16(u, 0, Alfred.PORT); Inet.put16(u, 2, Alfred.PORT); Inet.put16(u, 4, u.size)
        data.copyInto(u, 8)
        var s = Ipv6Host.checksum(src, dst, 17, u, 0, u.size)
        if (s == 0) s = 0xFFFF
        Inet.put16(u, 6, s)
        return u
    }

    /** A datagram from the node with MAC [from] to [to] (a unicast address, or ff02::1) as an Ethernet frame. */
    private fun datagram(from: ByteArray, to: ByteArray, ourMac: ByteArray, data: ByteArray): ByteArray {
        val src = Ipv6Host.linkLocalOf(from)
        val u = udp(src, to, data)
        val ip = ByteArray(40 + u.size)
        ip[0] = 0x60; Inet.put16(ip, 4, u.size); ip[6] = 17; ip[7] = 1
        src.copyInto(ip, 8); to.copyInto(ip, 24); u.copyInto(ip, 40)
        val dstMac = if (Ipv6Host.isMulticast(to)) Ipv6Host.multicastMac(to) else ourMac
        return Inet.ethernet(dstMac, from, 0x86DD, ip)
    }

    private fun announce(r: Rig, from: ByteArray) = r.ipv6.onFrame(datagram(from, Ipv6Host.ALL_NODES, us, Alfred.encodeAnnounce()))

    /** What Alfred datagram a frame we sent carries, and who it is addressed to. */
    private fun sentPacket(f: ByteArray): Pair<ByteArray, AlfredPacket> {
        assertEquals(0x86DD, Inet.u16(f, 12))
        val dstMac = f.copyOfRange(0, 6)
        assertEquals(17, f[14 + 6].toInt() and 0xFF)
        val payload = f.copyOfRange(14 + 40 + 8, f.size)
        return dstMac to assertNotNull(Alfred.parse(payload))
    }

    private fun answer(r: Rig, from: ByteArray, txId: Int, vararg records: AlfredRecord) {
        for (d in Alfred.encodePush(txId, records.toList())) r.ipv6.onFrame(datagram(from, r.ipv6.linkLocal, us, d))
    }

    private fun nodeRecord(mac: ByteArray, host: String, ip: String, start: String = "", limit: String = "") =
        AlfredRecord(mac, 102, 1, OpenManetRecords.encodeNode(NodeRecord(NodeAddressing.macText(mac), host, ip, GeoPosition(35.0, -97.0, 300f), start, limit)))

    @Test
    fun `nothing is sent until a primary has been heard`() {
        val r = Rig(us)
        r.node.publishing = true
        r.node.identity = { NodeRecord("x", "h", "10.41.5.5") }
        r.node.tick()
        assertTrue(r.sent.isEmpty())
        assertEquals(0, r.node.primaryCount())
        assertNull(r.node.primaryAddress())
    }

    @Test
    fun `when only listening, a primary's announcement leads to requests for nodes, gateway and neighbours, and no push`() {
        val r = Rig(us)
        announce(r, baseMac)
        assertEquals(1, r.node.primaryCount())
        r.node.tick()
        val packets = r.sent.map { sentPacket(it) }
        assertEquals(3, packets.size)
        packets.forEach { (to, p) ->
            assertContentEquals(baseMac, to, "unicast to the primary's MAC")
            assertIs<AlfredPacket.Request>(p)
        }
        assertEquals(setOf(102, 100, 103), packets.map { (it.second as AlfredPacket.Request).type }.toSet())
        assertTrue(packets.none { it.second is AlfredPacket.Push }, "not publishing yet")
    }

    @Test
    fun `the answers are read, our own record is left out and unasked-for data is ignored`() {
        val r = Rig(us)
        announce(r, baseMac)
        r.node.tick()
        val nodeReq = r.sent.map { sentPacket(it).second }.filterIsInstance<AlfredPacket.Request>().first { it.type == 102 }
        answer(
            r, baseMac, nodeReq.txId,
            nodeRecord(otherMac, "hd01-b", "10.41.7.7", "100", "16"),
            nodeRecord(baseMac, "base", "10.41.0.1", "132", "16"),
            nodeRecord(us, "me", "10.41.9.9"),
            AlfredRecord(otherMac, 105, 1, ByteArray(3)), // a jam report we did not ask for
        )
        val peers = r.node.peers()
        assertEquals(listOf("base", "hd01-b"), peers.map { it.hostname }, "ourselves and the jam report are not in it")
        assertEquals(35.0, peers.first { it.hostname == "hd01-b" }.position!!.latitude)
        assertEquals(setOf(PeersKey("10.41.7.7", 100), PeersKey("10.41.0.1", 132)), r.node.peerNodes().map { PeersKey(it.ip, it.dhcpStart!!) }.toSet())
        // an answer to a request we never made
        answer(r, otherMac, 0x7777, nodeRecord(hex("0a0a0a0a0a0a"), "ghost", "10.41.8.8"))
        assertEquals(2, r.node.peers().size)
        assertEquals(1, r.node.counter("rx.push.unrequested"))
    }

    private data class PeersKey(val ip: String, val start: Int)

    @Test
    fun `the gateway record is kept`() {
        val r = Rig(us)
        announce(r, baseMac)
        r.node.tick()
        val gwReq = r.sent.map { sentPacket(it).second }.filterIsInstance<AlfredPacket.Request>().first { it.type == 100 }
        answer(r, baseMac, gwReq.txId, AlfredRecord(baseMac, 100, 1, OpenManetRecords.encodeGateway(GatewayRecord("ec:b5:0a:ff:8c:22", "base", "10.41.0.1"))))
        assertEquals("10.41.0.1", r.node.gateways().single().ipaddr)
    }

    @Test
    fun `publishing pushes our record to the primary every ten seconds`() {
        val r = Rig(us)
        r.node.publishing = true
        r.node.identity = { NodeRecord(NodeAddressing.macText(us), "openroute-s22", "10.41.0.135", GeoPosition(35.1, -97.2, 350f)) }
        announce(r, baseMac)
        r.node.tick()
        val pushes = r.sent.map { sentPacket(it).second }.filterIsInstance<AlfredPacket.Push>()
        assertEquals(1, pushes.size)
        val rec = pushes.single().records.single()
        assertContentEquals(us, rec.source); assertEquals(102, rec.type); assertEquals(1, rec.version)
        val n = assertNotNull(OpenManetRecords.decodeNode(rec.payload))
        assertEquals("openroute-s22", n.hostname); assertEquals("10.41.0.135", n.ipaddr); assertEquals(35.1, n.position!!.latitude)
        assertTrue(r.sent.map { sentPacket(it).second }.any { it is AlfredPacket.TxEnd }, "the transaction is closed")
        r.sent.clear()
        r.now += 5_000; announce(r, baseMac); r.node.tick()
        assertTrue(r.sent.none { sentPacket(it).second is AlfredPacket.Push }, "not again after five seconds")
        r.now += 5_000; announce(r, baseMac); r.node.tick()
        assertEquals(1, r.sent.count { sentPacket(it).second is AlfredPacket.Push }, "again after ten")
    }

    @Test
    fun `with no identity yet nothing is pushed`() {
        val r = Rig(us)
        r.node.publishing = true
        r.node.identity = { null }
        announce(r, baseMac)
        r.node.tick()
        assertTrue(r.sent.map { sentPacket(it).second }.none { it is AlfredPacket.Push })
    }

    @Test
    fun `requests are repeated every thirty seconds and a lost answer is given up on`() {
        val r = Rig(us)
        announce(r, baseMac)
        r.node.tick()
        r.sent.clear()
        r.now += 29_000; announce(r, baseMac); r.node.tick()
        assertTrue(r.sent.isEmpty())
        r.now += 2_000; announce(r, baseMac); r.node.tick()
        assertEquals(3, r.sent.size, "asked again after thirty")
    }

    private fun neighborRecord(from: ByteArray, vararg heard: Pair<String, Long>) =
        AlfredRecord(
            from, 103, 1,
            OpenManetRecords.encodeNeighbors(
                NeighborReport("x", "n", heard.map { RadioNeighbor(it.first, "wlh0", 100, it.second) }, heard.map { BatmanNeighbor(it.first, "wlh0", it.second) })
            ),
        )

    @Test
    fun `what the other nodes say they hear is kept by the address they publish under, and ours is left out`() {
        val r = Rig(us)
        announce(r, baseMac)
        r.node.tick()
        val req = r.sent.map { sentPacket(it).second }.filterIsInstance<AlfredPacket.Request>().first { it.type == 103 }
        answer(
            r, baseMac, req.txId,
            neighborRecord(baseMac, "0c:bf:74:00:2b:e6" to 7100L, "0c:bf:74:00:28:e4" to 4900L),
            neighborRecord(us, "0c:bf:74:00:2b:e6" to 1L),
        )
        val reports = r.node.reports()
        assertEquals(setOf(NodeAddressing.macText(baseMac)), reports.keys, "our own report is not in it")
        assertEquals(listOf(7100L, 4900L), reports.getValue(NodeAddressing.macText(baseMac)).batman.map { it.throughputKbps })
    }

    @Test
    fun `a neighbour report nobody mentions for ten minutes is dropped`() {
        val r = Rig(us)
        announce(r, baseMac)
        r.node.tick()
        val req = r.sent.map { sentPacket(it).second }.filterIsInstance<AlfredPacket.Request>().first { it.type == 103 }
        answer(r, baseMac, req.txId, neighborRecord(baseMac, "0c:bf:74:00:2b:e6" to 7100L))
        assertEquals(1, r.node.reports().size)
        r.now += 601_000
        announce(r, baseMac)
        r.node.tick()
        assertEquals(0, r.node.reports().size)
    }

    @Test
    fun `who we hear goes in the same push as our record, so it is no extra packet`() {
        val r = Rig(us)
        r.node.publishing = true
        r.node.identity = { NodeRecord(NodeAddressing.macText(us), "openroute-s22", "10.41.0.135") }
        r.node.neighbours = { NeighborReport(NodeAddressing.macText(us), "openroute-s22", listOf(RadioNeighbor("0c:bf:74:00:2b:e6", "wlh0", 300, 6500))) }
        announce(r, baseMac)
        r.node.tick()
        val pushes = r.sent.map { sentPacket(it).second }.filterIsInstance<AlfredPacket.Push>()
        assertEquals(1, pushes.size, "one push packet")
        assertEquals(listOf(102, 103), pushes.single().records.map { it.type })
        val rep = assertNotNull(OpenManetRecords.decodeNeighbors(pushes.single().records[1].payload))
        assertEquals("0c:bf:74:00:2b:e6", rep.radio.single().mac)
    }

    @Test
    fun `the primary with the lowest MAC is used, and a primary that goes quiet is dropped for the next`() {
        val r = Rig(us)
        announce(r, otherMac); announce(r, baseMac)
        assertEquals(2, r.node.primaryCount())
        r.node.tick()
        assertContentEquals(otherMac, sentPacket(r.sent.first()).first, "ec:b5:0a:ff:83:9d is lower than ec:b5:0a:ff:8c:22")
        r.sent.clear()
        // only the base keeps announcing
        r.now += 30_000; announce(r, baseMac)
        r.now += 31_000; announce(r, baseMac)
        r.node.tick()
        assertEquals(1, r.node.primaryCount(), "the other one was silent for over 60 s")
        assertContentEquals(baseMac, sentPacket(r.sent.first()).first)
    }

    @Test
    fun `a node nobody has mentioned for ten minutes is dropped`() {
        val r = Rig(us)
        announce(r, baseMac)
        r.node.tick()
        val req = r.sent.map { sentPacket(it).second }.filterIsInstance<AlfredPacket.Request>().first { it.type == 102 }
        answer(r, baseMac, req.txId, nodeRecord(otherMac, "hd01-b", "10.41.7.7"))
        assertEquals(1, r.node.peers().size)
        r.now += 601_000
        announce(r, baseMac) // keeps the primary alive, says nothing about the node
        r.node.tick()
        assertEquals(0, r.node.peers().size)
    }

    @Test
    fun `an announcement from an address that is not an EUI-64 one is not taken as a primary`() {
        val r = Rig(us)
        val odd = ByteArray(16).also { it[0] = 0xFE.toByte(); it[1] = 0x80.toByte(); it[15] = 5 }
        val u = udp(odd, Ipv6Host.ALL_NODES, Alfred.encodeAnnounce())
        val ip = ByteArray(40 + u.size)
        ip[0] = 0x60; Inet.put16(ip, 4, u.size); ip[6] = 17; ip[7] = 1
        odd.copyInto(ip, 8); Ipv6Host.ALL_NODES.copyInto(ip, 24); u.copyInto(ip, 40)
        r.ipv6.onFrame(Inet.ethernet(hex("333300000001"), hex("0a0a0a0a0a0a"), 0x86DD, ip))
        assertEquals(0, r.node.primaryCount())
    }

    @Test
    fun `peers feed the address selection`() {
        val r = Rig(us)
        announce(r, baseMac)
        r.node.tick()
        val req = r.sent.map { sentPacket(it).second }.filterIsInstance<AlfredPacket.Request>().first { it.type == 102 }
        val natural = NodeAddressing.staticIpFor(us, emptyList())!!
        answer(r, baseMac, req.txId, nodeRecord(otherMac, "hd01-b", natural))
        val picked = NodeAddressing.staticIpFor(us, r.node.peerNodes())
        assertTrue(picked != natural, "a peer announcing our natural address moves us on")
    }
}
