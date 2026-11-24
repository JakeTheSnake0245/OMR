// SPDX-License-Identifier: GPL-2.0-or-later
package com.openmanet.halow.core

import com.openmanet.halow.core.TestProfiles.hex
import com.openmanet.halow.core.net.HostStack
import com.openmanet.halow.core.net.Inet
import com.openmanet.halow.core.net.Lease
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The lease kept between runs: what is written, what is read back, and what the host does with it. */
class LeaseRestoreTest {
    private val us = hex("0e0000000001")
    private val router = hex("ecb50aff8c22")
    private val routerIp = Inet.ip("10.41.0.1")
    private val myIp = Inet.ip("10.41.0.135")

    private class Rig(mac: ByteArray) {
        var now = 1_000_000L
        val sent = ArrayList<ByteArray>()
        val host = HostStack(mac, { sent += it; true }, { now }, java.util.Random(7))
        fun udpFrames() = sent.filter { Inet.u16(it, 12) == Inet.ETH_IPV4 && Inet.u8(it, 23) == Inet.PROTO_UDP }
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

    private fun lease(acquiredAt: Long, seconds: Long = 43_200, via: Boolean = true) =
        Lease(myIp, 16, routerIp, routerIp, routerIp, seconds, acquiredAt, network = "profile-1", viaGateway = via)

    // --- the file form ---------------------------------------------------------------------------------------

    @Test
    fun `a lease survives being written and read back`() {
        val l = lease(1_763_946_000_000)
        assertEquals(l, Lease.decode(l.encode()))
        val other = Lease(Inet.ip("10.41.0.151"), 24, Inet.ip("10.41.254.113"), 0, Inet.ip("10.41.254.113"), 600, 5, "net", false)
        assertEquals(other, Lease.decode(other.encode()))
    }

    @Test
    fun `anything that is not a sane lease is refused, never thrown`() {
        for (bad in listOf(
            "", "garbage", "openroute-lease-2\nip=10.0.0.1", "openroute-lease-1",
            "openroute-lease-1\nip=0.0.0.0\nprefix=16\nrouter=10.0.0.1\ndns=0.0.0.0\nserver=10.0.0.1\nseconds=100\nacquired=1",
            "openroute-lease-1\nip=10.0.0.5\nprefix=99\nrouter=10.0.0.1\ndns=0.0.0.0\nserver=10.0.0.1\nseconds=100\nacquired=1",
            "openroute-lease-1\nip=10.0.0.5\nprefix=16\nrouter=10.0.0.1\ndns=0.0.0.0\nserver=10.0.0.1\nseconds=-5\nacquired=1",
            "openroute-lease-1\nip=10.0.0.5\nprefix=16\nrouter=10.0.0.1\ndns=0.0.0.0\nserver=10.0.0.1\nseconds=notanumber\nacquired=1",
            "openroute-lease-1\nip=not.an.ip\nprefix=16\nrouter=10.0.0.1\ndns=0.0.0.0\nserver=10.0.0.1\nseconds=100\nacquired=1",
        )) assertNull(Lease.decode(bad), "accepted: $bad")
    }

    @Test
    fun `a lease knows how much of it is left`() {
        val l = lease(acquiredAt = 1_000, seconds = 60)
        assertEquals(60_000, l.remainingMs(1_000))
        assertEquals(1, l.remainingMs(60_999))
        assertTrue(l.remainingMs(61_000) <= 0)
    }

    // --- the host ---------------------------------------------------------------------------------------------

    @Test
    fun `a granted lease is handed to the app, and so is a renewal`() {
        val r = Rig(us)
        val got = ArrayList<Lease>()
        r.host.onLease = { got += it }
        r.host.startDhcp()
        val xid = Inet.i32(udpPayload(r.udpFrames().single()), 4)
        r.host.onEthernet(dhcpReply(2, xid, myIp, us))
        r.host.onEthernet(dhcpReply(5, xid, myIp, us, lease = 43_200))
        val l = got.single()
        assertEquals(myIp, l.ip); assertEquals(16, l.prefix); assertEquals(routerIp, l.router); assertEquals(routerIp, l.dns)
        assertEquals(routerIp, l.server); assertEquals(43_200, l.seconds); assertEquals(r.now, l.acquiredAtMs)

        r.now += 21_600_000 // half the lease later
        r.host.tick()
        val xid2 = Inet.i32(udpPayload(r.udpFrames().last()), 4)
        r.host.onEthernet(dhcpReply(5, xid2, myIp, us, lease = 43_200))
        assertEquals(2, got.size, "a renewal refreshes the kept lease")
        assertEquals(r.now, got.last().acquiredAtMs)
    }

