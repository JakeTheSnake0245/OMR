// SPDX-License-Identifier: GPL-2.0-or-later
package com.openmanet.halow.core.net

/**
 * The part of IPv6 a node on an OpenMANET mesh needs so that its alfred records can be exchanged: a link-local address made
 * from its MAC, answers to neighbour discovery (so the other nodes can find its MAC and send to it), UDP in and out, and
 * putting back together datagrams that arrive in fragments (a primary's answer can be bigger than one radio frame).
 *
 * It works on whole Ethernet frames, exactly what bat0 carries, like [HostStack] does for IPv4. It does not route, does not
 * do router discovery or address autoconfiguration beyond its one link-local address, and answers only for that address,
 * the all-nodes group ff02::1 and its own solicited-node group. Neighbour solicitations and advertisements must carry hop
 * limit 255 (RFC 4861); everything is checksummed both ways (the UDP checksum is mandatory over IPv6).
 *
 * Callbacks run inside the object's lock: hand the data on and return.
 */
class Ipv6Host(
    private val mac: ByteArray,
    private val transmit: (ByteArray) -> Boolean,
    private val nowMs: () -> Long = System::currentTimeMillis,
    private val log: (String) -> Unit = {},
) : UdpTransport {
    init { require(mac.size == 6) { "a MAC is six bytes" } }

    /** A UDP datagram for one of our listened ports; [srcMac] is the Ethernet source it came from. */
    fun interface UdpHandler {
        fun onUdp(src: ByteArray, srcPort: Int, dstPort: Int, srcMac: ByteArray, payload: ByteArray)
    }

    /** fe80::/64 plus the modified EUI-64 of [mac]: this is also how an alfred node is known to the others. */
    val linkLocal: ByteArray = linkLocalOf(mac)

    private val solicited: ByteArray = solicitedNodeOf(linkLocal)
    private val listeners = HashMap<Int, UdpHandler>()
    private val neighbours = HashMap<String, Neighbour>()
    private val fragments = HashMap<String, Reassembly>()
    private val counters = java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.atomic.AtomicLong>()

    private class Neighbour(val mac: ByteArray, val expiresMs: Long)

    private class Reassembly(val startMs: Long) {
        var firstNext = -1
        var total = -1
        val parts = java.util.TreeMap<Int, ByteArray>()
        var bytes = 0

        fun add(offset: Int, more: Boolean, next: Int, data: ByteArray): Boolean {
            if (offset == 0) firstNext = next
            if (!more) total = offset + data.size
            if (parts.put(offset, data) == null) bytes += data.size
            return bytes <= MAX_REASSEMBLED
        }

        fun complete(): ByteArray? {
            if (total < 0 || firstNext < 0) return null
            var next = 0
            for ((off, d) in parts) {
                if (off != next) return null
                next += d.size
            }
            if (next != total) return null
            val out = ByteArray(total)
            var p = 0
            for (d in parts.values) { d.copyInto(out, p); p += d.size }
            return out
        }
    }

    fun counter(name: String): Long = counters[name]?.get() ?: 0L

    private fun count(name: String) = counters.computeIfAbsent(name) { java.util.concurrent.atomic.AtomicLong() }.incrementAndGet()

    /** One line of what has been seen and sent, for the status line and the log. */
    fun describe(): String =
        "ip6[${text(linkLocal)} " + counters.entries.sortedBy { it.key }.joinToString(" ") { "${it.key}=${it.value.get()}" } + "]"

    @Synchronized
    override fun listen(port: Int, handler: UdpHandler) { listeners[port] = handler }

    /** The MAC a neighbour was last heard at, or derived from its link-local address when that is an EUI-64 one. */
    @Synchronized
    fun neighbourMac(addr: ByteArray): ByteArray? = lookup(addr)

    // --- clock --------------------------------------------------------------------------------------------

    @Synchronized
    fun tick() {
        val now = nowMs()
        neighbours.values.removeAll { it.expiresMs <= now }
        fragments.values.removeAll { now - it.startMs > FRAGMENT_TIMEOUT_MS }
    }

    // --- receive ------------------------------------------------------------------------------------------

    /** An Ethernet frame whose type is IPv6, as delivered for this host. */
    @Synchronized
    fun onFrame(f: ByteArray) {
        if (f.size < Inet.ETH_HLEN + HEADER || Inet.u16(f, 12) != ETH_IPV6) return
        val o = Inet.ETH_HLEN
        if (Inet.u8(f, o) shr 4 != 6) { count("rx.v6.bad"); return }
        val payloadLen = Inet.u16(f, o + 4)
        if (o + HEADER + payloadLen > f.size) { count("rx.v6.truncated"); return }
        val hop = Inet.u8(f, o + 7)
        val src = f.copyOfRange(o + 8, o + 24)
        val dst = f.copyOfRange(o + 24, o + 40)
        if (!forUs(dst)) { count("rx.v6.notforus"); return }
        count("rx.v6")
        val srcMac = f.copyOfRange(6, 12)
        if (!isUnspecified(src) && !isMulticast(src)) learn(src, srcMac)

        var next = Inet.u8(f, o + 6)
        var p = o + HEADER
        val end = p + payloadLen
        while (next == HOP_BY_HOP || next == DEST_OPTS) { // skipped: MLD and the like carry router-alert options we do not need
            if (end - p < 8) return
            val n = Inet.u8(f, p)
            val len = (Inet.u8(f, p + 1) + 1) * 8
            if (p + len > end) return
            next = n
            p += len
        }
        if (next == FRAGMENT) {
            if (end - p < 8) return
            val inner = Inet.u8(f, p)
            val field = Inet.u16(f, p + 2)
            val offset = (field ushr 3) * 8
            val more = field and 1 != 0
            val id = Inet.i32(f, p + 4)
            val data = f.copyOfRange(p + 8, end)
            val key = "${hex(src)}/${hex(dst)}/$id"
            val re = fragments.getOrPut(key) { Reassembly(nowMs()) }
            if (fragments.size > MAX_REASSEMBLIES || !re.add(offset, more, inner, data)) { fragments.remove(key); count("rx.v6.frag.drop"); return }
            val whole = re.complete() ?: return
            fragments.remove(key)
            count("rx.v6.frag.done")
            deliver(re.firstNext, src, dst, srcMac, hop, whole, 0, whole.size)
            return
        }
        deliver(next, src, dst, srcMac, hop, f, p, end)
    }

    private fun deliver(next: Int, src: ByteArray, dst: ByteArray, srcMac: ByteArray, hop: Int, b: ByteArray, p: Int, end: Int) {
        when (next) {
            ICMPV6 -> onIcmp(src, dst, srcMac, hop, b, p, end)
            UDP -> onUdp(src, dst, srcMac, b, p, end)
            else -> count("rx.v6.proto.$next")
        }
    }

    private fun onIcmp(src: ByteArray, dst: ByteArray, srcMac: ByteArray, hop: Int, b: ByteArray, p: Int, end: Int) {
        if (end - p < 8) return
        if (!checksumOk(src, dst, ICMPV6, b, p, end - p)) { count("rx.icmp6.badsum"); return }
        when (Inet.u8(b, p)) {
            NEIGHBOUR_SOLICITATION -> {
                if (hop != 255 || end - p < 24) return
                val target = b.copyOfRange(p + 8, p + 24)
                optionMac(b, p + 24, end, 1)?.let { if (!isUnspecified(src)) learn(src, it) }
                if (target.contentEquals(linkLocal)) {
                    count("rx.ns")
                    sendNeighbourAdvertisement(if (isUnspecified(src)) ALL_NODES else src, if (isUnspecified(src)) multicastMac(ALL_NODES) else srcMac, solicited = !isUnspecified(src))
                }
            }
            NEIGHBOUR_ADVERTISEMENT -> {
                if (hop != 255 || end - p < 24) return
                val target = b.copyOfRange(p + 8, p + 24)
                val m = optionMac(b, p + 24, end, 2) ?: srcMac
                if (!isMulticast(target)) learn(target, m)
                count("rx.na")
            }
            ECHO_REQUEST -> {
                val reply = b.copyOfRange(p, end)
                reply[0] = ECHO_REPLY.toByte()
                sendIcmp(src, reply, srcMac)
                count("rx.echo")
            }
        }
    }

    private fun onUdp(src: ByteArray, dst: ByteArray, srcMac: ByteArray, b: ByteArray, p: Int, end: Int) {
        if (end - p < 8) return
        val len = Inet.u16(b, p + 4)
        if (len < 8 || p + len > end) { count("rx.udp6.bad"); return }
        if (Inet.u16(b, p + 6) == 0 || !checksumOk(src, dst, UDP, b, p, len)) { count("rx.udp6.badsum"); return }
        val port = Inet.u16(b, p + 2)
        val h = listeners[port] ?: run { count("rx.udp6.noport"); return }
        count("rx.udp6")
        h.onUdp(src, Inet.u16(b, p), port, srcMac, b.copyOfRange(p + 8, p + len))
    }

    /** The link-layer address in a neighbour discovery option of [type] (1 source, 2 target), if there is one. */
    private fun optionMac(b: ByteArray, from: Int, end: Int, type: Int): ByteArray? {
        var q = from
        while (end - q >= 8) {
            val t = Inet.u8(b, q)
            val l = Inet.u8(b, q + 1) * 8
            if (l == 0 || q + l > end) return null
            if (t == type && l >= 8) return b.copyOfRange(q + 2, q + 8)
            q += l
        }
        return null
    }

    // --- send ---------------------------------------------------------------------------------------------

    /** Sends [payload] as UDP to [dst] (a link-local unicast address, or ff02::1). False if the neighbour is not known yet. */
    @Synchronized
    override fun sendUdp(dst: ByteArray, dstPort: Int, srcPort: Int, payload: ByteArray): Boolean {
        val ethDst = if (isMulticast(dst)) multicastMac(dst) else lookup(dst) ?: run { sendNeighbourSolicitation(dst); return false }
        val udp = ByteArray(8 + payload.size)
        Inet.put16(udp, 0, srcPort); Inet.put16(udp, 2, dstPort); Inet.put16(udp, 4, udp.size)
        payload.copyInto(udp, 8)
        var sum = checksum(linkLocal, dst, UDP, udp, 0, udp.size)
        if (sum == 0) sum = 0xFFFF
        Inet.put16(udp, 6, sum)
        count("tx.udp6")
        return transmit(ipv6Frame(ethDst, linkLocal, dst, UDP, if (isMulticast(dst)) 1 else 64, udp))
    }

    /** Tells the neighbourhood who has this address (an unsolicited neighbour advertisement to all nodes). */
    @Synchronized
    fun announce() = sendNeighbourAdvertisement(ALL_NODES, multicastMac(ALL_NODES), solicited = false)

    private fun sendNeighbourAdvertisement(dst: ByteArray, ethDst: ByteArray, solicited: Boolean) {
        val m = ByteArray(32)
        m[0] = NEIGHBOUR_ADVERTISEMENT.toByte()
        m[4] = (if (solicited) 0x60 else 0x20).toByte() // S (solicited) and O (override)
        linkLocal.copyInto(m, 8)
        m[24] = 2; m[25] = 1; mac.copyInto(m, 26) // option: target link-layer address
        Inet.put16(m, 2, checksum(linkLocal, dst, ICMPV6, m, 0, m.size))
        count("tx.na")
        transmit(ipv6Frame(ethDst, linkLocal, dst, ICMPV6, 255, m))
    }

    private fun sendNeighbourSolicitation(target: ByteArray) {
        val dst = solicitedNodeOf(target)
        val m = ByteArray(32)
        m[0] = NEIGHBOUR_SOLICITATION.toByte()
        target.copyInto(m, 8)
        m[24] = 1; m[25] = 1; mac.copyInto(m, 26) // option: our link-layer address
        Inet.put16(m, 2, checksum(linkLocal, dst, ICMPV6, m, 0, m.size))
        count("tx.ns")
        transmit(ipv6Frame(multicastMac(dst), linkLocal, dst, ICMPV6, 255, m))
    }

    private fun sendIcmp(dst: ByteArray, msg: ByteArray, ethDst: ByteArray) {
        Inet.put16(msg, 2, 0)
        Inet.put16(msg, 2, checksum(linkLocal, dst, ICMPV6, msg, 0, msg.size))
        transmit(ipv6Frame(ethDst, linkLocal, dst, ICMPV6, 64, msg))
    }

    private fun ipv6Frame(ethDst: ByteArray, src: ByteArray, dst: ByteArray, next: Int, hop: Int, payload: ByteArray): ByteArray {
        val ip = ByteArray(HEADER + payload.size)
        ip[0] = 0x60
        Inet.put16(ip, 4, payload.size)
        ip[6] = next.toByte(); ip[7] = hop.toByte()
        src.copyInto(ip, 8); dst.copyInto(ip, 24)
        payload.copyInto(ip, HEADER)
        return Inet.ethernet(ethDst, mac, ETH_IPV6, ip)
    }

    // --- neighbours ---------------------------------------------------------------------------------------

    private fun learn(addr: ByteArray, m: ByteArray) {
        neighbours[hex(addr)] = Neighbour(m, nowMs() + NEIGHBOUR_LIFETIME_MS)
    }

    private fun lookup(addr: ByteArray): ByteArray? {
        neighbours[hex(addr)]?.let { if (it.expiresMs > nowMs()) return it.mac }
        return macOfLinkLocal(addr)
    }

    private fun forUs(dst: ByteArray): Boolean =
        dst.contentEquals(linkLocal) || dst.contentEquals(ALL_NODES) || dst.contentEquals(solicited)

    companion object {
        const val ETH_IPV6 = 0x86DD
        private const val HEADER = 40
        private const val HOP_BY_HOP = 0
        private const val DEST_OPTS = 60
        private const val FRAGMENT = 44
        private const val ICMPV6 = 58
        private const val UDP = 17
        private const val ECHO_REQUEST = 128
        private const val ECHO_REPLY = 129
        private const val NEIGHBOUR_SOLICITATION = 135
        private const val NEIGHBOUR_ADVERTISEMENT = 136

        const val FRAGMENT_TIMEOUT_MS = 15_000L
        private const val NEIGHBOUR_LIFETIME_MS = 300_000L
        private const val MAX_REASSEMBLED = 16 * 1024
        private const val MAX_REASSEMBLIES = 4

        /** ff02::1, every node on the link. */
        val ALL_NODES = ByteArray(16).also { it[0] = 0xFF.toByte(); it[1] = 0x02; it[15] = 1 }

        /** fe80::/64 with the modified EUI-64 of [mac] (the universal/local bit flipped, ff:fe in the middle). */
        fun linkLocalOf(mac: ByteArray): ByteArray {
            val a = ByteArray(16)
            a[0] = 0xFE.toByte(); a[1] = 0x80.toByte()
            a[8] = (mac[0].toInt() xor 0x02).toByte(); a[9] = mac[1]; a[10] = mac[2]
            a[11] = 0xFF.toByte(); a[12] = 0xFE.toByte()
            a[13] = mac[3]; a[14] = mac[4]; a[15] = mac[5]
            return a
        }

        /** The MAC an EUI-64 link-local address was made from, or null if [a] is not of that form. */
        fun macOfLinkLocal(a: ByteArray): ByteArray? {
            if (a.size != 16 || a[0] != 0xFE.toByte() || a[1] != 0x80.toByte()) return null
            for (i in 2 until 8) if (a[i] != 0.toByte()) return null
            if (a[11] != 0xFF.toByte() || a[12] != 0xFE.toByte()) return null
            return byteArrayOf((a[8].toInt() xor 0x02).toByte(), a[9], a[10], a[13], a[14], a[15])
        }

        /** ff02::1:ffXX:XXXX, the group a neighbour solicitation for [a] is sent to. */
        fun solicitedNodeOf(a: ByteArray): ByteArray {
            val g = ByteArray(16)
            g[0] = 0xFF.toByte(); g[1] = 0x02; g[11] = 1; g[12] = 0xFF.toByte()
            g[13] = a[13]; g[14] = a[14]; g[15] = a[15]
            return g
        }

        /** 33:33 and the last four bytes of the group. */
        fun multicastMac(group: ByteArray): ByteArray = byteArrayOf(0x33, 0x33, group[12], group[13], group[14], group[15])

        fun isMulticast(a: ByteArray) = a[0] == 0xFF.toByte()

        fun isUnspecified(a: ByteArray) = a.all { it == 0.toByte() }

        fun hex(a: ByteArray) = a.joinToString("") { "%02x".format(it.toInt() and 0xFF) }

        /** "fe80::..." style text for logs. */
        fun text(a: ByteArray): String = (0 until 8).joinToString(":") { "%x".format(Inet.u16(a, it * 2)) }

        /**
         * The checksum of an ICMPv6 message or UDP datagram: one's complement of the sum of the pseudo header (source,
         * destination, length, next header) and the data, 16 bits at a time. Zero in the checksum field while computing.
         */
        fun checksum(src: ByteArray, dst: ByteArray, next: Int, b: ByteArray, off: Int, len: Int): Int {
            var sum = 0L
            fun add(x: ByteArray, from: Int, n: Int) {
                var i = 0
                while (i + 1 < n) { sum += ((x[from + i].toInt() and 0xFF) shl 8) or (x[from + i + 1].toInt() and 0xFF); i += 2 }
                if (n % 2 == 1) sum += (x[from + n - 1].toInt() and 0xFF) shl 8
            }
            add(src, 0, 16); add(dst, 0, 16)
            sum += len.toLong() + next
            add(b, off, len)
            while (sum ushr 16 != 0L) sum = (sum and 0xFFFF) + (sum ushr 16)
            return (sum.inv() and 0xFFFF).toInt()
        }

        /** True if the data including its own checksum sums to all ones. */
        fun checksumOk(src: ByteArray, dst: ByteArray, next: Int, b: ByteArray, off: Int, len: Int): Boolean =
            checksum(src, dst, next, b, off, len) == 0
    }
}
