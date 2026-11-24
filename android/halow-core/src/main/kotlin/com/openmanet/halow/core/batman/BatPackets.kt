// SPDX-License-Identifier: GPL-2.0-or-later
//
// batman-adv wire formats, compatibility version 15 (include/uapi/linux/batadv_packet.h of batman-adv 2025.4, the
// version OpenMANET's firmware ships). All multi-byte fields are big endian. Port of the structures, not of the
// kernel's skb handling.
package com.openmanet.halow.core.batman

import java.nio.ByteBuffer
import java.nio.ByteOrder

object Bat {
    /** The EtherType batman-adv frames carry on the wire. */
    const val ETHERTYPE = 0x4305
    const val COMPAT_VERSION = 15
    const val TTL = 50

    const val BCAST = 0x01
    const val ELP = 0x03
    const val OGM2 = 0x04
    const val UNICAST = 0x40
    const val UNICAST_FRAG = 0x41
    const val UNICAST_4ADDR = 0x42
    const val ICMP = 0x43
    const val UNICAST_TVLV = 0x44

    const val TVLV_TT = 0x04
    const val TVLV_GW = 0x01

    const val ICMP_ECHO_REPLY = 0
    const val ICMP_ECHO_REQUEST = 8

    // enum batadv_tt_data_flags
    const val TT_OGM_DIFF = 1 shl 0
    const val TT_REQUEST = 1 shl 1
    const val TT_RESPONSE = 1 shl 2
    const val TT_FULL_TABLE = 1 shl 4
    const val TT_DATA_TYPE_MASK = 0x0F

    // enum batadv_tt_client_flags (the ones that travel)
    const val TT_CLIENT_DEL = 1 shl 0
    const val TT_CLIENT_ROAM = 1 shl 1
    const val TT_SYNC_MASK = 0xF0

    const val THROUGHPUT_MAX = 0xFFFFFFFFL

    const val ELP_HLEN = 16
    const val OGM2_HLEN = 20
    const val BCAST_HLEN = 14 // type, version, ttl, reserved, seqno, orig: batadv_bcast_packet
    const val UNICAST_HLEN = 10
    const val UNICAST_4ADDR_HLEN = 18
    const val UNICAST_TVLV_HLEN = 20
    const val ICMP_HLEN = 20
    const val TT_CHANGE_LEN = 12

    val BROADCAST = ByteArray(6) { 0xFF.toByte() }

    private fun buf(n: Int) = ByteBuffer.allocate(n).order(ByteOrder.BIG_ENDIAN)

    fun u8(b: ByteArray, o: Int) = b[o].toInt() and 0xFF

    fun u16(b: ByteArray, o: Int) = (u8(b, o) shl 8) or u8(b, o + 1)

    fun u32(b: ByteArray, o: Int): Long =
        (u8(b, o).toLong() shl 24) or (u8(b, o + 1).toLong() shl 16) or (u8(b, o + 2).toLong() shl 8) or u8(b, o + 3).toLong()

    fun mac(b: ByteArray, o: Int): ByteArray = b.copyOfRange(o, o + 6)

    fun macString(a: ByteArray): String = a.joinToString(":") { "%02x".format(it) }

    fun parseMac(s: String): ByteArray = s.split(":").map { it.toInt(16).toByte() }.toByteArray()

    // --- ELP -------------------------------------------------------------------------------------------------

    class Elp(val orig: ByteArray, val seqno: Long, val intervalMs: Long) {
        fun encode(): ByteArray =
            buf(ELP_HLEN).put(ELP.toByte()).put(COMPAT_VERSION.toByte()).put(orig).putInt(seqno.toInt()).putInt(intervalMs.toInt()).array()

        companion object {
            /** Frames are padded on the air, so anything at least a header long is accepted (as the kernel does). */
            fun parse(p: ByteArray): Elp? {
                if (p.size < ELP_HLEN || u8(p, 0) != ELP || u8(p, 1) != COMPAT_VERSION) return null
                return Elp(mac(p, 2), u32(p, 8), u32(p, 12))
            }
        }
    }

    // --- OGM2 ------------------------------------------------------------------------------------------------

    class Ogm2(
        val ttl: Int,
        val flags: Int,
        val seqno: Long,
        val orig: ByteArray,
        val throughput: Long,
        val tvlv: ByteArray,
    ) {
        fun encode(): ByteArray =
            buf(OGM2_HLEN + tvlv.size)
                .put(OGM2.toByte()).put(COMPAT_VERSION.toByte()).put(ttl.toByte()).put(flags.toByte())
                .putInt(seqno.toInt()).put(orig).putShort(tvlv.size.toShort()).putInt(throughput.toInt())
                .put(tvlv).array()

        companion object {
            /** An OGM2 frame may carry several aggregated OGMs back to back; stops at the first malformed one. */
            fun parseAggregated(p: ByteArray): List<Ogm2> {
                val out = ArrayList<Ogm2>()
                var o = 0
                while (o + OGM2_HLEN <= p.size) {
                    if (u8(p, o) != OGM2 || u8(p, o + 1) != COMPAT_VERSION) break
                    val tvlvLen = u16(p, o + 14)
                    if (o + OGM2_HLEN + tvlvLen > p.size) break
                    out += Ogm2(
                        ttl = u8(p, o + 2), flags = u8(p, o + 3), seqno = u32(p, o + 4), orig = mac(p, o + 8),
                        throughput = u32(p, o + 16), tvlv = p.copyOfRange(o + OGM2_HLEN, o + OGM2_HLEN + tvlvLen),
                    )
                    o += OGM2_HLEN + tvlvLen
                }
                return out
            }
        }
    }

