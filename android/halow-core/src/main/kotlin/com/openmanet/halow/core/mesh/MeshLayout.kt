// SPDX-License-Identifier: GPL-2.0-or-later
package com.openmanet.halow.core.mesh

import com.openmanet.halow.core.openmanet.GeoPosition
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.sin

/**
 * Where things go on the Network screens, worked out apart from the drawing so it can be tested. Coordinates are in a unit
 * square from -1 to 1 with the origin at the centre and y growing downwards (screen order).
 */
object MeshLayout {
    data class Pt(val x: Double, val y: Double)

    const val NEAR_RING = 0.6
    const val FAR_RING = 0.95

    /**
     * The graph: this node in the middle, nodes heard directly on an inner ring and nodes reached through others on an outer
     * ring, each ring spread evenly starting from the top. The result is in the order of [hops] (1 = direct, anything
     * else = through another node), so a node keeps its place as long as the list's order is stable.
     */
    fun graph(hops: List<Int>): List<Pt> {
        val near = hops.count { it <= 1 }
        val far = hops.size - near
        var ni = 0
        var fi = 0
        return hops.map { h ->
            if (h <= 1) ringPoint(ni++, near, NEAR_RING, 0.0) else ringPoint(fi++, far, FAR_RING, 0.5)
        }
    }

    private fun ringPoint(i: Int, count: Int, radius: Double, stagger: Double): Pt {
        val a = -PI / 2 + 2 * PI * (i + stagger) / maxOf(count, 1)
        return Pt(radius * cos(a), radius * sin(a))
    }

    /** A plot of positions: where each node lies, and how far the width of the plot is on the ground. */
    class MapPlot(
        val self: Pt?,
        /** One entry per node, in the order given; null for a node that has not shared a position. */
        val nodes: List<Pt?>,
        /** The ground distance of the whole plot width (2 units), in metres. */
        val metersAcross: Double,
        /** A round distance for a scale bar, in metres, and its length as a share of the plot width (0 to 1). */
        val scaleMeters: Int,
        val scaleShare: Double,
    )

    /**
     * Projects positions onto a flat plot, north up, centred on their middle and scaled to fit with a margin. Null when
     * nobody (this node included) has a position. A group closer together than [MIN_EXTENT_M] is drawn at that size so a
     * node standing beside this one is not a dot on top of it.
     */
    fun map(self: GeoPosition?, nodes: List<GeoPosition?>): MapPlot? {
        val all = listOfNotNull(self) + nodes.filterNotNull()
        if (all.isEmpty()) return null
        val lat0 = all.sumOf { it.latitude } / all.size
        val lon0 = all.sumOf { it.longitude } / all.size
        val kx = 111_320.0 * cos(Math.toRadians(lat0))
        val ky = 110_540.0
        fun m(p: GeoPosition) = Pair((p.longitude - lon0) * kx, -(p.latitude - lat0) * ky) // north is up: y grows downwards
        val ms = all.map(::m)
        val extent = max(MIN_EXTENT_M, ms.maxOf { max(abs(it.first), abs(it.second)) })
        val k = FIT / extent
        fun pt(p: GeoPosition) = m(p).let { Pt(it.first * k, it.second * k) }
        val across = 2 * extent / FIT
        val (scale, share) = scaleBar(across)
        return MapPlot(self?.let(::pt), nodes.map { it?.let(::pt) }, across, scale, share)
    }

    const val MIN_EXTENT_M = 50.0
    const val FIT = 0.8

    /** The biggest 1, 2 or 5 times a power of ten that fits in a third of the plot width. */
    fun scaleBar(metersAcross: Double): Pair<Int, Double> {
        val target = metersAcross / 3
        val pow = 10.0.pow(floor(log10(target)))
        val m = listOf(5.0, 2.0, 1.0).map { it * pow }.first { it <= target }
        return m.toInt().coerceAtLeast(1) to (m / metersAcross)
    }

    /** "400 m" or "2 km". */
    fun distanceText(m: Int): String = if (m >= 1000) "${m / 1000} km" else "$m m"
}
