package com.naryzach.camlink.edit

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.log2
import kotlin.math.max
import kotlin.math.pow

/** What the sliders mean, worked out as tables that the shaders look things up in. */
internal object Tables {
    const val CURVE = 1024
    const val LIFT = 256
    const val TONES = 1024
    const val HUES = 256

    /** The curve table goes from 0 to [BRIGHTEST], in steps that grow with the light: about even up to 1/[EVEN], then in stops. */
    const val BRIGHTEST = 16f
    const val EVEN = 1024f

    /** The lift table goes from here to here, in stops. */
    const val LIFT_FROM = -14f
    const val LIFT_TO = 4f

    /** From light, after all changes to its brightness, to the values of the picture. */
    fun curve(base: BaseCurve, exposure: Float): FloatArray {
        val stops = log2(1 + BRIGHTEST * EVEN)
        val gain = 2f.pow(exposure)
        return FloatArray(CURVE) { base.at(soften((2f.pow(it * stops / (CURVE - 1)) - 1) / EVEN, gain, base.isPlain)) }
    }

    /**
     * More exposure pushes the brightest parts past white. Instead of cutting them off, this bends the bright half so that what was white before
     * still just is. Without more exposure it changes nothing.
     */
    private fun soften(x: Float, gain: Float, isPlain: Boolean): Float {
        val knee = if (isPlain) 0.5f else 0.25f
        if (gain <= 1f || x <= knee) return x
        val s = (x - knee) / (1 - knee)
        val most = (gain - knee) / (1 - knee)
        return knee + (1 - knee) * s * (1 + s / (most * most)) / (1 + s)
    }

    /**
     * How many stops to add, by how bright the surroundings are (in stops, after the exposure). Working on the surroundings and not on each pixel
     * keeps the detail in the bright and dark parts. A brighter place always stays brighter than a darker one.
     */
    fun lift(base: BaseCurve, s: EditSettings): FloatArray {
        val gain = 2f.pow(s.exposure)
        val shadows = s.shadows / 100
        val blacks = s.blacks / 100
        val highlights = s.highlights / 100
        val whites = s.whites / 100
        val step = (LIFT_TO - LIFT_FROM) / (LIFT - 1)
        val out = FloatArray(LIFT)
        var last = Float.NEGATIVE_INFINITY
        for (i in 0 until LIFT) {
            val stops = LIFT_FROM + i * step
            val d = base.at(soften(2f.pow(stops), gain, base.isPlain))
            var add = shadows * (if (shadows > 0) 1.9f else 1.7f) * ramp(d, 0f, 0.10f) * (1 - ramp(d, 0.12f, 0.52f))
            add += blacks * (if (blacks > 0) 1.6f else 2.2f) * (1 - ramp(d, 0.03f, 0.32f))
            add += highlights * (if (highlights > 0) 0.9f else 1.8f) * ramp(d, 0.42f, 0.92f)
            add += whites * (if (whites > 0) 0.8f else 0.9f) * ramp(d, 0.65f, 1f)
            val sum = max(stops + add, last + 0.2f * step)
            last = sum
            out[i] = sum - stops
        }
        return out
    }

    private fun ramp(x: Float, from: Float, to: Float): Float {
        val t = ((x - from) / (to - from)).coerceIn(0f, 1f)
        return t * t * (3 - 2 * t)
    }

    fun hasLift(s: EditSettings) = s.shadows != 0f || s.blacks != 0f || s.highlights != 0f || s.whites != 0f

    fun hasTones(s: EditSettings) = s.contrast != 0f || s.curves != ToneCurves()

    /** Contrast and the tone curves, for red, green and blue: four numbers per entry. */
    fun tones(s: EditSettings): FloatArray {
        val all = Spline(s.curves.all)
        val each = listOf(Spline(s.curves.red), Spline(s.curves.green), Spline(s.curves.blue))
        val out = FloatArray(4 * TONES)
        for (i in 0 until TONES) {
            val v = all.at(contrast(i / (TONES - 1f), s.contrast / 100))
            for (c in 0..2) out[4 * i + c] = each[c].at(v)
            out[4 * i + 3] = 1f
        }
        return out
    }

