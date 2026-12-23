package com.naryzach.camlink.raw

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlin.math.roundToInt

/** A DNG, Adobe's open RAW format, which most phones use. GoPro's .GPR is one too, with a compression of its own. */
class DngFile(private val source: ByteSource) : RawFile {
    private val main = Tiff(source).first
    private val pictures: List<Tiff.Ifd> = listOf(main) + main.children(SUB_PICTURES).flatMap { listOf(it) + it.children(SUB_PICTURES) }

    override val camera: String? = main.text(UNIQUE_MODEL) ?: main.text(MODEL)
    override val orientation: Int = main.int(ORIENTATION)?.takeIf { it in 1..8 } ?: 1
    override val previews: List<EmbeddedJpeg>

    init {
        if (DNG_VERSION !in main) throw RawException("CamLink can edit CR3, DNG and GPR files, but not this kind of RAW.")
        previews = pictures.mapNotNull { p ->
            val isPhoto = p.int(PHOTOMETRIC) != CFA && p.int(PHOTOMETRIC) != LINEAR
            val offset = (p.offsets(STRIP_OFFSETS) ?: p.offsets(TILE_OFFSETS))?.singleOrNull()
            val size = (p.ints(STRIP_SIZES) ?: p.ints(TILE_SIZES))?.singleOrNull()
            val isJpeg = p.int(COMPRESSION) == JPEG && isPhoto && offset != null && size != null && size > 4 && offset + size <= source.size
            if (isJpeg) EmbeddedJpeg(offset!!, size!!, p.int(WIDTH) ?: 0, p.int(HEIGHT) ?: 0) else null
        }.sortedByDescending { it.width }
    }

    override fun read(jpeg: EmbeddedJpeg): ByteArray = source.read(jpeg.offset, jpeg.size)

    override fun close() = source.close()

    override suspend fun decode(): RawPicture {
        val raw = pictures.filter { (it.int(SUBFILE_TYPE) ?: 0) and 1 == 0 && it.int(PHOTOMETRIC).let { p -> p == CFA || p == LINEAR } }
            .maxByOrNull { (it.int(WIDTH) ?: 0).toLong() * (it.int(HEIGHT) ?: 0) } ?: throw RawException("There is no RAW picture in this file.")
        val width = raw.int(WIDTH) ?: 0
        val height = raw.int(HEIGHT) ?: 0
        if (width !in 64..32767 || height !in 64..32767 || width.toLong() * height > MAX_PHOTOSITES) throw RawException("The RAW picture's header is damaged.")
        val whole = Area(0, 0, width, height)
        // the filters, the black levels and the crop are all counted from the corner of the active area
        val active = raw.ints(ACTIVE_AREA)?.takeIf { it.size == 4 }?.let { Area(it[1], it[0], it[3] - it[1], it[2] - it[0]) }?.takeIf { it isInside whole } ?: whole
        val redAt = redAt(raw) xor ((active.top and 1) * 2 + (active.left and 1))
        val table = raw.ints(LINEARIZATION)
        val bits = raw.int(BITS) ?: 16
        val stored = Stored(raw, width, height, redAt, bits, (raw.numbers(WHITE)?.firstOrNull() ?: 0.0).toInt())
        val samples = stored.read()
        if (table != null) for (i in samples.indices) samples[i] = table[minOf(samples[i].toInt() and 0xFFFF, table.lastIndex)].toShort()

        val black = black(raw, active, samples, width, stored.scale)
        val most = raw.numbers(WHITE)?.firstOrNull() ?: if (table != null) 65535.0 else ((1 shl minOf(bits, 16)) - 1).toDouble()
        val white = (most * stored.scale).toFloat()
        if (black.any { it >= white }) throw RawException("The RAW picture's header is damaged.")
        for (gain in Shading.read(raw.bytes(OPCODES_2))) gain.apply(samples, width, active, black, white)

        val origin = raw.numbers(CROP_ORIGIN)
        val size = raw.numbers(CROP_SIZE)
        val crop = if (origin?.size == 2 && size?.size == 2) {
            Area(active.left + origin[0].roundToInt(), active.top + origin[1].roundToInt(), size[0].roundToInt(), size[1].roundToInt()).takeIf { it isInside active }
        } else {
            null
        }
        val colors = Colors(main)
        val whiteLevel = fullLevel(samples, width, crop ?: active, white.toInt()).toFloat()
        return RawPicture(width, height, samples, redAt, crop ?: active, black, whiteLevel, colors.asShot, colors.fromXyz, (main.number(BASE_EXPOSURE) ?: 0.0).toFloat().coerceIn(-3f, 3f))
    }

