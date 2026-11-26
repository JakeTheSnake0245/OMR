// SPDX-License-Identifier: GPL-2.0-or-later
package com.openmanet.halow.core.mesh

import com.openmanet.halow.core.mesh.TxInfo.Rate

/**
 * Picks the transmit rate for each neighbour, from what the firmware says happened to the frames already sent.
 *
 * Every data frame used to go out at MCS0 and nothing else (a chain of one rate, four attempts). At 2 MHz that is
 * 0.65 Mbit/s on the air and about 0.35 Mbit/s of real traffic, whatever the link would carry, and it keeps the
 * dongle's power amplifier on at its most current-hungry setting for the longest time per byte (MM8108 data sheet
 * table 16: 243 mA at MCS0, 96 mA at MCS7 on the 3.3 V transmit rail, for the same power in the air for a fraction of
 * the time). The Linux driver does this with mac80211's rate control; a userspace mesh has to do it itself.
 *
 * It follows Minstrel's idea, kept small: for each neighbour keep the chance that a try at each MCS gets through
 * (an exponential average over the individual tries the firmware reports), rank the MCS by chance times speed, send
 * each frame with a chain of the best, the second best and MCS0 as the way out, and every so often put a faster MCS
 * first, for one try, to find out whether the link has improved. The firmware does the retrying down the chain; each
 * frame's status says how many tries each rate got and whether it was acknowledged.
 *
 * Group-addressed frames (nobody acknowledges them) stay at MCS0, one try, as before.
 */
