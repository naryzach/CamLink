package com.naryzach.camlink.eos

import com.naryzach.camlink.camera.CameraClock
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.time.ZoneId

/** One memory card slot reported by the camera (for example SD1 = 0x10001, SD2 = 0x20001). */
data class CameraStorage(
    val id: Int,
    val label: String,
    val maxCapacityBytes: Long,
    val freeBytes: Long,
)

enum class MediaKind(val badge: String) {
    Jpeg("JPG"),
    Raw("CR3"),
    /** A GoPro's RAW photo (a kind of DNG). */
    RawGpr("GPR"),
    Heif("HIF"),
    Video("MP4"),
    /** A GoPro MAX's unstitched all-round video. */
    Video360("360"),
    Other("FILE"),
}

/** One photo or video sitting on a memory card in the camera. */
data class CameraMediaItem(
    val handle: Int,
    val storageId: Int,
    val format: Int,
    val sizeBytes: Long,
    val parentHandle: Int,
    val filename: String,
    val epochSeconds: Long,
    /** Folder and name on the card, for cameras that find files by name (GoPro). Empty on a Canon, which goes by [handle]. */
    val path: String = "",
) {
    val isFolder: Boolean get() = format == FORMAT_FOLDER

    val kind: MediaKind
        get() {
            val upper = filename.uppercase()
            return when {
                upper.endsWith(".CR3") || upper.endsWith(".CR2") || format == FORMAT_CR3 || format == FORMAT_CR2 -> MediaKind.Raw
                upper.endsWith(".JPG") || upper.endsWith(".JPEG") || format == FORMAT_JPEG -> MediaKind.Jpeg
                upper.endsWith(".HIF") || upper.endsWith(".HEIF") -> MediaKind.Heif
                upper.endsWith(".GPR") -> MediaKind.RawGpr
                upper.endsWith(".360") -> MediaKind.Video360
                upper.endsWith(".MP4") || upper.endsWith(".MOV") || format == FORMAT_MP4 -> MediaKind.Video
                else -> MediaKind.Other
            }
        }

    val isVideo: Boolean get() = kind == MediaKind.Video || kind == MediaKind.Video360

    /** The type Android's gallery and the backup file it under. */
    val mimeType: String
        get() = when (kind) {
            MediaKind.Jpeg -> "image/jpeg"
            MediaKind.Heif -> "image/heif"
            MediaKind.Video -> "video/mp4"
            // RAW and 360 files go to Downloads: the gallery cannot show them, and would rename them
            MediaKind.Raw, MediaKind.RawGpr, MediaKind.Video360, MediaKind.Other -> "application/octet-stream"
        }

    val isMedia: Boolean get() = !isFolder && kind != MediaKind.Other

    companion object {
        const val FORMAT_FOLDER = 0x3001
        const val FORMAT_JPEG = 0x3801
        const val FORMAT_CR2 = 0xB103
        const val FORMAT_CR3 = 0xB108
        const val FORMAT_MP4 = 0xB982
    }
}

/** Parsers for Canon EOS PTP storage and bulk object-listing datasets, verified against an EOS R6 Mark II. */
object EosFiles {
    const val OP_GET_STORAGE_IDS = 0x1004
    const val OP_GET_OBJECT_INFO = 0x1008
    const val OP_GET_THUMB = 0x100A
    const val OP_EOS_GET_STORAGE_INFO = 0x9102
    const val OP_EOS_GET_THUMB_EX = 0x910A
    const val OP_EOS_DELETE_OBJECT = 0x9105
    const val OP_EOS_GET_PARTIAL_OBJECT_64 = 0x9172
    const val OP_EOS_GET_OBJECT_INFO_EX_64_LFN = 0x9173
    const val OP_EOS_GET_PARTIAL_OBJECT_EX_64 = 0x9174

    /** Parses standard PTP GetStorageIDs (0x1004): u32 count followed by count little-endian u32 IDs. */
    fun parseStorageIds(data: ByteArray): List<Int> {
        if (data.size < 4) return emptyList()
        val b = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
        val count = b.getInt()
        if (count <= 0 || count > 32) return emptyList()
        val out = ArrayList<Int>(count)
        for (i in 0 until count) {
            if (b.remaining() < 4) break
            out += b.getInt()
        }
        return out
    }

    /**
     * Parses EOS_GetStorageInfo (0x9102):
     * u16 storageType, u16 fsType, u16 accessCap, u64 maxCap, u64 freeSpace, u32 freeObjects, PTP UTF-16LE description.
     */
    fun parseStorageInfo(storageId: Int, data: ByteArray): CameraStorage {
        if (data.size < 27) return CameraStorage(storageId, "Card ${storageId ushr 16}", 0L, 0L)
        val b = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
        b.position(6)
        val maxCap = b.getLong()
        val freeBytes = b.getLong()
        b.getInt() // free objects
        val chars = b.get().toInt() and 0xFF
        val label = if (chars > 0 && b.remaining() >= chars * 2) {
            val raw = ByteArray(chars * 2)
            b.get(raw)
            String(raw, Charsets.UTF_16LE).trimEnd('\u0000').ifBlank { "Card ${storageId ushr 16}" }
        } else {
            "Card ${storageId ushr 16}"
        }
        return CameraStorage(storageId, label, maxCap, freeBytes)
    }

