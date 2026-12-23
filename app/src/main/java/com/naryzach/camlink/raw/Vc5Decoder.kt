package com.naryzach.camlink.raw

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlin.coroutines.coroutineContext
import kotlin.math.pow

/*
 * Decodes VC-5 (SMPTE ST 2073), the compression inside GoPro's .GPR files. Written from the standard's published pieces and from GoPro's GPR
 * SDK (github.com/gopro/gpr), whose code table is at the end of this file.
 *
 * The photosites are first put on a logarithmic scale of 12 bits, and each block of green, blue, red and green is turned into four pictures:
 * the brightness (the mean of the greens), how red and blue differ from it, and how the greens differ from each other. Each picture goes
 * through three levels of a wavelet. What is left of it, at an eighth of the size, is stored as it is; the details are quantized and stored
 * as runs of zeros and single values in a fixed prefix code.
 */
internal object Vc5Decoder {
    private const val LEVELS = 3
    private const val BANDS = 3 * LEVELS + 1
    private const val MIDDLE = 2048

    private class Band(val offset: Int, val size: Int, val step: Int, val precision: Int)

    /** Decodes [data] into a value of 16 bits per photosite, row by row. */
    suspend fun decode(data: ByteArray, width: Int, height: Int, redAt: Int): ShortArray = coroutineScope {
        if (data.size < 8 || data.ascii(0, 4) != "VC-5") throw RawException("The GoPro picture isn't in a format this app knows.")
        val bands = Array(4) { arrayOfNulls<Band>(BANDS) }
        val halved = readIndex(data, width, height, bands)
        val w = width / 2
        val h = height / 2
        // each picture in full: the four are needed together, and at different times
        val planes = (0..3).map { channel ->
            async(Dispatchers.Default) {
                val rows = rowsOf(data, bands[channel], w, h, halved[channel])
                val out = ShortArray(w * h)
                val row = IntArray(w + 1)
                for (y in 0 until h) {
                    if (y and 63 == 0) coroutineContext.ensureActive()
                    rows.next(row)
                    val at = y * w
                    for (x in 0 until w) out[at + x] = row[x].toShort()
                }
                out
            }
        }.awaitAll()
        val out = ShortArray(width * height)
        val parts = 4
        (0 until parts).map { part ->
            async(Dispatchers.Default) { for (y in h * part / parts until h * (part + 1) / parts) combine(planes, y, w, width, redAt, out) }
        }.awaitAll()
        out
    }

    private fun combine(planes: List<ShortArray>, y: Int, w: Int, width: Int, redAt: Int, out: ShortArray) {
        val curve = CURVE
        val redRow = redAt shr 1
        val redColumn = redAt and 1
        for (x in 0 until w) {
            val i = y * w + x
            val green = planes[0][i].toInt()
            val difference = planes[3][i] - MIDDLE
            val red = green + 2 * (planes[1][i] - MIDDLE)
            val blue = green + 2 * (planes[2][i] - MIDDLE)
            val top = 2 * y * width + 2 * x
            // the first green is the one in the upper row
            out[top + redRow * width + redColumn] = curve[red.coerceIn(0, 4095)]
            out[top + (1 - redRow) * width + 1 - redColumn] = curve[blue.coerceIn(0, 4095)]
            out[top + if (redRow == 0) 1 - redColumn else redColumn] = curve[(green + difference).coerceIn(0, 4095)]
            out[top + width + if (redRow == 0) redColumn else 1 - redColumn] = curve[(green - difference).coerceIn(0, 4095)]
        }
    }

