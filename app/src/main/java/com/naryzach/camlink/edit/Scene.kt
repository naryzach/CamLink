package com.naryzach.camlink.edit

import com.naryzach.camlink.raw.Light
import com.naryzach.camlink.raw.Matrix3
import com.naryzach.camlink.raw.RawPicture
import com.naryzach.camlink.raw.WhiteBalance
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt

/** How to read the photosites of a RAW photo, counted from its top left corner. */
class Mosaic(
    /** What they read without light, by their place in a block of 2x2. */
    val black: FloatArray,
    /** From there to colors that are balanced for the light, with green full at 1. */
    val gain: FloatArray,
    /** Where red is in the block: 0 or 1 to the right, and 0 or 1 down. */
    val red: FloatArray,
)

/** The maps of a photo that tell the shaders what is around a pixel. */
class Maps(
    /** The photo without its detail. */
    val blur: BlurMap,
    /** The photo without its finest detail. */
    val fine: BlurMap,
    val haze: HazeMap,
) {
    companion object {
        suspend fun of(overview: Overview): Maps {
            val small = overview.within(750)
            val stops = small.stops()
            val all = overview.stops()
            return Maps(
                BlurMap.of(small.width, small.height, stops, stops, max(2, max(small.width, small.height) / 36), 0.75f),
                BlurMap.of(overview.width, overview.height, all, all, max(1, (max(overview.width, overview.height) / 420f).roundToInt()), 0.45f),
                HazeMap.of(small, stops),
            )
        }
    }
}

/** A photo that has been opened, without its pixels: everything that has to be known to draw it. */
class Scene(
    /** The size as it is stored, which can be on its side. */
    val width: Int,
    val height: Int,
    /** How the camera was held, as in EXIF. */
    val orientation: Int,
    /** Null for a finished picture, like a JPEG. */
    val mosaic: Mosaic?,
    /** What red, green and blue were multiplied by for the light the camera saw. */
    private val asShot: FloatArray,
    private val fromXyz: DoubleArray,
    /** From there to linear sRGB, row by row. */
    val toSrgb: FloatArray,
    val curve: BaseCurve,
    /** The whole photo, small, in linear sRGB. */
    val overview: Overview,
    val noise: Noise,
    val maps: Maps,
) {
    val isRaw: Boolean get() = mosaic != null

    /** The light the camera saw. */
    val light: Light = WhiteBalance.light(asShot, fromXyz)

    /**
     * What an unedited photo looks like. A finished picture is left alone; a RAW photo needs a little of what the camera does for its own JPEGs.
     */
    val defaults: EditSettings = if (isRaw) EditSettings(sharpening = 40f, colorNoise = 25f) else EditSettings()

    /** The light that [settings] make neutral. */
    fun lightOf(settings: EditSettings) = Light(settings.temperature?.toDouble() ?: light.temperature, settings.tint?.toDouble() ?: light.tint)

    /** What to multiply red, green and blue by for the light in [settings], on top of what was done for the light the camera saw. */
    fun balance(settings: EditSettings): FloatArray {
        if (settings.temperature == null && settings.tint == null) return floatArrayOf(1f, 1f, 1f)
        val wanted = WhiteBalance.multipliers(lightOf(settings), fromXyz)
        return FloatArray(3) { wanted[it] / asShot[it] * asShot[1] }
    }

    /** From the colors of the photo as it was shot to those with [balance] applied, both in linear sRGB. */
    fun recoloring(balance: FloatArray): FloatArray {
        val there = DoubleArray(9) { toSrgb[it].toDouble() * balance[it % 3] }
        val back = Matrix3.inverse(DoubleArray(9) { toSrgb[it].toDouble() })
        return Matrix3.times(there, back).let { m -> FloatArray(9) { m[it].toFloat() } }
    }

    /** A guess at the light from the photo itself. */
    fun guessLight(): Light {
        val back = Matrix3.inverse(DoubleArray(9) { toSrgb[it].toDouble() })
        val seen = overview.within(250).recolored(FloatArray(9) { (back[it] / asShot[it / 3]).toFloat() }, floatArrayOf(1f, 1f, 1f))
        return AutoLight.find(seen, fromXyz, light)
    }

    /** The light in which a spot becomes grey that has the color [r], [g], [b] now, in linear sRGB as the photo was shot. */
    fun lightThatGreys(r: Float, g: Float, b: Float): Light {
        val seen = Matrix3.times(Matrix3.inverse(DoubleArray(9) { toSrgb[it].toDouble() }), r.toDouble(), g.toDouble(), b.toDouble())
        val least = max(1e-6, 0.02 * seen.max())
        return WhiteBalance.light(FloatArray(3) { (asShot[it] * max(seen[1], least) / max(seen[it], least)).toFloat() }, fromXyz)
    }

    companion object {
        private val SRGB = floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f)

        /** A camera that sees the way a screen shows. */
        private val SCREEN_FROM_XYZ = Matrix3.inverse(Matrix3.SRGB_TO_XYZ)

        /**
         * A RAW photo. [preview] is the JPEG the camera made of it, if there is one, as it is stored: the photo starts out looking like it.
         */
        suspend fun of(raw: RawPicture, camera: String?, orientation: Int, preview: Overview?): Scene {
            val fromXyz = raw.fromXyz ?: SCREEN_FROM_XYZ
            val toSrgb = if (raw.fromXyz == null) SRGB else CameraLook.toSrgb(raw.fromXyz, camera)
            val asShot = raw.asShot ?: WhiteBalance.multipliers(AutoLight.find(Overview.of(raw, floatArrayOf(1f, 1f, 1f)), fromXyz), fromXyz)
            val overview = Overview.of(raw, asShot).recolored(toSrgb, floatArrayOf(1f, 1f, 1f))
            val curve = preview?.let { match(overview, it) } ?: BaseCurve.STANDARD.brighter(raw.baseExposure)
            val left = raw.crop.left and 1
            val top = raw.crop.top and 1
            val black = FloatArray(4) { raw.black[((it shr 1) + top and 1) * 2 + (it + left and 1)] }
            val gain = FloatArray(3) { asShot[it] / (raw.white - raw.black.average().toFloat()) }
            val red = floatArrayOf(((raw.redAt and 1) + left and 1).toFloat(), ((raw.redAt shr 1) + top and 1).toFloat())
            return Scene(
                raw.crop.width, raw.crop.height, orientation, Mosaic(black, gain, red), asShot, fromXyz, toSrgb, curve, overview, Noise.of(raw, toSrgb, asShot), Maps.of(overview),
            )
        }

        /** A finished picture of [width] by [height]. [overview] is a small copy of it, and [noise] was measured on some of its pixels. */
        suspend fun of(width: Int, height: Int, orientation: Int, overview: Overview, noise: Noise) = Scene(
            width, height, orientation, null, floatArrayOf(1f, 1f, 1f), SCREEN_FROM_XYZ, SRGB, BaseCurve.PLAIN, overview, noise, Maps.of(overview),
        )

        /** Compares the photo with the camera's own picture, which may show only the middle of it. */
        private fun match(overview: Overview, preview: Overview): BaseCurve? {
            val scale = min(overview.width.toFloat() / preview.width, overview.height.toFloat() / preview.height)
            val w = preview.width * scale
            val h = preview.height * scale
            if (w * h < 0.3f * overview.width * overview.height) return null
            val columns = (300 * w / max(w, h)).roundToInt()
            val rows = (300 * h / max(w, h)).roundToInt()
            var scene = overview.resized(columns, rows, (overview.width - w) / 2, (overview.height - h) / 2, w, h)
            val camera = preview.resized(columns, rows)
            val colorless = camera.r.indices.all { kotlin.math.abs(camera.r[it] - camera.g[it]) + kotlin.math.abs(camera.b[it] - camera.g[it]) < 0.012f }
            if (colorless) {
                // the camera was set to black and white: only the brightness can be compared
                val grey = FloatArray(scene.r.size) { luminance(scene.r[it], scene.g[it], scene.b[it]) }
                scene = Overview(columns, rows, grey, grey, grey)
            }
            return BaseCurve.match(scene, camera)
        }
    }
}

