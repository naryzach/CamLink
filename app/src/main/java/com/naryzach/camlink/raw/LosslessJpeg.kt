package com.naryzach.camlink.raw

/**
 * Lossless JPEG (ITU T.81, annex H), which most DNG files are packed with. Each value is predicted from its neighbors, and the error is stored
 * in a Huffman code. A DNG often uses the format's "colors" for photosites next to each other, so this gives the values just in the order they
 * were stored.
 */
internal class LosslessJpeg(private val b: ByteArray) {
    var width = 0
        private set
    var height = 0
        private set
    var colors = 0
        private set

    private var bits = 0
    private var predictor = 0
    private var shift = 0
    private var restart = 0
    private val tables = arrayOfNulls<Huffman>(4)
    private var tableOf = IntArray(0)
    private var colorIds = IntArray(0)
    private var at = 0

    init {
        if (b.size < 4 || b.u16be(0) != 0xFFD8) damaged()
        at = 2
        while (true) {
            while (at + 4 <= b.size && b.u8(at) == 0xFF && b.u8(at + 1) == 0xFF) at++
            if (at + 4 > b.size || b.u8(at) != 0xFF) damaged()
            val marker = b.u8(at + 1)
            val start = at + 4
            val end = at + 2 + b.u16be(at + 2)
            if (end > b.size || end < start) damaged()
            when (marker) {
                0xC3 -> {
                    if (end - start < 6) damaged()
                    bits = b.u8(start)
                    height = b.u16be(start + 1)
                    width = b.u16be(start + 3)
                    colors = b.u8(start + 5)
                    if (bits !in 2..16 || colors !in 1..4 || width == 0 || height == 0 || end - start < 6 + 3 * colors) damaged()
                    colorIds = IntArray(colors) { b.u8(start + 6 + 3 * it) }
                    for (i in 0 until colors) if (b.u8(start + 7 + 3 * i) != 0x11) damaged()
                }
                0xC0, 0xC1, 0xC2, in 0xC5..0xC7, in 0xC9..0xCB, in 0xCD..0xCF -> throw RawException("This DNG is compressed in a way that isn't supported.")
                0xC4 -> {
                    var t = start
                    while (t + 17 <= end) {
                        val counts = IntArray(16) { b.u8(t + 1 + it) }
                        val n = counts.sum()
                        if (t + 17 + n > end) damaged()
                        tables[b.u8(t) and 3] = Huffman(counts, b.copyOfRange(t + 17, t + 17 + n))
                        t += 17 + n
                    }
                }
                0xDD -> restart = b.u16be(start)
                0xDA -> {
                    if (colors == 0 || b.u8(start) != colors || end - start < 4 + 2 * colors) damaged()
                    tableOf = IntArray(colors)
                    for (i in 0 until colors) {
                        val color = colorIds.indexOf(b.u8(start + 1 + 2 * i))
                        if (color < 0) damaged()
                        tableOf[color] = b.u8(start + 2 + 2 * i) shr 4 and 3
                    }
                    predictor = b.u8(start + 1 + 2 * colors)
                    shift = b.u8(start + 3 + 2 * colors) and 15
                    if (predictor !in 1..7 || shift >= bits) damaged()
                    at = end
                    break
                }
            }
            at = end
        }
    }

    /** Hands over the rows one after the other: [width] times [colors] values each. */
    fun decode(row: (y: Int, values: IntArray) -> Unit) {
        val n = width * colors
        var above = IntArray(n)
        var now = IntArray(n)
        val codes = Array(colors) { tables[tableOf[it]] ?: damaged() }
        val first = 1 shl (bits - shift - 1)
        val mask = 0xFFFF
        var untilRestart = if (restart > 0) restart else Int.MAX_VALUE
        var isFirstRow = true
        for (y in 0 until height) {
            for (x in 0 until width) {
                val start = x * colors
                val fresh = untilRestart == 0
                if (fresh) {
                    nextPart()
                    untilRestart = restart
                    isFirstRow = true
                }
                untilRestart--
                for (c in 0 until colors) {
                    val i = start + c
                    val predicted = when {
                        fresh || (x == 0 && isFirstRow) -> first
                        x == 0 -> above[i]
                        isFirstRow || predictor == 1 -> now[i - colors]
                        else -> {
                            val left = now[i - colors]
                            val up = above[i]
                            val corner = above[i - colors]
                            when (predictor) {
                                2 -> up
                                3 -> corner
                                4 -> left + up - corner
                                5 -> left + ((up - corner) shr 1)
                                6 -> up + ((left - corner) shr 1)
                                else -> (left + up) shr 1
                            }
                        }
                    }
                    now[i] = (predicted + difference(codes[c])) and mask
                }
            }
            if (shift > 0) row(y, IntArray(n) { now[it] shl shift }) else row(y, now)
            val done = above
            above = now
            now = done
            isFirstRow = false
        }
    }

    private var window = 0L
    private var ready = 0
    private var ended = false
    private var missing = 0

    private fun refill() {
        while (ready <= 48) {
            var next = 0
            if (!ended && at < b.size) {
                next = b.u8(at)
                if (next == 0xFF) {
                    // a real 0xFF is followed by a zero; anything else is the end of this part
                    if (at + 1 < b.size && b.u8(at + 1) == 0) at += 2 else { ended = true; next = 0 }
                } else {
                    at++
                }
            } else {
                ended = true
            }
            if (ended && ++missing > 64) damaged()
            window = window or (next.toLong() shl (56 - ready))
            ready += 8
        }
    }

    /** After the restart marker, everything starts afresh. */
    private fun nextPart() {
        window = 0L
        ready = 0
        missing = 0
        ended = false
        while (at + 1 < b.size && !(b.u8(at) == 0xFF && b.u8(at + 1) in 0xD0..0xD7)) at++
        at += 2
        if (at > b.size) damaged()
    }

    private fun difference(code: Huffman): Int {
        if (ready < 32) refill()
        val packed = code.find((window ushr 48).toInt())
        if (packed < 0) damaged()
        val length = packed shr 8
        val size = packed and 0xFF
        window = window shl length
        ready -= length
        if (size == 0) return 0
        if (size == 16) return 32768
        val v = (window ushr (64 - size)).toInt()
        window = window shl size
        ready -= size
        return if (v < (1 shl (size - 1))) v - (1 shl size) + 1 else v
    }

    /** [find] gives the length of the code that some 16 bits start with (above bit 8) and the number of bits that follow it. */
    private class Huffman(counts: IntArray, private val sizes: ByteArray) {
        private val fast = IntArray(512) { -1 }
        private val ends = IntArray(17) // for each length, the first 16 bits past its last code
        private val offsets = IntArray(17)

        init {
            var code = 0
            var n = 0
            for (length in 1..16) {
                offsets[length] = n - code
                repeat(counts[length - 1]) {
                    val size = sizes[n].toInt() and 0xFF
                    if (size > 16 || code >= (1 shl length)) throw RawException("The RAW picture is damaged.")
                    if (length <= 9) fast.fill((length shl 8) or size, code shl (9 - length), (code + 1) shl (9 - length))
                    code++
                    n++
                }
                ends[length] = code shl (16 - length)
                code = code shl 1
            }
        }

        fun find(next: Int): Int {
            val hit = fast[next shr 7]
            if (hit >= 0) return hit
            for (length in 10..16) if (next < ends[length]) {
                val n = (next shr (16 - length)) + offsets[length]
                return if (n in sizes.indices) (length shl 8) or (sizes[n].toInt() and 0xFF) else -1
            }
            return -1
        }
    }

    private fun damaged(): Nothing = throw RawException("The RAW picture is damaged.")
}
