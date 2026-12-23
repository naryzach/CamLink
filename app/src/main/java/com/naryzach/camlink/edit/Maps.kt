package com.naryzach.camlink.edit

import kotlin.math.max
import kotlin.math.min

/**
 * What an edge-aware blur of a picture comes to: at every point it is [a] times the sharp value plus [b]. Both change slowly, so a small map is
 * enough to blur the picture at any size, and the blur still stops at edges (K. He, J. Sun, X. Tang, "Guided Image Filtering", 2013).
 */
class BlurMap(val width: Int, val height: Int, val a: FloatArray, val b: FloatArray) {
    companion object {
        /**
         * Blurs [values] over [radius] pixels along the shapes of [guide]. Differences in the guide well below [edge] are smoothed away, those well
         * above it stay.
         */
        suspend fun of(width: Int, height: Int, guide: FloatArray, values: FloatArray, radius: Int, edge: Float): BlurMap {
            val n = guide.size
            val meanGuide = mean(width, height, guide, radius)
            val meanValues = if (values === guide) meanGuide else mean(width, height, values, radius)
            val square = mean(width, height, FloatArray(n) { guide[it] * guide[it] }, radius)
            val product = if (values === guide) square else mean(width, height, FloatArray(n) { guide[it] * values[it] }, radius)
            val a = FloatArray(n) { (product[it] - meanGuide[it] * meanValues[it]) / (max(square[it] - meanGuide[it] * meanGuide[it], 0f) + edge * edge) }
            val b = FloatArray(n) { meanValues[it] - a[it] * meanGuide[it] }
            return BlurMap(width, height, mean(width, height, a, radius), mean(width, height, b, radius))
        }

        /** The average over a square around each pixel, or over the part of it that is inside the picture. */
        internal suspend fun mean(width: Int, height: Int, v: FloatArray, radius: Int): FloatArray {
            val rows = FloatArray(v.size)
            inParts(height) { from, to ->
                for (y in from until to) {
                    val at = y * width
                    var sum = 0.0
                    for (x in 0 until min(radius, width)) sum += v[at + x]
                    for (x in 0 until width) {
                        if (x + radius < width) sum += v[at + x + radius]
                        if (x - radius - 1 >= 0) sum -= v[at + x - radius - 1]
                        rows[at + x] = (sum / (min(x + radius, width - 1) - max(x - radius, 0) + 1)).toFloat()
                    }
                }
            }
            val out = FloatArray(v.size)
            inParts(width) { from, to ->
                val sums = DoubleArray(to - from)
                for (y in 0 until min(radius, height)) for (x in from until to) sums[x - from] += rows[y * width + x]
                for (y in 0 until height) {
                    val count = min(y + radius, height - 1) - max(y - radius, 0) + 1
                    for (x in from until to) {
                        if (y + radius < height) sums[x - from] += rows[(y + radius) * width + x]
                        if (y - radius - 1 >= 0) sums[x - from] -= rows[(y - radius - 1) * width + x]
                        out[y * width + x] = (sums[x - from] / count).toFloat()
                    }
                }
            }
            return out
        }

        /** The smallest value in a square around each pixel. */
        internal fun least(width: Int, height: Int, v: FloatArray, radius: Int): FloatArray {
            fun along(a: FloatArray, count: Int, step: Int, lines: Int, lineStep: Int) = FloatArray(a.size).also { out ->
                for (line in 0 until lines) for (i in 0 until count) {
                    var least = Float.MAX_VALUE
                    for (k in max(0, i - radius)..min(count - 1, i + radius)) least = min(least, a[line * lineStep + k * step])
                    out[line * lineStep + i * step] = least
                }
            }
            return along(along(v, width, 1, height, width), height, width, width, 1)
        }
    }
}

/**
 * How much of the light in each part of the photo is haze: the more there is, the less any color can be dark (K. He, J. Sun, X. Tang, "Single
 * Image Haze Removal Using Dark Channel Prior", 2009). [clear] gives the share of light that came straight from the scene, by the brightness in
 * stops; [light] is the color of the haze.
 */
class HazeMap(val clear: BlurMap, val light: FloatArray) {
    companion object {
        suspend fun of(scene: Overview, stops: FloatArray): HazeMap {
            val n = scene.r.size
            val w = scene.width
            val h = scene.height
            val radius = max(2, max(w, h) / 50)
            val dark = BlurMap.least(w, h, FloatArray(n) { min(scene.r[it], min(scene.g[it], scene.b[it])).coerceIn(0f, 1f) }, radius)
            // the haze looks like the parts where even the darkest color is bright
            val limit = dark.sortedArray()[(n * 0.995f).toInt().coerceAtMost(n - 1)]
            val light = FloatArray(3)
            var count = 0
            for (i in 0 until n) if (dark[i] >= limit) {
                light[0] += scene.r[i].coerceIn(0f, 1f); light[1] += scene.g[i].coerceIn(0f, 1f); light[2] += scene.b[i].coerceIn(0f, 1f)
                count++
            }
            for (c in 0..2) light[c] = (light[c] / count).coerceIn(0.02f, 1f)
            val veil = BlurMap.least(w, h, FloatArray(n) { min(scene.r[it] / light[0], min(scene.g[it] / light[1], scene.b[it] / light[2])).coerceIn(0f, 1f) }, radius)
            return HazeMap(BlurMap.of(w, h, stops, FloatArray(n) { 1 - 0.95f * veil[it] }, radius * 4, 0.8f), light)
        }
    }
}
