package com.naryzach.camlink

import com.naryzach.camlink.map.MapPoint
import com.naryzach.camlink.map.MapView
import com.naryzach.camlink.map.MapWindow
import com.naryzach.camlink.map.Place
import com.naryzach.camlink.map.Tile
import com.naryzach.camlink.map.spotsOf
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.asinh
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.tan
import kotlin.random.Random

class MapViewTest {
    private val phone = MapWindow(1440, 2400, 665f)
    private val seattle = Place(47.606209, -122.332071)
    private val sydney = Place(-33.856784, 151.215297)
    private val suva = Place(-18.1416, 178.4419)
    private val apia = Place(-13.8333, -171.7667)

    private fun check(x: Double, y: Double, found: Pair<Float, Float>, within: Double = 0.6) {
        assertEquals(x, found.first.toDouble(), within)
        assertEquals(y, found.second.toDouble(), within)
    }

    @Test
    fun `zero, zero is no place, and neither is what lies beyond the poles`() {
        assertNull(Place.of(0.0, 0.0))
        assertNull(Place.of(90.1, 0.0))
        assertNull(Place.of(10.0, -180.5))
        assertNull(Place.of(Double.NaN, 1.0))
        assertNotNull(Place.of(0.0, 0.1))
        assertNotNull(Place.of(-90.0, 180.0))
    }

    @Test
    fun `places are where the tiles have them`() {
        assertEquals(MapPoint(0.5, 0.5), MapPoint.of(Place(0.0, 0.0)))
        assertEquals(0.0, MapPoint.of(Place(85.05112878, -180.0)).y, 1e-9)
        assertEquals(1.0, MapPoint.of(Place(-90.0, 180.0)).y, 1e-9)
        for (place in listOf(seattle, sydney, suva, apia)) {
            // the formula that OpenStreetMap gives for its tiles, which is another one than the app's
            val count = 1 shl 17
            val x = ((place.longitude + 180) / 360 * count).toInt()
            val y = ((1 - asinh(tan(place.latitude * PI / 180)) / PI) / 2 * count).toInt()
            val point = MapPoint.of(place)
            assertEquals(x to y, (point.x * count).toInt() to (point.y * count).toInt())
        }
    }

    @Test
    fun `the map stays under the fingers`() {
        val point = MapPoint.of(seattle)
        val view = MapView(point, 12.3)
        check(720.0, 1200.0, phone.find(point, view))
        val pulled = phone.moved(view, 100f, -50f)
        check(820.0, 1150.0, phone.find(point, pulled))
        val closer = phone.moved(pulled, 0f, 0f, 1.7f, 820f, 1150f)
        assertTrue(closer.zoom > pulled.zoom)
        check(820.0, 1150.0, phone.find(point, closer))
        // both at once: the point that was under the fingers is where they are now
        val both = phone.moved(closer, 30f, 40f, 0.6f, 850f, 1190f)
        check(850.0, 1190.0, phone.find(point, both))
        // no closer than the closest, and even then it doesn't slip away
        val closest = phone.moved(both, 0f, 0f, 1e6f, 850f, 1190f)
        assertEquals(MapWindow.CLOSEST, closest.zoom, 0.0)
        check(850.0, 1190.0, phone.find(point, closest), within = 40.0) // a float has no more digits for a map of this size
    }

    @Test
    fun `the map cannot get lost`() {
        val far = phone.moved(MapView(MapPoint(0.5, 0.5), 3.0), 0f, 1e7f)
        assertEquals("the north ends in the middle at most", 1200f, phone.find(MapPoint(0.5, 0.0), far).second, 0.5f)
        val other = phone.moved(far, 0f, -1e7f)
        assertEquals(1200f, phone.find(MapPoint(0.5, 1.0), other).second, 0.5f)
        // the whole world, as wide as the phone, or as high when it lies on its side
        for (window in listOf(phone, MapWindow(2400, 1440, 665f))) {
            val whole = window.moved(MapView(MapPoint(0.5, 0.5), 3.0), 0f, 0f, 1e-6f)
            assertEquals(1440.0, window.world(whole.zoom), 0.01)
            assertEquals(window.height / 2f, window.find(MapPoint(0.5, 0.5), whole).second, 0.5f)
        }
    }

    @Test
    fun `from the whole world to a street, always at the same place`() {
        var view = phone.showing(listOf(seattle, sydney).map { MapPoint.of(it) }, 200f)
        val point = MapPoint.of(seattle)
        val (x, y) = phone.find(point, view)
        repeat(60) {
            view = phone.moved(view, 0f, 0f, 1.25f, x, y)
            check(x.toDouble(), y.toDouble(), phone.find(point, view), within = if (view.zoom < 15) 0.6 else 5.0)
        }
        assertEquals(MapWindow.CLOSEST, view.zoom, 0.0)
        repeat(90) { view = phone.moved(view, 0f, 0f, 0.8f, x, y) }
        check(x.toDouble(), y.toDouble(), phone.find(point, view), within = 5.0)
    }