    private infix fun Area.isInside(other: Area) = left >= other.left && top >= other.top && right <= other.right && bottom <= other.bottom && width >= 64 && height >= 64

    /** Where red is in the block of 2x2. A picture that is no longer a mosaic is made into one, so that all are developed the same way. */
    private fun redAt(raw: Tiff.Ifd): Int {
        if (raw.int(PHOTOMETRIC) == LINEAR) return 0
        val pattern = raw.ints(CFA_PATTERN)
        val size = raw.ints(CFA_SIZE)
        val red = pattern?.indexOf(0) ?: -1
        val known = size != null && size.size == 2 && size[0] == 2 && size[1] == 2 && pattern?.size == 4 && red >= 0 && pattern[3 - red] == 2 &&
            pattern[red xor 1] == 1 && pattern[red xor 2] == 1 && (raw.int(CFA_LAYOUT) ?: 1) == 1
        if (!known) throw RawException("The sensor in this camera has a color pattern that isn't supported.")
        return red
    }

    private fun black(raw: Tiff.Ifd, active: Area, samples: ShortArray, width: Int, scale: Float): FloatArray {
        val levels = raw.numbers(BLACK) ?: doubleArrayOf(0.0)
        val repeat = raw.ints(BLACK_SIZE)?.takeIf { it.size == 2 && it[0] in 1..16 && it[1] in 1..16 } ?: intArrayOf(1, 1)
        val perPlace = maxOf(1, levels.size / (repeat[0] * repeat[1])) // a level for each color, in a picture that is no longer a mosaic
        val black = FloatArray(4) { place ->
            val y = ((place shr 1) + active.top) and 1
            val x = ((place and 1) + active.left) and 1
            (levels.getOrElse(((y % repeat[0]) * repeat[1] + x % repeat[1]) * perPlace) { levels[0] } * scale).toFloat()
        }
        // some cameras drift from row to row or from column to column
        val perRow = raw.numbers(BLACK_ROWS)?.takeIf { it.size >= active.height }
        val perColumn = raw.numbers(BLACK_COLUMNS)?.takeIf { it.size >= active.width }
        if (perRow != null || perColumn != null) for (y in 0 until active.height) for (x in 0 until active.width) {
            val i = (y + active.top) * width + x + active.left
            val drift = ((perRow?.get(y) ?: 0.0) + (perColumn?.get(x) ?: 0.0)) * scale
            samples[i] = ((samples[i].toInt() and 0xFFFF) - drift.roundToInt()).coerceIn(0, 65535).toShort()
        }
        return black
    }

