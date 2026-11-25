// SPDX-License-Identifier: GPL-2.0-or-later
package com.openmanet.halow.core.openmanet

/**
 * What another node's record says about it, as far as choosing an address goes: its MAC (text, "aa:bb:cc:dd:ee:ff"),
 * the IPv4 address it announces, and the DHCP pool it hands out (start as an offset from 10.41.0.0, and how many
 * addresses), if it serves one. A node that serves no pool leaves both out ([dhcpStart] and [dhcpLimit] null).
 */
data class PeerNode(
    val mac: String,
    val hostname: String = "",
    val ip: String = "",
    val dhcpStart: Int? = null,
    val dhcpLimit: Int? = null,
)

/**
 * How an OpenMANET node picks its own mesh address, so that a phone running the stack takes the address a node would,
 * from its MAC and what the other nodes announce, without asking anybody. Written from the documented behaviour of
 * openmanetd (its address reservation, merged 7 Nov 2026), not copied from it; the numbers below are what makes two
 * implementations agree.
 *
 *  - A point (non-gateway) node's address is in 10.41.1.1 to 10.41.252.254: third octet 1..252, fourth 1..254. The third
 *    octet 0 is for gateways; 253 and 254 are never handed out automatically (253 and 254 are safe for hand-assigned
 *    addresses, and a freshly flashed node sits at 10.41.254.1).
 *  - The MAC is hashed (FNV-1a, 32 bit, over the six bytes) to a slot, modulo 252 x 254 = 64,008. Slot s is
 *    10.41.(1 + s / 254).(1 + s % 254): the fourth octet runs first, then the third.
 *  - From that slot the search steps forward (wrapping) past any address a peer announces and any address inside a
 *    peer's DHCP pool, and takes the first free one.
 *  - If two nodes hold the same address, the one with the lower MAC (compared as lower-case text) keeps it and the other
 *    picks again.
 *  - A node's own DHCP pool is [DEFAULT_POOL_LIMIT] addresses: a block chosen from FNV-1a over the MAC followed by the
 *    word "dhcp", in blocks that never cross a .0 or .255.
 */
object NodeAddressing {
    private const val FIRST_THIRD = 1
    private const val THIRDS = 252
    private const val FOURTHS = 254
    private const val SLOTS = THIRDS * FOURTHS // 64,008

    /** Addresses in a node's DHCP pool (openmanetd's default). */
    const val DEFAULT_POOL_LIMIT = 16

    private val DHCP_SALT = "dhcp".toByteArray(Charsets.US_ASCII)

    /** FNV-1a, 32 bit, over the concatenation of [parts], as an unsigned value. */
    fun fnv1a32(vararg parts: ByteArray): Long {
        var h = 0x811C9DC5.toInt()
        for (part in parts) for (b in part) {
            h = h xor (b.toInt() and 0xFF)
            h *= 0x01000193
        }
        return h.toLong() and 0xFFFFFFFFL
    }

    private fun slotOf(mac: ByteArray, salt: ByteArray = ByteArray(0)): Int = (fnv1a32(mac, salt) % SLOTS).toInt()

    /** The address of [slot]: 10.41.(1 + slot / 254).(1 + slot % 254). */
    internal fun slotIp(slot: Int): String = "10.41.${FIRST_THIRD + slot / FOURTHS}.${1 + slot % FOURTHS}"

    private fun slotOffset(slot: Int): Int = (FIRST_THIRD + slot / FOURTHS) * 256 + 1 + slot % FOURTHS

    /** An address's offset from 10.41.0.0, or null if it is not in 10.41.0.0/16 (or not an IPv4 address). */
    fun offsetOf(ip: String): Int? {
        val p = ip.split('.')
        if (p.size != 4) return null
        val o = p.map { it.toIntOrNull() ?: return null }
        if (o.any { it !in 0..255 } || o[0] != 10 || o[1] != 41) return null
        return o[2] * 256 + o[3]
    }

    private class Pool(val first: Int, val last: Int)

    private fun poolsOf(peers: List<PeerNode>): List<Pool> =
        peers.mapNotNull { n ->
            val s = n.dhcpStart
            val l = n.dhcpLimit
            if (s != null && l != null && s > 0 && l > 0) Pool(s, s + l - 1) else null
        }

    /**
     * The address a point node with hardware address [mac] (six bytes) takes, given the other nodes' records, or null if
     * the whole range is taken.
     */
    fun staticIpFor(mac: ByteArray, peers: List<PeerNode>): String? {
        require(mac.size == 6) { "a MAC is six bytes" }
        val reserved = peers.mapNotNull { it.ip.takeIf { ip -> ip.isNotEmpty() } }.toHashSet()
        val pools = poolsOf(peers)
        val start = slotOf(mac)
        for (i in 0 until SLOTS) {
            val slot = (start + i) % SLOTS
            val ip = slotIp(slot)
            if (ip in reserved) continue
            val off = slotOffset(slot)
            if (pools.any { off in it.first..it.last }) continue
            return ip
        }
        return null
    }

    /**
     * Where a point node's own DHCP pool of [limit] addresses would start, as an offset from 10.41.0.0 (the form dnsmasq's
     * `start` takes), given the other nodes' records and the node's own address [ownIp]. Null if there is none free or
     * [limit] is not a size that fits.
     */
    fun dhcpStartFor(mac: ByteArray, peers: List<PeerNode>, ownIp: String, limit: Int = DEFAULT_POOL_LIMIT): Int? {
        require(mac.size == 6) { "a MAC is six bytes" }
        if (limit <= 0) return null
        val perThird = FOURTHS / limit
        if (perThird == 0) return null
        val pools = poolsOf(peers)
        val taken = ArrayList<Int>(peers.size + 1)
        peers.forEach { n -> offsetOf(n.ip)?.let { taken += it } }
        offsetOf(ownIp)?.let { taken += it }
        val blocks = THIRDS * perThird
        val start = slotOf(mac, DHCP_SALT) % blocks
        for (i in 0 until blocks) {
            val b = (start + i) % blocks
            val first = (FIRST_THIRD + b / perThird) * 256 + 1 + (b % perThird) * limit
            val last = first + limit - 1
            val blocked = pools.any { first <= it.last && it.first <= last } || taken.any { it in first..last }
            if (!blocked) return first
        }
        return null
    }

    /**
     * True if this node must pick a new address because a peer announces the one it holds: the node with the lower MAC
     * keeps it, so this node gives it up when any conflicting peer's MAC is lower than its own. [conflicting] are the peers
     * announcing this node's address.
     */
    fun yieldsAddress(ownMac: String, conflicting: List<PeerNode>): Boolean {
        val own = ownMac.lowercase()
        return conflicting.any { it.mac.isNotEmpty() && it.mac.lowercase() < own }
    }

    /** "aa:bb:cc:dd:ee:ff" as six bytes, or null if it is not one. */
    fun parseMac(text: String): ByteArray? {
        val p = text.split(':', '-')
        if (p.size != 6) return null
        val out = ByteArray(6)
        for (i in 0 until 6) out[i] = (p[i].toIntOrNull(16) ?: return null).also { if (it !in 0..255) return null }.toByte()
        return out
    }

    fun macText(mac: ByteArray): String = mac.joinToString(":") { "%02x".format(it.toInt() and 0xFF) }
}
