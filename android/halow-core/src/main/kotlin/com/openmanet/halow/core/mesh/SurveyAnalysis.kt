// SPDX-License-Identifier: GPL-2.0-or-later
package com.openmanet.halow.core.mesh

/**
 * What a survey (the radio listening on each channel in turn) found, turned into the answer to "why can't I find any peers".
 * The listening itself is the driver's; this is the reading of its results, apart from it so every case is tested.
 */
object SurveyAnalysis {
    /** Something heard on a channel: who sent it, how many frames, how strong, and the mesh ID if it was a mesh beacon. */
    class Heard(val source: String, val frames: Long, val rssi: Int, val meshId: String?)

    class ChannelScan(val channel: Int, val freqMhz: Double, val heard: List<Heard>)

    /** One mesh network heard on one channel. */
    class Network(val meshId: String, val channel: Int, val freqMhz: Double, val nodes: Int, val strongestRssi: Int)

    sealed interface Finding {
        /** The network is on the channel the profile uses. If the mesh still does not connect, the password or security is the likely mismatch. */
        class OnYourChannel(val network: Network) : Finding

        /** The network is on another channel: the profile can be switched to it. */
        class Elsewhere(val network: Network) : Finding

        /** Other mesh networks are heard, none with this name. */
        class OthersOnly(val networks: List<Network>) : Finding

        /** Something transmits (on these channels) but no mesh name could be read from it. */
        class ActivityOnly(val channels: List<Int>) : Finding

        /** Nothing heard on any channel. */
        object Nothing : Finding
    }

    private class Obs(val channel: Int, val freqMhz: Double, val heard: Heard)

    /** Signal strengths this close (dB) cannot tell which channel a node is on: a near node is heard about equally on its neighbours. */
    const val AMBIGUOUS_DB = 6

    /**
     * Every mesh network heard, strongest first. A node is counted on one channel only. A near node is also heard on the
     * channels next to its own (at close range about as strongly, since the receiver is overloaded), so the channel is the one
     * it is strongest on, except that when several are within [AMBIGUOUS_DB] of the strongest, [prefer] (the profile's own
     * channel) wins if it is one of them, and otherwise the one with more frames. A wrong "your network is on another channel"
     * is worse than none, so a doubtful case is put on the channel the person already uses.
     */
    fun networks(scans: List<ChannelScan>, prefer: Int? = null): List<Network> {
        val seen = HashMap<String, MutableList<Obs>>()
        for (s in scans) for (h in s.heard) {
            val id = h.meshId
            if (id.isNullOrEmpty()) continue
            seen.getOrPut(id + "|" + h.source) { ArrayList() } += Obs(s.channel, s.freqMhz, h)
        }
        val best = seen.values.map { obs ->
            val top = obs.maxOf { it.heard.rssi }
            val close = obs.filter { it.heard.rssi >= top - AMBIGUOUS_DB }
            close.firstOrNull { it.channel == prefer } ?: close.maxWith(compareBy<Obs>({ it.heard.rssi }, { it.heard.frames }))
        }
        return best.groupBy { it.heard.meshId!! to it.channel }.map { (k, obs) ->
            Network(k.first, k.second, obs.first().freqMhz, obs.size, obs.maxOf { it.heard.rssi })
        }.sortedByDescending { it.strongestRssi }
    }

    /**
     * @param meshId the network name the profile joins
     * @param channel the channel the profile uses
     */
    fun diagnose(scans: List<ChannelScan>, meshId: String, channel: Int): Finding {
        val nets = networks(scans, channel)
        val mine = nets.filter { it.meshId == meshId }
        mine.firstOrNull { it.channel == channel }?.let { return Finding.OnYourChannel(it) }
        mine.firstOrNull()?.let { return Finding.Elsewhere(it) } // already strongest first
        if (nets.isNotEmpty()) return Finding.OthersOnly(nets)
        val active = scans.filter { it.heard.isNotEmpty() }.map { it.channel }
        return if (active.isNotEmpty()) Finding.ActivityOnly(active) else Finding.Nothing
    }
}
