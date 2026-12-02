package com.naryzach.camlink.media

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.OutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Extracts the full-resolution embedded JPEG (6000x4000 on EOS R6 Mark II) from a Canon .CR3 (ISOBMFF) file
 * and preserves the camera's EXIF + GPS metadata (CMT1/CMT2/CMT4 boxes) in an APP1 Exif segment.
 *
 * Pure Kotlin, zero native dependencies, streams from disk via RandomAccessFile so large CR3 files stay low-memory.
 */
object Cr3Extractor {
    private val UUID_CANON_META = byteArrayOf(
        0x85.toByte(), 0xc0.toByte(), 0xb6.toByte(), 0x87.toByte(),
        0x82.toByte(), 0x0f, 0x11, 0xe0.toByte(),
        0x81.toByte(), 0x11, 0xf4.toByte(), 0xce.toByte(),
        0x46, 0x2b, 0x6a, 0x48,
    )
    private val UUID_PREVIEW = byteArrayOf(
        0xea.toByte(), 0xf4.toByte(), 0x2b, 0x5e,
        0x1c, 0x98.toByte(), 0x4b, 0x88.toByte(),
        0xb9.toByte(), 0xfb.toByte(), 0xb7.toByte(), 0xdc.toByte(),
        0x40, 0x6e, 0x4d, 0x16,
    )

    private data class Candidate(val offset: Long, val length: Long)

    private class ParsedCr3 {
        val jpegCandidates = mutableListOf<Candidate>()
        var cmt1: ByteArray? = null
        var cmt2: ByteArray? = null
        var cmt4: ByteArray? = null
    }

    /**
     * Extracts the largest embedded JPEG from [cr3File] and writes it (with EXIF/GPS injected when present) to [output].
     * Returns true on success, false if [cr3File] does not contain a valid embedded JPEG.
     */
    fun extractJpeg(cr3File: File, output: OutputStream): Boolean {
        if (!cr3File.isFile || cr3File.length() < 32) return false
        RandomAccessFile(cr3File, "r").use { raf ->
            val parsed = ParsedCr3()
            walkBoxes(raf, 0L, raf.length(), parsed)
            val best = parsed.jpegCandidates
                .filter { it.offset >= 0 && it.length > 64 && it.offset + it.length <= raf.length() }
                .sortedByDescending { it.length }
                .firstOrNull { isJpegAt(raf, it.offset, it.length) }
                ?: return false

            val exifSegment = buildApp1Exif(parsed.cmt1, parsed.cmt2, parsed.cmt4)
            writeJpegWithExif(raf, best.offset, best.length, exifSegment, output)
            return true
        }
    }

    private fun walkBoxes(raf: RandomAccessFile, start: Long, end: Long, out: ParsedCr3) {
        var pos = start
        val header = ByteArray(8)
        while (pos + 8 <= end) {
            raf.seek(pos)
            if (raf.read(header) != 8) break
            var size = u32be(header, 0)
            val type = String(header, 4, 4, Charsets.US_ASCII)
            var payloadStart = pos + 8
            if (size == 1L) {
                if (pos + 16 > end) break
                val ext = ByteArray(8)
                if (raf.read(ext) != 8) break
                size = ByteBuffer.wrap(ext).order(ByteOrder.BIG_ENDIAN).getLong()
                payloadStart = pos + 16
            } else if (size == 0L) {
                size = end - pos
            }
            if (size < 8 || pos + size > end) break
            val boxEnd = pos + size

            when (type) {
                "moov", "mdia", "minf", "stbl" -> walkBoxes(raf, payloadStart, boxEnd, out)
                "trak" -> parseTrack(raf, payloadStart, boxEnd, out)
                "uuid" -> parseUuid(raf, payloadStart, boxEnd, out)
            }
            pos = boxEnd
        }
    }

    private fun parseUuid(raf: RandomAccessFile, payloadStart: Long, boxEnd: Long, out: ParsedCr3) {
        if (payloadStart + 16 > boxEnd) return
        val uuid = ByteArray(16)
        raf.seek(payloadStart)
        if (raf.read(uuid) != 16) return
        val childStart = payloadStart + 16
        when {
            uuid.contentEquals(UUID_CANON_META) -> parseCanonMeta(raf, childStart, boxEnd, out)
            uuid.contentEquals(UUID_PREVIEW) -> parsePreviewUuid(raf, childStart, boxEnd, out)
        }
    }

