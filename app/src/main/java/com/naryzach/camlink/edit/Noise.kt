package com.naryzach.camlink.edit

import com.naryzach.camlink.raw.RawPicture
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * How strong the noise of a photo is, from black to white: in lightness and in color, both on the scale of Oklab. Knowing it lets the same slider
 * do the same for a photo taken at ISO 100 and at ISO 25600.
 */
class Noise(val lightness: FloatArray, val color: FloatArray) {
    companion object {
        const val STEPS = 16

        /**
         * For a RAW photo. Its noise has two parts: one that is always there, and one that grows with the light. Both show in how much photosites
         * of one color differ from their neighbors where the photo is plain. [toSrgb] and [asShot] tell what becomes of it in the picture.
         */
        suspend fun of(raw: RawPicture, toSrgb: FloatArray, asShot: FloatArray): Noise {
            val (always, withLight) = measure(raw)
            val lightness = FloatArray(STEPS)
            val color = FloatArray(STEPS)
            for (i in 0 until STEPS) {
                // a grey of this lightness, and how it changes when one photosite color does
                val grey = (i / (STEPS - 1f)).let { it * it * it }
                val here = Oklab.of(grey, grey, grey)
                var light = 0f
                var tint = 0f
                for (c in 0..2) {
                    val seen = grey / asShot[c]
                    val spread = sqrt(always + withLight * seen) * asShot[c]
                    val there = Oklab.of(grey + toSrgb[c] * spread, grey + toSrgb[3 + c] * spread, grey + toSrgb[6 + c] * spread)
                    light += (there[0] - here[0]) * (there[0] - here[0])
                    tint += ((there[1] - here[1]) * (there[1] - here[1]) + (there[2] - here[2]) * (there[2] - here[2])) / 2
                }
                lightness[i] = sqrt(light).coerceIn(0.002f, 0.2f)
                color[i] = sqrt(tint).coerceIn(0.002f, 0.2f)
            }
            return Noise(lightness, color)
        }

        /** The noise of photosites as a variance: what is always there, and what comes with light. A full photosite is 1. */
        internal suspend fun measure(raw: RawPicture): Pair<Float, Float> {
            val crop = raw.crop
            val left = crop.left + (crop.left and 1)
            val top = crop.top + (crop.top and 1)
            val columns = (crop.right - left) / BLOCK
            val rows = (crop.bottom - top) / BLOCK
            val means = FloatArray(columns * rows)
            val spreads = FloatArray(columns * rows)
            val green = if (raw.redAt == 0 || raw.redAt == 3) 1 else 0 // the place of the green in the first row
            val black = raw.black[green]
            val full = raw.white - black
            inParts(rows) { from, to ->
                for (r in from until to) for (c in 0 until columns) {
                    var sum = 0.0
                    var squares = 0.0
                    var count = 0
                    // a square of green photosites that are two apart, each compared with the two beside it, which takes out slopes
                    for (y in 0 until BLOCK step 2) for (x in 2 until BLOCK - 2 step 2) {
                        val at = (top + r * BLOCK + y) * raw.width + left + c * BLOCK + x + green
                        val v = (raw.samples[at].toInt() and 0xFFFF).toDouble()
                        val d = v - ((raw.samples[at - 2].toInt() and 0xFFFF) + (raw.samples[at + 2].toInt() and 0xFFFF)) / 2.0
                        sum += v
                        squares += d * d
                        count++
                    }
                    means[r * columns + c] = ((sum / count - black) / full).toFloat()
                    spreads[r * columns + c] = (squares / count / 1.5 / full / full).toFloat() // the difference has one and a half times the noise
                }
            }
            return line(means, spreads)
        }

        private const val BLOCK = 16

        /** Fits a line through the quietest blocks of each brightness: they are the ones that show nothing but noise. */
        private fun line(means: FloatArray, spreads: FloatArray): Pair<Float, Float> {
            val x = ArrayList<Float>()
            val y = ArrayList<Float>()
            val bins = 24
            val sorted = Array(bins) { ArrayList<Pair<Float, Float>>() }
            for (i in means.indices) {
                val m = means[i]
                if (m > 0.9f || m < -0.01f) continue
                sorted[(sqrt(max(m, 0f)) * bins).toInt().coerceIn(0, bins - 1)] += m to spreads[i]
            }
            for (bin in sorted) {
                if (bin.size < 40) continue
                bin.sortBy { it.second }
                val pick = bin[bin.size / 8]
                // the quietest of many are a little too quiet by chance
                x += pick.first
                y += pick.second * 1.15f
            }
            if (x.isEmpty()) return 4e-7f to 4e-5f
            if (x.size == 1) return 1e-7f to max(1e-6f, y[0] / max(x[0], 0.02f))
            // least squares in which every point counts by how far it is off in proportion
            var a11 = 0.0; var a12 = 0.0; var a22 = 0.0; var b1 = 0.0; var b2 = 0.0
            for (i in x.indices) {
                val w = 1.0 / (y[i].toDouble() * y[i] + 1e-16)
                a11 += w; a12 += w * x[i]; a22 += w * x[i] * x[i]
                b1 += w * y[i]; b2 += w * x[i] * y[i]
            }
            val det = a11 * a22 - a12 * a12
            var always = if (det > 0) (b1 * a22 - b2 * a12) / det else 0.0
            var withLight = if (det > 0) (a11 * b2 - a12 * b1) / det else 0.0
            if (withLight < 0) { withLight = 0.0; always = b1 / a11 }
            if (always < 0) { always = 0.0; withLight = b2 / a22 }
            return always.toFloat().coerceIn(1e-9f, 0.01f) to withLight.toFloat().coerceIn(1e-7f, 0.05f)
        }

        /**
         * For a finished picture: [argb] are pixels at their full size. The camera has already taken most of the noise away, so there is always
         * assumed to be a little.
         */
        fun of(width: Int, height: Int, argb: IntArray): Noise {
            val light = Array(STEPS) { ArrayList<Float>() }
            val tint = Array(STEPS) { ArrayList<Float>() }
            val lab = Array(BLOCK * BLOCK) { FloatArray(3) }
            for (top in 0..height - BLOCK step BLOCK) for (left in 0..width - BLOCK step BLOCK) {
                var mean = 0f
                for (i in lab.indices) {
                    val p = argb[(top + i / BLOCK) * width + left + i % BLOCK]
                    val v = Oklab.of(Srgb.DECODED[p shr 16 and 0xFF], Srgb.DECODED[p shr 8 and 0xFF], Srgb.DECODED[p and 0xFF])
                    v.copyInto(lab[i])
                    mean += v[0]
                }
                mean /= lab.size
                val sums = FloatArray(3)
                var count = 0
                for (y in 0 until BLOCK) for (x in 1 until BLOCK - 1) {
                    val i = y * BLOCK + x
                    for (c in 0..2) sums[c] += (lab[i][c] - (lab[i - 1][c] + lab[i + 1][c]) / 2).let { it * it }
                    count++
                }
                val bin = (mean * (STEPS - 1)).toInt().coerceIn(0, STEPS - 1)
                light[bin] += sqrt(sums[0] / count / 1.5f)
                tint[bin] += sqrt((sums[1] + sums[2]) / 2 / count / 1.5f)
            }
            fun quiet(bins: Array<ArrayList<Float>>, least: Float): FloatArray {
                val known = bins.map { if (it.size < 8) null else it.sorted()[it.size / 5] }
                return FloatArray(STEPS) { i ->
                    val nearest = known.indices.filter { known[it] != null }.minByOrNull { kotlin.math.abs(it - i) }
                    min(0.1f, max(least, 1.3f * (nearest?.let { known[it] } ?: 0f)))
                }
            }
            return Noise(quiet(light, 0.005f), quiet(tint, 0.005f))
        }
    }
}

