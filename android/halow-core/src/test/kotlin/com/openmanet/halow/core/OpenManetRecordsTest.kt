// SPDX-License-Identifier: GPL-2.0-or-later
package com.openmanet.halow.core

import com.openmanet.halow.core.TestProfiles.hex
import com.openmanet.halow.core.openmanet.GatewayRecord
import com.openmanet.halow.core.openmanet.GeoPosition
import com.openmanet.halow.core.openmanet.NodeRecord
import com.openmanet.halow.core.openmanet.OpenManetRecords
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class OpenManetRecordsTest {
    @Test
    fun `a node record is protobuf with the fields in node_proto order and defaults left out`() {
        val n = NodeRecord(mac = "aa:bb:cc:dd:ee:ff", hostname = "x", ipaddr = "10.41.1.1")
        // field 1 string (tag 0x0a, length 17), field 2 (0x12, 1, 'x'), field 3 (0x1a, 9, "10.41.1.1")
        assertContentEquals(
            hex("0a11") + "aa:bb:cc:dd:ee:ff".toByteArray() + hex("120178") + hex("1a09") + "10.41.1.1".toByteArray(),
            OpenManetRecords.encodeNode(n),
        )
    }

    @Test
    fun `position is a nested message of two doubles and a float`() {
        val n = NodeRecord("a", "h", "10.41.1.1", GeoPosition(35.5, -97.25, 300f))
        val b = OpenManetRecords.encodeNode(n)
        // the nested message: field 1 double (0x09 + 8 bytes), field 2 double (0x11 + 8), field 3 float (0x1d + 4)
        fun le64(v: Double) = ByteArray(8) { ((java.lang.Double.doubleToRawLongBits(v) ushr (8 * it)) and 0xFF).toByte() }
        assertContentEquals(hex("0000000000c04140"), le64(35.5), "35.5 as an IEEE double, little endian")
        val pos = hex("09") + le64(35.5) + hex("11") + le64(-97.25) + hex("1d") + hex("00009643") // 300f is 0x43960000
        val expectedField4 = hex("22") + byteArrayOf(pos.size.toByte()) + pos
        assertEquals(true, b.toList().windowed(expectedField4.size).any { it == expectedField4.toList() }, "field 4 is where and what it should be")
        val back = assertNotNull(OpenManetRecords.decodeNode(b))
        assertEquals(35.5, back.position!!.latitude); assertEquals(-97.25, back.position!!.longitude); assertEquals(300f, back.position!!.altitude)
    }

    @Test
    fun `a node record reads back whole, pool included`() {
        val n = NodeRecord("0e:bf:74:00:28:be", "openroute-s22", "10.41.0.135", GeoPosition(1.0, 2.0, 3f), "132", "16")
        assertEquals(n, OpenManetRecords.decodeNode(OpenManetRecords.encodeNode(n)))
        val peer = n.toPeer()
        assertEquals(132, peer.dhcpStart); assertEquals(16, peer.dhcpLimit); assertEquals("10.41.0.135", peer.ip)
    }

    @Test
    fun `no pool and no position are simply absent`() {
        val n = NodeRecord("0e:bf:74:00:28:be", "openroute", "10.41.5.5")
        val back = assertNotNull(OpenManetRecords.decodeNode(OpenManetRecords.encodeNode(n)))
        assertNull(back.position); assertEquals("", back.dhcpStart); assertNull(back.toPeer().dhcpStart)
    }

    @Test
    fun `a gateway record has three text fields`() {
        val g = GatewayRecord("ec:b5:0a:ff:8c:22", "base", "10.41.0.1")
        assertEquals(g, OpenManetRecords.decodeGateway(OpenManetRecords.encodeGateway(g)))
    }

    @Test
    fun `fields this client does not know are skipped, whatever their wire type`() {
        val known = OpenManetRecords.encodeNode(NodeRecord("m", "h", "10.41.2.2"))
        // a newer node adds field 9 (varint 300), field 10 (fixed32), field 11 (fixed64), field 12 (text)
        val extra = hex("48ac02") + hex("5500000000") + hex("5900000000" + "00000000") + hex("6203616263")
        val n = assertNotNull(OpenManetRecords.decodeNode(known + extra))
        assertEquals("m", n.mac); assertEquals("10.41.2.2", n.ipaddr)
    }

    @Test
    fun `damaged records are refused and not half-read`() {
        assertNull(OpenManetRecords.decodeNode(hex("0a11aabb")), "a string longer than the record")
        assertNull(OpenManetRecords.decodeNode(hex("0a")), "a tag with nothing after it")
        assertNull(OpenManetRecords.decodeNode(hex("ffffffffffffffffffff01")), "a varint that never ends")
        assertNull(OpenManetRecords.decodeGateway(hex("0f")), "a wire type that does not exist")
        assertNotNull(OpenManetRecords.decodeNode(ByteArray(0)), "an empty record is a node with nothing in it")
    }

    @Test
    fun `the data types are the ones openmanetd uses`() {
        assertEquals(100, OpenManetRecords.TYPE_GATEWAY)
        assertEquals(102, OpenManetRecords.TYPE_NODE)
        assertEquals(103, OpenManetRecords.TYPE_MESH_NEIGHBORS)
        assertEquals(1, OpenManetRecords.VERSION)
    }
}
