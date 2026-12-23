package com.naryzach.camlink.raw

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlin.coroutines.coroutineContext
import kotlin.math.abs

/*
 * Decodes "CRX", the compression inside Canon's .CR3 files: RAW (lossless) and C-RAW (lossy).
 *
 * Canon has never documented it. The format was worked out by Alexey Danilchenko, whose decoder is part of LibRaw (LGPL 2.1 / CDDL 1.0,
 * src/decoders/crx.cpp), and by Laurent Clevy (github.com/lclevy/canon_cr3). This is a new implementation written from their work.
 *
 * In short: the red, two green and blue photosites are four separate pictures ("planes"). For RAW, each photosite is predicted from its
 * neighbors (the median predictor of JPEG-LS) and the error is stored in an adaptive Rice code, with long runs of "as predicted" stored as
 * their length. For C-RAW, a plane first goes through three levels of the 5/3 wavelet of JPEG 2000; the ten resulting bands are quantized
 * and stored with the same Rice codes.
 */

/** The CMP1 box: how one picture inside a CR3 is encoded. */
class CrxHeader private constructor(
    val version: Int,
    val width: Int,
    val height: Int,
    val tileWidth: Int,
    val tileHeight: Int,
    val bits: Int,
    val planes: Int,
    /** Where red is in each block of 2x2: 0 top left, 1 top right, 2 bottom left, 3 bottom right. */
    val redAt: Int,
    val encoding: Int,
    val levels: Int,
    /** Bytes of tile, plane and band headers in front of the compressed data. */
    val indexSize: Int,
    val medianBits: Int,
) {
    companion object {
        /** [box] is the content of the CMP1 box, without its size and name. */
        fun parse(box: ByteArray): CrxHeader {
            if (box.size < 32) throw RawException("The RAW picture's header is cut short.")
            val bits = box.u8(24)
            val extended = box.size > 84 && box.u8(32) and 0x80 != 0
            val header = CrxHeader(
                version = box.u16be(4),
                width = box.i32be(8),
                height = box.i32be(12),
                tileWidth = box.i32be(16),
                tileHeight = box.i32be(20),
                bits = bits,
                planes = box.u8(25) shr 4,
                redAt = box.u8(25) and 0xF,
                encoding = box.u8(26) shr 4,
                levels = box.u8(26) and 0xF,
                indexSize = box.i32be(28),
                medianBits = if (extended && box.u8(56) and 0x40 != 0) box.u8(84) else bits,
            )
            header.check()
            return header
        }
    }

    private fun check() {
        val sane = width in 44..0x7FFF && height in 44..0x7FFF && tileWidth in 44..width && tileHeight in 44..height &&
            (width or height or tileWidth or tileHeight) and 1 == 0 && indexSize in 1..1_000_000 && redAt <= 3 && levels <= 3
        if (!sane) throw RawException("The RAW picture's header is damaged.")
        val known = (version == 0x100 || version == 0x200) && planes == 4 && bits in 9..14 && (encoding == 0 || encoding == 3)
        if (!known) throw RawException("This kind of CR3 isn't supported (version $version, encoding $encoding, $bits bits).")
        // Older cameras split a C-RAW picture into overlapping tiles. The ones from 2020 on (EOS-1D X Mark III, R5, R6 and later) do not.
        if (levels > 0 && (version != 0x200 || tileWidth != width || tileHeight != height)) {
            throw RawException("C-RAW from this camera model isn't supported yet. Its normal RAW files are.")
        }
    }
}

object CrxDecoder {
    /** Decodes the picture stored at [offset] into one value per photosite, row by row. */
    suspend fun decode(source: ByteSource, offset: Long, size: Long, header: CrxHeader): ShortArray = coroutineScope {
        if (header.indexSize > size || offset + size > source.size) throw RawException("The file is cut short.")
        val index = CrxIndex(source.read(offset, header.indexSize), header)
        val data = offset + header.indexSize
        for (tile in index.tiles) {
            if (header.levels == 0) continue
            if (tile.quantBytes == 0) throw RawException("The C-RAW picture's quality table is missing.")
            tile.steps = QuantSteps(source.read(data + tile.offset, tile.quantBytes), tile.width, tile.height, header.levels)
        }
        val out = ShortArray(header.width * header.height)
        (0 until header.planes).map { plane -> async(Dispatchers.Default) { decodePlane(source, data, header, index, plane, out) } }.awaitAll()
        if (header.encoding == 3) combinePlanes(out, header)
        out
    }

