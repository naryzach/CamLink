package com.naryzach.camlink.raw

/**
 * A Canon .CR3. It is built from nested boxes like an MP4 video, and each picture in it is a track: a full-size JPEG, a small RAW, the real
 * RAW, and Canon's notes about the shot. Laurent Clevy documented the layout at github.com/lclevy/canon_cr3.
 */
class Cr3File(private val source: ByteSource) : RawFile {
    private class Track(val kind: String, val header: ByteArray?, val areas: ByteArray?, val isJpeg: Boolean, val width: Int, val height: Int, val offset: Long, val size: Long)

    private val tracks = ArrayList<Track>()
    private val jpegs = ArrayList<EmbeddedJpeg>()

    /** The camera's EXIF, in the blocks the file keeps it in: the main one, the one about the exposure and the one about the place. */
    val exif = HashMap<String, ByteArray>()

    override val camera: String?
    override val orientation: Int

    /** The smallest picture in the file, 160 by 120 pixels. A photo of another shape has black bars in it. */
    var thumbnail: EmbeddedJpeg? = null
        private set

    /** Where the list of contents ends, for [findPreview]. */
    var contentsEnd = 0L
        private set

    // only when somebody asks: it is behind the list of contents, and the file may be one that comes from a camera piece by piece
    override val previews: List<EmbeddedJpeg> by lazy { (jpegs + listOfNotNull(runCatching { findPreview(source, contentsEnd) }.getOrNull())).sortedByDescending { it.width } }

    init {
        var at = 0L
        var found = false
        while (!found && at + 16 <= source.size) {
            val head = source.read(at, 16)
            val short = head.u32be(0)
            val size = if (short == 1L) head.i64be(8) else if (short == 0L) source.size - at else short
            if (size < 8 || at + size > source.size) break
            if (head.ascii(4, 4) == "moov") {
                if (size > MAX_INDEX) throw RawException("The file's list of contents is damaged.")
                readIndex(source.read(at, size.toInt()), at)
                contentsEnd = at + size
                found = true
            }
            at += size
        }
        if (!found) throw RawException("The file is damaged: it has no list of contents.")
        for (t in tracks) if (t.isJpeg && t.size in 1..Int.MAX_VALUE) jpegs += EmbeddedJpeg(t.offset, t.size.toInt(), t.width, t.height)
        val main = exif["CMT1"]?.let { runCatching { Tiff(it).first }.getOrNull() }
        camera = main?.text(0x110)
        orientation = main?.int(0x112)?.takeIf { it in 1..8 } ?: 1
    }

    override fun read(jpeg: EmbeddedJpeg): ByteArray = source.read(jpeg.offset, jpeg.size)

    override suspend fun decode(): RawPicture {
        // The biggest one is the photo. With "dual pixel RAW" there is a second of the same size, seen through the other half of each photosite.
        val track = tracks.filter { it.header != null }.maxByOrNull { it.header!!.u32be(8) * it.header.u32be(12) }
            ?: throw RawException("There is no RAW picture in this file.")
        val header = CrxHeader.parse(track.header!!)
        val samples = CrxDecoder.decode(source, track.offset, track.size, header)
        val whole = Area(0, 0, header.width, header.height)
        val crop = track.areas?.area(16)?.takeIf { it.isInside(whole) } ?: whole
        val notes = runCatching { ColorNotes.find(source, tracks.firstOrNull { it.kind == "CTMD" }?.let { source.read(it.offset, it.size.toInt()) }) }.getOrNull()
        val most = (1 shl header.bits) - 1
        val black = coveredEdge(samples, header, track.areas?.area(24)) ?: notes?.black ?: FloatArray(4) { (1 shl header.bits) / 32f }
        return RawPicture(
            header.width, header.height, samples, header.redAt, crop, black, fullLevel(samples, header.width, crop, most).toFloat(),
            notes?.asShot, CameraColors.find(camera),
        )
    }

    override fun close() = source.close()

    private fun Area.isInside(other: Area) = left >= 0 && top >= 0 && right <= other.right && bottom <= other.bottom && width >= 64 && height >= 64

