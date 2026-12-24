package com.naryzach.camlink.map

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.log2
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.round
import kotlin.math.roundToInt
import kotlin.math.sin

/** A point of the world map as it is drawn on the web (Web Mercator): [x] from 0 in the west to 1 in the east, [y] from 0 in the north to 1 in the south. */
data class MapPoint(val x: Double, val y: Double) {
    companion object {
        /** The map ends here in the north and the south, which makes it a square. */
        private const val EDGE = 85.05112878

        fun of(place: Place): MapPoint {
            val sine = sin(place.latitude.coerceIn(-EDGE, EDGE) * PI / 180)
            return MapPoint((place.longitude + 180) / 360, 0.5 - ln((1 + sine) / (1 - sine)) / (4 * PI))
        }
    }
}

/** One of the square pictures that the map is made of. On [level] 0 a single one shows the whole world, and four of the next level take the place of each. */
data class Tile(val level: Int, val x: Int, val y: Int) {
    companion object {
        const val DEEPEST = 19
    }
}

/** What part of the map is shown: the point in the middle, and how close it is. One step of [zoom] makes everything twice as large. */
data class MapView(val middle: MapPoint, val zoom: Double)

/** The window through which the map is seen, in pixels. A tile is [tile] pixels wide when [MapView.zoom] is its level. */
class MapWindow(val width: Int, val height: Int, val tile: Float) {
    /** Where a tile goes. */
    class Placed(val tile: Tile, val left: Double, val top: Double, val size: Double)

    /** The size of the whole world. */
    fun world(zoom: Double): Double = tile * 2.0.pow(zoom)

    /** The nearest view that makes sense: no smaller than the whole world, and with some of it in the middle. East and west there is always more of it. */
    fun within(view: MapView): MapView {
        val whole = log2(min(width, height) / tile).toDouble()
        val zoom = view.zoom.coerceIn(min(max(0.0, whole), CLOSEST), CLOSEST)
        return MapView(MapPoint(view.middle.x - floor(view.middle.x), view.middle.y.coerceIn(0.0, 1.0)), zoom)
    }

    /** Where [point] is in the window, as x and y. */
    fun find(point: MapPoint, view: MapView): Pair<Float, Float> {
        val across = point.x - view.middle.x
        val world = world(view.zoom)
        return (width / 2.0 + (across - round(across)) * world).toFloat() to (height / 2.0 + (point.y - view.middle.y) * world).toFloat()
    }

    /** Moves the map by [dx], [dy] and makes it [factor] times as large around the point [atX], [atY] of the window. */
    fun moved(view: MapView, dx: Float, dy: Float, factor: Float = 1f, atX: Float = width / 2f, atY: Float = height / 2f): MapView {
        val zoom = within(view.copy(zoom = view.zoom + log2(factor))).zoom
        val before = world(view.zoom)
        val after = world(zoom)
        // the point of the map under the fingers stays there
        val x = view.middle.x + (atX - dx - width / 2.0) / before
        val y = view.middle.y + (atY - dy - height / 2.0) / before
        return within(MapView(MapPoint(x - (atX - width / 2.0) / after, y - (atY - height / 2.0) / after), zoom))
    }

    /** The view that has all of [points] in it, [margin] pixels away from the edges, but no closer than [NEAR]. */
    fun showing(points: List<MapPoint>, margin: Float): MapView {
        if (points.isEmpty()) return within(MapView(MapPoint(0.5, 0.4), 0.0))
        // the short way around the world: the widest gap between two neighbors is what the window doesn't need
        val xs = points.map { it.x }.sorted()
        val first = xs.indices.maxBy { i -> if (i == 0) xs[0] + 1 - xs.last() else xs[i] - xs[i - 1] }
        val left = xs[first]
        val right = if (first == 0) xs.last() else xs[first - 1] + 1
        val top = points.minOf { it.y }
        val bottom = points.maxOf { it.y }
        fun zoom(room: Int, part: Double) = if (part <= 0) NEAR else log2(max(1f, room - 2 * margin) / tile / part)
        return within(MapView(MapPoint((left + right) / 2, (top + bottom) / 2), minOf(NEAR, zoom(width, right - left), zoom(height, bottom - top))))
    }

    /** The tiles that fill the window, the ones in the middle first. */
    fun tiles(view: MapView): List<Placed> {
        val level = view.zoom.roundToInt().coerceIn(0, Tile.DEEPEST)
        val count = 1 shl level
        val size = world(view.zoom) / count
        val left = view.middle.x * count * size - width / 2.0
        val top = view.middle.y * count * size - height / 2.0
        val columns = floor(left / size).toInt()..floor((left + width) / size).toInt()
        val rows = max(0, floor(top / size).toInt())..min(count - 1, floor((top + height) / size).toInt())
        return rows.flatMap { row -> columns.map { Placed(Tile(level, Math.floorMod(it, count), row), it * size - left, row * size - top, size) } }
            .sortedBy { hypot(it.left + size / 2 - width / 2.0, it.top + size / 2 - height / 2.0) }
    }

    companion object {
        const val CLOSEST = 20.0

        /** Close enough to see the streets around a place. */
        const val NEAR = 15.0
    }
}

/** Photos whose pictures would cover each other on the map. The picture of the first one stands for all of them, at the [point] where that was taken. */
class Spot<T>(val point: MapPoint, val photos: List<T>)

/** Puts [photos] together that are less than [apart] from the first one of a spot. That one stays the same for as long as the photos and their order do. */
fun <T> spotsOf(photos: List<T>, apart: Double, pointOf: (T) -> MapPoint): List<Spot<T>> {
    class Growing(val point: MapPoint, val photos: ArrayList<T>)

    val all = ArrayList<Growing>()
    // spots in reach are in the same square or in one next to it
    val squares = HashMap<Pair<Long, Long>, MutableList<Growing>>()
    for (photo in photos) {
        val point = pointOf(photo)
        val column = floor(point.x / apart).toLong()
        val row = floor(point.y / apart).toLong()
        var nearest: Growing? = null
        var distance = apart
        for (c in column - 1..column + 1) for (r in row - 1..row + 1) for (spot in squares[c to r].orEmpty()) {
            val d = max(abs(spot.point.x - point.x), abs(spot.point.y - point.y))
            if (d < distance) {
                nearest = spot
                distance = d
            }
        }
        if (nearest != null) {
            nearest.photos += photo
        } else {
            val spot = Growing(point, arrayListOf(photo))
            all += spot
            squares.getOrPut(column to row) { ArrayList(2) } += spot
        }
    }
    return all.map { Spot(it.point, it.photos) }
}