    private suspend fun decodePlane(source: ByteSource, dataStart: Long, header: CrxHeader, index: CrxIndex, plane: Int, out: ShortArray) {
        // the four planes are red, green, green, blue; [redAt] says how the camera's 2x2 block is turned
        val place = plane xor header.redAt
        val top = place shr 1
        val left = place and 1
        val most = (1 shl header.bits) - 1
        val middle = 1 shl (header.bits - 1)
        for (tile in index.tiles) {
            val part = tile.planes[plane]
            val start = tile.offset + tile.quantBytes + tile.extraBytes + part.offset
            val bytes = source.read(dataStart + start, part.size)
            val rows = rowsOf(bytes, part, tile, header)
            val row = IntArray(tile.width)
            for (y in 0 until tile.height) {
                if (y and 63 == 0) coroutineContext.ensureActive()
                rows.next(row)
                var at = ((tile.top + y) * 2 + top) * header.width + tile.left * 2 + left
                if (header.encoding == 3) {
                    for (x in 0 until tile.width) { out[at] = row[x].toShort(); at += 2 }
                } else {
                    for (x in 0 until tile.width) {
                        val v = row[x] + middle
                        out[at] = (if (v < 0) 0 else if (v > most) most else v).toShort()
                        at += 2
                    }
                }
            }
        }
    }

    /** The rows of one plane of one tile: straight from the code, or put together from wavelet bands. */
    private fun rowsOf(bytes: ByteArray, plane: CrxIndex.Plane, tile: CrxIndex.Tile, header: CrxHeader): Rows {
        fun band(i: Int, width: Int, height: Int, level: Int): Rows {
            val b = plane.bands[i]
            if (b.size == 0) return Rows { it.fill(0, 0, width) }
            val code = if (i == 0 && plane.predicted) PredictedBand(bytes, b.offset, b.size, width, plane.roundMask) else PlainBand(bytes, b.offset, b.size, width)
            return tile.steps?.let { Dequantized(code, width, height, b, it, level) } ?: code
        }
        if (header.levels == 0) return band(0, tile.width, tile.height, 0)
        // from the smallest level up: each one doubles the size, with three bands of detail
        val widths = generateSequence(tile.width) { (it + 1) / 2 }.take(header.levels + 1).toList()
        val heights = generateSequence(tile.height) { (it + 1) / 2 }.take(header.levels + 1).toList()
        var low = band(0, widths[header.levels], heights[header.levels], header.levels)
        for (level in header.levels downTo 1) {
            val w = widths[level - 1]
            val h = heights[level - 1]
            val first = 3 * (header.levels - level) + 1
            low = Wavelet(w, h, low, band(first, w / 2, (h + 1) / 2, level), band(first + 1, (w + 1) / 2, h / 2, level), band(first + 2, w / 2, h / 2, level))
        }
        return low
    }

    /** "RAW burst" pictures store brightness and color differences instead of red, green, green and blue. */
    private fun combinePlanes(out: ShortArray, header: CrxHeader) {
        val middle = (1 shl (header.medianBits - 1)) shl 10
        val top = (1 shl header.medianBits) - 1
        fun rounded(v: Int): Int = if (v < 0) -(((-v + 512) shr 9) and 1.inv()) else ((v + 512) shr 9) and 1.inv()
        val at = IntArray(4)
        for (y in 0 until header.height step 2) for (x in 0 until header.width step 2) {
            for (p in 0..3) {
                val place = p xor header.redAt
                at[p] = (y + (place shr 1)) * header.width + x + (place and 1)
            }
            val p0 = out[at[0]].toInt() shl 10
            val p1 = out[at[1]].toInt()
            val p2 = out[at[2]].toInt()
            val p3 = out[at[3]].toInt()
            val green = rounded(middle + p0 - 168 * p1 - 585 * p3)
            out[at[0]] = ((middle + p0 + 1510 * p3 + 512) shr 10).coerceIn(0, top).toShort()
            out[at[1]] = ((p2 + green + 1) shr 1).coerceIn(0, top).toShort()
            out[at[2]] = ((green - p2 + 1) shr 1).coerceIn(0, top).toShort()
            out[at[3]] = ((middle + p0 + 1927 * p1 + 512) shr 10).coerceIn(0, top).toShort()
        }
    }
}

