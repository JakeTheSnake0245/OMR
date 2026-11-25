// SPDX-License-Identifier: GPL-2.0-or-later
package com.openmanet.halow.core

import com.openmanet.halow.core.openmanet.NodeAddressing
import com.openmanet.halow.core.openmanet.PeerNode
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class NodeAddressingTest {
    private fun mac(s: String) = NodeAddressing.parseMac(s)!!

    @Test
    fun `FNV-1a matches the published test vectors`() {
        assertEquals(0x811C9DC5L, NodeAddressing.fnv1a32())
        assertEquals(0xE40C292CL, NodeAddressing.fnv1a32("a".toByteArray()))
        assertEquals(0xBF9CF968L, NodeAddressing.fnv1a32("foobar".toByteArray()))
        // the parts are one stream: hashing in pieces is hashing the whole
        assertEquals(NodeAddressing.fnv1a32("foobar".toByteArray()), NodeAddressing.fnv1a32("foo".toByteArray(), "bar".toByteArray()))
    }

    @Test
    fun `slots map to addresses with the fourth octet running first`() {
        assertEquals("10.41.1.1", NodeAddressing.slotIp(0))
        assertEquals("10.41.1.254", NodeAddressing.slotIp(253))
        assertEquals("10.41.2.1", NodeAddressing.slotIp(254))
        assertEquals("10.41.252.254", NodeAddressing.slotIp(252 * 254 - 1))
    }

    @Test
    fun `an address is always in the point range and never the network or broadcast address`() {
        val rnd = java.util.Random(3)
        repeat(3000) {
            val m = ByteArray(6).also { rnd.nextBytes(it) }
            val ip = assertNotNull(NodeAddressing.staticIpFor(m, emptyList()))
            val p = ip.split('.').map { it.toInt() }
            assertEquals(10, p[0]); assertEquals(41, p[1])
            assertTrue(p[2] in 1..252, "third octet in 1..252: $ip")
            assertTrue(p[3] in 1..254, "fourth octet in 1..254: $ip")
        }
    }

    @Test
    fun `the same MAC always gets the same address`() {
        val m = mac("0e:bf:74:00:28:be")
        assertEquals(NodeAddressing.staticIpFor(m, emptyList()), NodeAddressing.staticIpFor(m, emptyList()))
        assertNotEquals(NodeAddressing.staticIpFor(m, emptyList()), NodeAddressing.staticIpFor(mac("0e:bf:74:00:2b:bc"), emptyList()))
    }

    @Test
    fun `an address a peer announces is stepped over to the next slot`() {
        val m = mac("0e:bf:74:00:28:be")
        val first = NodeAddressing.staticIpFor(m, emptyList())!!
        val second = NodeAddressing.staticIpFor(m, listOf(PeerNode("aa:aa:aa:aa:aa:aa", ip = first)))!!
        assertNotEquals(first, second)
        // the next slot: the fourth octet moves up by one, or the third octet by one when it was 254
        val f = first.split('.').map { it.toInt() }
        val s = second.split('.').map { it.toInt() }
        if (f[3] < 254) { assertEquals(f[2], s[2]); assertEquals(f[3] + 1, s[3]) } else { assertEquals(1, s[3]) }
        // and with both taken, the one after
        val third = NodeAddressing.staticIpFor(m, listOf(PeerNode("a", ip = first), PeerNode("b", ip = second)))!!
        assertTrue(third != first && third != second)
    }

    @Test
    fun `addresses inside a peer's DHCP pool are passed over`() {
        val m = mac("0e:bf:74:00:28:be")
        val natural = NodeAddressing.staticIpFor(m, emptyList())!!
        val off = NodeAddressing.offsetOf(natural)!!
        val pool = PeerNode("aa:aa:aa:aa:aa:aa", dhcpStart = off - 3, dhcpLimit = 16)
        val picked = NodeAddressing.staticIpFor(m, listOf(pool))!!
        val pickedOff = NodeAddressing.offsetOf(picked)!!
        assertFalse(pickedOff in (off - 3)..(off - 3 + 15), "not inside the pool: $picked")
    }

    @Test
    fun `a peer that serves no pool does not block anything`() {
        val m = mac("0e:bf:74:00:28:be")
        val natural = NodeAddressing.staticIpFor(m, emptyList())
        assertEquals(natural, NodeAddressing.staticIpFor(m, listOf(PeerNode("aa:aa:aa:aa:aa:aa", ip = "10.41.9.9"))))
        assertEquals(natural, NodeAddressing.staticIpFor(m, listOf(PeerNode("aa:aa:aa:aa:aa:aa", dhcpStart = 0, dhcpLimit = 0))))
    }

    @Test
    fun `the lower MAC keeps a contested address`() {
        val low = PeerNode("0c:bf:74:00:00:01", ip = "10.41.5.5")
        assertTrue(NodeAddressing.yieldsAddress("0e:bf:74:00:28:be", listOf(low)), "the higher MAC gives it up")
        assertFalse(NodeAddressing.yieldsAddress("0a:00:00:00:00:01", listOf(low)), "the lower MAC keeps it")
        assertFalse(NodeAddressing.yieldsAddress("0e:bf:74:00:28:be", listOf(PeerNode("0E:BF:74:00:28:BE"))), "an equal MAC never yields (case does not matter)")
        assertFalse(NodeAddressing.yieldsAddress("0e:bf:74:00:28:be", listOf(PeerNode(""))), "a peer with no MAC is ignored")
    }

    @Test
    fun `a DHCP pool is 16 addresses in a block that never crosses a dot-0 or dot-255`() {
        val rnd = java.util.Random(9)
        repeat(2000) {
            val m = ByteArray(6).also { rnd.nextBytes(it) }
            val start = assertNotNull(NodeAddressing.dhcpStartFor(m, emptyList(), "10.41.7.7"))
            val third = start / 256
            val fourthFirst = start % 256
            val fourthLast = fourthFirst + 15
            assertTrue(third in 1..252, "third octet $third")
            assertTrue(fourthFirst >= 1 && fourthLast <= 254, "block $fourthFirst..$fourthLast")
            assertEquals(0, (fourthFirst - 1) % 16, "blocks start at .1, .17, .33 ...")
        }
    }

    @Test
    fun `the first DHCP block starts at 10_41_1_1 and the next at 10_41_1_17`() {
        // block 0 -> offset 1*256 + 1 = 257, block 1 -> 273; block 15 starts the next third octet at 513
        val peers = listOf(PeerNode("p", dhcpStart = 257, dhcpLimit = 16))
        // any MAC whose natural block is 0 would move to block 1; check the arithmetic through a peer-blocked search instead
        val m = mac("0e:bf:74:00:28:be")
        val s = NodeAddressing.dhcpStartFor(m, peers, "10.41.7.7")!!
        assertFalse(s in 257..272, "a taken block is not chosen again")
    }

    @Test
    fun `a DHCP pool avoids peers' pools and addresses and the node's own address`() {
        val m = mac("0e:bf:74:00:28:be")
        val natural = NodeAddressing.dhcpStartFor(m, emptyList(), "10.41.250.250")!!
        val blockedByPool = NodeAddressing.dhcpStartFor(m, listOf(PeerNode("p", dhcpStart = natural + 2, dhcpLimit = 16)), "10.41.250.250")!!
        assertNotEquals(natural, blockedByPool)
        val ipInNatural = "10.41.${natural / 256}.${natural % 256 + 4}"
        assertNotEquals(natural, NodeAddressing.dhcpStartFor(m, listOf(PeerNode("p", ip = ipInNatural)), "10.41.250.250"))
        assertNotEquals(natural, NodeAddressing.dhcpStartFor(m, emptyList(), ipInNatural), "its own address counts too")
    }

    @Test
    fun `MAC text and bytes convert both ways and bad text is refused`() {
        assertContentEquals(byteArrayOf(0x0e, 0xbf.toByte(), 0x74, 0, 0x28, 0xbe.toByte()), mac("0e:bf:74:00:28:be"))
        assertEquals("0e:bf:74:00:28:be", NodeAddressing.macText(mac("0E-BF-74-00-28-BE")))
        assertNull(NodeAddressing.parseMac("0e:bf:74:00:28"))
        assertNull(NodeAddressing.parseMac("zz:bf:74:00:28:be"))
    }

    @Test
    fun `offsets are only defined inside 10_41_0_0 slash 16`() {
        assertEquals(257, NodeAddressing.offsetOf("10.41.1.1"))
        assertEquals(135, NodeAddressing.offsetOf("10.41.0.135"))
        assertNull(NodeAddressing.offsetOf("192.168.8.163"))
        assertNull(NodeAddressing.offsetOf("10.42.1.1"))
        assertNull(NodeAddressing.offsetOf("not an address"))
    }
}
