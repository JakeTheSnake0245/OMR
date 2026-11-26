// SPDX-License-Identifier: GPL-2.0-or-later
package com.openmanet.halow.core.openmanet

import java.io.ByteArrayOutputStream

/** A position as a node publishes it: latitude and longitude in degrees, altitude in metres. */
data class GeoPosition(val latitude: Double, val longitude: Double, val altitude: Float = 0f)

/**
 * A node's record (alfred data type 102, `openmanet.network.v1.Node`): who it is, where it is and what it hands out.
 * Every field is text in the protobuf, as OpenMANET's nodes write them: the MAC as "aa:bb:cc:dd:ee:ff", the address as
 * dotted decimal, the DHCP pool start (an offset from 10.41.0.0) and size as decimal numbers, or empty for no pool.
 */
data class NodeRecord(
    val mac: String,
    val hostname: String,
    val ipaddr: String,
    val position: GeoPosition? = null,
    val dhcpStart: String = "",
    val dhcpLimit: String = "",
) {
    /** The part of the record that address selection needs. */
    fun toPeer() = PeerNode(mac, hostname, ipaddr, dhcpStart.toIntOrNull(), dhcpLimit.toIntOrNull())
}

/** A radio neighbour a node hears: its radio address, how long ago it was last heard and the rate to it. */
data class RadioNeighbor(val mac: String, val iface: String, val inactiveMs: Long, val rateKbps: Long)

/** A neighbour of the mesh software, with the throughput it estimates to it in kbit/s. */
data class BatmanNeighbor(val mac: String, val iface: String, val throughputKbps: Long)

/** What a node says it hears (type 103): the links around it, so others can draw the mesh between nodes. */
data class NeighborReport(
    val mac: String,
    val hostname: String,
    val radio: List<RadioNeighbor> = emptyList(),
    val batman: List<BatmanNeighbor> = emptyList(),
)

/** The gateway's record (type 100, `openmanet.network.v1.Gateway`); only a node in gateway mode publishes one. */
data class GatewayRecord(val mac: String, val hostname: String, val ipaddr: String)

/**
 * The records OpenMANET nodes exchange over alfred, in the protobuf form of `openmanet.network.v1` (the definitions are
 * public: node.proto, gateway.proto, mesh_neighbors.proto, datatype.proto). Plain protobuf, nothing signed or
 * encrypted. This is a small encoder and decoder for exactly these messages; unknown fields are skipped, so a newer node's
 * record with extra fields still reads.
 */
object OpenManetRecords {
    const val TYPE_GATEWAY = 100
    const val TYPE_NODE = 102
    const val TYPE_MESH_NEIGHBORS = 103

    /** The version number every one of these records carries in its alfred header. */
    const val VERSION = 1

    /** How often a node republishes its record. */
    const val NODE_INTERVAL_MS = 60_000L

    // --- Node ---------------------------------------------------------------------------------------------

    fun encodeNode(n: NodeRecord): ByteArray {
        val w = Writer()
        w.string(1, n.mac)
        w.string(2, n.hostname)
        w.string(3, n.ipaddr)
        n.position?.let { p ->
            val m = Writer()
            m.double(1, p.latitude)
            m.double(2, p.longitude)
            m.float(3, p.altitude)
            w.message(4, m.bytes())
        }
        w.string(5, n.dhcpStart)
        w.string(6, n.dhcpLimit)
        return w.bytes()
    }

    fun decodeNode(b: ByteArray): NodeRecord? = try {
        var mac = ""; var host = ""; var ip = ""; var pos: GeoPosition? = null; var start = ""; var limit = ""
        Reader(b).each { field, wire, r ->
            when {
                field == 1 && wire == LEN -> mac = r.string()
                field == 2 && wire == LEN -> host = r.string()
                field == 3 && wire == LEN -> ip = r.string()
                field == 4 && wire == LEN -> pos = decodePosition(r.bytes())
                field == 5 && wire == LEN -> start = r.string()
                field == 6 && wire == LEN -> limit = r.string()
                else -> r.skip(wire)
            }
        }
        NodeRecord(mac, host, ip, pos, start, limit)
    } catch (_: MalformedRecord) {
        null
    }