/** The list of tiles, planes and bands in front of the compressed data. Sizes here are of one plane: half the picture each way. */
private class CrxIndex(private val b: ByteArray, header: CrxHeader) {
    class Band(val offset: Int, val size: Int, val stepBase: Int, val stepFactor: Int)
    class Plane(val offset: Long, val size: Int, val predicted: Boolean, val roundMask: Int, val bands: List<Band>)
    class Tile(
        val left: Int, val top: Int, val width: Int, val height: Int,
        val offset: Long, val quantBytes: Int, val extraBytes: Int, val planes: List<Plane>,
    ) {
        var steps: QuantSteps? = null
    }

    private var at = 0
    val tiles: List<Tile>

    init {
        val columns = (header.width + header.tileWidth - 1) / header.tileWidth
        val rows = (header.height + header.tileHeight - 1) / header.tileHeight
        var offset = 0L
        tiles = List(columns * rows) { i ->
            val start = part("tile", 0xFF01, 0xFF11)
            val long = b.u16be(start + 2) == 16
            if (b.u16be(start + 8) != i) damaged("tile")
            val quantBytes = if (long) b.i32be(start + 12) else 0
            val extraBytes = if (long) b.u16be(start + 16) else 0
            if (quantBytes < 0) damaged("tile")
            var planeOffset = 0L
            val planes = List(header.planes) { p ->
                val plane = plane(p, planeOffset, header)
                planeOffset += plane.size
                plane
            }
            val left = (i % columns) * header.tileWidth
            val top = (i / columns) * header.tileHeight
            val tile = Tile(
                left / 2, top / 2, minOf(header.tileWidth, header.width - left) / 2, minOf(header.tileHeight, header.height - top) / 2,
                offset, quantBytes, extraBytes, planes,
            )
            offset += b.u32be(start + 4)
            tile
        }
    }

    private fun plane(number: Int, offset: Long, header: CrxHeader): Plane {
        val start = part("plane", 0xFF02, 0xFF12)
        val flags = b.u8(start + 8)
        val size = b.i32be(start + 4)
        if (flags shr 4 != number || size < 0) damaged("plane")
        val predicted = flags and 8 != 0
        val rounding = (flags shr 1) and 3
        if (rounding != 0 && (header.levels > 0 || !predicted)) damaged("plane")
        var bandOffset = 0
        val bands = List(3 * header.levels + 1) { i ->
            val band = part("band", 0xFF03, 0xFF13)
            val stored = b.i32be(band + 4)
            if (b.u8(band + 8) shr 4 != i || stored < 0) damaged("band")
            // the stored size is rounded up; the header also says by how much
            val result = if (b.u16be(band) == 0xFF13) {
                Band(bandOffset, stored - b.u16be(band + 16), stepBase = b.i32be(band + 12), stepFactor = b.u16be(band + 10))
            } else {
                Band(bandOffset, stored - (b.i32be(band + 8) and 0x7FFFF), stepBase = 0, stepFactor = 0)
            }
            if (result.size < 0 || bandOffset + stored > size) damaged("band")
            bandOffset += stored
            result
        }
        return Plane(offset, size, predicted, if (rounding == 0) 0 else 1 shl (rounding - 1), bands)
    }

    /** Steps over the next header and returns where it began. */
    private fun part(what: String, sign: Int, newSign: Int): Int {
        val start = at
        if (start + 12 > b.size) damaged(what)
        val found = b.u16be(start)
        val length = b.u16be(start + 2)
        if ((found != sign && found != newSign) || (length != 8 && length != 16) || start + length + 4 > b.size) damaged(what)
        at = start + length + 4
        return start
    }

    private fun damaged(what: String): Nothing = throw RawException("The RAW picture's $what list is damaged.")
}

private fun signed(code: Int): Int = -(code and 1) xor (code ushr 1)

/** The next Rice parameter: up when codes come out long, down when they come out short. */
private fun adapt(k: Int, code: Int): Int {
    val high = code shr k
    return k - (if (code < ((1 shl k) shr 1)) 1 else 0) + (if (high > 2) 1 else 0) + (if (high > 5) 1 else 0)
}

private fun median(left: Int, above: Int, corner: Int): Int {
    val sum = left + above - corner
    return if (left > above) (if (sum > left) left else if (sum < above) above else sum) else (if (sum > above) above else if (sum < left) left else sum)
}

