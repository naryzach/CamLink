package com.naryzach.camlink

import com.naryzach.camlink.raw.ByteSource
import com.naryzach.camlink.raw.RawException
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.TreeMap
import kotlin.math.abs
import kotlin.math.roundToInt

/*
 * The decoders the other way round, as simple as can be, to make small RAW files for the tests.
 */

internal class Memory(private val bytes: ByteArray) : ByteSource {
    var isClosed = false
    override val size: Long get() = bytes.size.toLong()

    override fun read(offset: Long, count: Int): ByteArray {
        if (offset < 0 || count < 0 || offset + count > size) throw RawException("The file is cut short.")
        return bytes.copyOfRange(offset.toInt(), offset.toInt() + count)
    }

    override fun close() { isClosed = true }
}

internal fun bigEndian(write: DataOutputStream.() -> Unit): ByteArray = ByteArrayOutputStream().also { DataOutputStream(it).write() }.toByteArray()

private class BitWriter {
    private val out = ByteArrayOutputStream()
    private var now = 0
    private var count = 0

    fun put(value: Int, bits: Int) {
        for (i in bits - 1 downTo 0) {
            now = (now shl 1) or ((value ushr i) and 1)
            if (++count == 8) { out.write(now); now = 0; count = 0 }
        }
    }

    fun bytes(filler: Int = 0): ByteArray {
        while (count != 0) put(filler, 1)
        return out.toByteArray()
    }
}

// ---- Canon's compression

private fun unsigned(v: Int) = if (v >= 0) 2 * v else -2 * v - 1

private fun median(left: Int, above: Int, corner: Int) = listOf(left, above, left + above - corner).sorted()[1]

private class BandWriter {
    val bits = BitWriter()
    var k = 0
    private var runIndex = 0

    fun code(value: Int) {
        val high = value shr k
        repeat(minOf(high, 41)) { bits.put(0, 1) }
        bits.put(1, 1)
        if (high >= 41) bits.put(value, 21) else if (k > 0) bits.put(value and ((1 shl k) - 1), k)
    }

    fun adapted(code: Int): Int {
        val high = code shr k
        return k - (if (code < ((1 shl k) shr 1)) 1 else 0) + (if (high > 2) 1 else 0) + (if (high > 5) 1 else 0)
    }

    fun adaptTo(code: Int) { k = minOf(adapted(code), 15) }

    fun run(length: Int, left: Int) {
        if (length == 0) return bits.put(0, 1)
        bits.put(1, 1)
        var n = 1
        if (length == left) {
            while (true) {
                bits.put(1, 1)
                n += 1 shl BITS[runIndex]
                if (n > left) return
                if (runIndex < 31) runIndex++
                if (n == left) return
            }
        }
        while (length - n >= 1 shl BITS[runIndex]) {
            bits.put(1, 1)
            n += 1 shl BITS[runIndex]
            if (runIndex < 31) runIndex++
        }
        bits.put(0, 1)
        if (BITS[runIndex] > 0) bits.put(length - n, BITS[runIndex])
        if (runIndex > 0) runIndex--
    }

    private companion object {
        val BITS = intArrayOf(0, 0, 0, 0, 1, 1, 1, 1, 2, 2, 2, 2, 3, 3, 3, 3, 4, 4, 5, 5, 6, 6, 7, 7, 8, 9, 10, 11, 12, 13, 14, 15)
    }
}

private fun packPicture(rows: List<IntArray>): ByteArray {
    val w = rows[0].size
    val out = BandWriter()
    var above = IntArray(w + 2)
    for ((y, values) in rows.withIndex()) {
        val row = IntArray(w + 2)
        values.copyInto(row, 1)
        row[0] = if (y == 0) 0 else above[1]
        row[w + 1] = row[w] + 1
        var x = 1
        while (x <= w) {
            val left = row[x - 1]
            var predicted = if (y == 0) left else median(left, above[x], above[x - 1])
            if (x < w && if (y == 0) left == 0 else left == above[x] && left == above[x + 1]) {
                var n = 0
                while (x + n <= w && row[x + n] == left) n++
                out.run(n, w - x + 1)
                x += n
                if (x > w) break
                predicted = if (y == 0) 0 else above[x]
            }
            val code = unsigned(row[x] - predicted)
            out.code(code)
            out.adaptTo(if (y > 0 && x < w) (code + 2 * abs(above[x + 1] - above[x])) shr 1 else code)
            x++
        }
        above = row
    }
    return out.bits.bytes()
}

