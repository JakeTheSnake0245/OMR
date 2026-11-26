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
    @Test
    fun `direct nodes sit on the inner ring, others on the outer one, in input order`() {
        val p = MeshLayout.graph(listOf(1, 2, 1, 1, 2))
        assertEquals(5, p.size)
        listOf(0, 2, 3).forEach { assertEquals(MeshLayout.NEAR_RING, hypot(p[it].x, p[it].y), 1e-9) }
        listOf(1, 4).forEach { assertEquals(MeshLayout.FAR_RING, hypot(p[it].x, p[it].y), 1e-9) }
    }

    @Test
    fun `the first node of a ring is straight up and the rest are spread evenly`() {
        val p = MeshLayout.graph(listOf(1, 1, 1, 1))
        assertEquals(0.0, p[0].x, 1e-9); assertTrue(p[0].y < 0, "up is negative y")
        assertEquals(MeshLayout.NEAR_RING, p[1].x, 1e-9, "a quarter turn clockwise is to the right")
        assertEquals(0.0, p[2].x, 1e-9); assertTrue(p[2].y > 0)
    }

    @Test
    fun `nothing and one node`() {
        assertTrue(MeshLayout.graph(emptyList()).isEmpty())
        val one = MeshLayout.graph(listOf(1)).single()
        assertEquals(0.0, one.x, 1e-9); assertEquals(-MeshLayout.NEAR_RING, one.y, 1e-9)
    }

    @Test
    fun `the outer ring is turned half a step so it does not line up with the inner one`() {
        val p = MeshLayout.graph(listOf(1, 2))
        assertEquals(0.0, p[0].x, 1e-9, "the inner node is at the top")
        assertTrue(abs(p[1].x) > 0.1 || p[1].y > 0, "the outer node is not behind it: ${p[1]}")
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
