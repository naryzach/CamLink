package com.naryzach.camlink

import com.naryzach.camlink.edit.CROP_SHAPES
import com.naryzach.camlink.edit.ColorMix
import com.naryzach.camlink.edit.Crop
import com.naryzach.camlink.edit.CropView
import com.naryzach.camlink.edit.CurvePoint
import com.naryzach.camlink.edit.EditSettings
import com.naryzach.camlink.edit.Framing
import com.naryzach.camlink.edit.Grip
import com.naryzach.camlink.edit.Tone
import com.naryzach.camlink.edit.ToneCurves
import com.naryzach.camlink.edit.Viewport
import com.naryzach.camlink.edit.dragged
import com.naryzach.camlink.edit.mirrored
import com.naryzach.camlink.edit.shaped
import com.naryzach.camlink.edit.turnedRight
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/** Something other than the default everywhere. */
internal val EVERYTHING = EditSettings(
    exposure = 1.35f, contrast = 12f, highlights = -40f, shadows = 33f, whites = 5f, blacks = -7f,
    curves = ToneCurves(
        listOf(CurvePoint(0f, 0.1f), CurvePoint(0.4f, 0.5f), CurvePoint(1f, 0.9f)), listOf(CurvePoint(0f, 0f), CurvePoint(1f, 0.8f)),
        listOf(CurvePoint(0.1f, 0f), CurvePoint(1f, 1f)), listOf(CurvePoint(0f, 0.2f), CurvePoint(0.9f, 1f)),
    ),
    temperature = 4350f, tint = -12f, vibrance = 20f, saturation = -15f,
    mixer = List(8) { ColorMix(it * 10f - 30, it * 5f, -it * 3f) }, monochrome = true, greys = List(8) { it * 7f - 20 },
    gradeShadows = Tone(210f, 30f, -5f), gradeMidtones = Tone(40f, 10f, 4f), gradeHighlights = Tone(80f, 22f, 9f), gradeBalance = 15f,
    texture = 11f, clarity = 22f, dehaze = -9f, vignette = -35f, vignetteMidpoint = 40f, vignetteFeather = 70f, grain = 18f, grainSize = 45f,
    sharpening = 55f, sharpenRadius = 1.4f, sharpenMasking = 30f, noise = 25f, colorNoise = 35f,
    turns = 3, flipped = true, angle = -3.7f, crop = Crop(-0.3f, -0.2f, 0.25f, 0.21f), distortion = 14f, corners = 28f,
)

class FramingTest {
    private fun Framing.at(x: Float, y: Float) = toStored.x(x, y) to toStored.y(x, y)

    private fun assertNear(expected: Pair<Float, Float>, found: Pair<Float, Float>, within: Float = 0.02f, what: String = "") {
        assertEquals("$what x", expected.first, found.first, within)
        assertEquals("$what y", expected.second, found.second, within)
    }

    @Test
    fun `the photo comes out the right way up for all eight ways to hold a camera`() {
        // the pixel (1, 0) of the finished picture, for a photo that is stored as 60 by 40
        val expected = mapOf(
            1 to (1f to 0f), 2 to (59f to 0f), 3 to (59f to 40f), 4 to (1f to 40f), 5 to (0f to 1f), 6 to (0f to 39f), 7 to (60f to 39f), 8 to (60f to 1f),
        )
        for ((orientation, stored) in expected) {
            val framing = Framing(60, 40, orientation, EditSettings())
            assertEquals(if (orientation < 5) 60 to 40 else 40 to 60, framing.width to framing.height)
            assertNear(stored, framing.at(1f, 0f), what = "orientation $orientation")
        }
    }

    @Test
    fun `an uncropped photo has all of its pixels`() {
        for ((w, h) in listOf(6000 to 4000, 5568 to 4176, 3744 to 2496, 8192 to 5464, 4001 to 3001)) {
            val framing = Framing(w, h, 1, EditSettings())
            assertEquals(w to h, framing.width to framing.height)
            assertNear(0f to 0f, framing.at(0f, 0f))
        }
    }

    @Test
    fun `turning and mirroring do that to the picture as it is seen`() {
        val random = Random(5)
        for (orientation in 1..8) for (flipped in listOf(false, true)) for (turns in 0..3) {
            val before = EditSettings(turns = turns, flipped = flipped, angle = 7f, crop = Crop(-0.2f, -0.15f, 0.1f, 0.12f))
            val old = Framing(600, 400, orientation, before)
            val turned = Framing(600, 400, orientation, before.turnedRight())
            val mirrored = Framing(600, 400, orientation, before.mirrored())
            assertEquals(old.height to old.width, turned.width to turned.height)
            repeat(5) {
                val x = random.nextFloat() * old.width
                val y = random.nextFloat() * old.height
                // the size is in whole pixels, the frame is not
                assertNear(old.at(x, y), turned.at(old.crop.height * old.unit - y, x), 0.05f, "turned")
                assertNear(old.at(x, y), mirrored.at(old.crop.width * old.unit - x, y), 0.05f, "mirrored")
            }
        }
        val start = EVERYTHING
        val round = start.turnedRight().turnedRight().turnedRight().turnedRight()
        assertEquals(start.turns, round.turns)
        assertEquals(start.crop!!.left, round.crop!!.left, 1e-6f)
        assertEquals(start.copy(angle = 0f), start.mirrored().mirrored().copy(angle = 0f))
    }

