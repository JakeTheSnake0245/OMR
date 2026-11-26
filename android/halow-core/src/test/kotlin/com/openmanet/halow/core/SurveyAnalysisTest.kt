// SPDX-License-Identifier: GPL-2.0-or-later
package com.openmanet.halow.core

import com.openmanet.halow.core.mesh.SurveyAnalysis
import com.openmanet.halow.core.mesh.SurveyAnalysis.ChannelScan
import com.openmanet.halow.core.mesh.SurveyAnalysis.Finding
import com.openmanet.halow.core.mesh.SurveyAnalysis.Heard
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

class SurveyAnalysisTest {
    private fun scan(ch: Int, vararg h: Heard) = ChannelScan(ch, 900.0 + ch * 0.5, h.toList())
    private fun beacon(src: String, mesh: String?, rssi: Int = -70, frames: Long = 3) = Heard(src, frames, rssi, mesh)

    @Test
    fun `nothing heard anywhere`() {
        assertIs<Finding.Nothing>(SurveyAnalysis.diagnose(listOf(scan(28), scan(46)), "openmanet", 46))
        assertIs<Finding.Nothing>(SurveyAnalysis.diagnose(emptyList(), "openmanet", 46))
    }

    @Test
    fun `the network on the profile's channel`() {
        val f = SurveyAnalysis.diagnose(listOf(scan(28), scan(46, beacon("a", "openmanet"), beacon("b", "openmanet", -80))), "openmanet", 46)
        val n = assertIs<Finding.OnYourChannel>(f).network
        assertEquals(46, n.channel); assertEquals(2, n.nodes); assertEquals(-70, n.strongestRssi)
    }

    @Test
    fun `the network on another channel`() {
        val f = SurveyAnalysis.diagnose(listOf(scan(28, beacon("a", "openmanet", -60)), scan(46)), "openmanet", 46)
        assertEquals(28, assertIs<Finding.Elsewhere>(f).network.channel)
    }

    @Test
    fun `heard on both channels, the profile's own channel wins even when the other is stronger`() {
        val f = SurveyAnalysis.diagnose(listOf(scan(28, beacon("a", "openmanet", -50)), scan(46, beacon("b", "openmanet", -90))), "openmanet", 46)
        assertEquals(46, assertIs<Finding.OnYourChannel>(f).network.channel)
    }

    @Test
    fun `on several other channels the strongest is offered`() {
        val f = SurveyAnalysis.diagnose(listOf(scan(10, beacon("a", "openmanet", -85)), scan(28, beacon("b", "openmanet", -60))), "openmanet", 46)
        assertEquals(28, assertIs<Finding.Elsewhere>(f).network.channel)
    }

    @Test
    fun `other networks only`() {
        val f = SurveyAnalysis.diagnose(listOf(scan(46, beacon("a", "field-net", -90)), scan(28, beacon("b", "other", -60))), "openmanet", 46)
        assertEquals(listOf("other", "field-net"), assertIs<Finding.OthersOnly>(f).networks.map { it.meshId }, "strongest first")
    }

    @Test
    fun `a name is matched exactly`() {
        assertIs<Finding.OthersOnly>(SurveyAnalysis.diagnose(listOf(scan(46, beacon("a", "OpenMANET"))), "openmanet", 46))
    }

    @Test
    fun `activity with no readable name`() {
        val f = SurveyAnalysis.diagnose(listOf(scan(12, beacon("a", null)), scan(30), scan(44, beacon("b", ""))), "openmanet", 46)
        assertEquals(listOf(12, 44), assertIs<Finding.ActivityOnly>(f).channels)
    }

    @Test
    fun `a near node heard weaker on the next channel is not a network there`() {
        val scans = listOf(
            scan(42, beacon("a", "openmanet", -75, 1)),
            scan(46, beacon("a", "openmanet", -30, 9), beacon("b", "openmanet", -40, 8)),
            scan(50, beacon("a", "openmanet", -58, 2), beacon("b", "openmanet", -66, 2)),
        )
        val nets = SurveyAnalysis.networks(scans)
        assertEquals(listOf(46), nets.map { it.channel })
        assertEquals(2, nets.single().nodes)
        assertIs<Finding.OnYourChannel>(SurveyAnalysis.diagnose(scans, "openmanet", 46))
    }

    @Test
    fun `equal strength is settled by the number of frames when nothing is preferred`() {
        val scans = listOf(scan(46, beacon("a", "openmanet", -24, 9)), scan(50, beacon("a", "openmanet", -24, 2)))
        assertEquals(listOf(46), SurveyAnalysis.networks(scans).map { it.channel })
    }

    @Test
    fun `when the strength cannot tell, the profile's own channel wins (seen on the phones side by side)`() {
        // both channels read -24 dBm and the other one even has more frames: it must NOT be offered as a switch
        val scans = listOf(scan(46, beacon("a", "openmanet", -24, 2), beacon("b", "openmanet", -24, 2)), scan(50, beacon("a", "openmanet", -24, 9), beacon("b", "openmanet", -22, 9)))
        assertEquals(listOf(46), SurveyAnalysis.networks(scans, prefer = 46).map { it.channel })
        assertIs<Finding.OnYourChannel>(SurveyAnalysis.diagnose(scans, "openmanet", 46))
    }

    @Test
    fun `a clearly stronger signal on another channel is still believed`() {
        val scans = listOf(scan(46, beacon("a", "openmanet", -60, 3)), scan(50, beacon("a", "openmanet", -30, 9)))
        assertEquals(50, assertIs<Finding.Elsewhere>(SurveyAnalysis.diagnose(scans, "openmanet", 46)).network.channel)
    }

    @Test
    fun `just inside and just outside the doubtful range`() {
        val inside = listOf(scan(46, beacon("a", "m", -36)), scan(50, beacon("a", "m", -30)))
        val outside = listOf(scan(46, beacon("a", "m", -37)), scan(50, beacon("a", "m", -30)))
        assertEquals(46, SurveyAnalysis.networks(inside, prefer = 46).single().channel)
        assertEquals(50, SurveyAnalysis.networks(outside, prefer = 46).single().channel)
    }

    @Test
    fun `two networks with different names on neighbouring channels stay separate`() {
        val scans = listOf(scan(46, beacon("a", "alpha", -40)), scan(50, beacon("b", "bravo", -42)))
        assertEquals(setOf("alpha" to 46, "bravo" to 50), SurveyAnalysis.networks(scans).map { it.meshId to it.channel }.toSet())
    }

    @Test
    fun `one node sending many frames counts once`() {
        val n = SurveyAnalysis.networks(listOf(scan(46, beacon("a", "openmanet", frames = 9), beacon("a", "openmanet", -60, 2)))).single()
        assertEquals(1, n.nodes); assertEquals(-60, n.strongestRssi)
    }
}