    private fun parseCanonMeta(raf: RandomAccessFile, start: Long, end: Long, out: ParsedCr3) {
        var pos = start
        val header = ByteArray(8)
        while (pos + 8 <= end) {
            raf.seek(pos)
            if (raf.read(header) != 8) break
            val size = u32be(header, 0)
            val type = String(header, 4, 4, Charsets.US_ASCII)
            if (size < 8 || pos + size > end) break
            val dataLen = (size - 8).toInt()
            if (dataLen in 16..512_000 && (type == "CMT1" || type == "CMT2" || type == "CMT4")) {
                val bytes = ByteArray(dataLen)
                raf.readFully(bytes)
                when (type) {
                    "CMT1" -> out.cmt1 = bytes
                    "CMT2" -> out.cmt2 = bytes
                    "CMT4" -> out.cmt4 = bytes
                }
            }
            pos += size
        }
    }

    private fun parsePreviewUuid(raf: RandomAccessFile, start: Long, end: Long, out: ParsedCr3) {
        // Skip optional 8-byte padding before PRVW (Canon writes 8 bytes of flags/zeros before PRVW inside the preview uuid)
        var pos = start
        val probe = ByteArray(8)
        if (pos + 16 <= end) {
            raf.seek(pos)
            raf.readFully(probe)
            val t0 = String(probe, 4, 4, Charsets.US_ASCII)
            if (t0 != "PRVW") pos += 8
        }
        while (pos + 8 <= end) {
            raf.seek(pos)
            if (raf.read(probe) != 8) break
            val size = u32be(probe, 0)
            val type = String(probe, 4, 4, Charsets.US_ASCII)
            if (size < 8 || pos + size > end) break
            if (type == "PRVW" && size > 24) {
                // PRVW payload: 4B unknown, u16 w, u16 h, 4B unknown, u32 jpegSize, then JPEG bytes
                val meta = ByteArray(16)
                raf.readFully(meta)
                val jpegLen = u32be(meta, 12)
                val jpegOff = pos + 8 + 16
                if (jpegLen > 64 && jpegOff + jpegLen <= pos + size) {
                    out.jpegCandidates += Candidate(jpegOff, jpegLen)
                }
            }
            pos += size
        }
    }

    private fun parseTrack(raf: RandomAccessFile, start: Long, end: Long, out: ParsedCr3) {
        var sampleOffset = -1L
        var sampleSize = -1L

        fun scan(s: Long, e: Long) {
            var pos = s
            val hdr = ByteArray(8)
            while (pos + 8 <= e) {
                raf.seek(pos)
                if (raf.read(hdr) != 8) break
                var size = u32be(hdr, 0)
                val type = String(hdr, 4, 4, Charsets.US_ASCII)
                var pStart = pos + 8
                if (size == 1L) {
                    if (pos + 16 > e) break
                    val ext = ByteArray(8)
                    raf.readFully(ext)
                    size = ByteBuffer.wrap(ext).order(ByteOrder.BIG_ENDIAN).getLong()
                    pStart = pos + 16
                } else if (size == 0L) {
                    size = e - pos
                }
                if (size < 8 || pos + size > e) break
                val boxEnd = pos + size
                when (type) {
                    "mdia", "minf", "stbl" -> scan(pStart, boxEnd)
                    "stco" -> if (pStart + 12 <= boxEnd) {
                        val b = ByteArray(12)
                        raf.seek(pStart); raf.readFully(b)
                        val count = u32be(b, 4)
                        if (count >= 1) sampleOffset = u32be(b, 8)
                    }
                    "co64" -> if (pStart + 16 <= boxEnd) {
                        val b = ByteArray(16)
                        raf.seek(pStart); raf.readFully(b)
                        val count = u32be(b, 4)
                        if (count >= 1) sampleOffset = ByteBuffer.wrap(b, 8, 8).order(ByteOrder.BIG_ENDIAN).getLong()
                    }
                    "stsz" -> if (pStart + 12 <= boxEnd) {
                        val b = ByteArray(12)
                        raf.seek(pStart); raf.readFully(b)
                        val fixed = u32be(b, 4)
                        val count = u32be(b, 8)
                        if (fixed > 0) {
                            sampleSize = fixed
                        } else if (count >= 1 && pStart + 16 <= boxEnd) {
                            val sz = ByteArray(4)
                            raf.readFully(sz)
                            sampleSize = u32be(sz, 0)
                        }
                    }
                }
                pos = boxEnd
            }
        }

        scan(start, end)
        if (sampleOffset > 0 && sampleSize > 64) {
            out.jpegCandidates += Candidate(sampleOffset, sampleSize)
        }
    }

