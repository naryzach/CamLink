package com.naryzach.camlink.edit

import kotlin.math.abs

/** Changing the points of a tone curve with a finger. A curve that was not touched yet has none, which stands for the two ends of a straight line. */
object CurvePoints {
    val STRAIGHT = listOf(CurvePoint(0f, 0f), CurvePoint(1f, 1f))
    private const val MOST = 12

    /** Two points can't be closer than this. */
    private const val APART = 0.03f

    fun of(points: List<CurvePoint>): List<CurvePoint> = points.ifEmpty { STRAIGHT }

    /** What to keep: nothing for a line that is still straight. */
    fun kept(points: List<CurvePoint>): List<CurvePoint> = if (points.all { abs(it.x - it.y) < 0.002f } && points.first().x == 0f && points.last().x == 1f) emptyList() else points

    /** The point at [x], [y] that is within [reachX] and [reachY], or null. */
    fun near(points: List<CurvePoint>, x: Float, y: Float, reachX: Float, reachY: Float): Int? =
        points.indices.filter { abs(points[it].x - x) <= reachX && abs(points[it].y - y) <= reachY }
            .minByOrNull { (points[it].x - x) / reachX * ((points[it].x - x) / reachX) + (points[it].y - y) / reachY * ((points[it].y - y) / reachY) }

    /** Adds a point on the curve at [x]. Null when there is no room for one. */
    fun added(points: List<CurvePoint>, x: Float): Pair<List<CurvePoint>, Int>? {
        if (points.size >= MOST || points.any { abs(it.x - x) < APART }) return null
        val at = points.indexOfFirst { it.x > x }.let { if (it < 0) points.size else it }
        return points.toMutableList().apply { add(at, CurvePoint(x, Spline(points).at(x))) } to at
    }

    /** Moves the point [index] to [x], [y], as far as its neighbors let it. */
    fun moved(points: List<CurvePoint>, index: Int, x: Float, y: Float): List<CurvePoint> {
        val least = if (index == 0) 0f else points[index - 1].x + APART
        val most = if (index == points.lastIndex) 1f else points[index + 1].x - APART
        return points.toMutableList().apply { this[index] = CurvePoint(x.coerceIn(least, maxOf(least, most)), y.coerceIn(0f, 1f)) }
    }

    /** Without the point [index]. The two ends always stay. */
    fun removed(points: List<CurvePoint>, index: Int): List<CurvePoint> = if (index == 0 || index == points.lastIndex) points else points.filterIndexed { i, _ -> i != index }
}