    private fun decodePosition(b: ByteArray): GeoPosition {
        var lat = 0.0; var lon = 0.0; var alt = 0f
        Reader(b).each { field, wire, r ->
            when {
                field == 1 && wire == I64 -> lat = r.double()
                field == 2 && wire == I64 -> lon = r.double()
                field == 3 && wire == I32 -> alt = r.float()
                else -> r.skip(wire)
            }
        }
        return GeoPosition(lat, lon, alt)
    }

    // --- Gateway ------------------------------------------------------------------------------------------

    fun encodeGateway(g: GatewayRecord): ByteArray {
        val w = Writer()
        w.string(1, g.mac); w.string(2, g.hostname); w.string(3, g.ipaddr)
        return w.bytes()
    }

    fun decodeGateway(b: ByteArray): GatewayRecord? = try {
        var mac = ""; var host = ""; var ip = ""
        Reader(b).each { field, wire, r ->
            when {
                field == 1 && wire == LEN -> mac = r.string()
                field == 2 && wire == LEN -> host = r.string()
                field == 3 && wire == LEN -> ip = r.string()
                else -> r.skip(wire)
            }
        }
        GatewayRecord(mac, host, ip)
    } catch (_: MalformedRecord) {
        null
    }

    // --- Mesh neighbours ----------------------------------------------------------------------------------

    /**
     * Who a node hears (type 103, `openmanet.network.v1.MeshNeighbors`), read from what a real node publishes: its own
     * address and name, a list of the radio neighbours it hears (address, interface, milliseconds since it last heard
     * them, rate) and a list of the mesh software's neighbours with their throughput in kbit/s. Fields this does not
     * use (counters, the node's other addresses) are skipped.
     */
    fun encodeNeighbors(n: NeighborReport): ByteArray {
        val w = Writer()
        w.string(1, n.mac)
        w.string(2, n.hostname)
        for (r in n.radio) {
            val m = Writer()
            m.string(1, r.mac); m.string(2, r.iface); m.varint(4, r.inactiveMs); m.varint(5, r.rateKbps)
            w.message(4, m.bytes())
        }
        for (b in n.batman) {
            val m = Writer()
            m.string(1, b.mac); m.string(4, b.iface); m.varint(5, b.throughputKbps)
            w.message(6, m.bytes())
        }
        return w.bytes()
    }

    fun decodeNeighbors(b: ByteArray): NeighborReport? = try {
        var mac = ""; var host = ""
        val radio = ArrayList<RadioNeighbor>(); val batman = ArrayList<BatmanNeighbor>()
        Reader(b).each { field, wire, r ->
            when {
                field == 1 && wire == LEN -> mac = r.string()
                field == 2 && wire == LEN -> host = r.string()
                field == 4 && wire == LEN -> radio += decodeRadioNeighbor(r.bytes())
                field == 6 && wire == LEN -> batman += decodeBatmanNeighbor(r.bytes())
                else -> r.skip(wire)
            }
        }
        NeighborReport(mac, host, radio, batman)
    } catch (_: MalformedRecord) {
        null
    }

    private fun decodeRadioNeighbor(b: ByteArray): RadioNeighbor {
        var mac = ""; var iface = ""; var inactive = 0L; var rate = 0L
        Reader(b).each { field, wire, r ->
            when {
                field == 1 && wire == LEN -> mac = r.string()
                field == 2 && wire == LEN -> iface = r.string()
                field == 4 && wire == VARINT -> inactive = r.varintValue()
                field == 5 && wire == VARINT -> rate = r.varintValue()
                else -> r.skip(wire)
            }
        }
        return RadioNeighbor(mac, iface, inactive, rate)
    }

