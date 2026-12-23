package com.naryzach.camlink

import com.naryzach.camlink.edit.Auto
import com.naryzach.camlink.edit.BaseCurve
import com.naryzach.camlink.edit.BlurMap
import com.naryzach.camlink.edit.Crop
import com.naryzach.camlink.edit.Drawing
import com.naryzach.camlink.edit.EditSettings
import com.naryzach.camlink.edit.Framing
import com.naryzach.camlink.edit.Histogram
import com.naryzach.camlink.edit.Noise
import com.naryzach.camlink.edit.Oklab
import com.naryzach.camlink.edit.Overview
import com.naryzach.camlink.edit.Planner
import com.naryzach.camlink.edit.Scene
import com.naryzach.camlink.edit.Srgb
import com.naryzach.camlink.edit.View
import com.naryzach.camlink.raw.Area
import com.naryzach.camlink.raw.CameraColors
import com.naryzach.camlink.raw.Light
import com.naryzach.camlink.raw.Matrix3
import com.naryzach.camlink.raw.RawPicture
import com.naryzach.camlink.raw.WhiteBalance
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.sqrt
import kotlin.random.Random

class EngineTest {
    private val fromXyz = CameraColors.find("Canon EOS R6m2")

    /** What the camera would see of a view with these colors (linear sRGB in daylight), in [light]. The noise is that of a real sensor. */
    private fun shoot(light: Light, asShot: Light = light, width: Int = 640, height: Int = 480, noise: Float = 1e-4f, view: (x: Float, y: Float) -> FloatArray): RawPicture {
        val random = java.util.Random(6)
        val seen = WhiteBalance.multipliers(light, fromXyz)
        val white = WhiteBalance.multipliers(Light(6504.0, 10.0), fromXyz)
        val samples = ShortArray(width * height) { i ->
            val x = i % width
            val y = i / width
            val c = view(x.toFloat() / width, y.toFloat() / height)
            val xyz = Matrix3.times(Matrix3.SRGB_TO_XYZ, c[0].toDouble(), c[1].toDouble(), c[2].toDouble())
            val camera = Matrix3.times(fromXyz, xyz[0], xyz[1], xyz[2])
            val color = if (x and 1 != y and 1) 1 else if (y and 1 == 0) 0 else 2
            // the view is lit by another light than the one its colors are given for
            val v = (camera[color] * white[color] / seen[color]).toFloat()
            (512 + (v + random.nextGaussian().toFloat() * sqrt(noise * (v + 0.001f))) * 15000).coerceIn(0f, 16383f).toInt().toShort()
        }
        return RawPicture(width, height, samples, 0, Area(0, 0, width, height), FloatArray(4) { 512f }, 15512f, WhiteBalance.multipliers(asShot, fromXyz), fromXyz)
    }

    private fun scene(raw: RawPicture, preview: Overview? = null): Scene = runBlocking { Scene.of(raw, "Canon EOS R6m2", 1, preview) }

    /** Greys of all kinds and a few colors. */
    private fun chart(x: Float, y: Float): FloatArray = when {
        y < 0.7f -> (0.01f + 0.6f * x * (0.4f + y)).let { floatArrayOf(it, it, it) }
        x < 0.33f -> floatArrayOf(0.3f, 0.12f, 0.08f)
        x < 0.66f -> floatArrayOf(0.1f, 0.2f, 0.07f)
        else -> floatArrayOf(0.12f, 0.16f, 0.35f)
    }

    private fun picture(width: Int = 600, height: Int = 400): Scene {
        val argb = IntArray(width * height) { i ->
            val c = chart(i % width / width.toFloat(), i / width / height.toFloat()).map { (Srgb.encode(it) * 255).toInt() }
            (255 shl 24) or (c[0] shl 16) or (c[1] shl 8) or c[2]
        }
        return runBlocking { Scene.of(width, height, 1, Overview.of(width, height, argb), Noise.of(width, height, argb)) }
    }

    @Test
    fun `grey is grey in the light the camera saw`() {
        for (temperature in listOf(3000.0, 5200.0, 8000.0)) {
            val scene = scene(shoot(Light(temperature, 5.0), noise = 0f, view = ::chart))
            assertEquals(temperature, scene.light.temperature, temperature * 0.01)
            val o = scene.overview
            val i = o.height / 3 * o.width + o.width / 2
            assertEquals(1f, o.r[i] / o.g[i], 0.01f)
            assertEquals(1f, o.b[i] / o.g[i], 0.01f)
            assertTrue(scene.balance(EditSettings()).all { it == 1f })
            val same = scene.balance(EditSettings(temperature = scene.light.temperature.toFloat(), tint = scene.light.tint.toFloat()))
            for (v in same) assertEquals(1f, v, 0.01f)
        }
    }