    @Test
    fun `a kept lease gives the old address back at once and asks the server to confirm it`() {
        val r = Rig(us)
        var configured: String? = null
        r.host.onConfigured = { configured = it }
        assertTrue(r.host.restoreLease(lease(acquiredAt = r.now - 3_600_000)))
        assertEquals(myIp, r.host.ip); assertEquals(16, r.host.prefixLength); assertEquals(routerIp, r.host.gateway)
        assertNotNull(configured)
        assertTrue(configured!!.contains("restored"))

        // the confirmation is a renewal request carrying our address as ciaddr
        val req = udpPayload(r.udpFrames().single())
        assertEquals(3, Inet.u8(req, 242)) // DHCPREQUEST
        assertEquals(myIp, Inet.i32(req, 12))
        assertEquals(HostStack.DhcpState.RENEWING, r.host.dhcpState)

        // an ACK keeps it
        r.host.onEthernet(dhcpReply(5, Inet.i32(req, 4), myIp, us, lease = 43_200))
        assertEquals(HostStack.DhcpState.BOUND, r.host.dhcpState)
        assertEquals(myIp, r.host.ip)
    }

    @Test
    fun `the old address keeps working while nobody answers, and is given up when the lease runs out`() {
        val r = Rig(us)
        val l = lease(acquiredAt = r.now - 43_000_000, seconds = 43_200) // 200 s left
        assertTrue(r.host.restoreLease(l))
        r.now += 100_000; r.host.tick()
        assertEquals(myIp, r.host.ip, "no answer yet: the address is still ours")
        assertTrue(r.udpFrames().size >= 2, "it keeps asking")

        r.now += 101_000; r.host.tick() // past the end of the lease
        assertEquals(HostStack.DhcpState.SELECTING, r.host.dhcpState)
        assertFalse(r.host.configured, "an expired lease is not used any more")
    }

    @Test
    fun `a refusal means this is another network so the old address goes and a discovery starts`() {
        val r = Rig(us)
        r.host.restoreLease(lease(acquiredAt = r.now - 1_000))
        val xid = Inet.i32(udpPayload(r.udpFrames().single()), 4)
        r.host.onEthernet(dhcpReply(6, xid, 0, us)) // NAK
        assertFalse(r.host.configured)
        assertEquals(HostStack.DhcpState.SELECTING, r.host.dhcpState)
        assertEquals(1, Inet.u8(udpPayload(r.udpFrames().last()), 242)) // DHCPDISCOVER
    }

    @Test
    fun `an expired lease or an address already in use is not restored`() {
        val r = Rig(us)
        assertFalse(r.host.restoreLease(lease(acquiredAt = r.now - 44_000_000, seconds = 43_200)))
        assertFalse(r.host.configured)
        assertTrue(r.udpFrames().isEmpty(), "nothing is sent for a lease that cannot be used")

        r.host.configureStatic(Inet.ip("10.41.9.9"), 16)
        assertFalse(r.host.restoreLease(lease(acquiredAt = r.now)), "a host that has an address keeps it")
        assertEquals(Inet.ip("10.41.9.9"), r.host.ip)
    }

    @Test
    fun `asking again through the gateway keeps the address in use until the answer comes`() {
        val r = Rig(us)
        r.host.startDhcp()
        val xid = Inet.i32(udpPayload(r.udpFrames().single()), 4)
        r.host.onEthernet(dhcpReply(2, xid, myIp, us))
        r.host.onEthernet(dhcpReply(5, xid, myIp, us))
        assertEquals(HostStack.DhcpState.BOUND, r.host.dhcpState)

        r.host.rediscover()
        assertEquals(HostStack.DhcpState.SELECTING, r.host.dhcpState)
        assertEquals(myIp, r.host.ip, "the old address stays in use while the answer is awaited")
        val d = udpPayload(r.udpFrames().last())
        assertEquals(1, Inet.u8(d, 242)) // DHCPDISCOVER

        // another address from the gateway's server replaces it when its ACK arrives
        val newIp = Inet.ip("10.41.0.140")
        val xid2 = Inet.i32(d, 4)
        r.host.onEthernet(dhcpReply(2, xid2, newIp, us))
        r.host.onEthernet(dhcpReply(5, xid2, newIp, us))
        assertEquals(newIp, r.host.ip)
        assertEquals(HostStack.DhcpState.BOUND, r.host.dhcpState)
    }

    @Test
    fun `rediscover does nothing unless the host is bound`() {
        val r = Rig(us)
        r.host.rediscover()
        assertEquals(HostStack.DhcpState.OFF, r.host.dhcpState)
        assertTrue(r.udpFrames().isEmpty())
        assertContentEquals(us, us) // keep the helper import honest
    }
}