/** What both ways of storing a band share. Rows are kept from index 1, so that a photosite's neighbors always exist. */
private abstract class Band(bytes: ByteArray, offset: Int, size: Int, protected val width: Int) : Rows {
    protected val bits = BitReader(bytes, offset, offset + size)
    protected var k = 0
    protected var above = IntArray(width + 2)
    protected var row = IntArray(width + 2)
    private var runIndex = 0
    private var first = true

    protected abstract fun firstRow()
    protected abstract fun nextRow()

    final override fun next(out: IntArray) {
        if (first) firstRow() else nextRow()
        first = false
        System.arraycopy(row, 1, out, 0, width)
        val done = row
        row = above
        above = done
    }

    protected fun code(): Int {
        val zeros = bits.zeros()
        return if (zeros >= 41) bits.take(21) else if (k > 0) (zeros shl k) or bits.take(k) else zeros
    }

    protected fun adaptTo(code: Int) {
        k = minOf(adapt(k, code), 15)
    }

    /** How many more times the last value repeats, out of the [left] photosites still to come. */
    protected fun run(left: Int): Int {
        if (bits.take(1) == 0) return 0
        var n = 1
        while (bits.take(1) == 1) {
            n += RUN_STEP[runIndex]
            if (n > left) { n = left; break }
            if (runIndex < 31) runIndex++
            if (n == left) break
        }
        if (n < left) {
            if (RUN_BITS[runIndex] > 0) n += bits.take(RUN_BITS[runIndex])
            if (runIndex > 0) runIndex--
            if (n > left) throw RawException("The RAW picture is damaged.")
        }
        return n
    }

    private companion object {
        val RUN_STEP = intArrayOf(
            1, 1, 1, 1, 2, 2, 2, 2, 4, 4, 4, 4, 8, 8, 8, 8,
            0x10, 0x10, 0x20, 0x20, 0x40, 0x40, 0x80, 0x80, 0x100, 0x200, 0x400, 0x800, 0x1000, 0x2000, 0x4000, 0x8000,
        )
        val RUN_BITS = intArrayOf(0, 0, 0, 0, 1, 1, 1, 1, 2, 2, 2, 2, 3, 3, 3, 3, 4, 4, 5, 5, 6, 6, 7, 7, 8, 9, 10, 11, 12, 13, 14, 15)
    }
}

/**
 * A picture-like band: each value is predicted from the ones to the left and above. With [roundMask] above 0 the camera dropped the lowest
 * bits, and differences up to that size count as none.
 */
private class PredictedBand(bytes: ByteArray, offset: Int, size: Int, width: Int, private val roundMask: Int) : Band(bytes, offset, size, width) {
    private val roundShift = 32 - Integer.numberOfLeadingZeros(roundMask or 1)

    override fun firstRow() {
        row[0] = 0
        var x = 1
        while (x <= width) {
            var predicted = row[x - 1]
            if (abs(predicted) <= roundMask && x < width) {
                repeat(run(width - x + 1)) { row[x++] = predicted }
                if (x > width) break
                predicted = 0
            } else if (roundMask > 0 && x == width) {
                predicted = 0 // as LibRaw has it
            }
            val code = code()
            row[x++] = predicted + step(code)
            adaptTo(code)
        }
        row[width + 1] = row[width] + 1
    }

    override fun nextRow() {
        if (roundMask > 0) return nextRoundedRow()
        val above = above
        val row = row
        val width = width
        row[0] = above[1]
        var left = row[0]
        var x = 1
        while (x < width) {
            var up = above[x]
            val predicted: Int
            if (left != up || left != above[x + 1]) {
                predicted = median(left, up, above[x - 1])
            } else {
                var n = run(width - x + 1)
                while (n-- > 0) row[x++] = left
                if (x > width) break
                up = above[x]
                predicted = up
            }
            val code = code()
            left = predicted + signed(code)
            row[x] = left
            adaptTo(if (x < width) (code + 2 * abs(above[x + 1] - up)) shr 1 else code)
            x++
        }
        if (x == width) {
            val code = code()
            row[x] = median(left, above[x], above[x - 1]) + signed(code)
            adaptTo(code)
        }
        row[width + 1] = row[width] + 1
    }

