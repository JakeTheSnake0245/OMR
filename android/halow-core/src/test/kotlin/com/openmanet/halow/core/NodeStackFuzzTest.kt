// SPDX-License-Identifier: GPL-2.0-or-later
package com.openmanet.halow.core

import com.openmanet.halow.core.TestProfiles.hex
import com.openmanet.halow.core.net.Inet
import com.openmanet.halow.core.net.Ipv6Host
import com.openmanet.halow.core.openmanet.Alfred
import com.openmanet.halow.core.openmanet.AlfredNode
import com.openmanet.halow.core.openmanet.AlfredRecord
import com.openmanet.halow.core.openmanet.NodeAddressing
import com.openmanet.halow.core.openmanet.NodeRecord
import com.openmanet.halow.core.openmanet.OpenManetRecords
import java.util.Random
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * The IPv6 and alfred code reads frames from other nodes on the mesh's main loop. Whatever arrives (a corrupted frame, a
 * newer node's odd record, an attacker's junk) must be dropped quietly: an exception there would count against the mesh loop
 * and could restart the mesh over and over. These feed it random and damaged input and require that nothing is thrown.
 */
class NodeStackFuzzTest {
    private val us = hex("2e395be46c76")
    private val peerMac = hex("ecb50aff8c22")
    private val peer = Ipv6Host.linkLocalOf(peerMac)

    private fun frame(dstMac: ByteArray, src: ByteArray, dst: ByteArray, next: Int, payload: ByteArray, hop: Int = 64, declared: Int = payload.size): ByteArray {
        val ip = ByteArray(40 + payload.size)
        ip[0] = 0x60
        Inet.put16(ip, 4, declared)
        ip[6] = next.toByte(); ip[7] = hop.toByte()
        src.copyInto(ip, 8); dst.copyInto(ip, 24)
        payload.copyInto(ip, 40)
        return Inet.ethernet(dstMac, peerMac, 0x86DD, ip)
    }

    private fun udp(src: ByteArray, dst: ByteArray, dport: Int, data: ByteArray): ByteArray {
        val u = ByteArray(8 + data.size)
        Inet.put16(u, 0, 0x4242); Inet.put16(u, 2, dport); Inet.put16(u, 4, u.size)
        data.copyInto(u, 8)
        var s = Ipv6Host.checksum(src, dst, 17, u, 0, u.size)
        if (s == 0) s = 0xFFFF
        Inet.put16(u, 6, s)
        return u
    }

    /** Valid-looking traffic that a mutation can start from. */
    private fun seeds(host: Ipv6Host): List<ByteArray> {
        val me = host.linkLocal
        val rec = AlfredRecord(peerMac, 102, 1, OpenManetRecords.encodeNode(NodeRecord("aa:bb:cc:dd:ee:ff", "node", "10.41.5.5", null, "100", "16")))
        val out = ArrayList<ByteArray>()
        out += frame(hex("333300000001"), peer, Ipv6Host.ALL_NODES, 17, udp(peer, Ipv6Host.ALL_NODES, Alfred.PORT, Alfred.encodeAnnounce()), 1)
        for (p in Alfred.encodePush(0x1234, listOf(rec))) out += frame(us, peer, me, 17, udp(peer, me, Alfred.PORT, p))
        val ns = ByteArray(32).also { it[0] = 135.toByte(); me.copyInto(it, 8); it[24] = 1; it[25] = 1; peerMac.copyInto(it, 26) }
        val d = Ipv6Host.solicitedNodeOf(me)
        Inet.put16(ns, 2, Ipv6Host.checksum(peer, d, 58, ns, 0, ns.size))
        out += frame(Ipv6Host.multicastMac(d), peer, d, 58, ns, 255)
        val frag = ByteArray(8 + 16).also { it[0] = 17; Inet.put16(it, 2, 1); Inet.put32(it, 4, 77) }
        out += frame(us, peer, me, 44, frag)
        out += frame(us, peer, me, 0, byteArrayOf(17, 0, 0, 0, 0, 0, 0, 0) + udp(peer, me, Alfred.PORT, Alfred.encodeAnnounce()))
        return out
    }

