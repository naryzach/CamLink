package com.naryzach.camlink.edit

import kotlin.math.abs
import kotlin.math.log2
import kotlin.math.max
import kotlin.math.pow

/**
 * How bright a photosite's light is shown: from linear light (1 is where green is full) to the values of a picture, from 0 to 1. For a RAW photo
 * this is what gives it contrast and rolls off its highlights, as film does.
 */
class BaseCurve private constructor(private val knots: FloatArray?) {
    /** The curve is the plain one of picture files: the photo already looks the way it should. */
    val isPlain: Boolean get() = knots == null

    fun at(x: Float): Float {
        if (x <= 0f) return 0f
        val c = knots ?: return if (x >= 1f) 1f else Srgb.encode(x)
        val at = (log2(x) - FIRST) / STEP
        if (at <= 0f) return c[0] * x / DARKEST // straight to zero
        if (at >= c.size - 1) return c.last()
        val i = at.toInt()
        // a smooth line through the knots that never turns back
        val slope = c[i + 1] - c[i]
        val a = slopeAt(c, i)
        val b = slopeAt(c, i + 1)
        val t = at - i
        return (((a + b - 2 * slope) * t + 3 * slope - 2 * a - b) * t + a) * t + c[i]
    }

    /** The same curve for a photo that is to start out [stops] brighter. */
    fun brighter(stops: Float): BaseCurve {
        if (stops == 0f || isPlain) return this
        return BaseCurve(FloatArray(COUNT) { at(2f.pow(FIRST + it * STEP + stops)) })
    }

    private fun slopeAt(c: FloatArray, i: Int): Float {
        if (i == 0 || i == c.size - 1) return 0f.takeIf { i > 0 } ?: (c[1] - c[0])
        val before = c[i] - c[i - 1]
        val after = c[i + 1] - c[i]
        return if (before <= 0 || after <= 0) 0f else 2 * before * after / (before + after)
    }

    companion object {
        private const val FIRST = -9f
        private const val STEP = 0.25f
        private const val COUNT = 41
        private val DARKEST = 2f.pow(FIRST)

        val PLAIN = BaseCurve(null)

        /** How Canon's "standard" picture style does it, measured on an EOS R6 Mark II, from 9 stops below full to 1 above in half stops. */
        private val STANDARD_KNOTS = floatArrayOf(
            0.0252f, 0.0350f, 0.0495f, 0.0705f, 0.0995f, 0.1400f, 0.1950f, 0.2690f, 0.3600f, 0.4560f, 0.5530f,
            0.6370f, 0.7080f, 0.7700f, 0.8310f, 0.8950f, 0.9480f, 0.9780f, 0.9920f, 0.9980f, 1f,
        ).let { half -> FloatArray(COUNT) { if (it % 2 == 0) half[it / 2] else (half[it / 2] + half[it / 2 + 1]) / 2 } }

        val STANDARD = BaseCurve(STANDARD_KNOTS)

        /**
         * Finds the curve that gives the camera's own picture of the shot. [scene] and [camera] are the same view at the same size; [scene] is what
         * comes out of the RAW data. Every color of every pixel says what one brightness became. The odd ones out (edges, corrections of the lens)
         * count for less, and where the photo says nothing the curve keeps the shape of the standard one.
         */
        fun match(scene: Overview, camera: Overview): BaseCurve {
            require(scene.width == camera.width && scene.height == camera.height)
            val n = scene.r.size
            val at = FloatArray(3 * n)
            val want = FloatArray(3 * n)
            var count = 0
            for (i in 0 until n) {
                val brightest = max(camera.r[i], max(camera.g[i], camera.b[i]))
                if (brightest > 0.93f || max(scene.r[i], max(scene.g[i], scene.b[i])) > 0.97f) continue // may have been cut off
                for (c in 0..2) {
                    val x = (if (c == 0) scene.r else if (c == 1) scene.g else scene.b)[i]
                    val y = (if (c == 0) camera.r else if (c == 1) camera.g else camera.b)[i]
                    if (x < DARKEST || y < 0.0006f) continue
                    at[count] = ((log2(x) - FIRST) / STEP).coerceIn(0f, COUNT - 1.001f)
                    want[count++] = Srgb.encode(y)
                }
            }
            if (count < 2000) return STANDARD
            val c = DoubleArray(COUNT) { STANDARD_KNOTS[it].toDouble() }
            repeat(6) {
                // least squares for the difference from the standard curve, which is held smooth
                val a = Array(COUNT) { DoubleArray(COUNT + 1) }
                var total = 0.0
                for (s in 0 until count) {
                    val i = at[s].toInt()
                    val t = (at[s] - i).toDouble()
                    val off = want[s] - (c[i] * (1 - t) + c[i + 1] * t)
                    val w = 1 / (1 + (off / 0.03) * (off / 0.03))
                    val y = want[s] - (STANDARD_KNOTS[i] * (1 - t) + STANDARD_KNOTS[i + 1] * t)
                    a[i][i] += w * (1 - t) * (1 - t)
                    a[i][i + 1] += w * t * (1 - t)
                    a[i + 1][i] += w * t * (1 - t)
                    a[i + 1][i + 1] += w * t * t
                    a[i][COUNT] += w * (1 - t) * y
                    a[i + 1][COUNT] += w * t * y
                    total += w
                }
                val stiff = total * 3e-3
                for (k in 1 until COUNT - 1) for ((i, p) in listOf(k - 1 to 1.0, k to -2.0, k + 1 to 1.0)) for ((j, q) in listOf(k - 1 to 1.0, k to -2.0, k + 1 to 1.0)) a[i][j] += stiff * p * q
                for (k in 0 until COUNT) a[k][k] += total * 2e-6
                a[COUNT - 1][COUNT - 1] += total
                val d = solve(a)
                for (k in 0 until COUNT) c[k] = STANDARD_KNOTS[k] + d[k]
            }
            val out = FloatArray(COUNT)
            for (k in 0 until COUNT) out[k] = max(c[k].toFloat().coerceIn(0f, 1f), if (k == 0) 0.002f else out[k - 1])
            // a picture that is nothing like the RAW data says nothing about the curve
            val strange = (0 until COUNT).any { abs(out[it] - STANDARD_KNOTS[it]) > 0.45f }
            return if (strange) STANDARD else BaseCurve(out)
        }

        /** Gauss elimination for equations that are sure to have an answer. */
        private fun solve(a: Array<DoubleArray>): DoubleArray {
            val n = a.size
            for (k in 0 until n) {
                val best = (k until n).maxByOrNull { abs(a[it][k]) }!!
                val row = a[best]; a[best] = a[k]; a[k] = row
                for (i in k + 1 until n) {
                    val f = a[i][k] / row[k]
                    if (f != 0.0) for (j in k..n) a[i][j] -= f * row[j]
                }
            }
            val x = DoubleArray(n)
            for (i in n - 1 downTo 0) {
                var v = a[i][n]
                for (j in i + 1 until n) v -= a[i][j] * x[j]
                x[i] = v / a[i][i]
            }
            return x
        }
    }
}
