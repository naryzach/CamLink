package com.naryzach.camlink.edit

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/** What the pixels of a picture on the graphics chip are made of. */
enum class Format(val channels: Int) { RGBA16F(4), RG16F(2), R16F(1), RGBA8(4) }

/** Numbers for the shaders to look up. A new [values] array means new numbers. */
class Table(val name: String, val width: Int, val height: Int, val format: Format, val values: FloatArray)

/** One step of drawing a photo: a shader makes a picture out of others. The same numbers always give the same picture. */
class Pass(
    val shader: String,
    /** The name of the picture it makes. An empty name is the screen, or whatever the finished picture goes to. */
    val slot: String,
    val width: Int,
    val height: Int,
    val format: Format,
    /** The pictures it reads, by their name in the shader. */
    val inputs: Map<String, String>,
    val uniforms: Map<String, FloatArray>,
    /** Whether the picture is needed in smaller sizes too. */
    val mips: Boolean = false,
)

class Drawing(val tables: List<Table>, val passes: List<Pass>)

/**
 * What to draw: [width] by [height] pixels of the finished picture, from [left], [top] on, at a size where [scale] pixels show one of the photo.
 * It may reach past the edges of the picture.
 */
class View(
    val scale: Float,
    val left: Int,
    val top: Int,
    val width: Int,
    val height: Int,
    /** Show this part of the photo and not only what is left of it after cropping. */
    val instead: Crop? = null,
    /** Mark what is pure black or white. */
    val warn: Boolean = false,
    /** Leave out what takes long and can hardly be seen while the picture moves. */
    val quick: Boolean = false,
    /** Whether it goes to a screen, where the bottom row comes first. */
    val toScreen: Boolean = false,
    /** What to show outside of the photo. */
    val around: FloatArray = floatArrayOf(0f, 0f, 0f),
)

/**
 * Works out the steps that develop a photo. The names of the pictures they start from are "mosaic" (the photosites of a RAW photo) and "photo" (the
 * pixels of any other). Everything the settings mean is decided here, so that the screen, the saved photo and the tests get the same.
 */
class Planner(private val scene: Scene) {
    private var curveFor: Float? = null
    private lateinit var curve: Table
    private var liftFor: List<Float>? = null
    private lateinit var lift: Table
    private var tonesFor: List<Any>? = null
    private lateinit var tones: Table
    private var huesFor: List<Any>? = null
    private lateinit var hues: Table
    private val fixed = listOf(
        Table("noise", Noise.STEPS, 1, Format.RG16F, FloatArray(2 * Noise.STEPS) { if (it % 2 == 0) scene.noise.lightness[it / 2] else scene.noise.color[it / 2] }),
        scene.maps.let { m ->
            val n = m.blur.a.size
            Table("blur", m.blur.width, m.blur.height, Format.RGBA16F, FloatArray(4 * n) {
                val i = it / 4
                when (it % 4) { 0 -> m.blur.a[i]; 1 -> m.blur.b[i]; 2 -> m.haze.clear.a[i]; else -> m.haze.clear.b[i] }
            })
        },
        scene.maps.fine.let { m -> Table("fine", m.width, m.height, Format.RG16F, FloatArray(2 * m.a.size) { if (it % 2 == 0) m.a[it / 2] else m.b[it / 2] }) },
    )

    private fun tables(s: EditSettings): List<Table> {
        if (curveFor != s.exposure) {
            curve = Table("curve", Tables.CURVE, 1, Format.R16F, Tables.curve(scene.curve, s.exposure))
            curveFor = s.exposure
        }
        val brightness = listOf(s.exposure, s.shadows, s.blacks, s.highlights, s.whites)
        if (liftFor != brightness) {
            lift = Table("lift", Tables.LIFT, 1, Format.R16F, Tables.lift(scene.curve, s))
            liftFor = brightness
        }
        if (tonesFor != listOf(s.contrast, s.curves)) {
            tones = Table("tones", Tables.TONES, 1, Format.RGBA16F, Tables.tones(s))
            tonesFor = listOf(s.contrast, s.curves)
        }
        if (huesFor != listOf(s.mixer, s.greys)) {
            hues = Table("hues", Tables.HUES, 1, Format.RGBA16F, Tables.hues(s))
            huesFor = listOf(s.mixer, s.greys)
        }
        return fixed + curve + lift + tones + hues
    }