/** Guesses the light of a photo whose file doesn't tell. */
internal object AutoLight {
    /**
     * Most photos have something grey in them, and the light is one that exists: somewhere between a bulb and the open shade. So this looks for the
     * light that makes the most of the photo nearly grey, and prefers those that are like [usual]. The colors in [scene] are the camera's own,
     * without any balance.
     */
    fun find(scene: Overview, fromXyz: DoubleArray, usual: Light = Light(5400.0, 10.0)): Light {
        val small = scene.within(250)
        val points = ArrayList<FloatArray>()
        for (i in small.r.indices) {
            val r = small.r[i]
            val g = small.g[i]
            val b = small.b[i]
            if (g < 0.004f || g > 0.9f || r < 0.001f || b < 0.001f || r > 0.9f || b > 0.9f) continue
            points += floatArrayOf(kotlin.math.log2(r / g), kotlin.math.log2(b / g), g.pow(0.33f))
        }
        if (points.size < 50) return usual
        var best = usual
        var most = -1.0
        for (step in 0..40) for (tint in -20..40 step 5) {
            val light = Light(1e6 / (100 + step * 7.5), tint.toDouble()) // from 10000 K to 2500 K
            val m = WhiteBalance.multipliers(light, fromXyz)
            val x = -kotlin.math.log2(m[0])
            val y = -kotlin.math.log2(m[2])
            var sum = 0.0
            for (p in points) {
                val d = (p[0] - x) * (p[0] - x) + (p[1] - y) * (p[1] - y)
                sum += p[2] / (1 + d * 120.0)
            }
            val far = (1e6 / light.temperature - 1e6 / usual.temperature) / 110
            val off = (tint - usual.tint) / 28.0
            val score = sum * kotlin.math.exp(-0.5 * (far * far + off * off))
            if (score > most) { most = score; best = light }
        }
        return best
    }
}