    @Test
    fun `touching something grey takes the color of the light out`() {
        // taken in the light of a bulb with the camera set to daylight: everything is orange
        val bulb = Light(2900.0, 3.0)
        val scene = scene(shoot(bulb, asShot = Light(5200.0, 5.0), noise = 0f, view = ::chart))
        val o = scene.overview
        val i = o.height / 3 * o.width + o.width / 2
        assertTrue(o.r[i] > 1.4f * o.b[i])
        val light = scene.lightThatGreys(o.r[i], o.g[i], o.b[i])
        assertEquals(bulb.temperature, light.temperature, 30.0)
        val balance = scene.balance(EditSettings(temperature = light.temperature.toFloat(), tint = light.tint.toFloat()))
        val there = scene.recoloring(balance)
        val c = FloatArray(3) { there[3 * it] * o.r[i] + there[3 * it + 1] * o.g[i] + there[3 * it + 2] * o.b[i] }
        assertEquals(1f, c[0] / c[1], 0.01f)
        assertEquals(1f, c[2] / c[1], 0.01f)
        // the button that guesses gets close
        val guess = scene.guessLight()
        assertTrue("guessed $guess", guess.temperature < 3700)
    }

    @Test
    fun `the auto button brightens a dark photo and leaves a good one mostly alone`() {
        val dark = scene(shoot(Light(5200.0, 5.0)) { x, y -> FloatArray(3) { c -> chart(x, y)[c] * 0.05f } })
        val much = Auto.light(dark, dark.defaults)
        assertTrue("${much.exposure}", much.exposure > 1.2f)
        val good = scene(shoot(Light(5200.0, 5.0)) { x, y -> FloatArray(3) { c -> chart(x, y)[c] * 0.2f } })
        assertTrue("${Auto.light(good, good.defaults).exposure}", abs(Auto.light(good, good.defaults).exposure) < 0.5f)
        val bright = scene(shoot(Light(5200.0, 5.0), view = ::chart))
        assertTrue("${Auto.light(bright, bright.defaults).exposure}", Auto.light(bright, bright.defaults).exposure < -0.8f)
        val changed = EVERYTHING
        val after = Auto.light(good, changed)
        assertEquals("only the brightness is touched", changed.copy(exposure = 0f, contrast = 0f, highlights = 0f, shadows = 0f, whites = 0f, blacks = 0f),
            after.copy(exposure = 0f, contrast = 0f, highlights = 0f, shadows = 0f, whites = 0f, blacks = 0f))
    }

    @Test
    fun `the photo starts out as bright as the camera's own picture`() {
        val raw = shoot(Light(5200.0, 5.0), width = 1200, height = 900, noise = 0f) { x, y -> chart(x, y).let { c -> FloatArray(3) { c[it] * (0.2f + 1.2f * y) } } }
        val plain = scene(raw).overview
        // a camera that shows everything a good deal brighter than usual
        fun camera(x: Float) = Srgb.decode(BaseCurve.STANDARD.at(x * 1.8f))
        val made = Overview(plain.width, plain.height, FloatArray(plain.r.size) { camera(plain.r[it]) }, FloatArray(plain.r.size) { camera(plain.g[it]) }, FloatArray(plain.r.size) { camera(plain.b[it]) })
        val curve = scene(raw, made).curve
        for (x in listOf(0.01f, 0.03f, 0.1f, 0.2f, 0.4f)) assertEquals("at $x", BaseCurve.STANDARD.at(x * 1.8f), curve.at(x), 0.02f)
        // a picture of something else is no help
        val other = Overview(plain.width, plain.height, FloatArray(plain.r.size) { 0.001f }, FloatArray(plain.r.size) { 0.001f }, FloatArray(plain.r.size) { 0.001f })
        for (x in listOf(0.03f, 0.2f)) assertEquals(BaseCurve.STANDARD.at(x), scene(raw, other).curve.at(x), 0.3f)
    }

    @Test
    fun `the noise of a sensor is measured in spite of what is in the photo`() {
        for (noise in listOf(4e-5f, 1e-3f)) {
            val (always, withLight) = runBlocking { Noise.measure(shoot(Light(5200.0, 5.0), width = 1200, height = 900, noise = noise, view = ::chart)) }
            assertEquals("noise $noise", noise * 15000 / 15000, withLight, noise * 0.3f)
            assertTrue(always < noise * 0.05f)
        }
        val quiet = scene(shoot(Light(5200.0, 5.0), noise = 4e-5f, view = ::chart)).noise
        val loud = scene(shoot(Light(5200.0, 5.0), noise = 1e-3f, view = ::chart)).noise
        for (i in 4 until Noise.STEPS - 1) assertTrue(loud.lightness[i] > 2.5f * quiet.lightness[i] && loud.color[i] > 2.5f * quiet.color[i])
    }

