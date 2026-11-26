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

    /**
     * Every mesh network heard, strongest first. A node is counted on one channel only: the one it was strongest on (then the
     * one with more frames). A near node is also heard, weaker, on the channels next to its own, and must not show up as a
     * network there.
     */
    fun networks(scans: List<ChannelScan>): List<Network> {
        val best = HashMap<String, Obs>()
        for (s in scans) for (h in s.heard) {
            val id = h.meshId
            if (id.isNullOrEmpty()) continue
            val key = id + "|" + h.source
            val cur = best[key]
            if (cur == null || h.rssi > cur.heard.rssi || (h.rssi == cur.heard.rssi && h.frames > cur.heard.frames)) best[key] = Obs(s.channel, s.freqMhz, h)
        }
        return best.values.groupBy { it.heard.meshId!! to it.channel }.map { (k, obs) ->
            Network(k.first, k.second, obs.first().freqMhz, obs.size, obs.maxOf { it.heard.rssi })
        }.sortedByDescending { it.strongestRssi }
    }

    /**
     * @param meshId the network name the profile joins
     * @param channel the channel the profile uses
     */
    fun diagnose(scans: List<ChannelScan>, meshId: String, channel: Int): Finding {
        val nets = networks(scans)
        val mine = nets.filter { it.meshId == meshId }
        mine.firstOrNull { it.channel == channel }?.let { return Finding.OnYourChannel(it) }
        mine.firstOrNull()?.let { return Finding.Elsewhere(it) } // already strongest first
        if (nets.isNotEmpty()) return Finding.OthersOnly(nets)
        val active = scans.filter { it.heard.isNotEmpty() }.map { it.channel }
        return if (active.isNotEmpty()) Finding.ActivityOnly(active) else Finding.Nothing
    }
}