    @Test
    fun `east goes on where west ends`() {
        val view = phone.within(MapView(MapPoint(1.3, 0.5), 5.0))
        assertEquals(0.3, view.middle.x, 1e-12)
        // Suva and Apia are close to each other, on two sides of the date line
        val near = MapView(MapPoint.of(suva), 5.0)
        val (x, _) = phone.find(MapPoint.of(apia), near)
        assertTrue("$x", x > 720 && x < 1440)
        val tiles = phone.tiles(MapView(MapPoint(0.999, 0.5), 5.0)).map { it.tile.x }.toSet()
        assertTrue("$tiles", 31 in tiles && 0 in tiles && tiles.all { it in 0..31 })
    }

    @Test
    fun `the tiles fill the window, the ones in the middle first`() {
        val random = Random(5)
        for (i in 0 until 300) {
            val window = MapWindow(random.nextInt(300, 3000), random.nextInt(300, 3000), 665f)
            val view = window.within(MapView(MapPoint(random.nextDouble(), random.nextDouble()), random.nextDouble(0.0, 20.0)))
            val tiles = window.tiles(view)
            val count = 1 shl tiles.first().tile.level
            assertTrue(tiles.all { it.tile.level in 0..Tile.DEEPEST && it.tile.x in 0 until count && it.tile.y in 0 until count })
            assertTrue("${tiles.first().size}", view.zoom > 19 || tiles.first().size in 665 * 0.7..665 * 1.42)
            assertTrue("nothing that is not seen", tiles.all { it.left < window.width && it.left + it.size > -1 && it.top < window.height && it.top + it.size > -1 })
            val top = max(0f, window.find(MapPoint(0.5, 0.0), view).second) + 0.01
            val bottom = min(window.height.toFloat(), window.find(MapPoint(0.5, 1.0), view).second) - 0.01
            for (j in 0 until 50) {
                val x = random.nextDouble(window.width.toDouble())
                val y = random.nextDouble(top, bottom)
                assertEquals("$x $y", 1, tiles.count { x >= it.left && x < it.left + it.size && y >= it.top && y < it.top + it.size })
            }
            val distances = tiles.map { hypot(it.left + it.size / 2 - window.width / 2.0, it.top + it.size / 2 - window.height / 2.0) }
            assertEquals(distances.sorted(), distances)
        }
    }

    @Test
    fun `a tile lies where its part of the world is`() {
        val view = MapView(MapPoint.of(sydney), 14.8)
        for (placed in phone.tiles(view)) {
            val count = 1 shl placed.tile.level
            check(placed.left, placed.top, phone.find(MapPoint(placed.tile.x.toDouble() / count, placed.tile.y.toDouble() / count), view))
        }
    }

    @Test
    fun `starts with all photos in the window`() {
        val london = Place(51.5033, -0.1195)
        val around = listOf(seattle, sydney, suva, london)
        for (places in listOf(listOf(seattle, sydney), listOf(suva, apia), listOf(seattle, Place(47.62, -122.35), Place(47.55, -122.2)), listOf(suva, sydney), around, around.reversed())) {
            val points = places.map { MapPoint.of(it) }
            val view = phone.showing(points, 200f)
            for (point in points) {
                val (x, y) = phone.find(point, view)
                assertTrue("$x $y", x in 199f..1241f && y in 199f..2201f)
            }
        }
        val one = phone.showing(listOf(MapPoint.of(seattle)), 200f)
        assertEquals(MapWindow.NEAR, one.zoom, 0.0)
        check(720.0, 1200.0, phone.find(MapPoint.of(seattle), one))
        assertNotNull(phone.showing(emptyList(), 200f))
    }

    @Test
    fun `photos from the same spot share a picture, and none gets lost`() {
        val random = Random(7)
        val photos = List(3000) { i -> i to MapPoint(0.3 + random.nextDouble() * 0.01, 0.3 + random.nextDouble() * 0.01) }
        for (apart in listOf(0.00001, 0.0007, 0.005, 1.0)) {
            val spots = spotsOf(photos, apart) { it.second }
            assertEquals(photos.map { it.first }, spots.flatMap { it.photos }.map { it.first }.sorted())
            assertEquals("the first photo stands for its spot", spots.map { it.photos.first().second }, spots.map { it.point })
            assertEquals("the first one of all is there however close the map is", 0, spots.first().photos.first().first)
            for (spot in spots) {
                assertEquals(spot.photos.map { it.first }.sorted(), spot.photos.map { it.first })
                assertTrue(spot.photos.all { abs(it.second.x - spot.point.x) < apart && abs(it.second.y - spot.point.y) < apart })
            }
            for (a in spots.take(200)) for (b in spots.take(200)) if (a !== b) assertTrue(max(abs(a.point.x - b.point.x), abs(a.point.y - b.point.y)) >= apart)
        }
        assertEquals(1, spotsOf(photos, 1.0) { it.second }.size)
        assertTrue(spotsOf(emptyList<Int>(), 1.0) { MapPoint(0.0, 0.0) }.isEmpty())
    }
}