    @Test
    fun `the map without detail keeps the edges`() {
        val random = Random(1)
        val v = FloatArray(120 * 80) { (if (it % 120 < 60) -4f else -1f) + random.nextFloat() * 0.2f }
        val map = runBlocking { BlurMap.of(120, 80, v, v, 6, 0.75f) }
        for (y in listOf(10, 40, 70)) for ((x, level) in listOf(20 to -3.9f, 57 to -3.9f, 62 to -0.9f, 100 to -0.9f)) {
            val i = y * 120 + x
            // a plain blur would be off by almost one next to the edge
            assertEquals("$x, $y", level, map.a[i] * v[i] + map.b[i], if (x in 50..70) 0.35f else 0.1f)
        }
    }

    @Test
    fun `colors survive the way to Oklab and back`() {
        val random = Random(2)
        repeat(200) {
            val c = FloatArray(3) { random.nextFloat() }
            val lab = Oklab.of(c[0], c[1], c[2])
            assertArrayEquals(c, Oklab.toLinear(lab[0], lab[1], lab[2]), 1e-4f)
        }
        assertEquals(1f, Oklab.of(1f, 1f, 1f)[0], 1e-3f)
        for (i in 0..255) assertEquals(i / 255f, Srgb.encode(Srgb.decode(i / 255f)), 1e-5f)
    }

    @Test
    fun `a small copy has the brightness of the large one`() {
        val o = Overview(90, 60, FloatArray(5400) { it % 90 / 90f }, FloatArray(5400) { 0.5f }, FloatArray(5400) { (it / 90 + it % 90) % 2f })
        val small = o.within(30)
        assertEquals(30 to 20, small.width to small.height)
        assertEquals(o.r.average(), small.r.average(), 1e-4)
        assertTrue(small.b.all { abs(it - 0.5f) < 0.06f })
        val odd = o.resized(17, 11)
        assertEquals(o.r.average(), odd.r.average(), 1e-3)
        val part = o.resized(10, 10, left = 45f, top = 0f, partWidth = 45f, partHeight = 60f)
        assertTrue(part.r.min() > 0.5f && part.r.max() < 1f)
    }

    @Test
    fun `the histogram counts every pixel`() {
        val h = Histogram.of(byteArrayOf(0, 5, -1, -1, 0, 5, 7, 0))
        assertEquals(2, h.red[0])
        assertEquals(2, h.green[5])
        assertEquals(1, h.blue[255])
        assertEquals(1, h.blue[7])
        assertEquals(6, h.red.sum() + h.green.sum() + h.blue.sum())
    }

    // ---- the plan

    /** Every step reads only what is there, and pictures that are read for more detail than they have pixels are smooth. */
    private fun check(d: Drawing, start: String) {
        val there = d.tables.map { it.name }.toMutableSet()
        there += start
        for (t in d.tables) {
            assertEquals(t.name, t.width * t.height * t.format.channels, t.values.size)
            assertTrue(t.name, t.values.all { it.isFinite() })
        }
        for (p in d.passes) {
            for ((name, slot) in p.inputs) assertTrue("${p.shader} reads $slot as $name", slot in there)
            assertFalse("${p.shader} reads what it makes", p.slot in p.inputs.values)
            assertTrue(p.width > 0 && p.height > 0)
            for ((name, v) in p.uniforms) assertTrue("${p.shader} $name", v.all { it.isFinite() })
            there += p.slot
        }
        assertEquals("", d.passes.last().slot)
    }

    private fun Drawing.steps() = passes.map { it.shader }

    @Test
    fun `an unedited picture goes straight through`() {
        val scene = picture()
        assertEquals(EditSettings(), scene.defaults)
        val d = Planner(scene).plan(EditSettings(), View(1f, 0, 0, 600, 400))
        check(d, "photo")
        assertEquals(listOf("source", "develop", "finish"), d.steps())
        val finish = d.passes.last().uniforms
        assertEquals("no dots are added", 0f, finish.getValue("dither")[0])
        assertEquals(0f, finish.getValue("sharpen")[0])
        assertTrue(d.passes[1].uniforms.getValue("uses").all { it == 0f })
        // turning it is no reason to add any either
        assertEquals(0f, Planner(scene).plan(EditSettings(turns = 1), View(1f, 0, 0, 400, 600)).passes.last().uniforms.getValue("dither")[0])
        assertTrue(Planner(scene).plan(EditSettings(contrast = 1f), View(1f, 0, 0, 600, 400)).passes.last().uniforms.getValue("dither")[0] > 0)
    }