private fun packDetails(rows: List<IntArray>): ByteArray {
    val w = rows[0].size
    val out = BandWriter()
    var above = IntArray(w + 2)
    val ks = IntArray(w + 2)
    for ((y, values) in rows.withIndex()) {
        val row = IntArray(w + 2)
        values.copyInto(row, 1)
        var x = 1
        while (x <= w) {
            var bump = 0
            if (x < w && row[x - 1] == 0 && (y == 0 || (above[x] == 0 && above[x + 1] == 0))) {
                var n = 0
                while (x + n <= w && row[x + n] == 0) ks[x + n++] = 0
                out.run(n, w - x + 1)
                x += n
                if (x > w) break
                bump = 1
            }
            val code = unsigned(row[x]) - bump
            out.code(code)
            if (y == 0 || x == w) {
                out.adaptTo(code)
            } else {
                val next = out.adapted(code)
                out.k = if (ks[x + 1] - next > 1) next + 1 else minOf(next, 15)
            }
            ks[x++] = out.k
        }
        above = row
    }
    return out.bits.bytes()
}

/** The 5/3 wavelet of JPEG 2000: a line at half size, and what is missing. */
private fun split(line: IntArray): Pair<IntArray, IntArray> {
    val n = line.size / 2
    val high = IntArray(n) { line[2 * it + 1] - if (2 * it + 2 < line.size) (line[2 * it] + line[2 * it + 2]) shr 1 else line[2 * it] }
    return IntArray((line.size + 1) / 2) { line[2 * it] + ((high[maxOf(0, it - 1)] + high[minOf(it, n - 1)] + 2) shr 2) } to high
}

private fun turned(rows: List<IntArray>) = List(rows[0].size) { x -> IntArray(rows.size) { rows[it][x] } }

private fun packWavelet(plane: List<IntArray>): List<ByteArray> {
    val details = ArrayList<ByteArray>()
    var low = plane
    repeat(3) {
        val columns = turned(low).map(::split)
        val upper = turned(columns.map { it.first }).map(::split)
        val lower = turned(columns.map { it.second }).map(::split)
        details.addAll(0, listOf(packDetails(upper.map { it.second }), packDetails(lower.map { it.first }), packDetails(lower.map { it.second })))
        low = upper.map { it.first }
    }
    return listOf(packPicture(low)) + details
}

