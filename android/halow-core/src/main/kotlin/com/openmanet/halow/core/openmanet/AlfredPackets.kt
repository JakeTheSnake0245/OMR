// SPDX-License-Identifier: GPL-2.0-or-later
package com.openmanet.halow.core.openmanet

/** One alfred data record: the MAC of the node it came from, its type and version, and its payload. */
class AlfredRecord(val source: ByteArray, val type: Int, val version: Int, val payload: ByteArray) {
    init { require(source.size == 6) { "an alfred source is a MAC, six bytes" } }
}

/** What an alfred datagram is, as far as a client of the mesh's primaries needs to tell. */
sealed interface AlfredPacket {
    /** Records pushed to us: the answer to a [Request], in one or more packets of the same [txId] numbered by [seqno]. */
    class Push(val txId: Int, val seqno: Int, val records: List<AlfredRecord>) : AlfredPacket

    /** A primary saying it is there (multicast, every 10 s). Who sent it comes from the IPv6 source address. */
    object AnnouncePrimary : AlfredPacket

    class Request(val type: Int, val txId: Int) : AlfredPacket

    /** The end of a transaction: [seqno] is the number of Push packets that were sent. */
    class TxEnd(val txId: Int, val seqno: Int) : AlfredPacket

    /** A packet type this client has no use for (server status, mode switches, events), or a version it does not know. */
    class Other(val type: Int) : AlfredPacket
}

/**
 * The alfred wire protocol, from the layouts in alfred's packet.h (MIT licence): every packet starts with a TLV header of
 * type (1 byte), version (1 byte, always 0) and the length of what follows (2 bytes, big endian). Datagrams go to UDP
 * port 0x4242 over IPv6 link-local; primaries announce on the multicast group ff02::1, everything else is unicast.
 *
 *   PUSH_DATA (0)         header, transaction id (2), sequence number (2, BE), then records
 *   ANNOUNCE_PRIMARY (1)  header only
 *   REQUEST (2)           header, requested type (1), transaction id (2)
 *   STATUS_TXEND (3)      header, transaction id (2), number of PUSH packets sent (2, BE)
 *   record                source MAC (6), type (1), version (1), payload length (2, BE), payload
 *
 * A transaction id is opaque: whoever answers echoes the two bytes it was given.
 */
object Alfred {
    const val PORT = 0x4242
    const val VERSION = 0

    const val PUSH_DATA = 0
    const val ANNOUNCE_PRIMARY = 1
    const val REQUEST = 2
    const val STATUS_TXEND = 3

    /** Primaries announce this often. */
    const val INTERVAL_MS = 10_000L

    /** A primary not heard from for this long is gone (alfred's own server timeout). */
    const val SERVER_TIMEOUT_MS = 60_000L

    private const val TLV = 4
    private const val RECORD_HEADER = 6 + 4

    /** Decodes one datagram's payload (the UDP data), or null if it is cut short or lies about its own length. */
    fun parse(b: ByteArray, off: Int = 0, len: Int = b.size - off): AlfredPacket? {
        if (len < TLV || off < 0 || off + len > b.size) return null
        val type = b[off].toInt() and 0xFF
        val version = b[off + 1].toInt() and 0xFF
        val length = u16(b, off + 2)
        if (TLV + length > len) return null
        if (version != VERSION) return AlfredPacket.Other(type)
        val body = off + TLV
        return when (type) {
            PUSH_DATA -> {
                if (length < 4) return null
                val txId = u16(b, body)
                val seqno = u16(b, body + 2)
                val records = ArrayList<AlfredRecord>()
                var p = body + 4
                val end = body + length
                while (p < end) {
                    if (end - p < RECORD_HEADER) return null
                    val rl = u16(b, p + 8)
                    if (p + RECORD_HEADER + rl > end) return null
                    records += AlfredRecord(
                        b.copyOfRange(p, p + 6), b[p + 6].toInt() and 0xFF, b[p + 7].toInt() and 0xFF,
                        b.copyOfRange(p + RECORD_HEADER, p + RECORD_HEADER + rl),
                    )
                    p += RECORD_HEADER + rl
                }
                AlfredPacket.Push(txId, seqno, records)
            }
            ANNOUNCE_PRIMARY -> AlfredPacket.AnnouncePrimary
            REQUEST -> if (length < 3) null else AlfredPacket.Request(b[body].toInt() and 0xFF, u16(b, body + 1))
            STATUS_TXEND -> if (length < 4) null else AlfredPacket.TxEnd(u16(b, body), u16(b, body + 2))
            else -> AlfredPacket.Other(type)
        }
    }

    /** Asks the primary at the other end for every record of [type]; it answers with Push packets and a TxEnd. */
    fun encodeRequest(type: Int, txId: Int): ByteArray {
        val out = ByteArray(TLV + 3)
        header(out, REQUEST, 3)
        out[4] = type.toByte()
        put16(out, 5, txId)
        return out
    }

    /** What a primary sends every 10 s; a client never needs to, it is here for tests and for a node that serves. */
    fun encodeAnnounce(): ByteArray = ByteArray(TLV).also { header(it, ANNOUNCE_PRIMARY, 0) }

    fun encodeTxEnd(txId: Int, packets: Int): ByteArray {
        val out = ByteArray(TLV + 4)
        header(out, STATUS_TXEND, 4)
        put16(out, 4, txId)
        put16(out, 6, packets)
        return out
    }

    /**
     * Records to push, split into as many PUSH_DATA packets as it takes to keep each datagram under [maxDatagram] bytes
     * (a record is never split), numbered from 0; then the matching TXEND. The result is every datagram to send, in order.
     */
    fun encodePush(txId: Int, records: List<AlfredRecord>, maxDatagram: Int = 1200): List<ByteArray> {
        val packets = ArrayList<ByteArray>()
        var batch = ArrayList<AlfredRecord>()
        var size = TLV + 4
        fun flush() {
            if (batch.isEmpty()) return
            val out = ByteArray(size)
            header(out, PUSH_DATA, size - TLV)
            put16(out, 4, txId)
            put16(out, 6, packets.size)
            var p = 8
            for (r in batch) {
                r.source.copyInto(out, p)
                out[p + 6] = r.type.toByte()
                out[p + 7] = r.version.toByte()
                put16(out, p + 8, r.payload.size)
                r.payload.copyInto(out, p + RECORD_HEADER)
                p += RECORD_HEADER + r.payload.size
            }
            packets += out
            batch = ArrayList()
            size = TLV + 4
        }
        for (r in records) {
            val need = RECORD_HEADER + r.payload.size
            require(need <= 0xFFFF - 4) { "a record is too large for one alfred packet" }
            if (size + need > maxDatagram && batch.isNotEmpty()) flush()
            batch += r
            size += need
        }
        flush()
        if (packets.isNotEmpty()) packets += encodeTxEnd(txId, packets.size)
        return packets
    }

    private fun header(b: ByteArray, type: Int, length: Int) {
        b[0] = type.toByte()
        b[1] = VERSION.toByte()
        put16(b, 2, length)
    }

    private fun u16(b: ByteArray, o: Int) = ((b[o].toInt() and 0xFF) shl 8) or (b[o + 1].toInt() and 0xFF)

    private fun put16(b: ByteArray, o: Int, v: Int) {
        b[o] = (v shr 8).toByte()
        b[o + 1] = v.toByte()
    }
}
