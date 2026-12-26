package com.naryzach.camlink.edit

import com.naryzach.camlink.map.Place
import com.naryzach.camlink.raw.ByteSource
import com.naryzach.camlink.raw.Cr3File
import com.naryzach.camlink.raw.Tiff
import com.naryzach.camlink.raw.TiffValue
import java.io.ByteArrayOutputStream
import java.io.OutputStream

/**
 * What a camera notes about a shot in its files (EXIF): when, how and where it was taken, and with which lens. Read from a photo of any kind, to go
 * into the pictures made from it.
 */
class ShotNotes private constructor(main: Tiff.Ifd?, exposure: Tiff.Ifd?, gps: Tiff.Ifd?) {
    private val main = pick(main, MAIN)
    private val exposure = pick(exposure, EXPOSURE)
    private val gps = pick(gps, PLACE)

    /** Where the photo was taken. Null when the camera did not know. */
    val place: Place? = gps?.degrees(2, 1, "S")?.let { latitude -> gps.degrees(4, 3, "W")?.let { Place.of(latitude, it) } }

    /** The notes for a finished picture of [width] by [height] pixels, as the block that goes to the start of a JPEG. */
    fun toJpegBlock(width: Int, height: Int, withPlace: Boolean): ByteArray {
        val first = main + mapOf(ORIENTATION to short(1), SOFTWARE to text("CamLink"))
        val second = mapOf(EXIF_VERSION to TiffValue(7, 4, "0232".toByteArray())) + exposure +
            mapOf(COLOR_SPACE to short(1), PIXELS_ACROSS to long(width), PIXELS_DOWN to long(height))
        val third = if (withPlace) gps else emptyMap()

        // the main list says where the others are, so their size has to be known first
        fun pointers(exif: Int, gps: Int) = first + (EXIF to long(exif)) + if (third.isEmpty()) emptyMap() else mapOf(GPS to long(gps))
        val exifAt = 8 + sizeOf(pointers(0, 0))
        val gpsAt = exifAt + sizeOf(second)
        val out = ByteArrayOutputStream()
        out.write(byteArrayOf('I'.code.toByte(), 'I'.code.toByte(), 42, 0, 8, 0, 0, 0))
        write(pointers(exifAt, gpsAt), out)
        write(second, out)
        if (third.isNotEmpty()) write(third, out)

        val length = out.size() + 8 // with the length itself and the name
        return byteArrayOf(0xFF.toByte(), 0xE1.toByte(), (length shr 8).toByte(), length.toByte()) + NAME + out.toByteArray()
    }

    private fun sizeOf(list: Map<Int, TiffValue>) = 2 + 12 * list.size + 4 + list.values.sumOf { if (it.bytes.size > 4) it.bytes.size + it.bytes.size % 2 else 0 }

    private fun write(list: Map<Int, TiffValue>, out: ByteArrayOutputStream) {
        var next = out.size() + 2 + 12 * list.size + 4
        val long = ByteArrayOutputStream()
        out.write(le(list.size, 2))
        for ((tag, value) in list.toSortedMap()) {
            out.write(le(tag, 2))
            out.write(le(value.type, 2))
            out.write(le(value.count, 4))
            if (value.bytes.size <= 4) {
                out.write(value.bytes.copyOf(4))
            } else {
                out.write(le(next, 4))
                val even = value.bytes.copyOf(value.bytes.size + value.bytes.size % 2)
                long.write(even)
                next += even.size
            }
        }
        out.write(le(0, 4))
        out.write(long.toByteArray())
    }