    /**
     * Goes through the list of tags in front of and between the bands. Returns, for each channel and level, whether the encoder divided the
     * picture by four before that level.
     */
    private fun readIndex(b: ByteArray, width: Int, height: Int, bands: Array<Array<Band?>>): Array<BooleanArray> {
        val divided = Array(4) { BooleanArray(LEVELS) }
        var channel = 0
        var band = 0
        var step = 0
        var precision = 16
        var left = 4 * BANDS
        var at = 4
        while (left > 0 && at + 4 <= b.size) {
            val signed = b.u16be(at).toShort().toInt()
            val tag = if (signed < 0) -signed else signed // a decoder may skip the tags below zero if it doesn't know them
            val value = b.u16be(at + 2)
            at += 4
            when {
                tag and 0x7F00 == 0x6000 -> { // the data of a band
                    val size = (((tag and 0xFF) shl 16) or value) * 4
                    if (channel > 3 || band >= BANDS || size > b.size - at) damaged()
                    if (bands[channel][band] == null) left--
                    bands[channel][band] = Band(at, size, step, precision)
                    at += size
                    if (++band == BANDS) {
                        band = 0
                        channel++
                    }
                }
                tag and 0x4000 != 0 -> at += value * 4 // notes
                tag and 0x2000 != 0 -> Unit // a section, whose content comes next
                tag == 0x0C -> if (value != 4) unknown()
                tag == 0x14 -> if (value != width) damaged()
                tag == 0x15 -> if (value != height) damaged()
                tag == 0x23 -> if (value in 8..16) precision = value else damaged()
                tag == 0x30 -> band = value
                tag == 0x35 -> step = value
                tag == 0x3E -> channel = value
                tag == 0x54 -> if (value != 4) unknown()
                tag == 0x6A || tag == 0x6B -> if (value != 2) unknown()
                tag == 0x6D -> if (channel < 4) for (c in channel..3) for (level in 0 until LEVELS) {
                    when ((value shr (14 - 2 * level)) and 3) {
                        0 -> divided[c][level] = false
                        2 -> divided[c][level] = true
                        else -> unknown()
                    }
                }
            }
        }
        if (left > 0) throw RawException("The file is cut short.")
        return divided
    }

    private fun rowsOf(data: ByteArray, bands: Array<Band?>, width: Int, height: Int, divided: BooleanArray): Rows {
        val widths = generateSequence(width) { (it + 1) / 2 }.take(LEVELS + 1).toList()
        val heights = generateSequence(height) { (it + 1) / 2 }.take(LEVELS + 1).toList()
        if (widths[LEVELS] < 3 || heights[LEVELS] < 3) unknown()
        val smallest = bands[0]!!
        if (smallest.size < (widths[LEVELS].toLong() * heights[LEVELS] * smallest.precision + 7) / 8) damaged()
        var low = Rows { throw IllegalStateException() }
        val bits = BitReader(data, smallest.offset, smallest.offset + smallest.size)
        low = Rows { out -> for (x in 0 until widths[LEVELS]) out[x] = if (smallest.precision == 16) bits.take(16).toShort().toInt() else bits.take(smallest.precision) }
        for (level in LEVELS downTo 1) {
            val first = 3 * (LEVELS - level) + 1
            val details = List(3) { bands[first + it]!!.let { b -> DetailBand(data, b.offset, b.size, widths[level], b.step) } }
            low = Vc5Wavelet(widths[level - 1], heights[level - 1], low, details[0], details[1], details[2], divided[level - 1])
        }
        return low
    }

    private fun damaged(): Nothing = throw RawException("The GoPro picture is damaged.")
    private fun unknown(): Nothing = throw RawException("This kind of GoPro RAW file isn't supported.")

    /** From the logarithmic scale back to light. */
    private val CURVE = ShortArray(4096) { (65535 * (113.0.pow(it / 4095.0) - 1) / 112).toInt().toShort() }

    /** The details of one direction. Runs of zeros go on from one row into the next. */
    private class DetailBand(data: ByteArray, offset: Int, size: Int, private val width: Int, step: Int) : Rows {
        private val bits = BitReader(data, offset, offset + size)
        private var zeros = 0

        // large values were squeezed before they were coded
        private val sizes = IntArray(256) { (it + (it.toDouble() * it * it * 768 / (255.0 * 255 * 255)).toInt()) * step }

        override fun next(out: IntArray) {
            var x = 0
            while (x < width) {
                if (zeros > 0) {
                    val n = minOf(zeros, width - x)
                    out.fill(0, x, x + n)
                    x += n
                    zeros -= n
                    continue
                }
                val code = Vc5Code.next(bits)
                when {
                    code < 256 -> out[x++] = if (code != 0 && bits.take(1) == 1) -sizes[code] else sizes[code]
                    code == Vc5Code.END -> throw RawException("The GoPro picture is damaged.")
                    else -> zeros = code - 256
                }
            }
        }
    }