class RateControl(
    private val bwMhz: Int,
    private val random: java.util.Random = java.util.Random(),
) {
    /** What the firmware reported for one frame: the rates it used and how many tries each got, in order. */
    class Used(val mcs: Int, val tries: Int)

    /** The rates to send one frame with, and the id its status will carry back. */
    class Plan(val pktId: Int, val rates: List<Rate>)

    private class Peer(val key: String) {
        /** Chance that one try at each MCS is acknowledged, 0 to 1. */
        val chance = DoubleArray(MCS_COUNT) { if (it == 0) START_CHANCE_MCS0 else START_CHANCE }
        var frames = 0L
        var acked = 0L
        var failed = 0L
    }

    private class Pending(val pktId: Int, val peer: Peer)

    private val peers = HashMap<String, Peer>()
    private val pending = arrayOfNulls<Pending>(RING)
    private var nextId = 0
    private val speed = SPEED[bwMhz] ?: SPEED.getValue(2)

    /** The rate chain for the next unicast frame to [da]. */
    @Synchronized
    fun plan(da: ByteArray): Plan {
        val peer = peers.getOrPut(key(da)) { Peer(key(da)) }
        peer.frames++
        nextId = (nextId + 1) and 0x00FFFFFF
        if (nextId == 0) nextId = 1
        pending[nextId and (RING - 1)] = Pending(nextId, peer)
        return Plan(nextId, chain(peer))
    }

    /** One frame's outcome from the firmware's TX status: the rates and tries it reports, and whether it was acknowledged. */
    @Synchronized
    fun onStatus(pktId: Int, acked: Boolean, used: List<Used>) {
        val slot = pending[pktId and (RING - 1)] ?: return
        if (slot.pktId != pktId) return // an older frame's slot, since reused
        pending[pktId and (RING - 1)] = null
        val peer = slot.peer
        val tries = used.filter { it.tries > 0 && it.mcs in 0 until MCS_COUNT }
        if (tries.isEmpty()) return
        if (acked) peer.acked++ else peer.failed++
        tries.forEachIndexed { i, u ->
            val last = i == tries.lastIndex
            for (t in 1..u.tries) {
                val gotThrough = acked && last && t == u.tries // the last try of the last rate is the one that was acknowledged
                peer.chance[u.mcs] += ALPHA * ((if (gotThrough) 1.0 else 0.0) - peer.chance[u.mcs])
            }
        }
    }

    /** The MCS ranked first for [da] right now, or null if nothing has been sent to it. */
    @Synchronized
    fun best(da: ByteArray): Int? = peers[key(da)]?.let { ranked(it).first() }

    @Synchronized
    fun describe(): String =
        peers.values.joinToString(" ") { p ->
            val total = p.acked + p.failed
            "${p.key.takeLast(5)}=MCS${ranked(p).first()}" + (if (total > 0) " ${(100 * p.acked / total)}%ok" else "")
        }

    /**
     * What the link to a neighbour looks like now: the rate it is best at, that rate's nominal air speed, and the chance a try
     * at it is acknowledged (null until enough frames have gone to it to say). Null if nothing has been sent to it.
     */
    @Synchronized
    fun linkOf(mac: String): LinkInfo? =
        peers[mac.lowercase()]?.let { p ->
            val mcs = ranked(p).first()
            LinkInfo(mcs, (speedOf(mcs) * 1000).toInt(), if (p.frames >= MIN_FRAMES_FOR_CHANCE) (p.chance[mcs] * 100).toInt() else null)
        }

    private fun speedOf(m: Int) = speed[m]

    /** MCS ranked by expected throughput, best first; a rate that almost never gets through counts as dead. */
    private fun ranked(p: Peer): List<Int> =
        (0 until MCS_COUNT).sortedWith(
            compareByDescending<Int> { if (p.chance[it] < DEAD_BELOW && it != 0) 0.0 else speedOf(it) * p.chance[it] }.thenBy { it }
        )

    private fun chain(p: Peer): List<Rate> {
        val r = ranked(p)
        val best = r[0]
        val second = r.drop(1).firstOrNull { it < best }
        val out = ArrayList<Rate>(TxInfo.MAX_RATES)
        // every so often, one try at a faster rate than the best, to notice that the link has got better
        val probe = if (best < MCS_COUNT - 1 && p.frames % PROBE_EVERY == 0L) best + 1 + random.nextInt(MCS_COUNT - 1 - best) else -1
        if (probe >= 0) out += rate(probe, 1)
        out += rate(best, if (probe >= 0) 2 else 2)
        if (second != null && second != 0) out += rate(second, if (probe >= 0) 1 else 2)
        if (best != 0) out += rate(0, 3) // the way out: the slowest, most robust rate
        else out[out.lastIndex] = rate(0, 4)
        return out.take(TxInfo.MAX_RATES)
    }

    private fun rate(mcs: Int, tries: Int) = Rate(RateCode.init(bwMhz, 0, mcs, if (bwMhz == 1) RateCode.PREAMBLE_S1G_1M else RateCode.PREAMBLE_S1G_SHORT), tries)

    private fun key(da: ByteArray) = da.joinToString(":") { "%02x".format(it) }

    companion object {
        /** MCS 0 to 7: the ones every width has (MCS 8 and 9 need more signal than a mesh link can count on). */
        const val MCS_COUNT = 8

        /** Weight of one try in the average: about the last ten tries count. */
        private const val ALPHA = 0.12
        private const val START_CHANCE = 0.6
        private const val START_CHANCE_MCS0 = 0.9
        private const val DEAD_BELOW = 0.08
        private const val PROBE_EVERY = 16L
        private const val MIN_FRAMES_FOR_CHANCE = 10L
        private const val RING = 4096

        /** Nominal one-stream rates in Mbit/s for MCS 0 to 7 (802.11ah, long guard interval), by operating width. */
        private val SPEED: Map<Int, DoubleArray> =
            mapOf(
                1 to doubleArrayOf(0.30, 0.60, 0.90, 1.20, 1.80, 2.40, 2.70, 3.00),
                2 to doubleArrayOf(0.65, 1.30, 1.95, 2.60, 3.90, 5.20, 5.85, 6.50),
                4 to doubleArrayOf(1.35, 2.70, 4.05, 5.40, 8.10, 10.80, 12.15, 13.50),
                8 to doubleArrayOf(2.93, 5.85, 8.78, 11.70, 17.55, 23.40, 26.33, 29.25),
            )

        /** The MCS in a rate code. */
        fun mcsOf(rateCode: Int): Int = (rateCode ushr 4) and 0xF
    }
}
