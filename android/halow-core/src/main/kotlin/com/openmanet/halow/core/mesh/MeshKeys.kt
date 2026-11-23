// SPDX-License-Identifier: GPL-2.0-or-later
package com.openmanet.halow.core.mesh

import java.util.concurrent.ConcurrentHashMap

/**
 * The keys wpa_supplicant installs through the driver's set_key, as mac80211 would hold them for a mesh interface:
 *
 *  - a pairwise key (MTK) per peer, for unicast frames in both directions (key id 0),
 *  - the peer's group key (MGTK), for group frames *from* that peer,
 *  - our own group key, for group frames *to* all peers (key id 1),
 *  - management group keys (IGTK, BIP) — held so wpa_supplicant's installs are accepted, not yet used.
 *
 * Key material is never logged. Each key owns its packet-number state: a transmit counter, and per-TID receive
 * counters that implement replay protection (a frame is accepted only if its PN is above the last accepted one).
 */
class MeshKeys {
    /** A CCMP temporal key with its PN state. [rxStart] is the receive replay counter to begin from (the key RSC). */
    class CcmpKey(val tk: ByteArray, val keyId: Int, txStart: Long = 0, rxStart: Long = 0) {
        private var tx = txStart
        private val rx = LongArray(RX_COUNTERS) { rxStart }

        /** The next PN to put on a frame; the counter only ever goes up. */
        @Synchronized
        fun nextTxPn(): Long {
            check(tx < Ccmp.MAX_PN) { "PN space exhausted: the key must be replaced" }
            return ++tx
        }

        /** The PN of the most recent frame sent (what wpa_supplicant reads as the key's sequence counter). */
        @Synchronized fun lastTxPn(): Long = tx

        /** Replay check, to be called only after the MIC verified: true if [pn] is new for [tid]. */
        @Synchronized
        fun acceptRx(tid: Int, pn: Long): Boolean {
            val i = tid.coerceIn(0, RX_COUNTERS - 1)
            if (pn <= rx[i]) return false
            rx[i] = pn
            return true
        }

        @Synchronized fun lastRxPn(tid: Int): Long = rx[tid.coerceIn(0, RX_COUNTERS - 1)]
    }

    /** A BIP management group key; not applied to frames yet. */
    class MgmtKey(val alg: Int, val keyId: Int, val key: ByteArray)

    private val pairwise = ConcurrentHashMap<String, CcmpKey>()
    private val peerGroup = ConcurrentHashMap<String, ConcurrentHashMap<Int, CcmpKey>>()
    private val peerMgmt = ConcurrentHashMap<String, ConcurrentHashMap<Int, MgmtKey>>()
    @Volatile private var ownGroupKey: CcmpKey? = null
    @Volatile private var ownMgmtKey: MgmtKey? = null

    fun pairwise(peer: ByteArray): CcmpKey? = pairwise[mac(peer)]

    fun peerGroup(peer: ByteArray, keyId: Int): CcmpKey? = peerGroup[mac(peer)]?.get(keyId)

    fun ownGroup(): CcmpKey? = ownGroupKey

    val hasMgmtKeys: Boolean
        get() = ownMgmtKey != null || peerMgmt.isNotEmpty()

