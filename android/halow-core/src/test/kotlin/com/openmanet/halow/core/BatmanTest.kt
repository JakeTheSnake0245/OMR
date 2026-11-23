// SPDX-License-Identifier: GPL-2.0-or-later
package com.openmanet.halow.core

import com.openmanet.halow.core.TestProfiles.hex
import com.openmanet.halow.core.batman.Bat
import com.openmanet.halow.core.batman.BatTransport
import com.openmanet.halow.core.batman.BatmanNode
import com.openmanet.halow.core.batman.Crc32c
import com.openmanet.halow.core.batman.TtCrc
import com.openmanet.halow.core.mesh.MeshData
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Checksums are cross-checked against an independent CRC-32C (Python) using the kernel's no-inversion variant. */
class BatmanTest {
    private val us = hex("0cbf74002be6")
    private val client = hex("020000000001")
    private val hd01 = hex("ecb50aff8c22")
    private val other = hex("020000000002")

    @Test
    fun `crc32c is the kernel variant`() {
        assertEquals(0x1cf96d7c, Crc32c.update(-1, "123456789".toByteArray())) // textbook CRC-32C is the complement
    }

    @Test
    fun `translation table entry and table checksums match independent values`() {
        assertEquals(0x29e723c0, TtCrc.entry(0, 0, client))
        assertEquals(0x568ac867, TtCrc.entry(0, 0, hd01))
        assertEquals(0x29e723c0 xor 0x568ac867, 0x7f6deba7.toInt() xor 0)
        assertEquals(0xdd9d262c.toInt(), TtCrc.entry(5, 0x10, client))
    }

    @Test
    fun `an ELP seen on the air parses, trailing padding and all`() {
        val elp = assertNotNull(Bat.Elp.parse(hex("030fecb50aff8c2229a5e02d000001f400000000")))
        assertContentEquals(hd01, elp.orig)
        assertEquals(0x29a5e02dL, elp.seqno)
        assertEquals(500L, elp.intervalMs)
        assertContentEquals(hex("030fecb50aff8c2229a5e02d000001f4"), elp.encode())
    }

    private class Radio(override val mac: ByteArray) : BatTransport {
        val sent = ArrayList<Pair<ByteArray, ByteArray>>()
        override fun send(da: ByteArray, packet: ByteArray): Boolean { sent += da to packet; return true }
        fun ofType(t: Int) = sent.filter { Bat.u8(it.second, 0) == t }
    }

    private fun frame(from: ByteArray, packet: ByteArray) =
        MeshData.Frame(Bat.BROADCAST, from, Bat.BROADCAST, from, 0, 31, 1, Bat.ETHERTYPE, packet, false)

    @Test
    fun `the node sends ELP at once, then OGMs announcing its client in the translation table`() {
        var now = 0L
        val radio = Radio(us)
        val node = BatmanNode(radio, client, nowMs = { now }, random = java.util.Random(1))
        node.tick()
        assertEquals(1, radio.ofType(Bat.ELP).size)
        assertEquals(0, radio.ofType(Bat.OGM2).size)
        now = 1300; node.tick()
        val ogm = Bat.Ogm2.parseAggregated(radio.ofType(Bat.OGM2).single().second).single()
        assertContentEquals(us, ogm.orig)
        assertEquals(Bat.TTL, ogm.ttl)
        assertEquals(Bat.THROUGHPUT_MAX, ogm.throughput)
        val tt = assertNotNull(Bat.TtData.parse(Bat.Tvlv.parseAll(ogm.tvlv).single { it.type == Bat.TVLV_TT }.value))
        assertEquals(1, tt.ttvn) // first commit
        assertEquals(Bat.TT_OGM_DIFF, tt.flags)
        assertEquals(0x29e723c0, tt.vlans.single().crc)
        assertContentEquals(client, tt.changes.single().addr)
    }

