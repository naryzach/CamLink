package com.naryzach.camlink.edit

import kotlin.math.log2
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt

/** What the "Auto" button does for the brightness of a photo. */
object Auto {
    /**
     * Brings the middle of the photo to a pleasant brightness, takes back what that costs in bright and dark places, and lets the brightest and
     * darkest spots come close to white and black. Works on a small copy of the photo with the same tables the shaders use.
     */
    fun light(scene: Scene, now: EditSettings): EditSettings {
        val stops = scene.overview.within(160).stops().sortedArray()
        val plain = now.copy(exposure = 0f, contrast = 0f, highlights = 0f, shadows = 0f, whites = 0f, blacks = 0f)
        fun shown(s: EditSettings): (Float) -> Float {
            val curve = Tables.curve(scene.curve, s.exposure)
            val lift = Tables.lift(scene.curve, s)
            return { at ->
                val here = at + s.exposure
                val i = ((here - Tables.LIFT_FROM) / (Tables.LIFT_TO - Tables.LIFT_FROM) * (Tables.LIFT - 1)).roundToInt().coerceIn(0, Tables.LIFT - 1)
                val light = 2f.pow(here + lift[i])
                val t = log2(1 + light * Tables.EVEN) / log2(1 + Tables.BRIGHTEST * Tables.EVEN)
                curve[(t * (Tables.CURVE - 1)).roundToInt().coerceIn(0, Tables.CURVE - 1)]
            }
        }
        fun mean(s: EditSettings): Float { val f = shown(s); return stops.sumOf { f(it).toDouble() }.toFloat() / stops.size }
        fun share(s: EditSettings, test: (Float) -> Boolean): Float { val f = shown(s); return stops.count { test(f(it)) }.toFloat() / stops.size }
        fun at(s: EditSettings, part: Float) = shown(s)(stops[(part * (stops.size - 1)).toInt()])

        // Dark photos are often meant to be dark, and bright ones bright, so go only part of the way.
        val before = mean(plain)
        val target = before + (0.45f - before) * 0.65f
        var s = plain.copy(exposure = solve(-2.5f, 2.5f) { mean(plain.copy(exposure = it)) - target })
        s = s.copy(exposure = (s.exposure * 20).roundToInt() / 20f)

        val bright = share(s) { it > 0.88f }
        val dark = share(s) { it < 0.14f }
        s = s.copy(highlights = tens(-min(80f, 260 * bright)), shadows = tens(min(60f, 130 * dark)))
        s = s.copy(whites = tens(solve(-60f, 60f) { at(s.copy(whites = it), 0.996f) - 0.965f } * 0.8f))
        s = s.copy(blacks = tens(solve(-50f, 30f) { at(s.copy(blacks = it), 0.006f) - 0.03f } * 0.8f))
        // a flat photo gets a little contrast
        val flat = at(s, 0.9f) - at(s, 0.1f)
        return s.copy(contrast = tens(((0.62f - flat) * 70).coerceIn(0f, 25f)), vibrance = max(now.vibrance, 10f))
    }

    private fun tens(x: Float) = (x / 5).roundToInt() * 5f

    /** Where a rising function crosses zero, or the end that comes closest. */
    private inline fun solve(from: Float, to: Float, rising: (Float) -> Float): Float {
        var low = from
        var high = to
        repeat(12) {
            val middle = (low + high) / 2
            if (rising(middle) < 0) low = middle else high = middle
        }
        return (low + high) / 2
    }
}

/** How many pixels there are of each brightness, from 0 to 255. */
class Histogram(val red: IntArray, val green: IntArray, val blue: IntArray) {
    companion object {
        /** [rgba] are the four numbers of one pixel after the other. */
        fun of(rgba: ByteArray): Histogram {
            val out = Histogram(IntArray(256), IntArray(256), IntArray(256))
            for (i in 0 until rgba.size / 4) {
                out.red[rgba[4 * i].toInt() and 0xFF]++
                out.green[rgba[4 * i + 1].toInt() and 0xFF]++
                out.blue[rgba[4 * i + 2].toInt() and 0xFF]++
            }
            return out
        }
    }
}