    @Test
    fun `a straightened photo has no empty corners and is as large as can be`() {
        for (angle in listOf(-45f, -10f, -0.5f, 0f, 3f, 20f, 45f)) {
            val framing = Framing(6000, 4000, 1, EditSettings(angle = angle))
            for (x in listOf(0f, framing.width.toFloat())) for (y in listOf(0f, framing.height.toFloat())) {
                val (px, py) = framing.at(x, y)
                assertTrue("angle $angle: $px, $py", px in -0.1f..6000.1f && py in -0.1f..4000.1f)
            }
            val bigger = framing.crop.let { Crop(it.left * 1.01f, it.top * 1.01f, it.right * 1.01f, it.bottom * 1.01f) }
            assertTrue(!Framing.fits(bigger, 1f, 2 / 3f, angle))
        }
    }

    @Test
    fun `the frame stays inside the photo wherever it is dragged`() {
        val random = Random(11)
        repeat(2000) {
            val angle = random.nextFloat() * 90 - 45
            val ratio = if (random.nextBoolean()) null else 0.4f + random.nextFloat() * 2
            val start = Framing.largest(ratio ?: 1.3f, 1f, 1f, 0.67f, angle).let { val s = 0.3f + random.nextFloat() * 0.7f; Crop(it.left * s, it.top * s, it.right * s, it.bottom * s) }
            val end = start.dragged(Grip.entries.random(random), random.nextFloat() * 3 - 1.5f, random.nextFloat() * 3 - 1.5f, ratio, 1f, 0.67f, angle)
            assertTrue("$start to $end at $angle", Framing.fits(end, 1f, 0.67f, angle))
            assertTrue(end.width >= 0.039f && end.height >= 0.039f)
            if (ratio != null) assertEquals(ratio, end.width / end.height, ratio * 0.0005f)
        }
    }

    @Test
    fun `dragging a side moves that side, and past the edge of the photo the other direction still works`() {
        val start = Crop(-0.2f, -0.2f, 0.2f, 0.2f)
        assertEquals(Crop(-0.1f, -0.2f, 0.2f, 0.2f), start.dragged(Grip.Left, 0.1f, 0.05f, null, 1f, 0.7f, 0f).rounded())
        assertEquals(Crop(-0.2f, -0.2f, 0.3f, 0.25f), start.dragged(Grip.BottomRight, 0.1f, 0.05f, null, 1f, 0.7f, 0f).rounded())
        assertEquals(Crop(-0.2f, -0.2f, 0.5f, 0.25f), start.dragged(Grip.BottomRight, 2f, 0.05f, null, 1f, 0.7f, 0f).rounded())
        assertEquals(Crop(0.1f, -0.15f, 0.5f, 0.25f), start.dragged(Grip.Whole, 9f, 0.05f, null, 1f, 0.7f, 0f).rounded())
        // with a fixed shape a corner takes both sides along, and the opposite corner stays
        assertEquals(Crop(-0.2f, -0.2f, 0.3f, 0.3f), start.dragged(Grip.BottomRight, 0.1f, 0.1f, 1f, 1f, 0.7f, 0f).rounded())
    }

    private fun Crop.rounded() = Crop(left.r(), top.r(), right.r(), bottom.r())
    private fun Float.r() = Math.round(this * 1000) / 1000f

    @Test
    fun `a shape is as large as fits, near where the frame was`() {
        val square = Crop(0.2f, -0.1f, 0.4f, 0.1f).shaped(1f, 1f, 0.6f, 0f)
        assertEquals(Crop(-0.1f, -0.3f, 0.5f, 0.3f), square.rounded())
        val wide = Crop(-0.3f, -0.2f, 0.1f, 0.2f).shaped(16 / 9f, 1f, 0.6f, 10f)
        assertEquals(16 / 9f, wide.width / wide.height, 1e-3f)
        assertTrue(Framing.fits(wide, 1f, 0.6f, 10f))
    }