    private fun nextRoundedRow() {
        above[0] = above[1]
        row[0] = above[1]
        var x = 1
        var edge = false
        while (x < width) {
            val rises = abs(above[x + 1] - above[x]) > roundMask
            if (rises || edge || abs(above[x - 1] - row[x - 1]) > roundMask) {
                rounded(x, median(row[x - 1], above[x], above[x - 1]), lookAhead = true)
                x++
                edge = rises
            } else {
                val left = row[x - 1]
                repeat(run(width - x + 1)) { row[x++] = left }
                if (x > width) break
                rounded(x, above[x], lookAhead = x < width)
                x++
                if (x <= width) edge = abs(above[x] - above[x - 1]) > roundMask
                if (x > width) break
            }
        }
        if (x == width) rounded(x, median(row[x - 1], above[x], above[x - 1]), lookAhead = false)
        row[width + 1] = row[width] + 1
    }

    private fun rounded(x: Int, predicted: Int, lookAhead: Boolean) {
        val code = code()
        row[x] = predicted + step(code)
        if (!lookAhead) return adaptTo(code)
        val rise = above[x + 1] - above[x]
        val steps = if (rise > 0) (rise + roundMask - 1) shr roundShift else (-rise + roundMask) shr roundShift
        adaptTo((code + 2 * steps) shr 1)
    }

    private fun step(code: Int): Int {
        val v = signed(code)
        return if (roundMask == 0) v else roundMask * 2 * v + (v shr 31)
    }
}

/** A band of detail: mostly zeros, so the values are stored as they are. The Rice parameter also follows that of the row above. */
private class PlainBand(bytes: ByteArray, offset: Int, size: Int, width: Int) : Band(bytes, offset, size, width) {
    private val kAbove = IntArray(width + 2)

    override fun firstRow() {
        var x = 1
        while (x <= width) {
            var isZero = false // a run of zeros has just ended, so what follows is anything but
            if (row[x - 1] == 0 && x < width) {
                repeat(run(width - x + 1)) { kAbove[x] = 0; row[x++] = 0 }
                if (x > width) return
                isZero = true
            }
            val code = code()
            row[x] = signed(if (isZero) code + 1 else code)
            adaptTo(code)
            kAbove[x++] = k
        }
    }

    override fun nextRow() {
        val above = above
        val row = row
        val kAbove = kAbove
        val width = width
        var left = 0
        var x = 1
        while (x <= width) {
            var bump = 0
            val lastOne = x == width
            if (!lastOne && (above[x + 1] or above[x] or left) == 0) {
                var n = run(width - x + 1)
                while (n-- > 0) { row[x] = 0; kAbove[x++] = 0 }
                if (x > width) return
                bump = 1
            }
            val code = code()
            left = signed(code + bump)
            row[x] = left
            if (x == width) {
                adaptTo(code)
            } else {
                val next = adapt(k, code)
                k = if (kAbove[x + 1] - next > 1) next + 1 else minOf(next, 15)
            }
            kAbove[x++] = k
        }
    }
}

private val STEP_TABLE = intArrayOf(0x28, 0x2D, 0x33, 0x39, 0x40, 0x48)

private fun stepOf(q: Int): Int = if (q / 6 >= 6) STEP_TABLE[q % 6] shl (q / 6 - 6) else STEP_TABLE[maxOf(0, q % 6)] shr (6 - q / 6)

/** How coarsely C-RAW stored each block of 8x2 photosites of a plane, worked out for each of the wavelet's levels. */
private class QuantSteps(bytes: ByteArray, width: Int, height: Int, levels: Int) {
    val columns = (width + 7) / 8
    private val rows = (height + 1) / 2
    private val steps: List<IntArray> // for level 1 (the finest) and up

    fun row(level: Int, y: Int): Int = columns * minOf(y, steps[level - 1].size / columns - 1)
    fun table(level: Int): IntArray = steps[level - 1]

    init {
        val q = read(bytes)
        steps = List(levels) { i ->
            val span = 1 shl i // one row of a coarser level covers this many rows of the table
            val count = (height + (2 shl i) - 1) / (2 shl i)
            IntArray(count * columns) { cell ->
                var sum = 0
                for (r in 0 until span) sum += q[minOf(cell / columns * span + r, rows - 1) * columns + cell % columns]
                stepOf(sum / span)
            }
        }
    }