    /**
     * One level of the inverse 2/6 wavelet, two rows at a time. A pair of rows (or columns) is the low one plus and minus the detail, where the
     * low one is first tilted by the slope between its neighbors. The first and last pair have a neighbor on one side only, and take the next
     * two there instead.
     */
    private class Vc5Wavelet(
        private val width: Int,
        private val height: Int,
        private val low: Rows,
        private val across: Rows,
        private val down: Rows,
        private val both: Rows,
        private val divided: Boolean,
    ) : Rows {
        private val n = (width + 1) / 2
        private val count = (height + 1) / 2
        private var lows = Array(3) { IntArray(n + 1) }
        private var highs = Array(3) { IntArray(n + 1) }
        private val lowDetail = IntArray(n + 1)
        private val highDetail = IntArray(n + 1)
        private val evenLow = IntArray(n)
        private val evenHigh = IntArray(n)
        private val oddLow = IntArray(n)
        private val oddHigh = IntArray(n)
        private var y = 0

        override fun next(out: IntArray) {
            if (y and 1 == 0) {
                val pair = y / 2
                if (pair == 0) {
                    repeat(3) { low.next(lows[it]); across.next(highs[it]) }
                } else if (pair in 2 until count - 1) {
                    lows = arrayOf(lows[1], lows[2], lows[0])
                    highs = arrayOf(highs[1], highs[2], highs[0])
                    low.next(lows[2])
                    across.next(highs[2])
                }
                down.next(lowDetail)
                both.next(highDetail)
                vertical(pair, lows, lowDetail, evenLow, oddLow)
                vertical(pair, highs, highDetail, evenHigh, oddHigh)
                horizontal(evenLow, evenHigh, out)
            } else {
                horizontal(oddLow, oddHigh, out)
            }
            y++
        }

        private fun vertical(pair: Int, rows: Array<IntArray>, detail: IntArray, even: IntArray, odd: IntArray) {
            val (a, b, c) = rows
            when (pair) {
                0 -> for (x in 0 until n) {
                    even[x] = (((11 * a[x] - 4 * b[x] + c[x] + 4) shr 3) + detail[x]) shr 1
                    odd[x] = (((5 * a[x] + 4 * b[x] - c[x] + 4) shr 3) - detail[x]) shr 1
                }
                count - 1 -> for (x in 0 until n) {
                    even[x] = (((5 * c[x] + 4 * b[x] - a[x] + 4) shr 3) + detail[x]) shr 1
                    odd[x] = (((11 * c[x] - 4 * b[x] + a[x] + 4) shr 3) - detail[x]) shr 1
                }
                else -> for (x in 0 until n) {
                    even[x] = (((a[x] - c[x] + 4) shr 3) + b[x] + detail[x]) shr 1
                    odd[x] = (((c[x] - a[x] + 4) shr 3) + b[x] - detail[x]) shr 1
                }
            }
        }

        private fun horizontal(low: IntArray, high: IntArray, out: IntArray) {
            // halving and undoing the division by four leaves a doubling
            val up = if (divided) 1 else 0
            val down = if (divided) 0 else 1
            var a = low[0]
            var b = low[1]
            var c = low[2]
            out[0] = ((((11 * a - 4 * b + c + 4) shr 3) + high[0]) shl up) shr down
            out[1] = ((((5 * a + 4 * b - c + 4) shr 3) - high[0]) shl up) shr down
            for (x in 1 until n - 1) {
                c = low[x + 1]
                out[2 * x] = ((((a - c + 4) shr 3) + b + high[x]) shl up) shr down
                out[2 * x + 1] = ((((c - a + 4) shr 3) + b - high[x]) shl up) shr down
                a = b
                b = c
            }
            a = low[n - 3]
            b = low[n - 2]
            c = low[n - 1]
            out[2 * n - 2] = ((((5 * c + 4 * b - a + 4) shr 3) + high[n - 1]) shl up) shr down
            if (width and 1 == 0) out[2 * n - 1] = ((((11 * c - 4 * b + a + 4) shr 3) - high[n - 1]) shl up) shr down
        }
    }
}