    /** The IAD1 box gives its rectangles as the first and last photosite. */
    private fun ByteArray.area(at: Int): Area? {
        if (size < at + 8) return null
        val left = u16be(at)
        val top = u16be(at + 2)
        return Area(left, top, u16be(at + 4) + 1 - left, u16be(at + 6) + 1 - top)
    }

    /** What the photosites under the black mask on the left read: the sensor's own zero. */
    private fun coveredEdge(samples: ShortArray, header: CrxHeader, area: Area?): FloatArray? {
        if (area == null || area.width < 3 * EDGE || area.height < 3 * EDGE || area.right > header.width || area.bottom > header.height) return null
        val sums = LongArray(4)
        val counts = IntArray(4)
        for (y in area.top + EDGE until area.bottom - EDGE) for (x in area.left + EDGE until area.right - EDGE) {
            val place = (y and 1) * 2 + (x and 1)
            sums[place] += (samples[y * header.width + x].toInt() and 0xFFFF).toLong()
            counts[place]++
        }
        val black = FloatArray(4) { (sums[it].toDouble() / counts[it]).toFloat() }
        val range = 1 shl header.bits
        return black.takeIf { b -> b.all { it > range / 128 && it < range / 6 } }
    }

    /** [b] is the list of contents, which starts at [place] in the file. */
    private fun readIndex(b: ByteArray, place: Long) {
        fun inside(from: Int, to: Int): Unit = b.boxes(from, to) { type, start, end ->
            when (type) {
                "moov" -> inside(start, end)
                "trak" -> track(b, start, end)?.let { tracks += it }
                "uuid" -> if (end - start > 16 && b.u32be(start) == CANON_UUID) b.boxes(start + 16, end) { name, s, e ->
                    if (name.startsWith("CMT")) exif[name] = b.copyOfRange(s, e)
                    if (name == "THMB" && e - s > 18 && b.u16be(s + 16) == JPEG_START) {
                        thumbnail = EmbeddedJpeg(place + s + 16, minOf(b.u32be(s + 8), e - s - 16L).toInt(), b.u16be(s + 4), b.u16be(s + 6))
                    }
                }
            }
        }
        inside(0, b.size)
    }

    private fun track(b: ByteArray, from: Int, to: Int): Track? {
        var kind = ""
        var header: ByteArray? = null
        var areas: ByteArray? = null
        var isJpeg = false
        var width = 0
        var height = 0
        var offset = -1L
        var size = -1L
        fun inside(from: Int, to: Int): Unit = b.boxes(from, to) { type, start, end ->
            when (type) {
                "mdia", "minf", "stbl" -> inside(start, end)
                "stsd" -> inside(start + 8, end)
                "CRAW" -> {
                    kind = type
                    if (end - start > 82) {
                        width = b.u16be(start + 24)
                        height = b.u16be(start + 26)
                        inside(start + 82, end)
                    }
                }
                "CTMD" -> kind = type
                "CDI1" -> inside(start + 4, end)
                "CMP1" -> if (end - start >= 32) header = b.copyOfRange(start, end)
                "IAD1" -> areas = b.copyOfRange(start, end)
                "JPEG" -> isJpeg = true
                // a burst file has many pictures per track; the first one is the photo here
                "stsz" -> if (end - start >= 12) size = b.u32be(start + 4).takeIf { it > 0 } ?: if (end - start >= 16) b.u32be(start + 12) else -1L
                "co64" -> if (end - start >= 16) offset = b.i64be(start + 8)
                "stco" -> if (end - start >= 12) offset = b.u32be(start + 8)
            }
        }
        inside(from, to)
        val ok = offset > 0 && size > 0 && offset + size <= source.size && size <= Int.MAX_VALUE
        return if (ok) Track(kind, header, areas, isJpeg, width, height, offset, size) else null
    }

