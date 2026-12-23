package com.naryzach.camlink.edit

import com.naryzach.camlink.raw.RawPicture
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlin.math.log2
import kotlin.math.max
import kotlin.math.pow

/** The standard curve between linear light and the values of a picture file, from 0 to 1. */
internal object Srgb {
    fun encode(x: Float): Float = if (x <= 0.0031308f) 12.92f * x else (1.055 * x.toDouble().pow(1 / 2.4) - 0.055).toFloat()
    fun decode(v: Float): Float = if (v <= 0.04045f) v / 12.92f else ((v + 0.055) / 1.055).pow(2.4).toFloat()

    val DECODED = FloatArray(256) { decode(it / 255f) }
}

internal fun luminance(r: Float, g: Float, b: Float): Float = 0.2126f * r + 0.7152f * g + 0.0722f * b

/** Does [work] on parts of 0 until [count], on several cores. */
internal suspend fun inParts(count: Int, work: (from: Int, to: Int) -> Unit): Unit = coroutineScope {
    val parts = minOf(count, 2 * Runtime.getRuntime().availableProcessors().coerceIn(1, 8))
    (0 until parts).map { p -> async(Dispatchers.Default) { work((count.toLong() * p / parts).toInt(), (count.toLong() * (p + 1) / parts).toInt()) } }.awaitAll()
}

/**
 * A small copy of the photo in linear light, for everything that looks at the photo as a whole. The colors of a RAW photo are the camera's own,
 * balanced for the light the camera saw; 1 is where green is full.
 */
class Overview(val width: Int, val height: Int, val r: FloatArray, val g: FloatArray, val b: FloatArray) {
    /** The part from [left], [top] with a size of [partWidth] by [partHeight], averaged down to [w] by [h]. */
    fun resized(w: Int, h: Int, left: Float = 0f, top: Float = 0f, partWidth: Float = width.toFloat(), partHeight: Float = height.toFloat()): Overview {
        val columns = Shares(w, left, partWidth, width)
        val rows = Shares(h, top, partHeight, height)
        fun shrink(a: FloatArray): FloatArray {
            val half = FloatArray(w * height)
            for (y in rows.first..rows.last) for (x in 0 until w) {
                var sum = 0f
                val row = y * width
                for (k in 0 until columns.counts[x]) sum += a[row + columns.starts[x] + k] * columns.weights[x][k]
                half[y * w + x] = sum
            }
            return FloatArray(w * h) { i ->
                var sum = 0f
                val y = i / w
                for (k in 0 until rows.counts[y]) sum += half[(rows.starts[y] + k) * w + i % w] * rows.weights[y][k]
                sum
            }
        }
        return Overview(w, h, shrink(r), shrink(g), shrink(b))
    }

    /** The whole of it with a longer side of at most [longest]. */
    fun within(longest: Int): Overview {
        val scale = longest.toFloat() / max(width, height)
        return if (scale >= 1) this else resized(max(1, Math.round(width * scale)), max(1, Math.round(height * scale)))
    }

    /** Which pixels make up each pixel of a smaller picture, and how much each of them counts. */
    private class Shares(count: Int, from: Float, length: Float, size: Int) {
        val starts = IntArray(count)
        val counts = IntArray(count)
        val weights: Array<FloatArray>
        val first: Int
        val last: Int

        init {
            val step = length / count
            weights = Array(count) { i ->
                val a = (from + i * step).coerceIn(0f, size - 1f)
                val b = (from + (i + 1) * step).coerceIn(a + 1e-3f, size.toFloat())
                val start = a.toInt()
                val end = minOf(kotlin.math.ceil(b).toInt(), size)
                starts[i] = start
                counts[i] = end - start
                FloatArray(end - start) { k -> (minOf(b, start + k + 1f) - max(a, (start + k).toFloat())) / (b - a) }
            }
            first = starts.first()
            last = starts.last() + counts.last() - 1
        }
    }

    /** The same picture with its colors changed by a matrix (row by row) and factors that come before it. */
    fun recolored(matrix: FloatArray, factors: FloatArray): Overview {
        val n = r.size
        val out = Overview(width, height, FloatArray(n), FloatArray(n), FloatArray(n))
        for (i in 0 until n) {
            val x = r[i] * factors[0]
            val y = g[i] * factors[1]
            val z = b[i] * factors[2]
            out.r[i] = matrix[0] * x + matrix[1] * y + matrix[2] * z
            out.g[i] = matrix[3] * x + matrix[4] * y + matrix[5] * z
            out.b[i] = matrix[6] * x + matrix[7] * y + matrix[8] * z
        }
        return out
    }

    /** The brightness in stops: 0 is where green is full. */
    fun stops(): FloatArray = FloatArray(r.size) { stopsOf(luminance(r[it], g[it], b[it])) }

    companion object {
        /** Black has no place on a scale of stops, so it ends here. The shaders do the same. */
        const val DARKEST = 1f / 16384

        fun stopsOf(luminance: Float): Float = log2(max(luminance, 0f) + DARKEST)

        /** Averages the photosites of [raw], in blocks that leave the longer side at 1250 to 2000. [asShot] balances the colors. */
        suspend fun of(raw: RawPicture, asShot: FloatArray): Overview {
            val crop = raw.crop
            val block = maxOf(2, 2 * Math.round(maxOf(crop.width, crop.height) / 3000f))
            val w = crop.width / block
            val h = crop.height / block
            val out = Overview(w, h, FloatArray(w * h), FloatArray(w * h), FloatArray(w * h))
            val planes = arrayOf(out.r, out.g, out.g, out.b)
            val each = block * block / 4
            inParts(h) { from, to ->
                val sums = LongArray(4)
                for (y in from until to) for (x in 0 until w) {
                    sums.fill(0)
                    for (sy in crop.top + y * block until crop.top + (y + 1) * block) {
                        val row = sy * raw.width
                        val side = (sy and 1) * 2
                        for (sx in crop.left + x * block until crop.left + (x + 1) * block) sums[side + (sx and 1)] += (raw.samples[row + sx].toInt() and 0xFFFF).toLong()
                    }
                    val i = y * w + x
                    for (place in 0..3) {
                        val color = place xor raw.redAt // red, two greens, blue
                        val v = (sums[place].toFloat() / each - raw.black[place]) / (raw.white - raw.black[place])
                        planes[color][i] += v * if (color == 0) asShot[0] else if (color == 3) asShot[2] else asShot[1] / 2
                    }
                }
            }
            return out
        }

        /** From the pixels of a bitmap, as Android gives them. */
        fun of(width: Int, height: Int, argb: IntArray): Overview {
            val table = Srgb.DECODED
            return Overview(
                width, height,
                FloatArray(argb.size) { table[argb[it] shr 16 and 0xFF] }, FloatArray(argb.size) { table[argb[it] shr 8 and 0xFF] }, FloatArray(argb.size) { table[argb[it] and 0xFF] },
            )
        }
    }
}
