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
    fun `one node sending many frames counts once`() {
        val n = SurveyAnalysis.networks(listOf(scan(46, beacon("a", "openmanet", frames = 9), beacon("a", "openmanet", -60, 2)))).single()
        assertEquals(1, n.nodes); assertEquals(-60, n.strongestRssi)
    }
}
