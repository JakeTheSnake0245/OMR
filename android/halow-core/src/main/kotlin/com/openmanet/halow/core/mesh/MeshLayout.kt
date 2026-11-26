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
     * The graph: this node ([root]) in the middle, the nodes it is linked to on an inner ring and everything further out on an
     * outer ring. A node further out sits in the direction of the node(s) it is reached through, so the lines between nodes
     * run outward instead of crossing the picture; nodes that share a direction are spread apart. Nodes with no path to
     * [root] (not heard for a while) go on the outer ring, at the bottom. The result depends only on the order of [ids]
     * and on [links], so a node keeps its place while the mesh stays as it is.
     */
    fun place(ids: List<String>, links: List<Pair<String, String>>, root: String): Map<String, Pt> {
        val adj = HashMap<String, MutableList<String>>()
        for ((a, b) in links) { adj.getOrPut(a) { ArrayList() } += b; adj.getOrPut(b) { ArrayList() } += a }
        val depth = HashMap<String, Int>()
        depth[root] = 0
        val queue = ArrayDeque<String>().apply { add(root) }
        while (queue.isNotEmpty()) {
            val n = queue.removeFirst()
            for (m in adj[n].orEmpty()) if (m !in depth) { depth[m] = depth.getValue(n) + 1; queue.add(m) }
        }
        val angle = HashMap<String, Double>()
        val out = HashMap<String, Pt>()
        out[root] = Pt(0.0, 0.0)
        val near = ids.filter { depth[it] == 1 }
        // two on opposite sides would put a link between them straight through this node, so two sit side by side
        if (near.size == 2) { angle[near[0]] = -PI / 2 - PAIR_SPREAD; angle[near[1]] = -PI / 2 + PAIR_SPREAD }
        else near.forEachIndexed { i, id -> angle[id] = -PI / 2 + 2 * PI * i / near.size }
        // every further level points the way its parents point
        val levels = ids.filter { (depth[it] ?: 0) >= 2 }.groupBy { depth.getValue(it) }.toSortedMap()
        for ((d, group) in levels) {
            for (id in group) {
                val parents = adj[id].orEmpty().filter { depth[it] == d - 1 && it in angle }
                angle[id] = circularMean(parents.map { angle.getValue(it) })
            }
        }
        val lost = ids.filter { it != root && it !in depth }
        lost.forEachIndexed { i, id -> angle[id] = PI / 2 + 0.4 * (i - (lost.size - 1) / 2.0) }
        val outer = ids.filter { (depth[it] ?: 2) >= 2 }
        spread(outer, angle)
        for (id in near) out[id] = polar(NEAR_RING, angle.getValue(id))
        for (id in outer) out[id] = polar(FAR_RING, angle.getValue(id))
        return out
    }

    private fun polar(r: Double, a: Double) = Pt(r * cos(a), r * sin(a))

    private fun circularMean(angles: List<Double>): Double =
        if (angles.isEmpty()) PI / 2 else kotlin.math.atan2(angles.sumOf { sin(it) }, angles.sumOf { cos(it) })

    /** Pushes nodes on one ring apart until none is closer than a minimum angle (or the ring is full), keeping their order. */
    private fun spread(ids: List<String>, angle: HashMap<String, Double>) {
        if (ids.size < 2) return
        val minGap = minOf(MIN_GAP, 2 * PI / ids.size)
        // ties are put in the order given, a hair apart, so the relaxation below keeps a strict order around the ring
        val order = ids.withIndex().sortedWith(compareBy({ norm(angle.getValue(it.value)) }, { it.index })).map { it.value }
        val a = DoubleArray(order.size) { norm(angle.getValue(order[it])) + it * 1e-6 }
        repeat(60) {
            for (i in a.indices) {
                val j = (i + 1) % a.size
                val gap = if (j == 0) a[0] + 2 * PI - a[i] else a[j] - a[i]
                if (gap < minGap) { val push = (minGap - gap) / 2; a[i] -= push; a[j] += push }
            }
        }
        order.forEachIndexed { i, id -> angle[id] = a[i] }
    }

    private fun norm(x: Double): Double = ((x % (2 * PI)) + 2 * PI) % (2 * PI)

    /** The least angle (radians) between two nodes on the outer ring: enough that two names do not sit on each other. */
    const val MIN_GAP = 0.5

    /** With two nodes on the inner ring, each is this far (radians) either side of straight up. */
    const val PAIR_SPREAD = 0.8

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