    /** Steeper or flatter around middle grey. Black and white stay where they are. */
    private fun contrast(x: Float, amount: Float): Float {
        if (amount == 0f || x <= 0f || x >= 1f) return x
        val power = 2f.pow(amount * 0.6f)
        val from = ln(MIDDLE / (1 - MIDDLE))
        return 1 / (1 + exp(-(from + power * (ln(x / (1 - x)) - from))))
    }

    private const val MIDDLE = 0.46f

    /** Where the eight colors of the mixer are on the wheel of Oklab, in degrees. */
    val HUES_OF_COLORS = floatArrayOf(25f, 58f, 105f, 145f, 200f, 257f, 300f, 345f)

    fun hasHues(s: EditSettings) = if (s.monochrome) s.greys.any { it != 0f } else s.mixer.any { it != ColorMix() }

    /** For each hue: how far to turn it (in radians), a factor for how colorful it is, how much lighter it gets, and the same for black and white. */
    fun hues(s: EditSettings): FloatArray {
        val out = FloatArray(4 * HUES)
        for (i in 0 until HUES) {
            val hue = i * 360f / (HUES - 1)
            for (c in 0 until EditSettings.COLORS) {
                val share = share(hue, c)
                if (share == 0f) continue
                val mix = s.mixer[c]
                out[4 * i] += share * mix.hue / 100 * (30 * PI / 180).toFloat()
                out[4 * i + 1] += share * (1 + mix.saturation / 100)
                out[4 * i + 2] += share * mix.luminance / 100 * 0.2f
                out[4 * i + 3] += share * s.greys[c] / 100 * 0.3f
            }
        }
        return out
    }

    /** How much of a hue belongs to a color: all of it in the middle, and less and less up to the middle of the next. */
    private fun share(hue: Float, color: Int): Float {
        val n = EditSettings.COLORS
        val here = HUES_OF_COLORS[color]
        val off = (hue - here).mod(360f).let { if (it > 180) it - 360 else it }
        val room = if (off >= 0) (HUES_OF_COLORS[(color + 1) % n] - here).mod(360f) else (here - HUES_OF_COLORS[(color + n - 1) % n]).mod(360f)
        val t = kotlin.math.abs(off) / room
        return if (t >= 1) 0f else (0.5 + 0.5 * cos(PI * t)).toFloat()
    }
}

/** A smooth curve through some points that never overshoots them (F. Fritsch and R. Carlson, 1980). It is level before the first and after the last. */
class Spline(private val points: List<CurvePoint>) {
    private val slopes = FloatArray(points.size)

    init {
        val n = points.size
        val steps = FloatArray(max(0, n - 1)) { (points[it + 1].y - points[it].y) / (points[it + 1].x - points[it].x) }
        for (i in 0 until n) slopes[i] = when {
            n < 2 -> 0f
            i == 0 -> steps[0]
            i == n - 1 -> steps[n - 2]
            steps[i - 1] * steps[i] <= 0 -> 0f
            else -> {
                val a = points[i].x - points[i - 1].x
                val b = points[i + 1].x - points[i].x
                3 * (a + b) / ((2 * b + a) / steps[i - 1] + (b + 2 * a) / steps[i])
            }
        }
    }

    fun at(x: Float): Float {
        if (points.size < 2) return x
        if (x <= points.first().x) return points.first().y
        if (x >= points.last().x) return points.last().y
        val i = points.indexOfLast { it.x <= x }
        val (x0, y0) = points[i]
        val (x1, y1) = points[i + 1]
        val h = x1 - x0
        val t = (x - x0) / h
        val u = 1 - t
        return (y0 * (1 + 2 * t) * u * u + slopes[i] * h * t * u * u + y1 * t * t * (3 - 2 * t) - slopes[i + 1] * h * t * t * u).coerceIn(0f, 1f)
    }
}