    // --- TVLV containers -------------------------------------------------------------------------------------

    class Tvlv(val type: Int, val version: Int, val value: ByteArray) {
        companion object {
            fun encodeAll(list: List<Tvlv>): ByteArray {
                val out = java.io.ByteArrayOutputStream()
                for (t in list) {
                    out.write(t.type); out.write(t.version); out.write(t.value.size shr 8); out.write(t.value.size and 0xFF)
                    out.write(t.value)
                }
                return out.toByteArray()
            }

            fun parseAll(b: ByteArray, off: Int = 0, len: Int = b.size - off): List<Tvlv> {
                val out = ArrayList<Tvlv>()
                var o = off
                val end = off + len
                while (end - o >= 4) {
                    val l = u16(b, o + 2)
                    if (o + 4 + l > end) break
                    out += Tvlv(u8(b, o), u8(b, o + 1), b.copyOfRange(o + 4, o + 4 + l))
                    o += 4 + l
                }
                return out
            }
        }
    }

    // --- gateway TVLV ----------------------------------------------------------------------------------------

    /**
     * struct batadv_tvlv_gateway_data: what a node with gw_mode server announces in its OGMs, the bandwidth it can
     * offer, in units of 100 kbit/s. A node that announces it is the one with the uplink.
     */
    class GwData(val down: Long, val up: Long) {
        fun encode(): ByteArray =
            java.nio.ByteBuffer.allocate(8).putInt(down.toInt()).putInt(up.toInt()).array()

        companion object {
            fun parse(b: ByteArray): GwData? = if (b.size < 8) null else GwData(u32(b, 0), u32(b, 4))
        }
    }

    // --- translation table TVLV ------------------------------------------------------------------------------

    class TtVlan(val crc: Int, val vid: Int)

    class TtChange(val flags: Int, val addr: ByteArray, val vid: Int) {
        val isDel: Boolean get() = flags and TT_CLIENT_DEL != 0
    }

    class TtData(val flags: Int, val ttvn: Int, val vlans: List<TtVlan>, val changes: List<TtChange>) {
        fun encode(): ByteArray {
            val b = buf(4 + 8 * vlans.size + TT_CHANGE_LEN * changes.size)
            b.put(flags.toByte()).put(ttvn.toByte()).putShort(vlans.size.toShort())
            for (v in vlans) b.putInt(v.crc).putShort(v.vid.toShort()).putShort(0)
            for (c in changes) b.put(c.flags.toByte()).put(0).put(0).put(0).put(c.addr).putShort(c.vid.toShort())
            return b.array()
        }

        companion object {
            fun parse(v: ByteArray): TtData? {
                if (v.size < 4) return null
                val numVlan = u16(v, 2)
                val head = 4 + 8 * numVlan
                if (v.size < head) return null
                val vlans = (0 until numVlan).map { TtVlan(u32(v, 4 + 8 * it).toInt(), u16(v, 8 + 8 * it)) }
                val changes = ArrayList<TtChange>()
                var o = head
                while (o + TT_CHANGE_LEN <= v.size) {
                    changes += TtChange(u8(v, o), mac(v, o + 4), u16(v, o + 10))
                    o += TT_CHANGE_LEN
                }
                return TtData(u8(v, 0), u8(v, 1), vlans, changes)
            }
        }
    }

    // --- data and control packets ----------------------------------------------------------------------------

    fun bcastPacket(ttl: Int, seqno: Long, orig: ByteArray, ethernetFrame: ByteArray): ByteArray =
        buf(BCAST_HLEN + ethernetFrame.size)
            .put(BCAST.toByte()).put(COMPAT_VERSION.toByte()).put(ttl.toByte()).put(0).putInt(seqno.toInt()).put(orig)
            .put(ethernetFrame).array()

    fun unicastPacket(ttl: Int, ttvn: Int, dest: ByteArray, ethernetFrame: ByteArray): ByteArray =
        buf(UNICAST_HLEN + ethernetFrame.size)
            .put(UNICAST.toByte()).put(COMPAT_VERSION.toByte()).put(ttl.toByte()).put(ttvn.toByte()).put(dest)
            .put(ethernetFrame).array()

    fun unicastTvlvPacket(ttl: Int, dst: ByteArray, src: ByteArray, tvlv: ByteArray): ByteArray =
        buf(UNICAST_TVLV_HLEN + tvlv.size)
            .put(UNICAST_TVLV.toByte()).put(COMPAT_VERSION.toByte()).put(ttl.toByte()).put(0).put(dst).put(src)
            .putShort(tvlv.size.toShort()).putShort(0).put(tvlv).array()
}