    /**
     * Parses EOS_GetObjectInfoEx64LFN (0x9173) records:
     * u32 count, then count variable-length records:
     *   +0  u32 recordSize (>= 44, typically 60)
     *   +4  u32 handle
     *   +8  u32 storageId
     *   +12 u16 objectFormat
     *   +24 u64 fileSize
     *   +32 u32 parentHandle
     *   +40 ASCII null-terminated filename (recordSize - 44 bytes)
     *   +(recordSize - 4) u32 time on the camera's clock (see [CameraClock.trueTime])
     */
    fun parseObjectListEx64(data: ByteArray, zone: ZoneId = ZoneId.systemDefault()): List<CameraMediaItem> {
        if (data.size < 4) return emptyList()
        val b = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
        val count = b.getInt()
        if (count <= 0) return emptyList()
        val out = ArrayList<CameraMediaItem>(minOf(count, 10_000))
        var offset = 4
        for (i in 0 until count) {
            if (offset + 44 > data.size) break
            val recSize = b.getInt(offset)
            if (recSize < 44 || offset + recSize > data.size) break
            val handle = b.getInt(offset + 4)
            val storageId = b.getInt(offset + 8)
            val format = b.getShort(offset + 12).toInt() and 0xFFFF
            val fileSize = b.getLong(offset + 24)
            val parentHandle = b.getInt(offset + 32)
            val nameStart = offset + 40
            val nameMaxEnd = offset + recSize - 4
            var nameEnd = nameStart
            while (nameEnd < nameMaxEnd && data[nameEnd].toInt() != 0) nameEnd++
            val filename = String(data, nameStart, nameEnd - nameStart, Charsets.US_ASCII).trim()
            val epoch = b.getInt(offset + recSize - 4).toLong() and 0xFFFF_FFFFL
            out += CameraMediaItem(
                handle = handle,
                storageId = storageId,
                format = format,
                sizeBytes = fileSize,
                parentHandle = parentHandle,
                filename = filename,
                epochSeconds = CameraClock.trueTime(epoch, zone),
            )
            offset += recSize
        }
        return out
    }

    /**
     * Parses standard PTP GetObjectInfo (0x1008) dataset for a single handle:
     * +0 storageId(u32), +4 format(u16), +8 compressedSize(u32), +38 parentHandle(u32), +52 filename(PTP UTF-16LE string), captureDate(PTP string).
     */
    fun parseObjectInfo(handle: Int, data: ByteArray, fallbackSizeBytes: Long = 0L): CameraMediaItem? {
        if (data.size < 53) return null
        val b = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
        val storageId = b.getInt(0)
        val format = b.getShort(4).toInt() and 0xFFFF
        val size32 = b.getInt(8).toLong() and 0xFFFF_FFFFL
        val parentHandle = b.getInt(38)
        b.position(52)
        val filename = readPtpString(b).trim()
        if (filename.isEmpty()) return null
        val captureDate = readPtpString(b).trim()
        val epoch = parsePtpDate(captureDate) ?: (System.currentTimeMillis() / 1000L)
        // Prefer standard GetObjectInfo compressedSize for all files < 4 GB; fall back to 64-bit event size only for >= 4 GB videos
        val finalSize = when {
            size32 in 1L until 0xFFFF_FFFFL -> size32
            fallbackSizeBytes in 1L until 100_000_000_000L -> fallbackSizeBytes
            else -> size32
        }
        return CameraMediaItem(
            handle = handle,
            storageId = storageId,
            format = format,
            sizeBytes = finalSize,
            parentHandle = parentHandle,
            filename = filename,
            epochSeconds = epoch,
        )
    }

    private fun readPtpString(b: ByteBuffer): String {
        if (b.remaining() < 1) return ""
        val chars = b.get().toInt() and 0xFF
        if (chars == 0 || b.remaining() < chars * 2) return ""
        val raw = ByteArray(chars * 2)
        b.get(raw)
        return String(raw, Charsets.UTF_16LE).trimEnd('\u0000')
    }

    /** Parses PTP ISO-8601 basic timestamp like "20261201T204512" into epoch seconds. */
    private fun parsePtpDate(text: String): Long? {
        if (text.length < 15) return null
        return runCatching {
            val y = text.substring(0, 4).toInt()
            val m = text.substring(4, 6).toInt()
            val d = text.substring(6, 8).toInt()
            val hh = text.substring(9, 11).toInt()
            val mm = text.substring(11, 13).toInt()
            val ss = text.substring(13, 15).toInt()
            java.time.LocalDateTime.of(y, m, d, hh, mm, ss)
                .atZone(java.time.ZoneId.systemDefault())
                .toEpochSecond()
        }.getOrNull()
    }
}
