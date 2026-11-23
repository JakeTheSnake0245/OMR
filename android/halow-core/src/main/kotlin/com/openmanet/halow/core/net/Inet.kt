// SPDX-License-Identifier: GPL-2.0-or-later
package com.openmanet.halow.core.net

/** Byte-level helpers for the Ethernet / IPv4 frames the host stack builds and reads. Addresses are plain Ints. */
object Inet {
    const val ETH_IPV4 = 0x0800
    const val ETH_ARP = 0x0806
    const val PROTO_ICMP = 1
    const val PROTO_UDP = 17
    const val ETH_HLEN = 14
    const val IPV4_HLEN = 20
    const val UDP_HLEN = 8

    val BROADCAST_MAC = ByteArray(6) { 0xFF.toByte() }
    const val LIMITED_BROADCAST = -1 // 255.255.255.255

    fun u8(b: ByteArray, o: Int) = b[o].toInt() and 0xFF

    fun u16(b: ByteArray, o: Int) = (u8(b, o) shl 8) or u8(b, o + 1)

    fun i32(b: ByteArray, o: Int) = (u8(b, o) shl 24) or (u8(b, o + 1) shl 16) or (u8(b, o + 2) shl 8) or u8(b, o + 3)

    fun put16(b: ByteArray, o: Int, v: Int) { b[o] = (v shr 8).toByte(); b[o + 1] = v.toByte() }

    fun put32(b: ByteArray, o: Int, v: Int) { put16(b, o, v ushr 16); put16(b, o + 2, v and 0xFFFF) }

    fun ip(s: String): Int {
        val p = s.trim().split(".")
        require(p.size == 4) { "not an IPv4 address: $s" }
        return p.fold(0) { acc, x -> (acc shl 8) or x.toInt().also { require(it in 0..255) { "not an IPv4 address: $s" } } }
    }

    fun ipString(v: Int) = "${(v ushr 24) and 0xFF}.${(v ushr 16) and 0xFF}.${(v ushr 8) and 0xFF}.${v and 0xFF}"

    fun mask(prefix: Int) = if (prefix <= 0) 0 else (-1 shl (32 - prefix))

    fun prefixOf(mask: Int) = Integer.bitCount(mask)

    fun isMulticast(ip: Int) = (ip ushr 28) == 0xE

    /** RFC 1112: 01:00:5e plus the low 23 bits of the group address. */
    fun multicastMac(ip: Int): ByteArray =
        byteArrayOf(0x01, 0x00, 0x5e, ((ip shr 16) and 0x7F).toByte(), ((ip shr 8) and 0xFF).toByte(), (ip and 0xFF).toByte())

    fun macString(m: ByteArray) = m.joinToString(":") { "%02x".format(it) }

    /** The Internet checksum (RFC 1071) of [len] bytes at [off], continuing from [seed]; 0 when it verifies. */
    fun checksum(b: ByteArray, off: Int, len: Int, seed: Long = 0): Int {
        var sum = seed
        var i = off
        val end = off + len
        while (i + 1 < end) { sum += (u8(b, i) shl 8) or u8(b, i + 1); i += 2 }
        if (i < end) sum += u8(b, i) shl 8
        while (sum shr 16 != 0L) sum = (sum and 0xFFFF) + (sum shr 16)
        return sum.inv().toInt() and 0xFFFF
    }

    fun ethernet(dst: ByteArray, src: ByteArray, etherType: Int, payload: ByteArray): ByteArray {
        val f = ByteArray(ETH_HLEN + payload.size)
        dst.copyInto(f, 0); src.copyInto(f, 6); put16(f, 12, etherType)
        payload.copyInto(f, ETH_HLEN)
        return f
    }

    /** An IPv4 packet, Don't Fragment set; [options] (a multiple of four bytes) go behind the 20 byte header. */
    fun ipv4(src: Int, dst: Int, protocol: Int, ttl: Int, id: Int, payload: ByteArray, options: ByteArray = ByteArray(0)): ByteArray {
        require(options.size % 4 == 0 && options.size <= 40) { "bad IP options" }
        val hlen = IPV4_HLEN + options.size
        val p = ByteArray(hlen + payload.size)
        p[0] = (0x40 or (hlen / 4)).toByte()
        put16(p, 2, p.size); put16(p, 4, id); put16(p, 6, 0x4000)
        p[8] = ttl.toByte(); p[9] = protocol.toByte()
        put32(p, 12, src); put32(p, 16, dst)
        options.copyInto(p, IPV4_HLEN)
        put16(p, 10, checksum(p, 0, hlen))
        payload.copyInto(p, hlen)
        return p
    }

    const val PROTO_IGMP = 2
    val ALL_HOSTS = ip("224.0.0.1")
    val ALL_ROUTERS = ip("224.0.0.2")

    /** The Router Alert option IGMP messages carry (RFC 2113). */
    val ROUTER_ALERT = byteArrayOf(0x94.toByte(), 0x04, 0x00, 0x00)

    /** A UDP datagram including its checksum over the IPv4 pseudo header. */
    fun udp(src: Int, dst: Int, srcPort: Int, dstPort: Int, payload: ByteArray): ByteArray {
        val d = ByteArray(UDP_HLEN + payload.size)
        put16(d, 0, srcPort); put16(d, 2, dstPort); put16(d, 4, d.size)
        payload.copyInto(d, UDP_HLEN)
        val pseudo = (src ushr 16).toLong() + (src and 0xFFFF) + (dst ushr 16) + (dst and 0xFFFF) + PROTO_UDP + d.size
        var c = checksum(d, 0, d.size, pseudo)
        if (c == 0) c = 0xFFFF // zero means "no checksum"
        put16(d, 6, c)
        return d
    }
}