    companion object {
        private const val MAX_INDEX = 64L * 1024 * 1024
        private const val CANON_UUID = 0x85C0B687L
        private const val PREVIEW_UUID = 0xEAF42B5EL
        private const val JPEG_START = 0xFFD8
        private const val EDGE = 16

        /**
         * The camera's preview, 1620 by 1080 pixels: sharp enough for a phone's screen, and in front of the photo itself. [contentsEnd] is where the list of
         * contents ends. Reads only a few bytes. Null when there is none.
         */
        fun findPreview(source: ByteSource, contentsEnd: Long): EmbeddedJpeg? {
            var at = contentsEnd
            while (at + 64 <= source.size) {
                val head = source.read(at, 64)
                val size = head.u32be(0).let { if (it == 1L) head.i64be(8) else it }
                if (size < 64 || at + size > source.size) return null
                if (head.ascii(4, 4) == "uuid" && head.u32be(8) == PREVIEW_UUID) {
                    // the box is not always directly behind the number that says what this is
                    val box = listOf(32, 24).firstOrNull { head.ascii(it + 4, 4) == "PRVW" } ?: return null
                    val start = box + 24
                    val length = head.u32be(box + 20)
                    return if (length in 64..size - start) EmbeddedJpeg(at + start, length.toInt(), head.u16be(box + 14), head.u16be(box + 16)) else null
                }
                at += size
            }
            return null
        }
    }
}

private inline fun ByteArray.boxes(from: Int, to: Int, each: (type: String, start: Int, end: Int) -> Unit) {
    var at = from
    while (at + 8 <= to) {
        var size = u32be(at)
        var start = at + 8
        if (size == 1L) {
            if (at + 16 > to) return
            size = i64be(at + 8)
            start = at + 16
        } else if (size == 0L) {
            size = (to - at).toLong()
        }
        if (size < start - at || at + size > to) return
        val end = at + size.toInt()
        each(ascii(at + 4, 4), start, end)
        at = end
    }
}

/**
 * The white balance Canon's notes give for the shot. They are in the "CTMD" track, which is a list of records; some hold blocks of Canon's
 * tags, and the one called ColorData (0x4001) starts with a version and moves things around with every generation of cameras. The positions
 * are the ones ExifTool has worked out.
 */
internal class ColorNotes private constructor(val asShot: FloatArray, val black: FloatArray?) {
    companion object {
        fun find(source: ByteSource, track: ByteArray?): ColorNotes? {
            if (track == null) return null
            var at = 0
            while (at + 12 <= track.size) {
                val size = track.i32le(at)
                if (size < 12 || at + size > track.size) return null
                if (track.u16le(at + 4) in 7..9) {
                    var block = at + 12
                    while (block + 8 < at + size) {
                        val length = track.i32le(block)
                        if (length < 8 || block + length > at + size) break
                        val tags = runCatching { Tiff(track.copyOfRange(block + 8, block + length)).first }.getOrNull()
                        tags?.ints(0x4001)?.let { return parse(it) }
                        block += length
                    }
                }
                at += size
            }
            return null
        }

        fun parse(data: IntArray): ColorNotes? {
            val (balance, black) = when (data.size) {
                1816, 1820, 1824 -> 0x47 to 0x149 // EOS R, RP, M50, 250D
                2024, 3656 -> 0x55 to 0x157 // EOS-1D X Mark III, R5, R6
                3973 -> 0x69 to 0x16B // EOS R3
                3778 -> if (data[0] and 0xFF <= 0x40) 0x69 to 0x16B else 0x69 to 0x17F // EOS R6 Mark II, R7, R8, R10, R50
                4528, 3447 -> 0x69 to 0x17F // EOS R1, R5 Mark II
                else -> return null
            }
            val red = data[balance]
            val green = (data[balance + 1] + data[balance + 2]) / 2f
            val blue = data[balance + 3]
            if (red !in 100..16000 || green < 100 || green > 16000 || blue !in 100..16000) return null
            return ColorNotes(
                floatArrayOf(red / green, 1f, blue / green),
                FloatArray(4) { data[black + it].toFloat() }.takeIf { b -> b.all { it in 32f..4096f } },
            )
        }

        private fun ByteArray.u16le(at: Int): Int = u8(at) or (u8(at + 1) shl 8)
        private fun ByteArray.i32le(at: Int): Int = u16le(at) or (u16le(at + 2) shl 16)
    }
}