/**
 * The code for the details: a value from 0 to 255, or how many zeros follow. Apart from the single bit 0, which means one zero, every code
 * begins with a 1, so its length can be seen from the number.
 */
internal object Vc5Code {
    const val END = 1 shl 20
    private const val FAST = 12

    /** For each beginning of [FAST] bits, the code it starts with: its length above bit 24 and what it means below. 0 if it is longer. */
    private val fast = IntArray(1 shl FAST)

    /** The longer codes, moved to the top of an Int and in order, and what they mean. */
    private val longCodes: IntArray
    private val longMeanings: IntArray

    fun next(bits: BitReader): Int {
        val start = bits.peek(26)
        val hit = fast[start ushr (26 - FAST)]
        if (hit != 0) {
            bits.skip(hit ushr 24)
            return hit and 0xFFFFFF
        }
        var low = 0
        var high = longCodes.size - 1
        while (low < high) {
            val middle = (low + high + 1) ushr 1
            if (longCodes[middle] <= start) low = middle else high = middle - 1
        }
        bits.skip(longMeanings[low] ushr 24)
        return longMeanings[low] and 0xFFFFFF
    }

    /** Every code with its length and meaning. */
    internal fun all(each: (code: Int, length: Int, meaning: Int) -> Unit) {
        VALUES.forEachIndexed { value, code -> each(code, maxOf(1, 32 - Integer.numberOfLeadingZeros(code)), value) }
        for (i in ZEROS.indices step 2) each(ZEROS[i + 1], 32 - Integer.numberOfLeadingZeros(ZEROS[i + 1]), 256 + ZEROS[i])
        each(END_CODE, 26, END)
    }

    private const val END_CODE = 0x3114BA3

    /** How many zeros, and the code for it. */
    private val ZEROS = intArrayOf(12, 0x69, 20, 0xD1, 32, 0x18A, 60, 0x343, 100, 0x685, 180, 0x18BF, 320, 0x1BA5)