    private fun decodeBatmanNeighbor(b: ByteArray): BatmanNeighbor {
        var mac = ""; var iface = ""; var tp = 0L
        Reader(b).each { field, wire, r ->
            when {
                field == 1 && wire == LEN -> mac = r.string()
                field == 4 && wire == LEN -> iface = r.string()
                field == 5 && wire == VARINT -> tp = r.varintValue()
                else -> r.skip(wire)
            }
        }
        return BatmanNeighbor(mac, iface, tp)
    }

    // --- protobuf wire format -----------------------------------------------------------------------------

    private const val VARINT = 0
    private const val I64 = 1
    private const val LEN = 2
    private const val I32 = 5

    class MalformedRecord : Exception("malformed protobuf")

    private class Writer {
        private val out = ByteArrayOutputStream()
        fun bytes(): ByteArray = out.toByteArray()

        private fun varint(v: Long) {
            var x = v
            while (x and 0x7FL.inv() != 0L) { out.write(((x and 0x7F) or 0x80).toInt()); x = x ushr 7 }
            out.write(x.toInt())
        }

        private fun tag(field: Int, wire: Int) = varint(((field shl 3) or wire).toLong())

        /** proto3 leaves out a field that has its default value, and so do we. */
        fun string(field: Int, s: String) {
            if (s.isEmpty()) return
            val b = s.toByteArray(Charsets.UTF_8)
            tag(field, LEN); varint(b.size.toLong()); out.write(b)
        }

        /** A number field; zero is left out like any default. */
        fun varint(field: Int, v: Long) {
            if (v == 0L) return
            tag(field, VARINT); varint(v)
        }

        fun message(field: Int, body: ByteArray) {
            if (body.isEmpty()) return
            tag(field, LEN); varint(body.size.toLong()); out.write(body)
        }

        fun double(field: Int, v: Double) {
            if (v == 0.0) return
            tag(field, I64)
            val bits = java.lang.Double.doubleToRawLongBits(v)
            for (i in 0 until 8) out.write(((bits ushr (8 * i)) and 0xFF).toInt())
        }

        fun float(field: Int, v: Float) {
            if (v == 0f) return
            tag(field, I32)
            val bits = java.lang.Float.floatToRawIntBits(v)
            for (i in 0 until 4) out.write((bits ushr (8 * i)) and 0xFF)
        }
    }

    private class Reader(private val b: ByteArray) {
        private var p = 0

        fun each(f: (field: Int, wire: Int, r: Reader) -> Unit) {
            while (p < b.size) {
                val t = varint()
                f((t ushr 3).toInt(), (t and 7).toInt(), this)
            }
        }

        private fun need(n: Int) { if (n < 0 || p + n > b.size) throw MalformedRecord() }

        private fun varint(): Long {
            var shift = 0
            var v = 0L
            while (true) {
                need(1)
                val c = b[p++].toInt() and 0xFF
                v = v or ((c and 0x7F).toLong() shl shift)
                if (c and 0x80 == 0) return v
                shift += 7
                if (shift > 63) throw MalformedRecord()
            }
        }

        fun varintValue(): Long = varint()

        fun bytes(): ByteArray {
            val n = varint()
            if (n < 0 || n > Int.MAX_VALUE) throw MalformedRecord()
            need(n.toInt())
            return b.copyOfRange(p, p + n.toInt()).also { p += n.toInt() }
        }

        fun string(): String = String(bytes(), Charsets.UTF_8)

        fun double(): Double { need(8); var bits = 0L; for (i in 0 until 8) bits = bits or ((b[p + i].toLong() and 0xFF) shl (8 * i)); p += 8; return java.lang.Double.longBitsToDouble(bits) }

        fun float(): Float { need(4); var bits = 0; for (i in 0 until 4) bits = bits or ((b[p + i].toInt() and 0xFF) shl (8 * i)); p += 4; return java.lang.Float.intBitsToFloat(bits) }

        fun skip(wire: Int) {
            when (wire) {
                VARINT -> varint()
                I64 -> { need(8); p += 8 }
                LEN -> bytes()
                I32 -> { need(4); p += 4 }
                else -> throw MalformedRecord()
            }
        }
    }
}
