// SPDX-License-Identifier: GPL-2.0-or-later
package com.openmanet.halow.core

import com.openmanet.halow.core.mesh.MeshLayout
import com.openmanet.halow.core.openmanet.GeoPosition
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MeshLayoutTest {
    private val me = "self"
    private fun place(ids: List<String>, vararg links: Pair<String, String>) = MeshLayout.place(ids, links.toList(), me)
    private fun r(p: MeshLayout.Pt) = hypot(p.x, p.y)

    @Test
    fun `this node is in the middle, its links on the inner ring and what is behind them on the outer one`() {
        val p = place(listOf("a", "b", "c"), me to "a", me to "b", "a" to "c")
        assertEquals(0.0, r(p.getValue(me)), 1e-9)
        assertEquals(MeshLayout.NEAR_RING, r(p.getValue("a")), 1e-9)
        assertEquals(MeshLayout.NEAR_RING, r(p.getValue("b")), 1e-9)
        assertEquals(MeshLayout.FAR_RING, r(p.getValue("c")), 1e-9)
    }

    @Test
    fun `a node behind another lies in the same direction, so the line between them runs outward`() {
        val p = place(listOf("a", "b", "c"), me to "a", me to "b", "b" to "c")
        val b = p.getValue("b"); val c = p.getValue("c")
        val cos = (b.x * c.x + b.y * c.y) / (r(b) * r(c))
        assertTrue(cos > 0.99, "c is straight out from b: $cos")
    }

    @Test
    fun `the first node of the inner ring is straight up and the rest are spread evenly`() {
        val p = place(listOf("a", "b", "c", "d"), me to "a", me to "b", me to "c", me to "d")
        assertEquals(0.0, p.getValue("a").x, 1e-9); assertTrue(p.getValue("a").y < 0, "up is negative y")
        assertEquals(MeshLayout.NEAR_RING, p.getValue("b").x, 1e-9, "a quarter turn clockwise is to the right")
        assertEquals(0.0, p.getValue("c").x, 1e-9); assertTrue(p.getValue("c").y > 0)
    }

    @Test
    fun `two neighbours sit side by side so a link between them does not run through this node`() {
        val p = place(listOf("a", "b"), me to "a", me to "b", "a" to "b")
        val a = p.getValue("a"); val b = p.getValue("b")
        // distance from the middle (0,0) to the line a-b
        val d = abs(a.x * b.y - b.x * a.y) / hypot(b.x - a.x, b.y - a.y)
        assertTrue(d > 0.25, "the a-b line passes well clear of the middle: $d")
    }

    @Test
    fun `nothing and one node`() {
        assertEquals(setOf(me), place(emptyList()).keys)
        val one = place(listOf("a"), me to "a").getValue("a")
        assertEquals(0.0, one.x, 1e-9); assertEquals(-MeshLayout.NEAR_RING, one.y, 1e-9)
    }

    @Test
    fun `nodes behind the same node are spread apart, not drawn on top of each other`() {
        val ids = listOf("a", "x", "y", "z")
        val p = place(ids, me to "a", "a" to "x", "a" to "y", "a" to "z")
        val outer = listOf("x", "y", "z").map { p.getValue(it) }
        for (i in outer.indices) for (j in i + 1 until outer.size)
            assertTrue(hypot(outer[i].x - outer[j].x, outer[i].y - outer[j].y) > 0.3, "$i and $j are apart")
    }

    @Test
    fun `a node with no path to this one goes on the outer ring at the bottom`() {
        val p = place(listOf("a", "gone"), me to "a")
        assertEquals(MeshLayout.FAR_RING, r(p.getValue("gone")), 1e-9)
        assertTrue(p.getValue("gone").y > 0.5, "bottom")
    }

    @Test
    fun `a node reached two ways points between the two`() {
        val p = place(listOf("a", "b", "c"), me to "a", me to "b", "a" to "c", "b" to "c")
        val c = p.getValue("c")
        val a = p.getValue("a"); val b = p.getValue("b")
        // a and b are side by side at the top: c is reached through both, so it lies midway between their directions
        assertTrue(abs(c.x) < 0.1 && c.y < 0, "c is straight out between them: $c ($a, $b)")
    }

    @Test
    fun `the same mesh gives the same picture`() {
        val ids = listOf("a", "b", "c", "d")
        val l = arrayOf(me to "a", me to "b", "a" to "c", "b" to "d")
        assertEquals(place(ids, *l), place(ids, *l))
    }

    @Test
    fun `no positions means no plot`() {
        assertNull(MeshLayout.map(null, listOf(null, null)))
        assertNull(MeshLayout.map(null, emptyList()))
    }

    @Test
    fun `north is up and east is right, scaled to fit with a margin`() {
        val self = GeoPosition(35.000, -97.000)
        val north = GeoPosition(35.002, -97.000) // about 220 m north
        val east = GeoPosition(35.000, -96.998)  // about 180 m east
        val plot = assertNotNull(MeshLayout.map(self, listOf(north, east, null)))
        val n = plot.nodes[0]!!; val e = plot.nodes[1]!!; val s = plot.self!!
        assertTrue(n.y < s.y, "north is above"); assertEquals(s.x, n.x, 0.02)
        assertTrue(e.x > s.x, "east is to the right"); assertEquals(s.y, e.y, 0.02)
        assertNull(plot.nodes[2])
        val all = listOf(n, e, s)
        assertTrue(all.all { abs(it.x) <= MeshLayout.FIT + 1e-9 && abs(it.y) <= MeshLayout.FIT + 1e-9 }, "inside the plot")
        assertEquals(MeshLayout.FIT, all.maxOf { maxOf(abs(it.x), abs(it.y)) }, 1e-6, "the furthest one touches the margin")
    }

    @Test
    fun `nodes standing close together are not drawn on top of each other`() {
        val a = GeoPosition(35.0, -97.0); val b = GeoPosition(35.00001, -97.0) // about a metre apart
        val plot = assertNotNull(MeshLayout.map(a, listOf(b)))
        assertEquals(2 * MeshLayout.MIN_EXTENT_M / MeshLayout.FIT, plot.metersAcross, 1e-6)
        assertTrue(hypot(plot.self!!.x - plot.nodes[0]!!.x, plot.self!!.y - plot.nodes[0]!!.y) < 0.1, "a metre is still a small gap on a 125 m plot")
    }

    @Test
    fun `the scale bar is a round distance that fits`() {
        listOf(60.0, 130.0, 400.0, 900.0, 4_000.0, 26_000.0, 250_000.0).forEach { across ->
            val (m, share) = MeshLayout.scaleBar(across)
            assertTrue(m <= across / 3 + 1e-9, "$m fits in a third of $across")
            assertEquals(m / across, share, 1e-9)
            val lead = m.toString().trimEnd('0')
            assertTrue(lead == "1" || lead == "2" || lead == "5", "$m starts with 1, 2 or 5")
        }
        assertEquals(100, MeshLayout.scaleBar(400.0).first)
        assertEquals("400 m", MeshLayout.distanceText(400)); assertEquals("2 km", MeshLayout.distanceText(2000))
    }
}