    fun plan(settings: EditSettings, view: View): Drawing {
        val framing = Framing(scene.width, scene.height, scene.orientation, view.instead?.let { settings.copy(crop = it) } ?: settings)
        val scale = view.scale
        val passes = ArrayList<Pass>()

        // the part to work on: what can be seen, and a little around it for the steps that look at the neighbors
        val sharpening = settings.sharpening > 0 && scale > 0.4f && !view.quick
        val quieting = (settings.noise > 0 || settings.colorNoise > 0) && !view.quick
        val margin = (if (sharpening) 8 else 0) + if (quieting) 24 else 0
        val wide = ceil(framing.width * scale).toInt().coerceAtLeast(1)
        val high = ceil(framing.height * scale).toInt().coerceAtLeast(1)
        val left = (view.left - margin).coerceIn(0, wide - 1)
        val top = (view.top - margin).coerceIn(0, high - 1)
        val width = (view.left + view.width + margin).coerceIn(left + 1, wide) - left
        val height = (view.top + view.height + margin).coerceIn(top + 1, high) - top
        val toPhoto = Affine.move(left.toFloat(), top.toFloat()).then(Affine.scale(1 / scale)).then(framing.toStored)
        val place = mapOf("toPhoto" to toPhoto.toMatrix(), "size" to floatArrayOf(scene.width.toFloat(), scene.height.toFloat()), "lens" to framing.lens)

        // the photo's own pixels
        val balance = scene.balance(settings)
        val image: String
        val window: FloatArray
        val texels: Float // of the image per pixel of the photo
        if (scene.mosaic == null) {
            image = "photo"
            window = floatArrayOf(0f, 0f, 1f / scene.width, 1f / scene.height)
            texels = 1f
        } else {
            val m = scene.mosaic
            val full = "full" to FloatArray(3) { m.gain[it] / m.gain[1] }
            val reading = mapOf("black" to m.black, "gain" to m.gain, "red" to m.red)
            if (scale <= WHOLE_UNTIL) {
                val w = scene.width / 2
                val h = scene.height / 2
                passes += Pass("half", "half", w, h, Format.RGBA16F, mapOf("mosaic" to "mosaic"), reading + ("corner" to floatArrayOf(0f, 0f)) + full, mips = true)
                image = "half"
                window = floatArrayOf(0f, 0f, 0.5f / w, 0.5f / h)
                texels = 0.5f
            } else {
                val part = partOfPhoto(toPhoto, width, height, framing.lens)
                val corner = "corner" to floatArrayOf(part[0].toFloat(), part[1].toFloat())
                val w = part[2] - part[0]
                val h = part[3] - part[1]
                passes += Pass("slopes", "slopes", w, h, Format.RG16F, mapOf("mosaic" to "mosaic"), reading + corner)
                passes += Pass("green", "greens", w, h, Format.RG16F, mapOf("mosaic" to "mosaic", "slopes" to "slopes"), reading + corner)
                passes += Pass("colors", "full", w, h, Format.RGBA16F, mapOf("greens" to "greens"), mapOf(corner, "red" to m.red, full), mips = scale < 1)
                image = "full"
                window = floatArrayOf(part[0].toFloat(), part[1].toFloat(), 1f / w, 1f / h)
                texels = 1f
            }
        }
        passes += Pass(
            "source", "source", width, height, Format.RGBA16F, mapOf("image" to image),
            place + mapOf(
                "window" to window, "sharp" to one(scale >= texels * 0.99f && (scale > texels * 1.01f || framing.toStored.isTilted || framing.lens[0] != 0f)),
                "isRaw" to one(scene.isRaw), "balance" to balance, "colors" to columns(scene.toSrgb),
            ),
        )
        var source = "source"
        if (quieting) source = quiet(passes, settings, scale, width, height)

        // brightness and color
        val corners = settings.corners / 100 * 1.6f
        val crop = Framing(scene.width, scene.height, scene.orientation, settings).let { floatArrayOf(it.crop.left, it.crop.top, it.crop.right, it.crop.bottom) }
        val half = floatArrayOf((crop[2] - crop[0]) / 2 * framing.unit * scale, (crop[3] - crop[1]) / 2 * framing.unit * scale)
        val middle = floatArrayOf(((crop[0] + crop[2]) / 2 - framing.crop.left) * framing.unit * scale, ((crop[1] + crop[3]) / 2 - framing.crop.top) * framing.unit * scale)
        val start = 0.1f + 0.8f * settings.vignetteMidpoint / 100
        val spread = 0.12f + 1.1f * settings.vignetteFeather / 100
        val local = settings.clarity != 0f || settings.texture != 0f || settings.dehaze != 0f
        val lifts = Tables.hasLift(settings)
        val recolor = scene.recoloring(balance)
        val air = scene.maps.haze.light
        passes += Pass(
            "develop", "developed", width, height, Format.RGBA16F,
            mapOf("source" to source, "blur" to "blur", "fine" to "fine", "curve" to "curve", "lift" to "lift", "tones" to "tones", "hues" to "hues"),
            place + mapOf(
                "frame" to floatArrayOf(1 / half[0], 1 / half[1], (left - middle[0]) / half[0], (top - middle[1]) / half[1]),
                "exposure" to floatArrayOf(settings.exposure),
                "uses" to floatArrayOf(if (lifts) 1f else 0f, if (Tables.hasTones(settings)) 1f else 0f, if (Tables.hasHues(settings)) 1f else 0f, if (lifts || local) 1f else 0f),
                "local" to floatArrayOf(settings.clarity / 100, settings.texture / 100, settings.dehaze / 100),
                "haze" to FloatArray(3) { max(0.001f, recolor[3 * it] * air[0] + recolor[3 * it + 1] * air[1] + recolor[3 * it + 2] * air[2]) },
                "vignette" to floatArrayOf(settings.vignette / 100 * if (settings.vignette < 0) 3f else 2f, start - spread / 2, 1 / spread),
                "corners" to floatArrayOf(corners),
                "chroma" to floatArrayOf(settings.vibrance / 100, settings.saturation / 100, one(settings.monochrome)[0]),
                "gradeShadows" to grade(settings.gradeShadows), "gradeMidtones" to grade(settings.gradeMidtones), "gradeHighlights" to grade(settings.gradeHighlights),
                "gradeBalance" to floatArrayOf(settings.gradeBalance / 100),
            ),
        )

        // the finishing touches
        val longer = max(framing.width, framing.height)
        val speck = (1f + 5f * settings.grainSize / 100) * max(scene.width, scene.height) / 6000
        val isPlain = !scene.isRaw && settings == EditSettings().withFramingOf(settings)
        passes += Pass(
            "finish", "", view.width, view.height, Format.RGBA8, mapOf("developed" to "developed"),
            mapOf(
                "offset" to floatArrayOf((view.left - left).toFloat(), (view.top - top).toFloat()),
                "sharpen" to floatArrayOf(
                    if (sharpening) settings.sharpening / 100 * 3.4f * ((scale - 0.4f) / 0.4f).coerceIn(0f, 1f) else 0f,
                    max(0.45f, settings.sharpenRadius * 0.8f * scale), settings.sharpenMasking / 100 * 0.12f, 0f,
                ),
                "grain" to floatArrayOf(settings.grain / 100 * 0.25f, 1 / scale, 1 / speck, longer % 97 + 0.5f),
                "at" to floatArrayOf(view.left.toFloat(), view.top.toFloat()),
                "dither" to floatArrayOf(if (isPlain) 0f else 0.5f / 255),
                "flip" to floatArrayOf(if (view.toScreen) view.height.toFloat() else 0f),
                "warn" to one(view.warn),
                "around" to view.around,
            ),
        )
        return Drawing(tables(settings), passes)
    }