    /*
     * The code for each value from 0 to 255: codebook 17 of the GPR SDK, source/lib/vc5_common/table17.inc.
     *
     * Copyright 2018 GoPro, Inc. Permission is hereby granted, free of charge, to any person obtaining a copy of this software and associated
     * documentation files (the "Software"), to deal in the Software without restriction, including without limitation the rights to use, copy,
     * modify, merge, publish, distribute, sublicense, and/or sell copies of the Software, and to permit persons to whom the Software is
     * furnished to do so, subject to the following conditions: The above copyright notice and this permission notice shall be included in all
     * copies or substantial portions of the Software. THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR IMPLIED,
     * INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY, FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL
     * THE AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR
     * OTHERWISE, ARISING FROM, OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE SOFTWARE.
     */
    private val VALUES = intArrayOf(
        0x0, 0x2, 0x7, 0x19, 0x30, 0x36, 0x63, 0x6B, 0x6F, 0xD4, 0xDC, 0x189, 0x1A0, 0x1AB, 0x310, 0x316, 0x354, 0x375, 0x377, 0x623,
        0x684, 0x6AB, 0x6EC, 0xC44, 0xC5C, 0xC5E, 0xD55, 0xDD1, 0xDD3, 0xDDB, 0x188B, 0x18BB, 0x1AA8, 0x1BA0, 0x1BA4, 0x1BB5, 0x3115,
        0x3175, 0x317D, 0x3553, 0x3768, 0x6228, 0x62E8, 0x62F8, 0x6AA4, 0x6E85, 0x6E87, 0x6ED3, 0xC453, 0xC5D3, 0xC5F3, 0xDD08, 0xDD0C,
        0xDDA4, 0x188A4, 0x18BA5, 0x18BE5, 0x1AA95, 0x1AA97, 0x1BA13, 0x1BB4A, 0x1BB4B, 0x31748, 0x317C8, 0x35528, 0x3552C, 0x37424,
        0x37434, 0x37436, 0x62294, 0x62E92, 0x62F92, 0x6AA52, 0x6AA5A, 0x6E84A, 0x6E86A, 0x6E86E, 0xC452A, 0xC5D27, 0xC5F26, 0xD54A6,
        0xD54B6, 0xDD096, 0xDD0D6, 0xDD0DE, 0x188A56, 0x18BA4D, 0x18BE4E, 0x18BE4F, 0x1AA96E, 0x1BA12E, 0x1BA12F, 0x1BA1AF, 0x1BA1BF,
        0x317498, 0x35529C, 0x35529D, 0x3552DE, 0x3552DF, 0x37435D, 0x37437D, 0x62295D, 0x62E933, 0x6AA53D, 0x6AA53E, 0x6AA53F,
        0x6E86B9, 0x6E86F8, 0xC452B8, 0xC5D265, 0xD54A78, 0xD54A79, 0xDD0D70, 0xDD0D71, 0xDD0DF2, 0xDD0DF3, 0x3114BA2, 0x188A5B1,
        0x188A58B, 0x188A595, 0x188A5D6, 0x188A5D7, 0x188A5A8, 0x188A5AE, 0x188A5AF, 0x188A5C4, 0x188A5C5, 0x188A587, 0x188A584,
        0x188A585, 0x188A5C6, 0x188A5C7, 0x188A5CC, 0x188A5CD, 0x188A581, 0x188A582, 0x188A583, 0x188A5CE, 0x188A5CF, 0x188A5C2,
        0x188A5C3, 0x188A5C1, 0x188A5B4, 0x188A5B5, 0x188A5E6, 0x188A5E7, 0x188A5E4, 0x188A5E5, 0x188A5AB, 0x188A5E0, 0x188A5E1,
        0x188A5E2, 0x188A5E3, 0x188A5B6, 0x188A5B7, 0x188A5FD, 0x188A57E, 0x188A57F, 0x188A5EC, 0x188A5ED, 0x188A5FE, 0x188A5FF,
        0x188A57D, 0x188A59C, 0x188A59D, 0x188A5E8, 0x188A5E9, 0x188A5EA, 0x188A5EB, 0x188A5EF, 0x188A57A, 0x188A57B, 0x188A578,
        0x188A579, 0x188A5BA, 0x188A5BB, 0x188A5B8, 0x188A5B9, 0x188A588, 0x188A589, 0x18BA4C8, 0x18BA4C9, 0x188A5FA, 0x188A5FB,
        0x188A5BC, 0x188A5BD, 0x188A598, 0x188A599, 0x188A5F4, 0x188A5F5, 0x188A59B, 0x188A5DE, 0x188A5DF, 0x188A596, 0x188A597,
        0x188A5F8, 0x188A5F9, 0x188A5F1, 0x188A58E, 0x188A58F, 0x188A5DC, 0x188A5DD, 0x188A5F2, 0x188A5F3, 0x188A58C, 0x188A58D,
        0x188A5A4, 0x188A5F0, 0x188A5A5, 0x188A5A6, 0x188A5A7, 0x188A59A, 0x188A5A2, 0x188A5A3, 0x188A58A, 0x188A5B0, 0x188A5A0,
        0x188A5A1, 0x188A5DA, 0x188A5DB, 0x188A59E, 0x188A59F, 0x188A5D8, 0x188A5EE, 0x188A5D9, 0x188A5F6, 0x188A5F7, 0x188A57C,
        0x188A5C8, 0x188A5C9, 0x188A594, 0x188A5FC, 0x188A5CA, 0x188A5CB, 0x188A5B2, 0x188A5AA, 0x188A5B3, 0x188A572, 0x188A573,
        0x188A5C0, 0x188A5BE, 0x188A5BF, 0x188A592, 0x188A580, 0x188A593, 0x188A590, 0x188A591, 0x188A586, 0x188A5A9, 0x188A5D2,
        0x188A5D3, 0x188A5D4, 0x188A5D5, 0x188A5AC, 0x188A5AD, 0x188A5D0,
    )

    init {
        val long = ArrayList<IntArray>()
        all { code, length, meaning ->
            val packed = (length shl 24) or meaning
            if (length <= FAST) fast.fill(packed, code shl (FAST - length), (code + 1) shl (FAST - length)) else long += intArrayOf(code shl (26 - length), packed)
        }
        long.sortBy { it[0] }
        longCodes = IntArray(long.size) { long[it][0] }
        longMeanings = IntArray(long.size) { long[it][1] }
    }
}