    /** The picture as it is stored: in one piece, in strips or in tiles, and packed in one of a few ways. */
    private inner class Stored(raw: Tiff.Ifd, val width: Int, val height: Int, val redAt: Int, val bits: Int, white: Int) {
        private val compression = raw.int(COMPRESSION) ?: 1
        private val colors = raw.int(COLORS) ?: 1
        private val isTiled = TILE_WIDTH in raw
        private val tileWidth = if (isTiled) raw.int(TILE_WIDTH) ?: 0 else width
        private val tileHeight = if (isTiled) raw.int(TILE_HEIGHT) ?: 0 else minOf(raw.int(STRIP_HEIGHT) ?: height, height)
        private val offsets = raw.offsets(if (isTiled) TILE_OFFSETS else STRIP_OFFSETS) ?: LongArray(0)
        private val sizes = raw.offsets(if (isTiled) TILE_SIZES else STRIP_SIZES) ?: LongArray(0)

        /** GoPro's pictures come out with 16 bits; the levels in the file are for fewer. */
        val scale: Float = if (compression == VC5) (1 shl (Integer.numberOfLeadingZeros(maxOf(white, 1)) - 16).coerceIn(0, 8)).toFloat() else 1f

        suspend fun read(): ShortArray = coroutineScope {
            val expected = if (tileWidth < 1 || tileHeight < 1) 0 else ((width + tileWidth - 1) / tileWidth) * ((height + tileHeight - 1) / tileHeight)
            if (expected == 0 || offsets.size < expected || sizes.size < expected || colors !in intArrayOf(1, 3) || (main.int(PLANAR) ?: 1) != 1) {
                throw RawException("The RAW picture's header is damaged.")
            }
            if (compression == VC5) {
                if (expected != 1 || width and 1 != 0 || height and 1 != 0) throw RawException("This kind of GoPro RAW file isn't supported.")
                return@coroutineScope Vc5Decoder.decode(source.read(offsets[0], sizes[0].toInt()), width, height, redAt)
            }
            if (compression != UNCOMPRESSED && compression != JPEG) throw RawException("This DNG is compressed in a way that isn't supported ($compression).")
            if (compression == UNCOMPRESSED && bits !in 8..16) throw RawException("DNG files with $bits bits aren't supported.")
            val out = ShortArray(width * height)
            val workers = Runtime.getRuntime().availableProcessors().coerceIn(1, 8)
            (0 until workers).map { worker ->
                async(Dispatchers.Default) {
                    for (i in worker until expected step workers) {
                        ensureActive()
                        val data = source.read(offsets[i], sizes[i].toInt())
                        val left = i % ((width + tileWidth - 1) / tileWidth) * tileWidth
                        val top = i / ((width + tileWidth - 1) / tileWidth) * tileHeight
                        if (compression == JPEG) unpackJpeg(data, left, top, out) else unpack(data, left, top, out)
                    }
                }
            }.awaitAll()
            out
        }

        private fun unpack(data: ByteArray, left: Int, top: Int, out: ShortArray) {
            val perRow = tileWidth * colors
            val rowBytes = (perRow.toLong() * bits + 7) / 8
            val rows = minOf(tileHeight, height - top)
            if (data.size < rowBytes * rows) throw RawException("The file is cut short.")
            val values = IntArray(perRow)
            for (y in 0 until rows) {
                val start = (rowBytes * y).toInt()
                if (bits == 16) {
                    if (littleEndian) for (x in 0 until perRow) values[x] = data.u8(start + 2 * x) or (data.u8(start + 2 * x + 1) shl 8)
                    else for (x in 0 until perRow) values[x] = data.u16be(start + 2 * x)
                } else {
                    val reader = BitReader(data, start, start + rowBytes.toInt())
                    for (x in 0 until perRow) values[x] = reader.take(bits)
                }
                put(values, 0, left, top + y, out)
            }
        }

        private fun unpackJpeg(data: ByteArray, left: Int, top: Int, out: ShortArray) {
            val jpeg = LosslessJpeg(data)
            // the rows of the JPEG may be cut up differently; only the order of the values counts
            val perRow = tileWidth * colors
            val values = IntArray(perRow)
            var filled = 0
            var y = top
            jpeg.decode { _, row ->
                var from = 0
                while (from < row.size) {
                    val n = minOf(row.size - from, perRow - filled)
                    System.arraycopy(row, from, values, filled, n)
                    from += n
                    filled += n
                    if (filled == perRow) {
                        if (y < height) put(values, 0, left, y, out)
                        y++
                        filled = 0
                    }
                }
            }
            if (y < minOf(top + tileHeight, height)) throw RawException("The file is cut short.")
        }

        private fun put(values: IntArray, from: Int, left: Int, y: Int, out: ShortArray) {
            val n = minOf(tileWidth, width - left)
            val start = y * width + left
            if (colors == 1) {
                for (x in 0 until n) out[start + x] = values[from + x].toShort()
            } else {
                // keep the color that a photosite in this place would have seen
                for (x in 0 until n) {
                    val place = ((y and 1) * 2 + ((left + x) and 1)) xor redAt
                    out[start + x] = values[from + 3 * x + if (place == 0) 0 else if (place == 3) 2 else 1].toShort()
                }
            }
        }
    }

    private val littleEndian = source.read(0, 2).ascii(0, 2) == "II"

    /** What the file says about color, for the light the photo was taken in. */
    private class Colors(main: Tiff.Ifd) {
        val asShot: FloatArray?
        val fromXyz: DoubleArray?

