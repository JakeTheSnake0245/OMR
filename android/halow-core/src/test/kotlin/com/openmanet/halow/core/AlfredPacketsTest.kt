// SPDX-License-Identifier: GPL-2.0-or-later
package com.openmanet.halow.core

import com.openmanet.halow.core.TestProfiles.hex
import com.openmanet.halow.core.openmanet.Alfred
import com.openmanet.halow.core.openmanet.AlfredPacket
import com.openmanet.halow.core.openmanet.AlfredRecord
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AlfredPacketsTest {
    private val mac = hex("0ebf740028be")

    @Test
    fun `a request is the TLV header, the type and the transaction id`() {
        // type 2, version 0, length 3, requested type 102 (0x66), transaction id 0x1234
        assertContentEquals(hex("020000036612" + "34"), Alfred.encodeRequest(102, 0x1234))
        val p = assertIs<AlfredPacket.Request>(Alfred.parse(Alfred.encodeRequest(102, 0x1234)))
        assertEquals(102, p.type); assertEquals(0x1234, p.txId)
    }

    @Test
    fun `an announcement is only the header`() {
        assertContentEquals(hex("01000000"), Alfred.encodeAnnounce())
        assertIs<AlfredPacket.AnnouncePrimary>(Alfred.parse(hex("01000000")))
    }

    @Test
    fun `the end of a transaction carries the id and the number of packets`() {
        assertContentEquals(hex("0300000412340002"), Alfred.encodeTxEnd(0x1234, 2))
        val p = assertIs<AlfredPacket.TxEnd>(Alfred.parse(hex("0300000412340002")))
        assertEquals(0x1234, p.txId); assertEquals(2, p.seqno)
    }

    @Test
    fun `a pushed record is laid out as source, type, version, length, payload`() {
        val payload = byteArrayOf(1, 2, 3)
        val out = Alfred.encodePush(0xBEEF, listOf(AlfredRecord(mac, 102, 1, payload)))
        assertEquals(2, out.size, "one push packet and the end of the transaction")
        // push: type 0, version 0, length 4 (tx) + 10 (record header) + 3 = 17; tx id, seqno 0; record
        assertContentEquals(hex("00000011" + "beef0000" + "0ebf740028be" + "6601" + "0003" + "010203"), out[0])
        assertContentEquals(hex("03000004" + "beef0001"), out[1])
    }

    @Test
    fun `what is pushed is read back, several records and several packets`() {
        val records = (0 until 12).map { AlfredRecord(mac, 102, 1, ByteArray(150) { b -> (it + b).toByte() }) }
        val out = Alfred.encodePush(7, records, maxDatagram = 600)
        val pushes = out.dropLast(1)
        assertTrue(pushes.size >= 3, "split across packets: ${pushes.size}")
        assertTrue(pushes.all { it.size <= 600 }, "each under the limit")
        val parsed = pushes.map { assertIs<AlfredPacket.Push>(Alfred.parse(it)) }
        assertEquals(List(pushes.size) { it }, parsed.map { it.seqno }, "numbered from 0")
        assertTrue(parsed.all { it.txId == 7 })
        val back = parsed.flatMap { it.records }
        assertEquals(12, back.size)
        back.forEachIndexed { i, r ->
            assertContentEquals(mac, r.source); assertEquals(102, r.type); assertEquals(1, r.version)
            assertContentEquals(records[i].payload, r.payload)
        }
        assertEquals(pushes.size, assertIs<AlfredPacket.TxEnd>(Alfred.parse(out.last())).seqno, "the end says how many")
    }

    @Test
    fun `nothing to push means nothing is sent, not even an end`() {
        assertTrue(Alfred.encodePush(1, emptyList()).isEmpty())
    }

    @Test
    fun `a record bigger than a datagram still goes out in a packet of its own`() {
        val big = AlfredRecord(mac, 103, 1, ByteArray(2000))
        val small = AlfredRecord(mac, 102, 1, ByteArray(10))
        val out = Alfred.encodePush(1, listOf(small, big), maxDatagram = 1200)
        assertEquals(3, out.size, "the small one, the big one, the end")
        assertEquals(1, assertIs<AlfredPacket.Push>(Alfred.parse(out[0])).records.size)
        assertEquals(2000, assertIs<AlfredPacket.Push>(Alfred.parse(out[1])).records.single().payload.size)
    }

    @Test
    fun `damaged packets are refused and unknown ones are not mistaken for anything`() {
        assertNull(Alfred.parse(ByteArray(0)))
        assertNull(Alfred.parse(hex("0200")), "shorter than a header")
        assertNull(Alfred.parse(hex("0200000366")), "longer than it is")
        assertNull(Alfred.parse(hex("0000000a" + "0000" + "0000" + "0ebf")), "a push whose record is cut short")
        assertNull(Alfred.parse(hex("00000002" + "0001")), "a push too short to hold its transaction")
        assertIs<AlfredPacket.Other>(Alfred.parse(hex("08000000")), "server status")
        assertIs<AlfredPacket.Other>(Alfred.parse(hex("01010000")), "a version we do not know")
    }

    @Test
    fun `trailing bytes after the stated length are ignored and an offset is honoured`() {
        val req = Alfred.encodeRequest(100, 5)
        val padded = byteArrayOf(9, 9) + req + byteArrayOf(7, 7, 7)
        val p = assertIs<AlfredPacket.Request>(Alfred.parse(padded, 2, req.size + 3))
        assertEquals(100, p.type); assertEquals(5, p.txId)
    }
}