/** A picture in the way of RAW (in tiles), or of C-RAW with every step of its scale at 1, so that nothing is lost. Gives the header and the data. */
internal fun packCrx(samples: ShortArray, width: Int, height: Int, tileWidth: Int, redAt: Int, wavelet: Boolean): Pair<ByteArray, ByteArray> {
    val data = ByteArrayOutputStream()
    val index = bigEndian {
        for (tile in 0 until (width + tileWidth - 1) / tileWidth) {
            val left = tile * tileWidth
            val w = minOf(tileWidth, width - left) / 2
            val h = height / 2
            // in the table of steps, a one bit is "the same as before"
            val steps = ByteArray(if (wavelet) (h + 1) / 2 * ((w + 7) / 8) / 8 + 1 else 0) { -1 }
            val planes = List(4) { p ->
                val place = p xor redAt
                val rows = List(h) { y -> IntArray(w) { x -> samples[(2 * y + (place shr 1)) * width + left + 2 * x + (place and 1)] - 8192 } }
                if (wavelet) packWavelet(rows) else listOf(packPicture(rows))
            }
            fun padded(size: Int) = (size + 7) / 8 * 8
            writeShort(if (wavelet) 0xFF11 else 0xFF01); writeShort(if (wavelet) 16 else 8)
            writeInt(steps.size + planes.sumOf { p -> p.sumOf { padded(it.size) } })
            writeShort(tile); writeShort(0)
            if (wavelet) { writeInt(steps.size); writeInt(0) }
            data.write(steps)
            for ((p, bands) in planes.withIndex()) {
                writeShort(if (wavelet) 0xFF12 else 0xFF02); writeShort(8); writeInt(bands.sumOf { padded(it.size) }); writeInt((p shl 4 or 8) shl 24)
                for ((i, band) in bands.withIndex()) {
                    val spare = padded(band.size) - band.size
                    if (wavelet) {
                        writeShort(0xFF13); writeShort(16); writeInt(padded(band.size)); writeInt((i shl 4) shl 24); writeInt(1); writeInt(spare shl 16)
                    } else {
                        writeShort(0xFF03); writeShort(8); writeInt(padded(band.size)); writeInt((i shl 28) or spare)
                    }
                    data.write(band)
                    data.write(ByteArray(spare))
                }
            }
        }
    }
    val header = bigEndian {
        writeInt(0); writeShort(if (wavelet) 0x200 else 0x100); writeShort(0)
        writeInt(width); writeInt(height); writeInt(tileWidth); writeInt(height)
        writeByte(14); writeByte((4 shl 4) or redAt); writeByte(if (wavelet) 3 else 0); writeByte(0); writeInt(index.size)
        writeInt(0); writeLong(0)
    }
    return header to index + data.toByteArray()
}

internal fun box(type: String, vararg parts: ByteArray): ByteArray = bigEndian {
    writeInt(8 + parts.sumOf { it.size })
    writeBytes(type)
    parts.forEach { write(it) }
}

/** The camera's thumbnail the way it is in a CR3: goes among the notes as "THMB". */
internal fun thumbnailBox(jpeg: ByteArray): ByteArray = bigEndian { writeInt(0); writeShort(160); writeShort(120); writeInt(jpeg.size); writeShort(1); writeShort(0); write(jpeg) }

/** What comes behind the list of contents in a CR3: something else, and then the camera's preview. */
internal fun previewBoxes(jpeg: ByteArray): ByteArray =
    box("uuid", ByteArray(16) { 7 }, ByteArray(65_000)) + box("uuid", bigEndian { writeInt(0xEAF42B5E.toInt()); write(ByteArray(12)); writeLong(1) },
        box("PRVW", bigEndian { writeInt(0); writeShort(1); writeShort(1620); writeShort(1080); writeShort(1); writeInt(jpeg.size); write(jpeg) }))

/**
 * A CR3 with a JPEG, a RAW picture and Canon's notes. [areas] are the first and last photosites of the photo and of the covered edge. [behind] comes after the
 * list of contents.
 */