    /** Takes the noise out in several rounds that look farther and farther away (P. Burt, 1981; H. Dammertz and others, 2010). */
    private fun quiet(passes: MutableList<Pass>, settings: EditSettings, scale: Float, width: Int, height: Int): String {
        passes += Pass("split", "quiet", width, height, Format.RGBA16F, mapOf("source" to "source"), emptyMap())
        var from = "quiet"
        val lightness = settings.noise / 100
        val color = settings.colorNoise / 100
        // seen from afar the noise averages out by itself
        val left = min(1f, scale)
        var round = 0
        for (step in 0..4) {
            val apart = (1 shl step) * scale
            if (apart < 0.6f) continue
            val to = if (from == "quietA") "quietB" else "quietA"
            // each round leaves less for the next
            val rest = left * if (round == 0) 1f else 0.5f.pow(round)
            passes += Pass(
                "quiet", to, width, height, Format.RGBA16F, mapOf("image" to from, "noise" to "noise"),
                mapOf(
                    "apart" to floatArrayOf(max(1f, apart)),
                    "strength" to floatArrayOf(if (step < 3) 4.5f * lightness * rest else 0f, 9f * sqrt(color) * rest),
                ),
            )
            from = to
            round++
        }
        if (round == 0) {
            passes.removeAt(passes.lastIndex)
            return "source"
        }
        passes += Pass("join", "clean", width, height, Format.RGBA16F, mapOf("image" to from), emptyMap())
        return "clean"
    }