    @Test
    fun `whatever is set, the steps fit together`() {
        val random = Random(9)
        val raw = scene(shoot(Light(5200.0, 5.0), width = 1200, height = 900, view = ::chart))
        for (scene in listOf(raw, picture(1200, 900))) {
            val planner = Planner(scene)
            for (settings in listOf(EditSettings(), scene.defaults, EVERYTHING, EVERYTHING.copy(monochrome = false, angle = 0f, crop = null))) repeat(12) {
                val scale = listOf(0.1f, 0.3f, 0.5f, 0.68f, 0.7f, 1f, 1.7f, 6f).random(random)
                val view = View(scale, random.nextInt(-300, 900), random.nextInt(-300, 900), 500, 700, quick = it % 3 == 0, toScreen = true, instead = if (it % 4 == 0) Crop(-0.6f, -0.6f, 0.6f, 0.6f) else null)
                val d = planner.plan(settings, view)
                check(d, if (scene.isRaw) "mosaic" else "photo")
                assertEquals(500 to 700, d.passes.last().let { p -> p.width to p.height })
                assertTrue("no more than what can be seen is worked on", d.passes.filter { p -> p.shader == "develop" }.all { p -> p.width <= 564 && p.height <= 764 })
                if (scene.isRaw) assertEquals(if (scale <= 0.68f) "half" else "slopes", d.steps().first())
            }
        }
    }

    @Test
    fun `the photosites that are worked on hold everything that is shown`() {
        val scene = scene(shoot(Light(5200.0, 5.0), width = 1200, height = 900, view = ::chart))
        val planner = Planner(scene)
        val random = Random(3)
        repeat(60) { n ->
            val settings = EVERYTHING.copy(angle = random.nextFloat() * 20 - 10, turns = n % 4, distortion = random.nextFloat() * 200 - 100, crop = null)
            val framing = Framing(scene.width, scene.height, 1, settings)
            val view = View(1f, random.nextInt(0, 500), random.nextInt(0, 400), 200, 150)
            val d = planner.plan(settings, view)
            val part = d.passes.first { it.shader == "colors" }
            val corner = part.uniforms.getValue("corner")
            for (px in 0..200 step 20) for (py in 0..150 step 15) {
                val fx = view.left + px.toFloat()
                val fy = view.top + py.toFloat()
                if (fx > framing.width || fy > framing.height) continue
                val x = framing.toStored.x(fx, fy)
                val y = framing.toStored.y(fx, fy)
                // through the lens correction, as the shader does it
                val dx = x - scene.width / 2f
                val dy = y - scene.height / 2f
                val f = (1 + framing.lens[0] * (dx * dx + dy * dy) / (0.25f * (scene.width.toFloat().pow(2) + scene.height.toFloat().pow(2)))) * framing.lens[1]
                val sx = (scene.width / 2f + dx * f).coerceIn(0f, scene.width.toFloat())
                val sy = (scene.height / 2f + dy * f).coerceIn(0f, scene.height.toFloat())
                assertTrue("$sx, $sy in ${corner.toList()} + ${part.width} x ${part.height}", sx >= corner[0] && sy >= corner[1] && sx <= corner[0] + part.width && sy <= corner[1] + part.height)
            }
        }
    }

    @Test
    fun `tables are made again only when they change`() {
        val scene = picture()
        val planner = Planner(scene)
        val view = View(1f, 0, 0, 100, 100)
        val first = planner.plan(EditSettings(), view).tables.associateBy { it.name }
        val same = planner.plan(EditSettings(saturation = 20f, crop = Crop(-0.1f, -0.1f, 0.1f, 0.1f)), view).tables.associateBy { it.name }
        for ((name, table) in first) assertSame(name, table, same[name])
        val brighter = planner.plan(EditSettings(exposure = 1f), view).tables.associateBy { it.name }
        assertEquals(setOf("curve", "lift"), first.keys.filter { first[it] !== brighter[it] }.toSet())
    }

    @Test
    fun `what moves is drawn without the slow steps, and small pictures need less`() {
        val planner = Planner(picture())
        val settings = EditSettings(noise = 50f, colorNoise = 50f, sharpening = 50f)
        val slow = planner.plan(settings, View(1f, 0, 0, 300, 300)).steps()
        assertTrue(slow.count { it == "quiet" } >= 4 && "split" in slow && "join" in slow)
        assertEquals(listOf("source", "develop", "finish"), planner.plan(settings, View(1f, 0, 0, 300, 300, quick = true)).steps())
        assertTrue(planner.plan(settings, View(0.2f, 0, 0, 120, 80)).steps().count { it == "quiet" } < slow.count { it == "quiet" })
    }
}