internal fun makeCr3(
    raw: Pair<ByteArray, ByteArray>, jpeg: ByteArray, areas: List<Int>, exif: Map<String, ByteArray>, colorData: IntArray?, behind: ByteArray = ByteArray(0),
): ByteArray {
    val notes = colorData?.let { list ->
        val tiff = TiffMaker(ByteOrder.LITTLE_ENDIAN).apply { shorts(0x4001, *list) }.bytes()
        ByteBuffer.allocate(20 + tiff.size).order(ByteOrder.LITTLE_ENDIAN).putInt(20 + tiff.size).putShort(8).putShort(0).putInt(0).putInt(8 + tiff.size).putInt(0).put(tiff).array()
    }
    val pieces = listOfNotNull(jpeg, raw.second, notes)
    val start = box("ftyp", "crx ".toByteArray(), ByteArray(8))
    val uuid = box("uuid", ByteBuffer.allocate(16).putInt(0x85C0B687.toInt()).putInt(0x820F11E0.toInt()).putInt(0x8111F4CE.toInt()).putInt(0x462B6A48).array(), *exif.map { box(it.key, it.value) }.toTypedArray())
    fun index(first: Long): ByteArray {
        var at = first
        val tracks = pieces.mapIndexed { i, piece ->
            val kind = when (i) {
                0 -> box("CRAW", ByteArray(82).also { it[24] = 1; it[25] = 64; it[26] = 0; it[27] = 200.toByte() }, box("JPEG", ByteArray(4)))
                1 -> box("CRAW", ByteArray(82), box("CMP1", raw.first), box("CDI1", ByteArray(4), box("IAD1", bigEndian { writeLong(0); writeLong(0); areas.forEach { writeShort(it) } })))
                else -> box("CTMD", ByteArray(8))
            }
            val sizes = box("stsz", bigEndian { writeInt(0); writeInt(piece.size); writeInt(1) })
            val places = box("co64", bigEndian { writeInt(0); writeInt(1); writeLong(at) })
            at += piece.size
            box("trak", box("mdia", box("minf", box("stbl", box("stsd", ByteArray(8), kind), sizes, places))))
        }
        return box("moov", uuid, *tracks.toTypedArray())
    }
    val before = start.size + index(0).size + behind.size + 8L
    return start + index(before) + behind + box("mdat", *pieces.toTypedArray())
}

// ---- TIFF and DNG

/** One directory of tags. What the tags point to goes in front of it with [add]. */
internal class TiffMaker(private val order: ByteOrder) {
    private class Value(val type: Int, val count: Int, val bytes: ByteArray)

    private val data = ByteArrayOutputStream()
    private val tags = TreeMap<Int, Value>()

    /** Gives the place of [bytes] in the file. */
    fun add(bytes: ByteArray): Int {
        val at = 8 + data.size()
        data.write(bytes)
        if (bytes.size % 2 == 1) data.write(0)
        return at
    }

    private fun put(tag: Int, type: Int, count: Int, size: Int, write: ByteBuffer.() -> Unit) {
        tags[tag] = Value(type, count, ByteBuffer.allocate(size).order(order).apply(write).array())
    }

    fun shorts(tag: Int, vararg v: Int) = put(tag, 3, v.size, 2 * v.size) { v.forEach { putShort(it.toShort()) } }
    fun longs(tag: Int, vararg v: Int) = put(tag, 4, v.size, 4 * v.size) { v.forEach { putInt(it) } }
    fun ratios(tag: Int, vararg v: Double) = put(tag, 10, v.size, 8 * v.size) { v.forEach { putInt((it * 10000).roundToInt()); putInt(10000) } }
    fun raw(tag: Int, type: Int, v: ByteArray) = put(tag, type, v.size, v.size) { put(v) }
    fun text(tag: Int, v: String) = raw(tag, 2, (v + "\u0000").toByteArray())

    /** A directory of its own that [tag] points to. */
    fun child(tag: Int, fill: TiffMaker.() -> Unit) {
        val inner = TiffMaker(order).apply(fill)
        val before = 8 + data.size()
        longs(tag, add(inner.directory(before)))
    }

    private var next = 0

    /** A directory that comes behind this one. */
    fun next(fill: TiffMaker.() -> Unit) {
        val inner = TiffMaker(order).apply(fill)
        next = add(inner.directory(8 + data.size()))
    }

    private fun directory(at: Int): ByteArray {
        val far = at + 2 + 12 * tags.size + 4
        val values = ByteArrayOutputStream()
        val list = ByteBuffer.allocate(2 + 12 * tags.size + 4).order(order).putShort(tags.size.toShort())
        for ((tag, v) in tags) {
            list.putShort(tag.toShort()).putShort(v.type.toShort()).putInt(v.count)
            if (v.bytes.size <= 4) {
                list.put(v.bytes.copyOf(4))
            } else {
                list.putInt(far + values.size())
                values.write(v.bytes)
                if (v.bytes.size % 2 == 1) values.write(0)
            }
        }
        list.putInt(next)
        return list.array() + values.toByteArray()
    }