    companion object {
        private const val ORIENTATION = 0x112
        private const val SOFTWARE = 0x131
        private const val EXIF = 0x8769
        private const val GPS = 0x8825
        private const val EXIF_VERSION = 0x9000
        private const val COLOR_SPACE = 0xA001
        private const val PIXELS_ACROSS = 0xA002
        private const val PIXELS_DOWN = 0xA003
        private val NAME = "Exif\u0000\u0000".toByteArray(Charsets.US_ASCII)

        /** Description, camera, date, artist and copyright. */
        private val MAIN = listOf(0x10E, 0x10F, 0x110, 0x132, 0x13B, 0x8298)

        /** Exposure, dates, lens and the like. What describes the original's pixels, and the maker's own notes, would be wrong for an edited copy. */
        private val EXPOSURE = listOf(0x829A, 0x829D, 0x8822, 0x8827) + (0x8830..0x8835) + EXIF_VERSION + listOf(0x9003, 0x9004) + (0x9010..0x9012) +
            (0x9201..0x920A) + 0x9286 + (0x9290..0x9292) + (0xA402..0xA406) + (0xA430..0xA435)
        private val PLACE = (0..31).toList()

        /** Nothing worth keeping is longer, and everything together has to fit into 64 KB. */
        private const val LONGEST = 800

        /** Null when the file has none, or they can't be made out. [most] is how much of a file to search that can have them anywhere. */
        fun read(source: ByteSource, most: Long = 1L shl 26): ShotNotes? = runCatching {
            if (String(source.read(0, 16), 4, 8, Charsets.ISO_8859_1) == "ftypcrx ") {
                val blocks = Cr3File(source).exif
                fun list(name: String) = blocks[name]?.let { runCatching { Tiff(it).first }.getOrNull() }
                return@runCatching ShotNotes(list("CMT1"), list("CMT2"), list("CMT4"))
            }
            val tiff = tiffIn(source, most) ?: return null
            ShotNotes(tiff.first, tiff.first.children(EXIF).firstOrNull(), tiff.first.children(GPS).firstOrNull())
        }.getOrNull()

        /** The notes of a photo as the camera wrote them, unless it is a CR3, which has them in several blocks. */
        fun tiffIn(source: ByteSource, most: Long): Tiff? {
            val start = String(source.read(0, 4), Charsets.ISO_8859_1)
            if (start == "II*\u0000" || start == "MM\u0000*") return Tiff(source)
            return (if (start.startsWith("\u00FF\u00D8")) findInJpeg(source) else find(source, most))?.let { Tiff(From(source, it)) }
        }

        /** The shortest block for a JPEG that says which way up it is: [orientation] is a number from 1 to 8. Null when it is the right way up already. */
        fun turned(orientation: Int): ByteArray? {
            if (orientation !in 2..8) return null
            return byteArrayOf(0xFF.toByte(), 0xE1.toByte(), 0, 34) + NAME + byteArrayOf('I'.code.toByte(), 'I'.code.toByte(), 42, 0, 8, 0, 0, 0) +
                le(1, 2) + le(ORIENTATION, 2) + le(3, 2) + le(1, 4) + le(orientation, 4) + le(0, 4)
        }

        /** Writes [jpeg] with [block] in it. */
        fun insert(jpeg: ByteArray, block: ByteArray?, out: OutputStream) {
            out.write(jpeg, 0, 2)
            if (block != null) out.write(block)
            out.write(jpeg, 2, jpeg.size - 2)
        }

        private fun pick(from: Tiff.Ifd?, wanted: List<Int>): Map<Int, TiffValue> {
            if (from == null) return emptyMap()
            return wanted.mapNotNull { tag -> from.copy(tag)?.takeIf { it.bytes.size <= LONGEST }?.let { tag to it } }.toMap()
        }

        /** An angle: degrees, minutes and seconds, each a fraction, and the letter for the side of the world it is on. */
        private fun Tiff.Ifd.degrees(tag: Int, side: Int, negative: String): Double? {
            val parts = numbers(tag)?.takeIf { it.isNotEmpty() } ?: return null
            val angle = parts[0] + (parts.getOrNull(1) ?: 0.0) / 60 + (parts.getOrNull(2) ?: 0.0) / 3600
            return if (text(side) == negative) -angle else angle
        }

        /** Where the notes begin in a JPEG. The blocks in front of the picture follow one another, and each says how long it is. */
        private fun findInJpeg(source: ByteSource): Long? {
            var at = 2L
            while (at + JPEG_BLOCK_START <= minOf(source.size, JPEG_AT_MOST)) {
                val block = source.read(at, JPEG_BLOCK_START)
                val kind = block[1].toInt() and 0xFF
                when {
                    block[0] != 0xFF.toByte() -> return find(source, JPEG_AT_MOST) // not the way it should be
                    kind == 0xFF -> at++ // there may be some more of these in front of a block
                    kind == 0xDA || kind == 0xD9 -> return null // here the picture begins
                    kind == 0xE1 && block.says(4, "Exif\u0000\u0000") && (block.says(10, "II*\u0000") || block.says(10, "MM\u0000*")) -> return at + 10
                    else -> at += 2 + (block[2].toInt() and 0xFF shl 8 or (block[3].toInt() and 0xFF))
                }
            }
            return null
        }

        /** Where the notes begin in a HEIF or PNG. It is easy to see from what is in front of them, so there is no need to understand the rest of the file. */
        private fun find(source: ByteSource, most: Long): Long? {
            val end = minOf(source.size, most)
            var at = 0L
            var much = FIRST_BLOCK
            while (at < end) {
                val block = source.read(at, minOf(much.toLong(), source.size - at).toInt())
                for (i in 0 until block.size - NEEDED) {
                    val skip = when (block[i].toInt()) {
                        'E'.code -> if (block.says(i, "Exif\u0000\u0000")) 6 else continue
                        'e'.code -> if (block.says(i, "eXIf")) 4 else continue
                        // in a HEIF the name can be missing, and then there are just four zeros
                        0 -> if (block.says(i, "\u0000\u0000\u0000\u0000")) 4 else continue
                        else -> continue
                    }
                    if (block.says(i + skip, "II*\u0000") || block.says(i + skip, "MM\u0000*")) return at + i + skip
                }
                if (block.size < much) break
                at += much - NEEDED
                much = BLOCK
            }
            return null
        }

        /** Enough of a block to see that it has the notes. */
        private const val JPEG_BLOCK_START = 14
        private const val JPEG_AT_MOST = 1L shl 20

        /** Mostly the notes are right at the start, and the file may be one that comes from a camera. */
        private const val FIRST_BLOCK = 1 shl 12
        private const val BLOCK = 1 shl 18
        private const val NEEDED = 12

        private fun ByteArray.says(at: Int, text: String): Boolean = text.indices.all { this[at + it].toInt() == text[it].code }

        private fun le(value: Int, count: Int) = ByteArray(count) { (value shr 8 * it).toByte() }
        private fun short(value: Int) = TiffValue(3, 1, le(value, 2))
        private fun long(value: Int) = TiffValue(4, 1, le(value, 4))
        private fun text(value: String) = (value + "\u0000").toByteArray(Charsets.US_ASCII).let { TiffValue(2, it.size, it) }
    }

    /** The rest of a file from [start] on. */
    private class From(private val source: ByteSource, private val start: Long) : ByteSource {
        override val size: Long get() = source.size - start
        override fun read(offset: Long, count: Int): ByteArray = source.read(start + offset, count)
        override fun close() = Unit
    }
}