        init {
            val matrices = listOf(1 to COLOR_1, 2 to COLOR_2).mapNotNull { (n, tag) ->
                val matrix = main.numbers(tag)?.takeIf { it.size == 9 } ?: return@mapNotNull null
                val calibration = main.numbers(if (n == 1) CALIBRATION_1 else CALIBRATION_2)?.takeIf { it.size == 9 }
                val balance = main.numbers(ANALOG_BALANCE)?.takeIf { it.size == 3 && it.all { v -> v > 0 } }
                val full = calibration?.let { Matrix3.times(it, matrix) } ?: matrix
                if (balance != null) for (i in 0..8) full[i] *= balance[i / 3]
                val light = ILLUMINANTS[main.int(if (n == 1) LIGHT_1 else LIGHT_2) ?: 0] ?: if (n == 1) 2850.0 else 6500.0
                light to full
            }.sortedBy { it.first }
            val neutral = main.numbers(NEUTRAL)?.takeIf { it.size == 3 && it.all { v -> v > 0.01 && v < 100 } }
            asShot = neutral?.let { n -> FloatArray(3) { (n[1] / n[it]).toFloat() } }
            fromXyz = when (matrices.size) {
                0 -> null
                1 -> matrices[0].second
                else -> {
                    // Two measurements: one in warm light, one in daylight. In between, mix them by how warm the light of the photo was.
                    val (warm, day) = matrices
                    var mix = 1.0
                    if (neutral != null) repeat(8) {
                        val temperature = WhiteBalance.temperatureOf(neutral, blend(warm.second, day.second, mix))
                        mix = ((1 / warm.first - 1 / temperature) / (1 / warm.first - 1 / day.first)).coerceIn(0.0, 1.0)
                    }
                    blend(warm.second, day.second, mix)
                }
            }
        }

        private fun blend(a: DoubleArray, b: DoubleArray, mix: Double) = DoubleArray(9) { a[it] + (b[it] - a[it]) * mix }
    }

    private companion object {
        const val MAX_PHOTOSITES = 210_000_000L

        const val SUBFILE_TYPE = 0xFE
        const val WIDTH = 0x100
        const val HEIGHT = 0x101
        const val BITS = 0x102
        const val COMPRESSION = 0x103
        const val PHOTOMETRIC = 0x106
        const val MODEL = 0x110
        const val STRIP_OFFSETS = 0x111
        const val ORIENTATION = 0x112
        const val COLORS = 0x115
        const val STRIP_HEIGHT = 0x116
        const val STRIP_SIZES = 0x117
        const val PLANAR = 0x11C
        const val TILE_WIDTH = 0x142
        const val TILE_HEIGHT = 0x143
        const val TILE_OFFSETS = 0x144
        const val TILE_SIZES = 0x145
        const val SUB_PICTURES = 0x14A
        const val CFA_SIZE = 0x828D
        const val CFA_PATTERN = 0x828E
        const val DNG_VERSION = 0xC612
        const val UNIQUE_MODEL = 0xC614
        const val CFA_LAYOUT = 0xC617
        const val LINEARIZATION = 0xC618
        const val BLACK_SIZE = 0xC619
        const val BLACK = 0xC61A
        const val BLACK_COLUMNS = 0xC61B
        const val BLACK_ROWS = 0xC61C
        const val WHITE = 0xC61D
        const val CROP_ORIGIN = 0xC61F
        const val CROP_SIZE = 0xC620
        const val COLOR_1 = 0xC621
        const val COLOR_2 = 0xC622
        const val CALIBRATION_1 = 0xC623
        const val CALIBRATION_2 = 0xC624
        const val ANALOG_BALANCE = 0xC627
        const val NEUTRAL = 0xC628
        const val BASE_EXPOSURE = 0xC62A
        const val LIGHT_1 = 0xC65A
        const val LIGHT_2 = 0xC65B
        const val ACTIVE_AREA = 0xC68D
        const val OPCODES_2 = 0xC741

        const val UNCOMPRESSED = 1
        const val JPEG = 7
        const val VC5 = 9
        const val CFA = 32803
        const val LINEAR = 34892

        /** The temperatures of EXIF's light sources, in kelvin. */
        val ILLUMINANTS = mapOf(
            1 to 5500.0, 2 to 4150.0, 3 to 2850.0, 4 to 5500.0, 9 to 5500.0, 10 to 6500.0, 11 to 7500.0, 12 to 6430.0, 13 to 5000.0, 14 to 4150.0, 15 to 3450.0,
            17 to 2856.0, 18 to 4874.0, 19 to 6774.0, 20 to 5503.0, 21 to 6504.0, 22 to 7504.0, 23 to 5003.0, 24 to 3200.0,
        )
    }
}

/**
 * How much brighter to make each part of the picture, because the lens gives less light to the corners ("GainMap" in the DNG specification).
 * It is a coarse grid of factors for one of the four places in the block of 2x2.
 */