    private fun isJpegAt(raf: RandomAccessFile, offset: Long, length: Long): Boolean {
        val head = ByteArray(3)
        raf.seek(offset)
        if (raf.read(head) != 3) return false
        if (head[0] != 0xFF.toByte() || head[1] != 0xD8.toByte() || head[2] != 0xFF.toByte()) return false
        // Check end marker within the last 16 bytes (Canon occasionally pads trailing zeros)
        val tailLen = minOf(16L, length).toInt()
        val tail = ByteArray(tailLen)
        raf.seek(offset + length - tailLen)
        if (raf.read(tail) != tailLen) return false
        for (i in tail.size - 2 downTo 0) {
            if (tail[i] == 0xFF.toByte() && tail[i + 1] == 0xD9.toByte()) return true
        }
        return false
    }

    private fun writeJpegWithExif(
        raf: RandomAccessFile,
        offset: Long,
        length: Long,
        app1Exif: ByteArray?,
        output: OutputStream,
    ) {
        raf.seek(offset)
        val soi = ByteArray(2)
        raf.readFully(soi)
        output.write(soi)
        if (app1Exif != null) output.write(app1Exif)
        var remaining = length - 2
        val buf = ByteArray(65_536)
        while (remaining > 0) {
            val n = raf.read(buf, 0, minOf(buf.size.toLong(), remaining).toInt())
            if (n <= 0) break
            output.write(buf, 0, n)
            remaining -= n
        }
    }

    /**
     * Merges Canon's standalone little-endian TIFF boxes (CMT1 = IFD0, CMT2 = ExifIFD, CMT4 = GPSInfo IFD)
     * into a single JPEG APP1 Exif segment (`FF E1 [len] "Exif\0\0" [TIFF]`). Returns null if CMT1 is missing/invalid.
     */
    internal fun buildApp1Exif(cmt1: ByteArray?, cmt2: ByteArray?, cmt4: ByteArray?): ByteArray? {
        if (cmt1 == null) return null
        val ifd0 = parseSingleIfdTiff(cmt1) ?: return null
        val exifIfd = cmt2?.let(::parseSingleIfdTiff)?.filter { it.tag != 0x927C } // drop huge MakerNote so APP1 stays < 64 KB
        val gpsIfd = cmt4?.let(::parseSingleIfdTiff)

        val tiff = encodeMergedTiff(ifd0, exifIfd, gpsIfd) ?: return null
        val payloadLen = 6 + tiff.size // "Exif\0\0" + TIFF
        if (payloadLen + 2 > 0xFFFF) return null
        val seg = ByteArray(4 + payloadLen)
        seg[0] = 0xFF.toByte()
        seg[1] = 0xE1.toByte()
        val markerLen = payloadLen + 2
        seg[2] = ((markerLen ushr 8) and 0xFF).toByte()
        seg[3] = (markerLen and 0xFF).toByte()
        "Exif\u0000\u0000".toByteArray(Charsets.US_ASCII).copyInto(seg, 4)
        tiff.copyInto(seg, 10)
        return seg
    }

    private data class TiffEntry(val tag: Int, val type: Int, val count: Int, val valueBytes: ByteArray)

    private fun tiffTypeSize(type: Int): Int = when (type) {
        1, 2, 6, 7 -> 1
        3, 8 -> 2
        4, 9, 11 -> 4
        5, 10, 12 -> 8
        else -> 0
    }

    private fun parseSingleIfdTiff(tiff: ByteArray): List<TiffEntry>? {
        if (tiff.size < 16) return null
        val order = when {
            tiff[0] == 'I'.code.toByte() && tiff[1] == 'I'.code.toByte() -> ByteOrder.LITTLE_ENDIAN
            tiff[0] == 'M'.code.toByte() && tiff[1] == 'M'.code.toByte() -> ByteOrder.BIG_ENDIAN
            else -> return null
        }
        val b = ByteBuffer.wrap(tiff).order(order)
        if ((b.getShort(2).toInt() and 0xFFFF) != 42) return null
        val ifdOffset = b.getInt(4)
        if (ifdOffset < 8 || ifdOffset + 2 > tiff.size) return null
        val count = b.getShort(ifdOffset).toInt() and 0xFFFF
        val out = ArrayList<TiffEntry>(count)
        var pos = ifdOffset + 2
        for (i in 0 until count) {
            if (pos + 12 > tiff.size) break
            val tag = b.getShort(pos).toInt() and 0xFFFF
            val type = b.getShort(pos + 2).toInt() and 0xFFFF
            val elemCount = b.getInt(pos + 4)
            val unit = tiffTypeSize(type)
            val totalBytes = elemCount.toLong() * unit
            if (unit == 0 || elemCount < 0 || totalBytes > 32_768) {
                pos += 12
                continue
            }
            val data = if (totalBytes <= 4) {
                tiff.copyOfRange(pos + 8, pos + 8 + totalBytes.toInt())
            } else {
                val valOff = b.getInt(pos + 8)
                if (valOff < 0 || valOff + totalBytes > tiff.size) {
                    pos += 12
                    continue
                }
                tiff.copyOfRange(valOff, valOff + totalBytes.toInt())
            }
            // Convert big-endian multi-byte values if needed; Canon CMT boxes are always II (little-endian)
            if (order == ByteOrder.LITTLE_ENDIAN) {
                out += TiffEntry(tag, type, elemCount, data)
            }
            pos += 12
        }
        return out
    }