    /** The table itself is compressed much like a RAW picture, without the runs. */
    private fun read(bytes: ByteArray): IntArray {
        val bits = BitReader(bytes, 0, bytes.size)
        var k = 0
        fun code(): Int {
            val zeros = bits.zeros()
            return if (zeros >= 23) bits.take(8) else if (k > 0) (zeros shl k) or bits.take(k) else zeros
        }
        val out = IntArray(rows * columns)
        var above = IntArray(columns + 2)
        var row = IntArray(columns + 2)
        for (y in 0 until rows) {
            row[0] = if (y == 0) 0 else above[1]
            for (x in 1..columns) {
                val predicted = if (y == 0) row[x - 1] else median(row[x - 1], above[x], above[x - 1])
                val code = code()
                row[x] = predicted + signed(code)
                k = minOf(adapt(k, if (y > 0 && x < columns) (code + 2 * abs(above[x + 1] - above[x])) shr 1 else code), 7)
                out[y * columns + x - 1] = row[x] + 4
            }
            row[columns + 1] = row[columns] + 1
            val done = row
            row = above
            above = done
        }
        return out
    }
}

/** Gives the values of a C-RAW band their real size back. */
private class Dequantized(
    private val code: Rows,
    private val width: Int,
    private val height: Int,
    private val band: CrxIndex.Band,
    private val steps: QuantSteps,
    private val level: Int,
) : Rows {
    private var y = 0

    override fun next(out: IntArray) {
        code.next(out)
        val table = steps.table(level)
        var cell = steps.row(level, minOf(y++, height - 1))
        val block = 1 shl (3 - level) // columns of this band that share one step
        var x = 0
        while (x < width) {
            val step = (band.stepBase + ((table[cell++] * band.stepFactor) shr 3)).coerceIn(1, 0x168000)
            val end = minOf(x + block, width)
            while (x < end) out[x++] *= step
        }
    }
}

/**
 * One level of the inverse 5/3 wavelet, a row at a time. [low] is the picture at half size; [across], [down] and [both] hold what is missing
 * in each direction. Rows and columns are "lifted": even ones are corrected with the details beside them, odd ones are the average of
 * their even neighbors plus their own detail.
 */
private class Wavelet(
    private val width: Int,
    private val height: Int,
    private val low: Rows,
    private val across: Rows,
    private val down: Rows,
    private val both: Rows,
) : Rows {
    private val coarse = IntArray((width + 1) / 2)
    private val fine = IntArray(width / 2 + 1)
    private var detail = IntArray(width) // the details of rows 2n+1
    private var nextDetail = IntArray(width)
    private var even = IntArray(width) // row 2n, finished
    private var nextEven = IntArray(width)
    private var y = 0

    override fun next(out: IntArray) {
        if (y == 0) {
            join(low, across, even)
            if (height > 1) {
                join(down, both, detail)
                for (x in 0 until width) even[x] -= (detail[x] + 1) shr 1
            }
        }
        if (y and 1 == 0) {
            System.arraycopy(even, 0, out, 0, width)
        } else if (y + 1 < height) {
            join(low, across, nextEven)
            val details = if (y + 2 < height) nextDetail.also { join(down, both, it) } else detail
            for (x in 0 until width) {
                val e = nextEven[x] - ((detail[x] + details[x] + 2) shr 2)
                nextEven[x] = e
                out[x] = detail[x] + ((even[x] + e) shr 1)
            }
            val e = even
            even = nextEven
            nextEven = e
            if (y + 2 < height) {
                val d = detail
                detail = nextDetail
                nextDetail = d
            }
        } else {
            for (x in 0 until width) out[x] = detail[x] + even[x]
        }
        y++
    }

    /** Puts a row back together from its low and high half. */
    private fun join(lows: Rows, highs: Rows, out: IntArray) {
        lows.next(coarse)
        highs.next(fine)
        val n = width / 2
        var e = coarse[0] - ((fine[0] + 1) shr 1)
        out[0] = e
        for (i in 1 until coarse.size) {
            val f = fine[i - 1]
            val next = coarse[i] - ((f + (if (i < n) fine[i] else f) + 2) shr 2)
            out[2 * i - 1] = f + ((e + next) shr 1)
            out[2 * i] = next
            e = next
        }
        if (width and 1 == 0) out[width - 1] = fine[n - 1] + e
    }
}
