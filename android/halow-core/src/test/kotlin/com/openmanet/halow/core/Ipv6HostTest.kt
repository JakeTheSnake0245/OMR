// SPDX-License-Identifier: GPL-2.0-or-later
package com.openmanet.halow.core

import com.openmanet.halow.core.TestProfiles.hex
import com.openmanet.halow.core.net.Inet
import com.openmanet.halow.core.net.Ipv6Host
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class Ipv6HostTest {
    private val us = hex("2e395be46c76")        // our MAC
    private val peerMac = hex("ecb50aff8c22")   // a node
    private val peer = Ipv6Host.linkLocalOf(peerMac)

    private class Rig(mac: ByteArray) {
        var now = 1_000_000L
        val sent = ArrayList<ByteArray>()
        val host = Ipv6Host(mac, { sent += it; true }, { now })
    }

    /** An IPv6 packet inside an Ethernet frame, with the extension header chain and payload given. */
    private fun frame(dstMac: ByteArray, srcMac: ByteArray, src: ByteArray, dst: ByteArray, next: Int, payload: ByteArray, hop: Int = 64): ByteArray {
        val ip = ByteArray(40 + payload.size)
        ip[0] = 0x60
        Inet.put16(ip, 4, payload.size)
        ip[6] = next.toByte(); ip[7] = hop.toByte()
        src.copyInto(ip, 8); dst.copyInto(ip, 24)
        payload.copyInto(ip, 40)
        return Inet.ethernet(dstMac, srcMac, 0x86DD, ip)
    }

    private fun udp(src: ByteArray, dst: ByteArray, sport: Int, dport: Int, data: ByteArray, goodSum: Boolean = true): ByteArray {
        val u = ByteArray(8 + data.size)
        Inet.put16(u, 0, sport); Inet.put16(u, 2, dport); Inet.put16(u, 4, u.size)
        data.copyInto(u, 8)
        var s = Ipv6Host.checksum(src, dst, 17, u, 0, u.size)
        if (s == 0) s = 0xFFFF
        Inet.put16(u, 6, if (goodSum) s else s xor 0x1234)
        return u
    }

    private fun ns(src: ByteArray, target: ByteArray, srcMac: ByteArray?, hop: Int = 255): Pair<ByteArray, ByteArray> {
        val dst = Ipv6Host.solicitedNodeOf(target)
        val m = ByteArray(if (srcMac != null) 32 else 24)
        m[0] = 135.toByte()
        target.copyInto(m, 8)
        if (srcMac != null) { m[24] = 1; m[25] = 1; srcMac.copyInto(m, 26) }
        Inet.put16(m, 2, Ipv6Host.checksum(src, dst, 58, m, 0, m.size))
        return dst to m
    }

    // --- addresses ------------------------------------------------------------------------------------------

    @Test
    fun `the link-local address is the modified EUI-64 of the MAC and goes back to it`() {
        val a = Ipv6Host.linkLocalOf(hex("0ebf740028be"))
        assertContentEquals(hex("fe80000000000000" + "0cbf74fffe0028be"), a, "the universal/local bit is flipped and ff:fe goes in the middle")
        assertContentEquals(hex("0ebf740028be"), Ipv6Host.macOfLinkLocal(a))
        assertNull(Ipv6Host.macOfLinkLocal(hex("20010db8000000000000000000000001")), "not link-local")
        assertNull(Ipv6Host.macOfLinkLocal(hex("fe800000000000000cbf74aaaa0028be")), "no ff:fe in the middle")
    }

    @Test
    fun `the solicited-node group and the Ethernet multicast addresses follow the standard`() {
        val g = Ipv6Host.solicitedNodeOf(Ipv6Host.linkLocalOf(hex("0ebf740028be")))
        assertContentEquals(hex("ff0200000000000000000001ff0028be"), g)
        assertContentEquals(hex("3333ff0028be"), Ipv6Host.multicastMac(g))
        assertContentEquals(hex("333300000001"), Ipv6Host.multicastMac(Ipv6Host.ALL_NODES))
    }

    @Test
    fun `the checksum matches a worked example`() {
        // a UDP datagram "hi" from ::1 to ::1, ports 1 and 2: the sum is checkable by hand
        val src = ByteArray(16).also { it[15] = 1 }
        val u = byteArrayOf(0, 1, 0, 2, 0, 10, 0, 0, 'h'.code.toByte(), 'i'.code.toByte())
        // pseudo header words: ::1 twice = 1 + 1, length 10, next header 17; data words: 1, 2, 10, 0x6869
        val expected = (0xFFFF - (1 + 1 + 10 + 17 + 1 + 2 + 10 + 0x6869)) and 0xFFFF
        assertEquals(expected, Ipv6Host.checksum(src, src, 17, u, 0, u.size))
    }

    // --- neighbour discovery --------------------------------------------------------------------------------

    @Test
    fun `a neighbour solicitation for us is answered with our MAC and a valid checksum`() {
        val r = Rig(us)
        val (dst, msg) = ns(peer, r.host.linkLocal, peerMac)
        r.host.onFrame(frame(Ipv6Host.multicastMac(dst), peerMac, peer, dst, 58, msg, hop = 255))
        val reply = r.sent.single()
        assertContentEquals(peerMac, reply.copyOfRange(0, 6), "unicast back to the asker")
        assertContentEquals(us, reply.copyOfRange(6, 12))
        assertEquals(0x86DD, Inet.u16(reply, 12))
        val icmp = reply.copyOfRange(14 + 40, reply.size)
        assertEquals(136, icmp[0].toInt() and 0xFF, "a neighbour advertisement")
        assertEquals(0x60, icmp[4].toInt() and 0xFF, "solicited and override")
        assertContentEquals(r.host.linkLocal, icmp.copyOfRange(8, 24))
        assertContentEquals(hex("0201") + us, icmp.copyOfRange(24, 32), "our MAC as the target link-layer address")
        assertTrue(Ipv6Host.checksumOk(r.host.linkLocal, peer, 58, icmp, 0, icmp.size))
        assertEquals(255, reply[14 + 7].toInt() and 0xFF, "hop limit 255")
    }

    @Test
    fun `a solicitation for someone else, with a bad hop limit or a bad checksum gets no answer`() {
        val r = Rig(us)
        val other = Ipv6Host.linkLocalOf(hex("0a0b0c0d0e0f"))
        val (d1, m1) = ns(peer, other, peerMac)
        r.host.onFrame(frame(Ipv6Host.multicastMac(d1), peerMac, peer, d1, 58, m1, 255)) // not our group: not for us
        val (d2, m2) = ns(peer, r.host.linkLocal, peerMac)
        r.host.onFrame(frame(Ipv6Host.multicastMac(d2), peerMac, peer, d2, 58, m2, hop = 64)) // not 255
        m2[3] = (m2[3].toInt() xor 0x55).toByte()
        r.host.onFrame(frame(Ipv6Host.multicastMac(d2), peerMac, peer, d2, 58, m2, hop = 255)) // bad checksum
        assertTrue(r.sent.isEmpty())
    }

    @Test
    fun `the MAC of a neighbour is learned from what it sends and derived from an EUI-64 address`() {
        val r = Rig(us)
        val stranger = ByteArray(16).also { it[0] = 0xFE.toByte(); it[1] = 0x80.toByte(); it[15] = 9 } // not EUI-64
        assertNull(r.host.neighbourMac(stranger))
        assertContentEquals(peerMac, r.host.neighbourMac(peer), "derived")
        val strangerMac = hex("0a0a0a0a0a0a")
        val (d, m) = ns(stranger, r.host.linkLocal, strangerMac)
        r.host.onFrame(frame(Ipv6Host.multicastMac(d), strangerMac, stranger, d, 58, m, 255))
        assertContentEquals(strangerMac, r.host.neighbourMac(stranger), "learned from the solicitation")
        r.now += 301_000
        r.host.tick()
        assertNull(r.host.neighbourMac(stranger), "and forgotten after five minutes")
    }

    @Test
    fun `announcing ourselves sends an unsolicited advertisement to all nodes`() {
        val r = Rig(us)
        r.host.announce()
        val f = r.sent.single()
        assertContentEquals(hex("333300000001"), f.copyOfRange(0, 6))
        val icmp = f.copyOfRange(14 + 40, f.size)
        assertEquals(136, icmp[0].toInt() and 0xFF)
        assertEquals(0x20, icmp[4].toInt() and 0xFF, "override only, not solicited")
    }

    // --- UDP ------------------------------------------------------------------------------------------------

    @Test
    fun `a datagram to a listened port reaches its handler with the sender and the payload`() {
        val r = Rig(us)
        var got: Triple<Int, Int, String>? = null
        var from: ByteArray? = null
        r.host.listen(0x4242) { src, sport, dport, srcMac, payload -> got = Triple(sport, dport, String(payload)); from = srcMac; assertContentEquals(peer, src) }
        val dst = Ipv6Host.ALL_NODES
        r.host.onFrame(frame(hex("333300000001"), peerMac, peer, dst, 17, udp(peer, dst, 40000, 0x4242, "announce".toByteArray()), hop = 1))
        assertEquals(Triple(40000, 0x4242, "announce"), got)
        assertContentEquals(peerMac, from)
    }

    @Test
    fun `a datagram with a bad checksum, a zero checksum or no listener is dropped`() {
        val r = Rig(us)
        var n = 0
        r.host.listen(0x4242) { _, _, _, _, _ -> n++ }
        val dst = r.host.linkLocal
        r.host.onFrame(frame(us, peerMac, peer, dst, 17, udp(peer, dst, 1, 0x4242, ByteArray(4), goodSum = false)))
        val noSum = udp(peer, dst, 1, 0x4242, ByteArray(4)); Inet.put16(noSum, 6, 0)
        r.host.onFrame(frame(us, peerMac, peer, dst, 17, noSum))
        r.host.onFrame(frame(us, peerMac, peer, dst, 17, udp(peer, dst, 1, 9999, ByteArray(4)))) // nobody listens on 9999
        assertEquals(0, n)
        assertEquals(1, r.host.counter("rx.udp6.noport"))
        assertEquals(2, r.host.counter("rx.udp6.badsum"))
    }

    @Test
    fun `a frame for another address is ignored`() {
        val r = Rig(us)
        var n = 0
        r.host.listen(0x4242) { _, _, _, _, _ -> n++ }
        val other = Ipv6Host.linkLocalOf(hex("0a0b0c0d0e0f"))
        r.host.onFrame(frame(us, peerMac, peer, other, 17, udp(peer, other, 1, 0x4242, ByteArray(4))))
        assertEquals(0, n)
    }

    @Test
    fun `sending UDP to a link-local address goes to the MAC it was made from, with a valid checksum`() {
        val r = Rig(us)
        assertTrue(r.host.sendUdp(peer, 0x4242, 0x4242, "hello".toByteArray()))
        val f = r.sent.single()
        assertContentEquals(peerMac, f.copyOfRange(0, 6))
        assertContentEquals(us, f.copyOfRange(6, 12))
        assertContentEquals(r.host.linkLocal, f.copyOfRange(14 + 8, 14 + 24))
        val u = f.copyOfRange(14 + 40, f.size)
        assertEquals(0x4242, Inet.u16(u, 0)); assertEquals(0x4242, Inet.u16(u, 2))
        assertEquals("hello", String(u, 8, u.size - 8))
        assertTrue(Ipv6Host.checksumOk(r.host.linkLocal, peer, 17, u, 0, u.size))
    }

    @Test
    fun `sending to all nodes uses the multicast MAC and hop limit 1`() {
        val r = Rig(us)
        assertTrue(r.host.sendUdp(Ipv6Host.ALL_NODES, 0x4242, 0x4242, ByteArray(3)))
        val f = r.sent.single()
        assertContentEquals(hex("333300000001"), f.copyOfRange(0, 6))
        assertEquals(1, f[14 + 7].toInt() and 0xFF)
    }

    @Test
    fun `sending to a neighbour that is not known asks for its MAC first and reports not sent`() {
        val r = Rig(us)
        val stranger = ByteArray(16).also { it[0] = 0xFE.toByte(); it[1] = 0x80.toByte(); it[15] = 9 }
        assertFalse(r.host.sendUdp(stranger, 0x4242, 0x4242, ByteArray(3)))
        val f = r.sent.single()
        assertEquals(135, f[14 + 40].toInt() and 0xFF, "a neighbour solicitation")
        assertContentEquals(Ipv6Host.multicastMac(Ipv6Host.solicitedNodeOf(stranger)), f.copyOfRange(0, 6))
    }

    @Test
    fun `an echo request is answered`() {
        val r = Rig(us)
        val echo = ByteArray(12).also { it[0] = 128.toByte(); it[4] = 0x12; it[5] = 0x34; it[8] = 1 }
        Inet.put16(echo, 2, Ipv6Host.checksum(peer, r.host.linkLocal, 58, echo, 0, echo.size))
        r.host.onFrame(frame(us, peerMac, peer, r.host.linkLocal, 58, echo))
        val icmp = r.sent.single().copyOfRange(14 + 40, 14 + 40 + 12)
        assertEquals(129, icmp[0].toInt() and 0xFF)
        assertEquals(0x1234, Inet.u16(icmp, 4), "the identifier is echoed")
        assertTrue(Ipv6Host.checksumOk(r.host.linkLocal, peer, 58, icmp, 0, icmp.size))
    }

    // --- fragments ------------------------------------------------------------------------------------------

    private fun fragment(src: ByteArray, dst: ByteArray, id: Int, offset: Int, more: Boolean, inner: Int, data: ByteArray): ByteArray {
        val p = ByteArray(8 + data.size)
        p[0] = inner.toByte()
        Inet.put16(p, 2, ((offset / 8) shl 3) or (if (more) 1 else 0))
        Inet.put32(p, 4, id)
        data.copyInto(p, 8)
        return frame(us, peerMac, src, dst, 44, p)
    }

    @Test
    fun `a datagram that arrives in fragments, out of order, is put back together`() {
        val r = Rig(us)
        var got: ByteArray? = null
        r.host.listen(0x4242) { _, _, _, _, payload -> got = payload }
        val dst = r.host.linkLocal
        val data = ByteArray(3000) { (it * 7).toByte() }
        val u = udp(peer, dst, 5, 0x4242, data)
        val a = u.copyOfRange(0, 1024); val b = u.copyOfRange(1024, 2048); val c = u.copyOfRange(2048, u.size)
        r.host.onFrame(fragment(peer, dst, 77, 2048, false, 17, c))
        assertNull(got)
        r.host.onFrame(fragment(peer, dst, 77, 0, true, 17, a))
        assertNull(got)
        r.host.onFrame(fragment(peer, dst, 77, 1024, true, 17, b))
        assertContentEquals(data, got)
    }

    @Test
    fun `fragments of different datagrams do not mix and a stale one is dropped`() {
        val r = Rig(us)
        var n = 0
        r.host.listen(0x4242) { _, _, _, _, _ -> n++ }
        val dst = r.host.linkLocal
        val u1 = udp(peer, dst, 5, 0x4242, ByteArray(2000)); val u2 = udp(peer, dst, 5, 0x4242, ByteArray(2000) { 1 })
        r.host.onFrame(fragment(peer, dst, 1, 0, true, 17, u1.copyOfRange(0, 1024)))
        r.host.onFrame(fragment(peer, dst, 2, 1024, false, 17, u2.copyOfRange(1024, u2.size))) // a different id
        assertEquals(0, n, "two halves of different datagrams are not one")
        r.now += Ipv6Host.FRAGMENT_TIMEOUT_MS + 1
        r.host.tick()
        r.host.onFrame(fragment(peer, dst, 1, 1024, false, 17, u1.copyOfRange(1024, u1.size)))
        assertEquals(0, n, "the first half expired, so the second cannot complete it")
    }

    @Test
    fun `a datagram that would be huge is not collected`() {
        val r = Rig(us)
        val dst = r.host.linkLocal
        r.host.onFrame(fragment(peer, dst, 9, 0, true, 17, ByteArray(1400)))
        repeat(20) { r.host.onFrame(fragment(peer, dst, 9, 1400 + it * 1400, true, 17, ByteArray(1400))) }
        assertTrue(r.host.counter("rx.v6.frag.drop") >= 1)
    }

    @Test
    fun `extension headers ahead of the payload are skipped`() {
        val r = Rig(us)
        var got: String? = null
        r.host.listen(0x4242) { _, _, _, _, payload -> got = String(payload) }
        val dst = r.host.linkLocal
        val u = udp(peer, dst, 5, 0x4242, "ok".toByteArray())
        val hbh = byteArrayOf(17, 0, 0, 0, 0, 0, 0, 0) + u // hop-by-hop (8 bytes), next header UDP
        r.host.onFrame(frame(us, peerMac, peer, dst, 0, hbh))
        assertEquals("ok", got)
    }

    @Test
    fun `short and damaged frames are ignored without harm`() {
        val r = Rig(us)
        r.host.onFrame(ByteArray(10))
        r.host.onFrame(frame(us, peerMac, peer, r.host.linkLocal, 17, ByteArray(3)))
        val f = frame(us, peerMac, peer, r.host.linkLocal, 17, udp(peer, r.host.linkLocal, 1, 2, ByteArray(10)))
        r.host.onFrame(f.copyOf(f.size - 5)) // cut short: the payload is shorter than the header says
        assertTrue(r.sent.isEmpty())
        assertNotNull(r.host)
    }
}