/** Björn Ottosson's Oklab: lightness, and two axes of color in which equal steps look equal. */
object Oklab {
    fun of(r: Float, g: Float, b: Float): FloatArray {
        val l = root(0.4122214708f * r + 0.5363325363f * g + 0.0514459929f * b)
        val m = root(0.2119034982f * r + 0.6806995451f * g + 0.1073969566f * b)
        val s = root(0.0883024619f * r + 0.2817188376f * g + 0.6299787005f * b)
        return floatArrayOf(
            0.2104542553f * l + 0.7936177850f * m - 0.0040720468f * s,
            1.9779984951f * l - 2.4285922050f * m + 0.4505937099f * s,
            0.0259040371f * l + 0.7827717662f * m - 0.8086757660f * s,
        )
    }

    /** Back to linear sRGB. */
    fun toLinear(lightness: Float, a: Float, b: Float): FloatArray {
        val l = (lightness + 0.3963377774f * a + 0.2158037573f * b).let { it * it * it }
        val m = (lightness - 0.1055613458f * a - 0.0638541728f * b).let { it * it * it }
        val s = (lightness - 0.0894841775f * a - 1.2914855480f * b).let { it * it * it }
        return floatArrayOf(
            4.0767416621f * l - 3.3077115913f * m + 0.2309699292f * s,
            -1.2684380046f * l + 2.6097574011f * m - 0.3413193965f * s,
            -0.0041960863f * l - 0.7034186147f * m + 1.7076147010f * s,
        )
    }

    private fun root(x: Float) = Math.cbrt(x.toDouble()).toFloat()
}
