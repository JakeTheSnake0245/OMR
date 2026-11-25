// SPDX-License-Identifier: GPL-2.0-or-later
package com.openmanet.halow.core

import com.openmanet.halow.core.TestProfiles.hex
import com.openmanet.halow.core.net.Cot
import com.openmanet.halow.core.net.HostStack
import com.openmanet.halow.core.net.Inet
import com.openmanet.halow.core.openmanet.NodeAddressing
import com.openmanet.halow.core.openmanet.PeerNode
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class HostStackTest {
    private val us = hex("0e0000000001")
    private val router = hex("ecb50aff8c22")
    private val routerIp = Inet.ip("10.41.0.1")
    private val myIp = Inet.ip("10.41.7.23")

    private class Rig(mac: ByteArray) {
        var now = 0L
        val sent = ArrayList<ByteArray>()
        val host = HostStack(mac, { sent += it; true }, { now }, java.util.Random(7))
        fun ofType(t: Int) = sent.filter { Inet.u16(it, 12) == t }
        fun ipFrames(proto: Int) = ofType(Inet.ETH_IPV4).filter { Inet.u8(it, 23) == proto }
    }

    private fun udpPayload(f: ByteArray) = f.copyOfRange(Inet.ETH_HLEN + Inet.IPV4_HLEN + Inet.UDP_HLEN, Inet.ETH_HLEN + Inet.u16(f, 16))

    private fun dhcpReply(type: Int, xid: Int, yiaddr: Int, mac: ByteArray, lease: Int = 3600): ByteArray {
        val opts = java.io.ByteArrayOutputStream()
        fun opt(code: Int, v: ByteArray) { opts.write(code); opts.write(v.size); opts.write(v) }
        fun ipb(a: Int) = ByteArray(4) { (a ushr (24 - 8 * it)).toByte() }
        opt(53, byteArrayOf(type.toByte()))
        opt(54, ipb(routerIp)); opt(1, ipb(Inet.ip("255.255.0.0"))); opt(3, ipb(routerIp)); opt(6, ipb(routerIp)); opt(51, ipb(lease))
        opts.write(255)
        val m = ByteArray(300)
        m[0] = 2; m[1] = 1; m[2] = 6
        Inet.put32(m, 4, xid); Inet.put32(m, 16, yiaddr); mac.copyInto(m, 28); Inet.put32(m, 236, 0x63825363)
        opts.toByteArray().copyInto(m, 240)
        val udp = Inet.udp(routerIp, Inet.LIMITED_BROADCAST, 67, 68, m)
        return Inet.ethernet(Inet.BROADCAST_MAC, router, Inet.ETH_IPV4, Inet.ipv4(routerIp, Inet.LIMITED_BROADCAST, Inet.PROTO_UDP, 64, 1, udp))
    }

    private fun arpRequest(from: ByteArray, fromIp: Int, targetIp: Int): ByteArray {
        val a = ByteArray(28)
        Inet.put16(a, 0, 1); Inet.put16(a, 2, 0x0800); a[4] = 6; a[5] = 4; Inet.put16(a, 6, 1)
        from.copyInto(a, 8); Inet.put32(a, 14, fromIp); Inet.put32(a, 24, targetIp)
        return Inet.ethernet(Inet.BROADCAST_MAC, from, Inet.ETH_ARP, a)
    }

    private fun arpReply(from: ByteArray, fromIp: Int, to: ByteArray, toIp: Int): ByteArray {
        val a = ByteArray(28)
        Inet.put16(a, 0, 1); Inet.put16(a, 2, 0x0800); a[4] = 6; a[5] = 4; Inet.put16(a, 6, 2)
        from.copyInto(a, 8); Inet.put32(a, 14, fromIp); to.copyInto(a, 18); Inet.put32(a, 24, toIp)
        return Inet.ethernet(to, from, Inet.ETH_ARP, a)
    }

    @Test
    fun `the internet checksum matches the textbook header`() {
        val h = hex("450000730000400040110000c0a80001c0a800c7")
        assertEquals(0xb861, Inet.checksum(h, 0, 20))
        Inet.put16(h, 10, 0xb861)
        assertEquals(0, Inet.checksum(h, 0, 20))
    }

    @Test
    fun `addresses and multicast mapping`() {
        assertEquals(Inet.ip("10.41.7.23"), 0x0a290717)
        assertEquals("10.41.7.23", Inet.ipString(0x0a290717))
        assertContentEquals(hex("01005e020301"), Inet.multicastMac(Inet.ip("239.2.3.1")))
        assertContentEquals(hex("01005e020301"), Inet.multicastMac(Inet.ip("239.130.3.1"))) // the 24th bit is dropped
        assertEquals(16, Inet.prefixOf(Inet.ip("255.255.0.0")))
        assertEquals(0xFFFF0000.toInt(), Inet.mask(16))
    }

    @Test
    fun `DHCP acquires an address, announces it, and renews halfway through the lease`() {
        val r = Rig(us)
        var configured: String? = null
        r.host.onConfigured = { configured = it }
        r.host.startDhcp()
        val discover = r.ipFrames(Inet.PROTO_UDP).single()
        assertContentEquals(Inet.BROADCAST_MAC, discover.copyOfRange(0, 6))
        assertContentEquals(us, discover.copyOfRange(6, 12))
        val d = udpPayload(discover)
        assertEquals(1, d[0].toInt()) // BOOTREQUEST
        assertContentEquals(us, d.copyOfRange(28, 34))
        assertEquals(0x63825363, Inet.i32(d, 236))
        assertEquals(53, d[240].toInt()); assertEquals(1, d[242].toInt()) // DHCPDISCOVER
        val xid = Inet.i32(d, 4)
        assertEquals(0x8000, Inet.u16(d, 10)) // asks for a broadcast reply

        // an offer for someone else's transaction is ignored; ours is answered with a REQUEST for that address
        r.host.onEthernet(dhcpReply(2, xid + 1, myIp, us))
        assertEquals(1, r.ipFrames(Inet.PROTO_UDP).size)
        r.host.onEthernet(dhcpReply(2, xid, myIp, us))
        val request = udpPayload(r.ipFrames(Inet.PROTO_UDP).last())
        assertEquals(3, request[242].toInt()) // DHCPREQUEST
        assertEquals(HostStack.DhcpState.REQUESTING, r.host.dhcpState)

        r.host.onEthernet(dhcpReply(5, xid, myIp, us, lease = 3600))
        assertEquals(HostStack.DhcpState.BOUND, r.host.dhcpState)
        assertEquals(myIp, r.host.ip); assertEquals(16, r.host.prefixLength); assertEquals(routerIp, r.host.gateway)
        assertNotNull(configured)
        val garp = r.ofType(Inet.ETH_ARP).last() // gratuitous ARP for our new address
        assertEquals(myIp, Inet.i32(garp, 14 + 14)); assertEquals(myIp, Inet.i32(garp, 14 + 24))

        // halfway through the lease it asks again, keeping its address
        r.now = 1_799_999
        r.host.tick()
        assertEquals(HostStack.DhcpState.BOUND, r.host.dhcpState) // not yet
        r.now = 1_800_000
        r.host.tick()
        assertEquals(HostStack.DhcpState.RENEWING, r.host.dhcpState)
        val renew = udpPayload(r.ipFrames(Inet.PROTO_UDP).last())
        assertEquals(myIp, Inet.i32(renew, 12)) // ciaddr
        val xid2 = Inet.i32(renew, 4)
        r.host.onEthernet(dhcpReply(5, xid2, myIp, us, lease = 3600))
        assertEquals(HostStack.DhcpState.BOUND, r.host.dhcpState)
        assertEquals(myIp, r.host.ip)
    }

    private fun Rig.tickFor(ms: Long, step: Long = 500) { var t = 0L; while (t < ms) { now += step; host.tick(); t += step } }

    private fun arpProbes(r: Rig) = r.ofType(Inet.ETH_ARP).filter { Inet.i32(it, 14 + 14) == 0 && Inet.i32(it, 14 + 24) != 0 }

    @Test
    fun `with no DHCP server the host takes an address of its own after probing it`() {
        val r = Rig(us)
        r.host.startDhcp()
        r.tickFor(19_000)
        assertFalse(r.host.configured, "it waits for DHCP first")
        assertTrue(arpProbes(r).isEmpty())
        r.tickFor(1_000)
        r.tickFor(4_000)
        assertTrue(r.host.configured)
        assertTrue(r.host.selfAssigned)
        val third = (r.host.ip shr 8) and 0xFF
        assertEquals(0x0a29, r.host.ip ushr 16, "10.41.x.x")
        assertTrue(third in 1..252, "a node-style address, clear of the base's 10.41.0.x and the 10.41.253-254.x nodes: ${Inet.ipString(r.host.ip)}")
        assertEquals(16, r.host.prefixLength)
        assertEquals(0, r.host.gateway)
        val probes = arpProbes(r)
        assertEquals(3, probes.size, "three ARP probes, nobody's address as the sender")
        assertTrue(probes.all { Inet.i32(it, 14 + 24) == r.host.ip })
        assertEquals(HostStack.DhcpState.SELECTING, r.host.dhcpState, "DHCP goes on asking in the background")
        assertEquals(HostStack.selfAddress(us), r.host.ip, "the same MAC always gets the same address")
    }

    @Test
    fun `the self-assigned address keeps clear of what the other nodes have announced`() {
        val natural = HostStack.selfAddress(us)
        val r = Rig(us)
        // a node announces our natural address, and another a DHCP pool that covers the one after it
        val first = PeerNode("aa:aa:aa:aa:aa:01", ip = Inet.ipString(natural))
        val next = HostStack.selfAddress(us, listOf(first))
        val offset = NodeAddressing.offsetOf(Inet.ipString(next))!!
        val pool = PeerNode("aa:aa:aa:aa:aa:02", dhcpStart = offset - 2, dhcpLimit = 16)
        r.host.neighbours = { listOf(first, pool) }
        r.host.startDhcp()
        r.tickFor(26_000)
        assertTrue(r.host.selfAssigned)
        val picked = NodeAddressing.offsetOf(Inet.ipString(r.host.ip))!!
        assertTrue(r.host.ip != natural, "not the address a peer holds")
        assertTrue(picked !in (offset - 2)..(offset - 2 + 15), "not inside the peer's pool: ${Inet.ipString(r.host.ip)}")
    }

    @Test
    fun `an address someone else holds is not taken`() {
        val r = Rig(us)
        val other = hex("0e0000000002")
        r.host.startDhcp()
        r.tickFor(21_000)
        val first = HostStack.selfAddress(us)
        assertFalse(r.host.configured, "still probing")
        r.host.onEthernet(arpReply(other, first, us, 0)) // another host answers for it
        r.tickFor(5_000)
        assertTrue(r.host.configured)
        assertTrue(r.host.ip != first, "moved on to the next candidate")
        assertEquals(HostStack.selfAddress(us, listOf(PeerNode("", ip = Inet.ipString(first)))), r.host.ip)
    }

    @Test
    fun `a DHCP lease replaces the self-assigned address`() {
        val r = Rig(us)
        r.host.startDhcp()
        val xid = Inet.i32(udpPayload(r.ipFrames(Inet.PROTO_UDP).first()), 4)
        r.tickFor(26_000)
        assertTrue(r.host.selfAssigned)
        val own = r.host.ip
        r.host.onEthernet(dhcpReply(2, xid, myIp, us)) // the base came back
        r.host.onEthernet(dhcpReply(5, xid, myIp, us))
        assertEquals(HostStack.DhcpState.BOUND, r.host.dhcpState)
        assertEquals(myIp, r.host.ip)
        assertTrue(own != myIp)
        assertFalse(r.host.selfAssigned)
        assertEquals(routerIp, r.host.gateway)
    }

    @Test
    fun `a DHCP server that answers in time is never second-guessed`() {
        val r = Rig(us)
        r.host.startDhcp()
        val xid = Inet.i32(udpPayload(r.ipFrames(Inet.PROTO_UDP).first()), 4)
        r.tickFor(5_000)
        r.host.onEthernet(dhcpReply(2, xid, myIp, us))
        r.host.onEthernet(dhcpReply(5, xid, myIp, us))
        r.tickFor(60_000)
        assertEquals(myIp, r.host.ip)
        assertFalse(r.host.selfAssigned)
        assertTrue(arpProbes(r).isEmpty(), "no probes were sent")
    }

    @Test
    fun `self-assigned addresses stay in the node range and off the network and broadcast addresses`() {
        val rnd = java.util.Random(11)
        repeat(2000) {
            val m = ByteArray(6).also { rnd.nextBytes(it) }
            val taken = ArrayList<PeerNode>()
            repeat(4) {
                val a = HostStack.selfAddress(m, taken)
                assertEquals(0x0a29, a ushr 16)
                assertTrue(((a shr 8) and 0xFF) in 1..252, "third octet: ${Inet.ipString(a)}")
                assertTrue((a and 0xFF) in 1..254, "fourth octet: ${Inet.ipString(a)}")
                assertTrue(taken.none { it.ip == Inet.ipString(a) }, "each attempt is a new address")
                taken += PeerNode("", ip = Inet.ipString(a))
            }
        }
    }

    @Test
    fun `DHCP keeps asking while nobody answers, and starts over after a refusal`() {
        val r = Rig(us)
        r.host.startDhcp()
        repeat(3) { r.now += 3_000; r.host.tick() }
        assertTrue(r.ipFrames(Inet.PROTO_UDP).size >= 3)
        assertFalse(r.host.configured)
        val xid = Inet.i32(udpPayload(r.ipFrames(Inet.PROTO_UDP).first()), 4)
        r.host.onEthernet(dhcpReply(2, xid, myIp, us))
        val xid2 = Inet.i32(udpPayload(r.ipFrames(Inet.PROTO_UDP).last()), 4)
        r.host.onEthernet(dhcpReply(6, xid2, 0, us)) // NAK
        assertEquals(HostStack.DhcpState.SELECTING, r.host.dhcpState)
        assertEquals(1, Inet.u8(udpPayload(r.ipFrames(Inet.PROTO_UDP).last()), 242))
    }

    @Test
    fun `a static address answers ARP and pings`() {
        val r = Rig(us)
        r.host.configureStatic(myIp, 16, routerIp)
        assertEquals(myIp, r.host.ip)
        r.sent.clear()

        r.host.onEthernet(arpRequest(router, routerIp, myIp))
        val reply = r.ofType(Inet.ETH_ARP).single()
        assertContentEquals(router, reply.copyOfRange(0, 6))
        assertEquals(2, Inet.u16(reply, 14 + 6))
        assertContentEquals(us, reply.copyOfRange(14 + 8, 14 + 14))

        r.sent.clear()
        r.host.onEthernet(arpRequest(router, routerIp, Inet.ip("10.41.9.9"))) // not us
        assertTrue(r.sent.isEmpty())

        // an echo request from the router (its MAC was learned from the ARP request)
        val echo = ByteArray(16).also { it[0] = 8; Inet.put16(it, 4, 0x1234); Inet.put16(it, 6, 1); it[8] = 0x55 }
        Inet.put16(echo, 2, Inet.checksum(echo, 0, echo.size))
        r.host.onEthernet(Inet.ethernet(us, router, Inet.ETH_IPV4, Inet.ipv4(routerIp, myIp, Inet.PROTO_ICMP, 64, 5, echo)))
        val pong = r.ipFrames(Inet.PROTO_ICMP).single()
        assertContentEquals(router, pong.copyOfRange(0, 6))
        assertEquals(0, Inet.checksum(pong, 14, 20)) // valid header
        val icmp = pong.copyOfRange(34, 34 + 16)
        assertEquals(0, icmp[0].toInt()); assertEquals(0, Inet.checksum(icmp, 0, 16))
        assertEquals(0x1234, Inet.u16(icmp, 4)); assertEquals(0x55, icmp[8].toInt())
        assertEquals(routerIp, Inet.i32(pong, 14 + 16))
    }

    @Test
    fun `ping resolves the next hop first and reports the round trip, or a timeout`() {
        val r = Rig(us)
        r.host.configureStatic(myIp, 16, routerIp)
        r.sent.clear()
        var rtt: Long? = -1
        r.host.ping(routerIp) { rtt = it }
        // the echo waits for the address resolution
        assertTrue(r.ipFrames(Inet.PROTO_ICMP).isEmpty())
        val req = r.ofType(Inet.ETH_ARP).single()
        assertEquals(1, Inet.u16(req, 14 + 6)); assertEquals(routerIp, Inet.i32(req, 14 + 24))

        r.now = 40
        r.host.onEthernet(arpReply(router, routerIp, us, myIp))
        val echo = r.ipFrames(Inet.PROTO_ICMP).single()
        assertContentEquals(router, echo.copyOfRange(0, 6))
        assertEquals(8, echo[34].toInt())

        r.now = 95
        val reply = echo.copyOfRange(34, echo.size).also { it[0] = 0; Inet.put16(it, 2, 0); Inet.put16(it, 2, Inet.checksum(it, 0, it.size)) }
        r.host.onEthernet(Inet.ethernet(us, router, Inet.ETH_IPV4, Inet.ipv4(routerIp, myIp, Inet.PROTO_ICMP, 64, 6, reply)))
        assertEquals(95L, rtt) // measured from the call, so the address resolution is included

        // no answer: reported after the timeout
        var second: Long? = -1
        r.host.ping(routerIp, timeoutMs = 1000) { second = it }
        r.now += 1001; r.host.tick()
        assertNull(second)
    }

    @Test
    fun `multicast UDP goes out with the group's link address, and joined groups are delivered`() {
        val r = Rig(us)
        r.host.configureStatic(myIp, 16, routerIp)
        val got = ArrayList<HostStack.Udp>()
        r.host.joinGroup(Inet.ip(Cot.SA_GROUP))
        r.host.listen(Cot.SA_PORT) { got += it }
        r.sent.clear()

        assertTrue(r.host.sendUdp(Inet.ip(Cot.SA_GROUP), Cot.SA_PORT, 40000, "x".toByteArray()))
        val f = r.ipFrames(Inet.PROTO_UDP).single()
        assertContentEquals(hex("01005e020301"), f.copyOfRange(0, 6))
        assertEquals(1, f[22].toInt()) // TTL 1: stays on the segment
        assertEquals(Inet.ip(Cot.SA_GROUP), Inet.i32(f, 14 + 16))
        assertEquals(0, Inet.checksum(f, 14, 20))

        val cot = Cot.ping("probe-1", Instant.parse("2026-11-23T12:00:00Z"))
        val udp = Inet.udp(Inet.ip("10.41.3.3"), Inet.ip(Cot.SA_GROUP), 4242, Cot.SA_PORT, cot)
        val frame = Inet.ethernet(hex("01005e020301"), router, Inet.ETH_IPV4, Inet.ipv4(Inet.ip("10.41.3.3"), Inet.ip(Cot.SA_GROUP), Inet.PROTO_UDP, 1, 2, udp))
        r.host.onEthernet(frame)
        val d = got.single()
        assertEquals(Inet.ip("10.41.3.3"), d.src); assertEquals(4242, d.srcPort)
        assertEquals("t-x-c-t", Cot.parse(d.payload)!!.type)

        // a group we did not join, and a port nobody listens on, are dropped
        got.clear()
        val other = Inet.udp(Inet.ip("10.41.3.3"), Inet.ip("239.9.9.9"), 1, Cot.SA_PORT, cot)
        r.host.onEthernet(Inet.ethernet(Inet.multicastMac(Inet.ip("239.9.9.9")), router, Inet.ETH_IPV4, Inet.ipv4(Inet.ip("10.41.3.3"), Inet.ip("239.9.9.9"), Inet.PROTO_UDP, 1, 3, other)))
        assertTrue(got.isEmpty())
    }

    private fun igmp(r: Rig) = r.ipFrames(Inet.PROTO_IGMP)

    @Test
    fun `joining a group announces it with IGMP once there is an address, answers queries, and leaves`() {
        val r = Rig(us)
        val sa = Inet.ip(Cot.SA_GROUP)
        r.host.joinGroup(sa) // before there is an address: nothing to say yet
        r.host.tick()
        assertTrue(igmp(r).isEmpty())

        r.host.configureStatic(myIp, 16, routerIp)
        r.now = 600; r.host.tick()
        r.now = 2000; r.host.tick()
        val reports = igmp(r)
        assertEquals(2, reports.size) // the unsolicited report is repeated once
        val f = reports.first()
        assertContentEquals(hex("01005e020301"), f.copyOfRange(0, 6)) // to the group itself
        assertEquals(0x46, f[14].toInt()) // IHL 6: the Router Alert option is there
        assertEquals(1, f[22].toInt()) // TTL 1
        assertEquals(0, Inet.checksum(f, 14, 24))
        val m = f.copyOfRange(14 + 24, f.size)
        assertEquals(0x16, m[0].toInt()); assertEquals(sa, Inet.i32(m, 4)); assertEquals(0, Inet.checksum(m, 0, 8))

        // a general query from the router is answered within its maximum response time
        r.sent.clear()
        val q = ByteArray(8).also { it[0] = 0x11; it[1] = 100 }.also { Inet.put16(it, 2, Inet.checksum(it, 0, 8)) }
        r.host.onEthernet(Inet.ethernet(hex("01005e000001"), router, Inet.ETH_IPV4, Inet.ipv4(routerIp, Inet.ALL_HOSTS, Inet.PROTO_IGMP, 1, 9, q, Inet.ROUTER_ALERT)))
        r.now += 10_001; r.host.tick()
        assertEquals(1, igmp(r).size)

        // leaving tells the routers
        r.sent.clear()
        r.host.leaveGroup(sa)
        val leave = igmp(r).single()
        assertContentEquals(hex("01005e000002"), leave.copyOfRange(0, 6))
        assertEquals(0x17, leave[14 + 24].toInt())
        assertEquals(sa, Inet.i32(leave, 14 + 24 + 4))
    }

    @Test
    fun `corrupt or fragmented packets are dropped`() {
        val r = Rig(us)
        r.host.configureStatic(myIp, 16, routerIp)
        val got = ArrayList<HostStack.Udp>()
        r.host.listen(9999) { got += it }
        val udp = Inet.udp(routerIp, myIp, 1, 9999, byteArrayOf(1, 2, 3))
        val good = Inet.ethernet(us, router, Inet.ETH_IPV4, Inet.ipv4(routerIp, myIp, Inet.PROTO_UDP, 64, 1, udp))
        r.host.onEthernet(good)
        assertEquals(1, got.size)

        val bad = good.copyOf().also { it[14 + 8] = 1 } // TTL changed: header checksum no longer adds up
        r.host.onEthernet(bad)
        val frag = good.copyOf().also { it[14 + 6] = 0x20; Inet.put16(it, 14 + 10, 0); Inet.put16(it, 14 + 10, Inet.checksum(it, 14, 20)) } // more fragments
        r.host.onEthernet(frag)
        assertEquals(1, got.size)
        assertTrue(r.host.describe().contains("rx.ip.badchecksum=1"))
        assertTrue(r.host.describe().contains("rx.ip.fragment.dropped=1"))
    }

    @Test
    fun `a TAK situational awareness event is recognised`() {
        val xml = """<?xml version="1.0"?><event version="2.0" uid="ANDROID-abc" type="a-f-G-U-C" how="m-g" time="t" start="t" stale="t">
            <point lat="38.8977" lon="-77.0365" hae="10.0" ce="9999999.0" le="9999999.0"/>
            <detail><contact callsign="Cyan 1" endpoint="*:-1:stcp"/><__group name="Cyan" role="Team Member"/></detail></event>"""
        val e = assertNotNull(Cot.parse(xml.toByteArray()))
        assertEquals("ANDROID-abc", e.uid); assertEquals("a-f-G-U-C", e.type); assertEquals("Cyan 1", e.callsign)
        assertEquals(38.8977, e.lat!!, 1e-9); assertEquals(-77.0365, e.lon!!, 1e-9)
        assertNull(Cot.parse("hello".toByteArray()))
        assertNull(Cot.parse("<event version=\"2.0\">".toByteArray())) // no uid
    }

    private fun tcpSyn(src: Int, dst: Int): ByteArray {
        val t = ByteArray(20)
        Inet.put16(t, 0, 40000); Inet.put16(t, 2, 80); t[12] = 0x50; t[13] = 0x02 // header length 5 words, SYN
        return Inet.ipv4(src, dst, 6, 64, 5, t)
    }

    private fun icmpEcho(type: Int, id: Int, seq: Int): ByteArray {
        val m = ByteArray(12)
        m[0] = type.toByte(); Inet.put16(m, 4, id); Inet.put16(m, 6, seq)
        Inet.put16(m, 2, Inet.checksum(m, 0, m.size))
        return m
    }

    private fun toUs(r: Rig, packet: ByteArray) = r.host.onEthernet(Inet.ethernet(us, router, Inet.ETH_IPV4, packet))

    @Test
    fun `packets the stack does not handle itself go to the bridge, whole`() {
        val r = Rig(us)
        r.host.configureStatic(myIp, 16, routerIp)
        val got = ArrayList<ByteArray>()
        r.host.ipSink = { got += it }

        val syn = tcpSyn(routerIp, myIp)
        toUs(r, syn)
        assertContentEquals(syn, got.single(), "TCP goes up untouched")

        val dns = Inet.ipv4(routerIp, myIp, Inet.PROTO_UDP, 64, 6, Inet.udp(routerIp, myIp, 53, 4000, byteArrayOf(1, 2)))
        toUs(r, dns)
        assertContentEquals(dns, got.last(), "UDP for a port nobody listens on goes up too")
        assertEquals(2, got.size)

        var heard = 0
        r.host.listen(4000) { heard++ }
        toUs(r, dns)
        assertEquals(1, heard, "a listener still gets its datagrams")
        assertEquals(2, got.size, "and the bridge does not see them")

        // an echo request is answered here, whatever the bridge is doing
        toUs(r, Inet.ipv4(routerIp, myIp, Inet.PROTO_ICMP, 64, 7, icmpEcho(8, 1, 1)))
        assertEquals(2, got.size)
        assertEquals(1, r.ipFrames(Inet.PROTO_ICMP).size)

        // an echo reply nobody here asked for belongs to the bridge's own ping
        val reply = Inet.ipv4(routerIp, myIp, Inet.PROTO_ICMP, 64, 8, icmpEcho(0, 0x1234, 3))
        toUs(r, reply)
        assertContentEquals(reply, got.last())

        // packets for other hosts and for groups we have not joined are not ours to hand on
        toUs(r, tcpSyn(routerIp, Inet.ip("10.41.8.8")))
        toUs(r, tcpSyn(routerIp, Inet.ip("239.2.3.1")))
        assertEquals(3, got.size)
    }

    @Test
    fun `a joined group's datagrams go to the bridge as well as to a listener, other groups to neither`() {
        val r = Rig(us)
        r.host.configureStatic(myIp, 16, routerIp)
        val sa = Inet.ip("239.2.3.1")
        r.host.joinGroup(sa)
        var heard = 0
        r.host.listen(6969) { heard++ }
        val got = ArrayList<ByteArray>()
        r.host.ipSink = { got += it }

        fun toGroup(group: Int): ByteArray {
            val pkt = Inet.ipv4(routerIp, group, Inet.PROTO_UDP, 1, 3, Inet.udp(routerIp, group, 4000, 6969, byteArrayOf(1, 2, 3)))
            r.host.onEthernet(Inet.ethernet(Inet.multicastMac(group), router, Inet.ETH_IPV4, pkt))
            return pkt
        }
        val pkt = toGroup(sa)
        assertEquals(1, heard, "the listener still hears it")
        assertContentEquals(pkt, got.single(), "and the bridge gets the whole packet")

        toGroup(Inet.ip("239.9.9.9"))
        assertEquals(1, heard)
        assertEquals(1, got.size, "a group nobody joined is not passed on")
    }

    @Test
    fun `a gateway override beats the router DHCP handed out, and clearing it goes back`() {
        val r = Rig(us)
        r.host.configureStatic(myIp, 16, routerIp)
        val baseIp = Inet.ip("10.41.0.1")
        val baseMac = hex("0e0000000099")
        val world = tcpSyn(myIp, Inet.ip("8.8.8.8"))

        r.host.gatewayOverride = baseIp
        assertTrue(r.host.sendPacket(world))
        assertEquals(baseIp, Inet.i32(r.ofType(Inet.ETH_ARP).last(), 14 + 24), "ARP is for the override, not the DHCP router")
        r.host.onEthernet(arpReply(baseMac, baseIp, us, myIp))
        assertContentEquals(baseMac, r.ipFrames(6).last().copyOfRange(0, 6))

        r.host.gatewayOverride = 0
        assertTrue(r.host.sendPacket(world))
        assertEquals(routerIp, Inet.i32(r.ofType(Inet.ETH_ARP).last(), 14 + 24), "back to the router DHCP gave")
    }

    @Test
    fun `a reply to the host's own ping stays here`() {
        val r = Rig(us)
        r.host.configureStatic(myIp, 16, routerIp)
        val got = ArrayList<ByteArray>()
        r.host.ipSink = { got += it }
        var rtt: Long? = null
        r.host.ping(routerIp) { rtt = it }
        r.host.onEthernet(arpReply(router, routerIp, us, myIp))
        val req = r.ipFrames(Inet.PROTO_ICMP).single()
        val id = Inet.u16(req, 14 + 20 + 4)
        val seq = Inet.u16(req, 14 + 20 + 6)
        r.now += 25
        toUs(r, Inet.ipv4(routerIp, myIp, Inet.PROTO_ICMP, 64, 9, icmpEcho(0, id, seq)))
        assertEquals(25L, rtt)
        assertTrue(got.isEmpty())
    }

    @Test
    fun `without a bridge unknown protocols are counted and dropped as before`() {
        val r = Rig(us)
        r.host.configureStatic(myIp, 16, routerIp)
        toUs(r, tcpSyn(routerIp, myIp))
        assertTrue(r.host.describe().contains("rx.ip.proto.6=1"))
    }

    @Test
    fun `the bridge sends with the next hop resolved here, and only from our own address`() {
        val r = Rig(us)
        r.host.configureStatic(myIp, 16, routerIp)
        val peerIp = Inet.ip("10.41.9.9")
        val peerMac = hex("0e0000000077")

        // on-link: ARP for the destination itself, then the packet goes out unchanged
        val onLink = tcpSyn(myIp, peerIp)
        assertTrue(r.host.sendPacket(onLink))
        assertEquals(0, r.ipFrames(6).size, "held while the address is resolved")
        assertEquals(peerIp, Inet.i32(r.ofType(Inet.ETH_ARP).last(), 14 + 24))
        r.host.onEthernet(arpReply(peerMac, peerIp, us, myIp))
        val f = r.ipFrames(6).single()
        assertContentEquals(peerMac, f.copyOfRange(0, 6))
        assertContentEquals(us, f.copyOfRange(6, 12))
        assertContentEquals(onLink, f.copyOfRange(14, f.size))

        // off-link: through the gateway
        val offLink = tcpSyn(myIp, Inet.ip("192.168.5.5"))
        assertTrue(r.host.sendPacket(offLink))
        assertEquals(routerIp, Inet.i32(r.ofType(Inet.ETH_ARP).last(), 14 + 24))
        r.host.onEthernet(arpReply(router, routerIp, us, myIp))
        assertContentEquals(router, r.ipFrames(6).last().copyOfRange(0, 6))

        // a packet from some other address, a short one, and one whose length field lies are refused
        assertFalse(r.host.sendPacket(tcpSyn(Inet.ip("10.41.1.1"), peerIp)))
        assertFalse(r.host.sendPacket(ByteArray(10)))
        assertFalse(r.host.sendPacket(onLink + byteArrayOf(0)))
        assertTrue(r.host.describe().contains("tx.bridge.badsource=1"))
        assertEquals(2, r.ipFrames(6).size)

        // and nothing goes out before there is an address
        val bare = Rig(us)
        assertFalse(bare.host.sendPacket(onLink))
    }
}