    private fun encodeMergedTiff(
        ifd0Raw: List<TiffEntry>,
        exifIfd: List<TiffEntry>?,
        gpsIfd: List<TiffEntry>?,
    ): ByteArray? {
        val baseIfd0 = ifd0Raw.filter { it.tag != 0x8769 && it.tag != 0x8825 }.toMutableList()
        val hasExif = !exifIfd.isNullOrEmpty()
        val hasGps = !gpsIfd.isNullOrEmpty()
        // Add placeholder pointer entries so we know exact IFD0 size
        if (hasExif) baseIfd0 += TiffEntry(0x8769, 4, 1, ByteArray(4))
        if (hasGps) baseIfd0 += TiffEntry(0x8825, 4, 1, ByteArray(4))
        baseIfd0.sortBy { it.tag }

        val out = ByteArrayOutputStream()
        // TIFF header: II, 42, IFD0 at offset 8
        out.write(byteArrayOf('I'.code.toByte(), 'I'.code.toByte(), 42, 0, 8, 0, 0, 0))

        fun ifdBlockSize(entries: List<TiffEntry>): Int {
            var dataBytes = 0
            for (e in entries) {
                if (e.valueBytes.size > 4) dataBytes += (e.valueBytes.size + 1) and 1.inv()
            }
            return 2 + entries.size * 12 + 4 + dataBytes
        }

        val ifd0Size = ifdBlockSize(baseIfd0)
        val exifOffset = 8 + ifd0Size
        val exifSize = if (hasExif) ifdBlockSize(exifIfd!!.sortedBy { it.tag }) else 0
        val gpsOffset = exifOffset + exifSize

        // Fill in exact offsets for ExifIFD (0x8769) and GPSInfo (0x8825)
        val finalIfd0 = baseIfd0.map { entry ->
            when (entry.tag) {
                0x8769 -> entry.copy(valueBytes = le32(exifOffset))
                0x8825 -> entry.copy(valueBytes = le32(gpsOffset))
                else -> entry
            }
        }

        fun writeIfd(entries: List<TiffEntry>, baseOffset: Int) {
            val sorted = entries.sortedBy { it.tag }
            val dataStart = baseOffset + 2 + sorted.size * 12 + 4
            var nextDataOffset = dataStart
            val extraData = ByteArrayOutputStream()
            out.write(le16(sorted.size))
            for (e in sorted) {
                out.write(le16(e.tag))
                out.write(le16(e.type))
                out.write(le32(e.count))
                if (e.valueBytes.size <= 4) {
                    val padded = ByteArray(4)
                    e.valueBytes.copyInto(padded)
                    out.write(padded)
                } else {
                    out.write(le32(nextDataOffset))
                    extraData.write(e.valueBytes)
                    if (e.valueBytes.size % 2 != 0) extraData.write(0)
                    nextDataOffset += (e.valueBytes.size + 1) and 1.inv()
                }
            }
            out.write(le32(0)) // next IFD = 0
            out.write(extraData.toByteArray())
        }

        writeIfd(finalIfd0, 8)
        if (hasExif) writeIfd(exifIfd!!, exifOffset)
        if (hasGps) writeIfd(gpsIfd!!, gpsOffset)
        return out.toByteArray()
    }

    private fun le16(v: Int): ByteArray = byteArrayOf((v and 0xFF).toByte(), ((v ushr 8) and 0xFF).toByte())
    private fun le32(v: Int): ByteArray = byteArrayOf(
        (v and 0xFF).toByte(),
        ((v ushr 8) and 0xFF).toByte(),
        ((v ushr 16) and 0xFF).toByte(),
        ((v ushr 24) and 0xFF).toByte(),
    )

    private fun u32be(b: ByteArray, off: Int): Long =
        ((b[off].toLong() and 0xFF) shl 24) or
            ((b[off + 1].toLong() and 0xFF) shl 16) or
            ((b[off + 2].toLong() and 0xFF) shl 8) or
            (b[off + 3].toLong() and 0xFF)
}