    fun bytes(): ByteArray {
        val at = 8 + data.size()
        val head = ByteBuffer.allocate(8).order(order).put((if (order == ByteOrder.LITTLE_ENDIAN) "II" else "MM").toByteArray()).putShort(42).putInt(at).array()
        return head + data.toByteArray() + directory(at)
    }
}

/** Numbers of [bits] bits in a row, each line starting at a new byte. */
internal fun packBits(values: IntArray, perLine: Int, bits: Int, order: ByteOrder): ByteArray {
    if (bits == 16) return ByteBuffer.allocate(2 * values.size).order(order).also { b -> values.forEach { b.putShort(it.toShort()) } }.array()
    val out = ByteArrayOutputStream()
    for (start in values.indices step perLine) out.write(BitWriter().apply { for (i in start until start + perLine) put(values[i], bits) }.bytes())
    return out.toByteArray()
}

internal fun losslessJpeg(values: IntArray, width: Int, height: Int, colors: Int, bits: Int, predictor: Int, restart: Int = 0): ByteArray {
    // small differences get short codes and big ones long codes, so that both ways of looking them up are used
    val counts = IntArray(16).also { it[2] = 5; it[5] = 4; it[10] = 8 }
    val codes = ArrayList<Pair<Int, Int>>()
    var code = 0
    for (length in 1..16) {
        repeat(counts[length - 1]) { codes += code++ to length }
        code = code shl 1
    }
    val out = ByteArrayOutputStream()
    out.write(bigEndian {
        writeShort(0xFFD8)
        writeShort(0xFFC4); writeShort(2 + 17 + 17); writeByte(0); counts.forEach { writeByte(it) }; (0..16).forEach { writeByte(it) }
        writeShort(0xFFC3); writeShort(8 + 3 * colors); writeByte(bits); writeShort(height); writeShort(width); writeByte(colors); repeat(colors) { writeByte(it + 1); writeByte(0x11); writeByte(0) }
        if (restart > 0) { writeShort(0xFFDD); writeShort(4); writeShort(restart) }
        writeShort(0xFFDA); writeShort(6 + 2 * colors); writeByte(colors); repeat(colors) { writeByte(it + 1); writeByte(0) }; writeByte(predictor); writeByte(0); writeByte(0)
    })
    var writer = BitWriter()
    fun flush() = writer.bytes(filler = 1).forEach { out.write(it.toInt()); if (it.toInt() == -1) out.write(0) }
    val n = width * colors
    var firstLine = 0
    for (y in 0 until height) for (x in 0 until width) {
        val pixel = y * width + x
        val fresh = restart > 0 && pixel > 0 && pixel % restart == 0
        if (fresh) {
            flush()
            writer = BitWriter()
            out.write(0xFF)
            out.write(0xD0 + (pixel / restart - 1) % 8)
            firstLine = y
        }
        for (c in 0 until colors) {
            val i = y * n + x * colors + c
            fun left() = values[i - colors]
            fun up() = values[i - n]
            fun corner() = values[i - n - colors]
            val predicted = when {
                fresh || (x == 0 && y == firstLine) -> 1 shl (bits - 1)
                x == 0 -> up()
                y == firstLine -> left()
                else -> when (predictor) {
                    1 -> left()
                    2 -> up()
                    3 -> corner()
                    4 -> left() + up() - corner()
                    5 -> left() + ((up() - corner()) shr 1)
                    6 -> up() + ((left() - corner()) shr 1)
                    else -> (left() + up()) shr 1
                }
            }
            val d = (values[i] - predicted).toShort().toInt()
            val size = 32 - Integer.numberOfLeadingZeros(abs(d))
            writer.put(codes[size].first, codes[size].second)
            if (size in 1..15) writer.put(if (d >= 0) d else d + (1 shl size) - 1, size)
        }
    }
    flush()
    out.write(0xFF)
    out.write(0xD9)
    return out.toByteArray()
}