internal class Shading private constructor(
    private val area: Area, private val rowStep: Int, private val columnStep: Int,
    private val rows: Int, private val columns: Int, private val spacingY: Double, private val spacingX: Double, private val originY: Double, private val originX: Double,
    private val factors: FloatArray,
) {
    suspend fun apply(samples: ShortArray, width: Int, active: Area, black: FloatArray, white: Float): Unit = coroutineScope {
        val bottom = minOf(area.bottom, active.height)
        val right = minOf(area.right, active.width)
        val parts = 8
        val count = (bottom - area.top + rowStep - 1) / rowStep
        // where each column falls in the grid
        val xs = (area.left until right step columnStep).toList().toIntArray()
        val cell = IntArray(xs.size)
        val share = FloatArray(xs.size)
        for (i in xs.indices) {
            val at = ((xs[i].toDouble() / active.width - originX) / spacingX).coerceIn(0.0, columns - 1.0)
            cell[i] = minOf(at.toInt(), maxOf(0, columns - 2))
            share[i] = (at - cell[i]).toFloat()
        }
        (0 until parts).map { part ->
            async(Dispatchers.Default) {
                val line = FloatArray(columns)
                for (n in count * part / parts until count * (part + 1) / parts) {
                    val y = area.top + n * rowStep
                    val at = ((y.toDouble() / active.height - originY) / spacingY).coerceIn(0.0, rows - 1.0)
                    val above = minOf(at.toInt(), maxOf(0, rows - 2))
                    val below = minOf(above + 1, rows - 1)
                    val t = (at - above).toFloat()
                    for (c in 0 until columns) line[c] = factors[above * columns + c] * (1 - t) + factors[below * columns + c] * t
                    val start = (active.top + y) * width + active.left
                    val row = (active.top + y) and 1
                    for (i in xs.indices) {
                        val left = line[cell[i]]
                        val gain = left + (line[minOf(cell[i] + 1, columns - 1)] - left) * share[i]
                        val zero = black[row * 2 + ((active.left + xs[i]) and 1)]
                        val v = zero + ((samples[start + xs[i]].toInt() and 0xFFFF) - zero) * gain
                        samples[start + xs[i]] = v.coerceIn(0f, white).roundToInt().toShort()
                    }
                }
            }
        }.awaitAll()
    }

    companion object {
        private const val GAIN_MAP = 9

        /** The grids in a DNG's list of corrections. The list has its own format, which is the same whatever the byte order of the file. */
        fun read(b: ByteArray?): List<Shading> {
            if (b == null || b.size < 4) return emptyList()
            val out = ArrayList<Shading>()
            var at = 4
            repeat(b.i32be(0).coerceIn(0, 64)) {
                if (at + 16 > b.size) return out
                val size = b.i32be(at + 12)
                val start = at + 16
                if (size < 0 || start + size > b.size) return out
                if (b.i32be(at) == GAIN_MAP && size >= 76) one(b, start, size)?.let { out += it }
                at = start + size
            }
            return out
        }

        private fun one(b: ByteArray, at: Int, size: Int): Shading? {
            fun number(n: Int) = Double.fromBits(b.i64be(at + n))
            val area = Area(b.i32be(at + 4), b.i32be(at), b.i32be(at + 12) - b.i32be(at + 4), b.i32be(at + 8) - b.i32be(at))
            val rowStep = b.i32be(at + 24)
            val columnStep = b.i32be(at + 28)
            val rows = b.i32be(at + 32)
            val columns = b.i32be(at + 36)
            val planes = b.i32be(at + 72)
            val sane = area.left >= 0 && area.top >= 0 && area.width > 0 && area.height > 0 && rowStep in 1..64 && columnStep in 1..64 &&
                rows in 1..4096 && columns in 1..4096 && planes in 1..4 && size >= 76L + 4L * rows * columns * planes &&
                (rows == 1 || number(40) > 0) && (columns == 1 || number(48) > 0)
            if (!sane) return null
            val factors = FloatArray(rows * columns) { Float.fromBits(b.i32be(at + 76 + 4 * it * planes)).let { f -> if (f in 0.05f..64f) f else 1f } }
            return Shading(area, rowStep, columnStep, rows, columns, number(40).takeIf { it > 0 } ?: 1.0, number(48).takeIf { it > 0 } ?: 1.0, number(56), number(64), factors)
        }
    }
}