    /** The pixels of the photo that are needed, in steps so that moving the picture a little needs no others: left, top, right, bottom. */
    private fun partOfPhoto(toPhoto: Affine, width: Int, height: Int, lens: FloatArray): IntArray {
        var x0 = Float.MAX_VALUE
        var y0 = Float.MAX_VALUE
        var x1 = -Float.MAX_VALUE
        var y1 = -Float.MAX_VALUE
        val w = scene.width.toFloat()
        val h = scene.height.toFloat()
        // the lens correction bends the edges, so look at some points along them
        for (i in 0..8) for ((px, py) in listOf(i / 8f to 0f, i / 8f to 1f, 0f to i / 8f, 1f to i / 8f)) {
            val x = toPhoto.x(px * width, py * height)
            val y = toPhoto.y(px * width, py * height)
            val dx = x - w / 2
            val dy = y - h / 2
            val f = (1 + lens[0] * (dx * dx + dy * dy) / (0.25f * (w * w + h * h))) * lens[1]
            x0 = min(x0, w / 2 + dx * f); x1 = max(x1, w / 2 + dx * f)
            y0 = min(y0, h / 2 + dy * f); y1 = max(y1, h / 2 + dy * f)
        }
        val spare = 12
        val left = floor((x0 - spare) / STEP).toInt() * STEP
        val top = floor((y0 - spare) / STEP).toInt() * STEP
        val right = ceil((x1 + spare) / STEP).toInt() * STEP
        val bottom = ceil((y1 + spare) / STEP).toInt() * STEP
        val l = left.coerceIn(0, scene.width - 2)
        val t = top.coerceIn(0, scene.height - 2)
        return intArrayOf(l, t, right.coerceIn(l + 2, scene.width), bottom.coerceIn(t + 2, scene.height))
    }

    private fun grade(tone: Tone): FloatArray {
        val hue = tone.hue / 180 * PI
        val much = tone.strength / 100 * 0.13f
        return floatArrayOf((much * cos(hue)).toFloat(), (much * sin(hue)).toFloat(), tone.luminance / 100 * 0.35f, one(tone.strength != 0f || tone.luminance != 0f)[0])
    }

    private fun one(yes: Boolean) = floatArrayOf(if (yes) 1f else 0f)

    private fun columns(m: FloatArray) = FloatArray(9) { m[it % 3 * 3 + it / 3] }

    private val Affine.isTilted: Boolean get() = abs(a) > 1e-6f && abs(b) > 1e-6f

    private fun Float.pow(n: Int): Float { var v = 1f; repeat(n) { v *= this }; return v }

    companion object {
        /** Up to this size a RAW photo is drawn from its version of half the size. */
        private const val WHOLE_UNTIL = 0.68f
        private const val STEP = 256
    }
}
