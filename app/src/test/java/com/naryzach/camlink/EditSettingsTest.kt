package com.naryzach.camlink

import com.naryzach.camlink.edit.Crop
import com.naryzach.camlink.edit.CurvePoint
import com.naryzach.camlink.edit.CurvePoints
import com.naryzach.camlink.edit.EditHistory
import com.naryzach.camlink.edit.EditSettings
import com.naryzach.camlink.edit.EditStore
import com.naryzach.camlink.edit.Look
import com.naryzach.camlink.edit.PhotoFile
import com.naryzach.camlink.edit.PhotoSaver
import com.naryzach.camlink.edit.Preset
import com.naryzach.camlink.edit.Spline
import com.naryzach.camlink.edit.Tables
import com.naryzach.camlink.edit.BaseCurve
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class EditSettingsTest {
    @Test
    fun `everything survives being written down`() {
        assertEquals(EVERYTHING, EditSettings.fromJson(JSONObject(EVERYTHING.toJson().toString())))
        assertEquals(EditSettings(), EditSettings.fromJson(JSONObject(EditSettings().toJson().toString())))
    }

    @Test
    fun `an unedited photo writes nothing down but the version`() {
        assertEquals(listOf("version"), EditSettings().toJson().keys().asSequence().toList())
    }

    @Test
    fun `nonsense in a file does no harm`() {
        val read = EditSettings.fromJson(
            JSONObject("""{"version":9,"exposure":99,"contrast":"much","mixer":[1,2,3],"crop":[0,0,0,0],"turns":-1,"curve":[0,0],"tint":-900,"greys":7,"new thing":[1]}"""),
        )
        assertEquals(EditSettings(exposure = 5f, turns = 3, tint = -150f), read)
    }

    @Test
    fun `a slider that moves is one step to undo`() {
        val history = EditHistory(EditSettings())
        assertFalse(history.canUndo)
        for (i in 1..20) history.change(EditSettings(contrast = i.toFloat()), finished = false)
        assertTrue(history.canUndo)
        history.finish()
        history.change(history.now.copy(exposure = 1f), finished = true)
        history.undo()
        assertEquals(EditSettings(contrast = 20f), history.now)
        history.undo()
        assertEquals(EditSettings(), history.now)
        assertFalse(history.canUndo)
        history.redo()
        history.redo()
        assertEquals(EditSettings(contrast = 20f, exposure = 1f), history.now)
        assertFalse(history.canRedo)
    }

    @Test
    fun `undoing in the middle of a change takes back that change only`() {
        val history = EditHistory(EditSettings())
        history.change(EditSettings(contrast = 5f), finished = true)
        history.change(EditSettings(contrast = 5f, shadows = 9f), finished = false)
        history.undo()
        assertEquals(EditSettings(contrast = 5f), history.now)
        history.redo()
        assertEquals(EditSettings(contrast = 5f, shadows = 9f), history.now)
    }

    @Test
    fun `a change that comes back to where it began leaves no step, and a new one ends the way forward`() {
        val history = EditHistory(EditSettings())
        history.change(EditSettings(contrast = 5f), finished = false)
        history.change(EditSettings(), finished = true)
        assertFalse(history.canUndo)
        history.change(EditSettings(contrast = 5f), finished = true)
        history.undo()
        assertTrue(history.canRedo)
        history.change(EditSettings(contrast = 8f), finished = true)
        assertFalse(history.canRedo)
        history.redo()
        assertEquals(EditSettings(contrast = 8f), history.now)
    }

    @Test
    fun `presets keep the exposure, the light, the frame and the photo's own corrections`() {
        val raw = EditSettings(sharpening = 40f, colorNoise = 25f)
        assertEquals("Original", Preset.ALL.first().name)
        assertEquals(raw, Preset.ALL.first().on(raw.copy(contrast = 50f, grain = 20f), raw))
        for (preset in Preset.ALL) {
            val on = preset.on(EVERYTHING, raw)
            assertEquals(EVERYTHING.crop, on.crop)
            assertEquals(EVERYTHING.angle, on.angle)
            assertEquals(EVERYTHING.exposure, on.exposure)
            assertEquals(EVERYTHING.temperature, on.temperature)
            assertEquals(EVERYTHING.noise, on.noise)
            assertEquals("choosing ${preset.name} twice changes nothing", on, preset.on(on, raw))
        }
        assertEquals(Preset.ALL.size, Preset.ALL.map { it.on(raw, raw) }.toSet().size)
    }

    @Test
    fun `pasting keeps the crop, and the light only between photos of a kind`() {
        val now = EditSettings(crop = Crop(-0.1f, -0.1f, 0.1f, 0.1f), turns = 1, temperature = 6000f, sharpening = 3f)
        val same = Look(EVERYTHING, fromRaw = true).on(now, isRaw = true)
        assertEquals(EVERYTHING.withFramingOf(now), same)
        val other = Look(EVERYTHING, fromRaw = true).on(now, isRaw = false)
        assertEquals(6000f, other.temperature)
        assertNull(other.tint)
        assertEquals(3f, other.sharpening)
        assertEquals(EVERYTHING.contrast, other.contrast)
    }

    @Test
    fun `a curve goes through its points without overshooting`() {
        val points = listOf(CurvePoint(0f, 0f), CurvePoint(0.2f, 0.02f), CurvePoint(0.25f, 0.8f), CurvePoint(0.7f, 0.82f), CurvePoint(1f, 1f))
        val spline = Spline(points)
        for (p in points) assertEquals(p.y, spline.at(p.x), 1e-5f)
        var last = 0f
        for (i in 0..1000) {
            val y = spline.at(i / 1000f)
            assertTrue("falls at $i", y >= last - 1e-6f)
            last = y
        }
        assertEquals(0.3f, Spline(emptyList()).at(0.3f))
        for (i in 0..10) assertEquals(i / 10f, Spline(CurvePoints.STRAIGHT).at(i / 10f), 1e-6f)
    }

    @Test
    fun `points of a curve are added on it, stay in order and can be taken away again`() {
        val start = CurvePoints.of(emptyList())
        val (more, at) = CurvePoints.added(start, 0.4f)!!
        assertEquals(1, at)
        assertEquals(0.4f, more[1].x, 0f)
        assertEquals(0.4f, more[1].y, 1e-5f)
        assertEquals(emptyList<CurvePoint>(), CurvePoints.kept(more))
        val moved = CurvePoints.moved(more, 1, 5f, -3f)
        assertTrue(moved[1].x < 1f && moved[1].x > 0.9f)
        assertEquals(0f, moved[1].y)
        assertEquals(moved, CurvePoints.kept(moved))
        assertEquals(start, CurvePoints.removed(moved, 1))
        assertEquals("the ends stay", moved, CurvePoints.removed(moved, 0))
        assertNull("no room next to another", CurvePoints.added(more, 0.41f))
        assertEquals(1, CurvePoints.near(more, 0.42f, 0.37f, 0.05f, 0.05f))
        assertNull(CurvePoints.near(more, 0.6f, 0.4f, 0.05f, 0.05f))
    }

    @Test
    fun `sliders at rest change nothing`() {
        val untouched = EditSettings()
        assertFalse(Tables.hasLift(untouched) || Tables.hasTones(untouched) || Tables.hasHues(untouched))
        assertTrue(Tables.lift(BaseCurve.STANDARD, untouched).all { abs(it) < 1e-6f })
        val tones = Tables.tones(untouched)
        for (i in 0 until Tables.TONES) assertEquals(i / (Tables.TONES - 1f), tones[4 * i], 1e-5f)
        val hues = Tables.hues(untouched)
        for (i in 0 until Tables.HUES) {
            assertEquals(0f, hues[4 * i], 1e-6f)
            assertEquals("every hue belongs to the colors around it, no more and no less", 1f, hues[4 * i + 1], 1e-5f)
        }
    }

    @Test
    fun `brighter places stay brighter whatever the sliders say`() {
        for (highlights in listOf(-100f, 100f)) for (shadows in listOf(-100f, 100f)) for (whites in listOf(-100f, 100f)) for (blacks in listOf(-100f, 100f)) for (exposure in listOf(-3f, 0f, 3f)) {
            val lift = Tables.lift(BaseCurve.STANDARD, EditSettings(exposure, 0f, highlights, shadows, whites, blacks))
            val step = (Tables.LIFT_TO - Tables.LIFT_FROM) / (Tables.LIFT - 1)
            for (i in 1 until Tables.LIFT) assertTrue(lift[i] + step > lift[i - 1])
        }
    }

    @Test
    fun `contrast leaves black and white where they are`() {
        for (amount in listOf(-100f, 100f)) {
            val tones = Tables.tones(EditSettings(contrast = amount))
            assertEquals(0f, tones[0], 1e-5f)
            assertEquals(1f, tones[4 * (Tables.TONES - 1)], 1e-5f)
            assertTrue((tones[4 * 200] < 200f / 1023) == (amount > 0))
            assertTrue((tones[4 * 900] > 900f / 1023) == (amount > 0))
        }
    }

    @Test
    fun `the base curve and more exposure never push white over the edge`() {
        for (exposure in listOf(-2f, 0f, 1f, 4f)) {
            val curve = Tables.curve(BaseCurve.STANDARD, exposure)
            assertEquals(0f, curve[0], 1e-4f)
            for (i in 1 until Tables.CURVE) assertTrue(curve[i] >= curve[i - 1] - 1e-6f && curve[i] <= 1f + 1e-6f)
        }
    }

    @Test
    fun `copies get names of their own`() {
        assertEquals("IMG_1234-edit.jpg", PhotoSaver.freeName("IMG_1234.CR3", emptyList()))
        assertEquals("IMG_1234-edit-3.jpg", PhotoSaver.freeName("IMG_1234.CR3", listOf("img_1234-EDIT.jpg", "IMG_1234-edit-2.jpg", "IMG_1.jpg")))
    }

    @Test
    fun `the editor is offered for photos, not for videos and RAW files it can't read`() {
        for (name in listOf("IMG_1.CR3", "a.b.dng", "GOPR0001.GPR", "IMG_1.JPG", "x.jpeg", "IMG_1.HIF", "x.heic", "x.heif", "x.png", "x.webp")) {
            assertTrue(name, PhotoFile.canEdit(name))
        }
        for (name in listOf("MVI_1.MP4", "GX010001.360", "IMG_1.CR2", "x.nef", "jpg", "x.", "")) assertFalse(name, PhotoFile.canEdit(name))
        assertTrue(PhotoFile("IMG_1.HIF", 1, 0).isHeif)
        assertFalse(PhotoFile("IMG_1.HIF", 1, 0).isRaw || PhotoFile("IMG_1.CR3", 1, 0).isHeif || PhotoFile("IMG_1.JPG", 1, 0).isHeif)
    }

    @Test
    fun `the same file has the same key on the phone and on the NAS`() {
        assertEquals(EditStore.keyOf("IMG_1.CR3", 5), EditStore.keyOf("img_1.cr3", 5))
        assertNotEquals(EditStore.keyOf("IMG_1.CR3", 5), EditStore.keyOf("IMG_1.CR3", 6))
        assertTrue(EditStore.keyOf("../a b/ü?.jpg", 1).none { it in "/\\?* " })
    }
}