    @Test
    fun `the shape a crop was made with can be seen from the crop`() {
        fun shape(settings: EditSettings, width: Int = 6000) = Framing(width, 4000, 1, settings).shape
        for ((name, shape) in CROP_SHAPES) for (ratio in listOf(shape, 1 / shape)) for (angle in listOf(0f, -3.3f, 17f)) {
            val settings = EditSettings(crop = Crop(-0.2f, -0.1f, 0.3f, 0.25f).shaped(ratio, 1f, 2 / 3f, angle), angle = angle)
            assertEquals("$name at $angle", ratio, shape(settings) ?: 0f, 1e-3f)
            assertEquals("$name at $angle, turned", 1 / ratio, shape(settings.turnedRight()) ?: 0f, 1e-3f)
            assertEquals("$name at $angle, mirrored", ratio, shape(settings.mirrored()) ?: 0f, 1e-3f)
        }
        assertEquals("that of the whole photo", 1.75f, shape(EditSettings(crop = Crop(-0.35f, -0.2f, 0.35f, 0.2f)), width = 7000) ?: 0f, 1e-3f)
        assertNull("none of them", shape(EditSettings(crop = Crop(-0.2f, -0.1f, 0.3f, 0.25f))))
    }

    @Test
    fun `turning a photo back gives the frame its size back`() {
        val wish = Crop(-0.45f, -0.25f, 0.45f, 0.25f)
        val tilted = Framing.inside(wish, 1f, 0.6f, 12f)
        assertTrue(tilted.width < wish.width)
        assertEquals(wish.rounded(), Framing.inside(wish, 1f, 0.6f, 0f).rounded())
    }

    // ---- the screen

    private val photo = Framing(6000, 4000, 1, EditSettings())

    @Test
    fun `at first the whole photo is on the screen, in the middle`() {
        val view = Viewport().within(photo, 1080, 1400).view(photo, 1080, 1400)
        assertEquals(0.18f, view.scale, 1e-5f)
        assertEquals(0, view.left)
        assertEquals(-340, view.top) // 720 pixels high in 1400
    }

    @Test
    fun `what is under the fingers stays there while the photo grows`() {
        // from where it fills the screen; before that it stays in the middle
        var now = Viewport().moved(photo, 1080, 1400, 0f, 0f, 2.5f, 540f, 700f)
        val before = now.pictureAt(photo, 1080, 1400, 700f, 800f)
        repeat(8) { now = now.moved(photo, 1080, 1400, 0f, 0f, 1.2f, 700f, 800f) }
        val after = now.pictureAt(photo, 1080, 1400, 700f, 800f)
        assertEquals(before.first, after.first, 3f)
        assertEquals(before.second, after.second, 3f)
        assertTrue(now.zoom > 8)
    }

    @Test
    fun `the photo can't be pushed off the screen or made smaller than it`() {
        var now = Viewport().toggled(photo, 1080, 1400, 100f, 700f)
        assertEquals("a double tap shows it pixel for pixel", 1f, now.scale(photo, 1080, 1400), 1e-4f)
        repeat(50) { now = now.moved(photo, 1080, 1400, 900f, 900f, 1f, 500f, 500f) }
        assertEquals(0, now.view(photo, 1080, 1400).left)
        assertEquals(0, now.view(photo, 1080, 1400).top)
        repeat(100) { now = now.moved(photo, 1080, 1400, -900f, -900f, 1f, 500f, 500f) }
        assertEquals(6000 - 1080, now.view(photo, 1080, 1400).left)
        assertEquals(4000 - 1400, now.view(photo, 1080, 1400).top)
        assertEquals(Viewport(), now.moved(photo, 1080, 1400, 0f, 0f, 0.001f, 500f, 500f))
        assertEquals(Viewport(), now.toggled(photo, 1080, 1400, 1f, 1f))
        repeat(50) { now = now.moved(photo, 1080, 1400, 0f, 0f, 2f, 500f, 500f) }
        assertEquals(Viewport.MOST, now.scale(photo, 1080, 1400), 1e-3f)
    }

    @Test
    fun `the crop tool shows the whole photo with room around it`() {
        val view = CropView(photo, 1080, 1400, 2f)
        assertEquals(88f, view.screenX(-0.5f), 0.01f)
        assertEquals(992f, view.screenX(0.5f), 0.01f)
        val drawn = view.view(photo, quick = false, around = floatArrayOf(0f, 0f, 0f))
        assertNotNull(drawn.instead)
        assertEquals(904f / 6000, drawn.scale, 1e-6f)
        // the finished picture it asks for has the photo's corner where the frame draws it
        val all = Framing(6000, 4000, 1, EditSettings(crop = drawn.instead))
        val (x, y) = all.at(88f / drawn.scale, view.screenY(-1 / 3f) / drawn.scale)
        assertEquals(0f, x, 1f)
        assertEquals(0f, y, 1f)
        // a tall photo needs less room above and below
        val tall = CropView(Framing(4000, 6000, 1, EditSettings()), 1080, 1400, 2f)
        assertEquals(60f, tall.screenY(-0.5f), 0.01f)
        assertEquals(1340f, tall.screenY(0.5f), 0.01f)
    }
}