    @Test
    fun `an OGM from a neighbour without an ELP is ignored, and one after it is accepted with a matching table`() {
        var now = 0L
        val radio = Radio(us)
        val node = BatmanNode(radio, client, nowMs = { now }, random = java.util.Random(1))
        node.tick()
        val tt = Bat.TtData(
            Bat.TT_OGM_DIFF, 1, listOf(Bat.TtVlan(TtCrc.entry(0, 0, other), 0)),
            listOf(Bat.TtChange(0, other, 0)),
        )
        val ogm = Bat.Ogm2(50, 0, 100, hd01, Bat.THROUGHPUT_MAX, Bat.Tvlv.encodeAll(listOf(Bat.Tvlv(Bat.TVLV_TT, 1, tt.encode())))).encode()

        node.onFrame(frame(hd01, ogm))
        assertTrue(node.originatorMacs().isEmpty(), "needs an ELP first")

        node.onFrame(frame(hd01, Bat.Elp(hd01, 1, 500).encode()))
        node.onFrame(frame(hd01, ogm))
        assertEquals(listOf("ec:b5:0a:ff:8c:22"), node.neighbourMacs())
        assertEquals(listOf("02:00:00:00:00:02"), node.clientsOf("ec:b5:0a:ff:8c:22"))
        assertEquals(0, radio.ofType(Bat.UNICAST_TVLV).size, "checksum matched: no table request")
    }

    @Test
    fun `a broadcast packet has a 14 byte header and the frame inside reaches the host intact`() {
        val arp = hex("ffffffffffff") + other + hex("0806") + ByteArray(28) { (it + 1).toByte() }
        // layout written out from struct batadv_bcast_packet: type, version, ttl, reserved, seqno, orig
        assertContentEquals(hex("010f3200") + hex("00000007") + hd01 + arp, Bat.bcastPacket(50, 7, hd01, arp))

        var now = 0L
        val radio = Radio(us)
        val node = BatmanNode(radio, client, nowMs = { now }, random = java.util.Random(1))
        val got = ArrayList<ByteArray>()
        node.ethernetSink = { got += it }
        node.tick()
        node.onFrame(frame(hd01, Bat.Elp(hd01, 1, 500).encode()))
        val tt = Bat.TtData(Bat.TT_OGM_DIFF, 1, listOf(Bat.TtVlan(TtCrc.entry(0, 0, other), 0)), listOf(Bat.TtChange(0, other, 0)))
        node.onFrame(frame(hd01, Bat.Ogm2(50, 0, 100, hd01, Bat.THROUGHPUT_MAX, Bat.Tvlv.encodeAll(listOf(Bat.Tvlv(Bat.TVLV_TT, 1, tt.encode())))).encode()))
        node.onFrame(frame(hd01, Bat.bcastPacket(50, 7, hd01, arp)))
        assertContentEquals(arp, got.single())

        // and what we flood ourselves is laid out the same way
        radio.sent.clear()
        assertTrue(node.sendEthernet(hex("ffffffffffff") + client + hex("0806") + ByteArray(28)))
        val out = radio.ofType(Bat.BCAST).first().second
        assertContentEquals(hex("010f3200"), out.copyOfRange(0, 4))
        assertContentEquals(us, out.copyOfRange(8, 14))
        assertContentEquals(hex("ffffffffffff") + client + hex("0806") + ByteArray(28), out.copyOfRange(14, out.size))
    }

    @Test
    fun `a table that does not add up is requested from the originator`() {
        var now = 0L
        val radio = Radio(us)
        val node = BatmanNode(radio, client, nowMs = { now }, random = java.util.Random(1))
        node.tick()
        val tt = Bat.TtData(Bat.TT_OGM_DIFF, 7, listOf(Bat.TtVlan(0x1234, 0)), emptyList())
        val ogm = Bat.Ogm2(50, 0, 100, hd01, Bat.THROUGHPUT_MAX, Bat.Tvlv.encodeAll(listOf(Bat.Tvlv(Bat.TVLV_TT, 1, tt.encode())))).encode()
        node.onFrame(frame(hd01, Bat.Elp(hd01, 1, 500).encode()))
        node.onFrame(frame(hd01, ogm))
        val req = radio.ofType(Bat.UNICAST_TVLV).single()
        assertContentEquals(hd01, req.first) // sent to the neighbour that is also the originator
        val t = Bat.Tvlv.parseAll(req.second, Bat.UNICAST_TVLV_HLEN).single()
        val data = assertNotNull(Bat.TtData.parse(t.value))
        assertEquals(Bat.TT_REQUEST or Bat.TT_FULL_TABLE, data.flags)
        assertEquals(7, data.ttvn)
    }
}