    /** What [install] did, for the log: key *kinds* and indices only. */
    fun install(
        alg: Int,
        addr: ByteArray?,
        keyIdx: Int,
        flags: Int,
        seq: ByteArray,
        key: ByteArray,
    ): String {
        val group = addr == null || addr.all { it == 0xFF.toByte() } || addr.all { it == 0.toByte() }
        val rsc = pn(seq)
        if (alg == ALG_NONE) {
            when {
                group -> {
                    if (ownGroupKey?.keyId == keyIdx) ownGroupKey = null
                    if (ownMgmtKey?.keyId == keyIdx) ownMgmtKey = null
                    return "own key $keyIdx cleared"
                }
                flags and PAIRWISE != 0 || keyIdx == 0 && !peerGroupHas(addr!!, 0) -> {
                    pairwise.remove(mac(addr))
                    return "pairwise key removed"
                }
                else -> {
                    peerGroup[mac(addr)]?.remove(keyIdx)
                    peerMgmt[mac(addr)]?.remove(keyIdx)
                    return "peer group key $keyIdx removed"
                }
            }
        }
        when (alg) {
            ALG_CCMP -> {
                require(key.size == 16) { "CCMP key must be 16 bytes" }
                val k = key.copyOf()
                return when {
                    flags and PAIRWISE != 0 -> {
                        pairwise[mac(addr!!)] = CcmpKey(k, 0, rxStart = rsc)
                        "pairwise key installed"
                    }
                    group -> {
                        ownGroupKey = CcmpKey(k, keyIdx, txStart = rsc)
                        "own group key $keyIdx installed (pn $rsc)"
                    }
                    else -> {
                        peerGroup.computeIfAbsent(mac(addr!!)) { ConcurrentHashMap() }[keyIdx] =
                            CcmpKey(k, keyIdx, rxStart = rsc)
                        "peer group key $keyIdx installed (rsc $rsc)"
                    }
                }
            }
            ALG_BIP_CMAC_128 -> {
                require(key.size == 16) { "BIP key must be 16 bytes" }
                val m = MgmtKey(alg, keyIdx, key.copyOf())
                if (group) ownMgmtKey = m else peerMgmt.computeIfAbsent(mac(addr!!)) { ConcurrentHashMap() }[keyIdx] = m
                return "management key $keyIdx held (BIP not applied yet)"
            }
        }
        throw IllegalArgumentException("unsupported cipher $alg")
    }

    private fun peerGroupHas(peer: ByteArray, keyId: Int) = peerGroup[mac(peer)]?.containsKey(keyId) == true

    /** The sequence counter wpa_supplicant asks for, 6 bytes, least significant first. */
    fun seqnum(addr: ByteArray?, keyIdx: Int): ByteArray {
        val group = addr == null || addr.all { it == 0xFF.toByte() } || addr.all { it == 0.toByte() }
        val v =
            if (group) ownGroupKey?.takeIf { it.keyId == keyIdx }?.lastTxPn() ?: 0L
            else peerGroup[mac(addr!!)]?.get(keyIdx)?.lastRxPn(0) ?: 0L
        return ByteArray(6) { (v shr (8 * it)).toByte() }
    }

    /** Forget everything held for [peer] (link closed). Our own keys stay. */
    fun removePeer(peer: ByteArray) {
        val m = mac(peer)
        pairwise.remove(m)
        peerGroup.remove(m)
        peerMgmt.remove(m)
    }

    fun clear() {
        pairwise.clear(); peerGroup.clear(); peerMgmt.clear()
        ownGroupKey = null; ownMgmtKey = null
    }

    companion object {
        const val ALG_NONE = 0
        const val ALG_CCMP = 3
        const val ALG_BIP_CMAC_128 = 4

        // enum key_flag in hostap's common/defs.h
        const val RX = 1 shl 2
        const val TX = 1 shl 3
        const val GROUP = 1 shl 4
        const val PAIRWISE = 1 shl 5

        private const val RX_COUNTERS = 17 // 16 TIDs, plus one for management

        /** The replay counter management frames use (IEEE 802.11-2020 12.5.3.4.4: one for all of them). */
        const val MGMT_COUNTER = 16

        fun mac(a: ByteArray): String = a.joinToString(":") { "%02x".format(it) }

        /** A 6-byte, least-significant-first counter as a number. */
        fun pn(seq: ByteArray): Long {
            var v = 0L
            for (i in 0 until minOf(6, seq.size)) v = v or ((seq[i].toLong() and 0xFF) shl (8 * i))
            return v
        }
    }
}