    @Test
    fun `random and damaged frames never throw out of the IPv6 stack or the alfred client`() {
        val rnd = Random(20261126)
        var now = 1_000_000L
        val sent = ArrayList<ByteArray>()
        val host = Ipv6Host(us, { sent.add(it); sent.clear(); true }, { now })
        val alfred = AlfredNode(host, us, { now }, random = Random(1))
        alfred.start()
        alfred.publishing = true
        alfred.identity = { NodeRecord(NodeAddressing.macText(us), "me", "10.41.9.9") }
        val seeds = seeds(host)
        repeat(60_000) { i ->
            val f: ByteArray = when (rnd.nextInt(4)) {
                0 -> ByteArray(rnd.nextInt(200)).also { rnd.nextBytes(it) } // pure noise
                1 -> { // noise behind a plausible Ethernet + IPv6 header
                    val body = ByteArray(rnd.nextInt(120)).also { rnd.nextBytes(it) }
                    frame(if (rnd.nextBoolean()) us else hex("333300000001"), peer, if (rnd.nextBoolean()) host.linkLocal else Ipv6Host.ALL_NODES,
                        listOf(0, 17, 44, 58, 60, rnd.nextInt(256)).random(rnd), body, listOf(1, 64, 255).random(rnd), rnd.nextInt(300))
                }
                2 -> seeds[rnd.nextInt(seeds.size)].copyOf().also { s -> repeat(1 + rnd.nextInt(4)) { if (s.size > 14) s[14 + rnd.nextInt(s.size - 14)] = rnd.nextInt(256).toByte() } }
                else -> { val s = seeds[rnd.nextInt(seeds.size)]; s.copyOf(rnd.nextInt(s.size + 1)) } // cut short anywhere
            }
            host.onFrame(f)
            if (i % 50 == 0) { now += 1_000; host.tick(); alfred.tick() }
        }
        // reaching here without an exception is the test; these make sure the input really got into the parsing paths
        assertTrue(host.counter("rx.v6") > 1_000, "IPv6 frames accepted: ${host.counter("rx.v6")}")
        assertTrue(host.counter("rx.udp6") > 100, "UDP datagrams delivered: ${host.counter("rx.udp6")}")
        assertTrue(host.counter("rx.v6.frag.done") + host.counter("rx.v6.frag.drop") > 0, "fragments were exercised")
        assertTrue(alfred.counter("rx.announce") + alfred.counter("rx.bad") > 100, alfred.describe())
    }

    @Test
    fun `random and mutated alfred packets and node records are refused or read, never thrown`() {
        val rnd = Random(7)
        val good = Alfred.encodePush(9, listOf(AlfredRecord(peerMac, 102, 1, OpenManetRecords.encodeNode(NodeRecord("aa:bb:cc:dd:ee:ff", "n", "10.41.1.1")))))
        repeat(80_000) {
            val b = when (rnd.nextInt(3)) {
                0 -> ByteArray(rnd.nextInt(120)).also { rnd.nextBytes(it) }
                1 -> good[rnd.nextInt(good.size)].copyOf().also { s -> repeat(1 + rnd.nextInt(5)) { if (s.isNotEmpty()) s[rnd.nextInt(s.size)] = rnd.nextInt(256).toByte() } }
                else -> good[0].copyOf(rnd.nextInt(good[0].size + 1))
            }
            Alfred.parse(b)
            Alfred.parse(b, rnd.nextInt(b.size + 1), rnd.nextInt(b.size + 2)) // offsets and lengths that may not fit
            OpenManetRecords.decodeNode(b)
            OpenManetRecords.decodeGateway(b)
            NodeAddressing.parseMac(String(b, Charsets.ISO_8859_1))
        }
        assertTrue(true)
    }

    private fun <T> List<T>.random(rnd: Random): T = this[rnd.nextInt(size)]
}
