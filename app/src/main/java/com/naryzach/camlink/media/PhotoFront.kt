package com.naryzach.camlink.media

import com.naryzach.camlink.edit.ShotNotes
import com.naryzach.camlink.raw.ByteSource
import com.naryzach.camlink.raw.Cr3File
import com.naryzach.camlink.raw.EmbeddedJpeg

/** What the beginning of a photo has to show of it. That is quick to get, also from a file that is still on the camera. */
class PhotoFront private constructor(
    /** Which way up the photo is, as in EXIF: 1 to 8. */
    val orientation: Int,
    /** The camera's thumbnail as a JPEG, lying the way the sensor does. */
    val thumbnail: ByteArray?,
    /** Where to look for the sharper preview of a CR3. */
    private val contentsEnd: Long?,
) {
    /** The preview of a CR3 that is sharp enough for a phone's screen. Reads only a few bytes of [source], which is the same file. Null when it has none. */
    fun findPreview(source: ByteSource): EmbeddedJpeg? = contentsEnd?.let { Cr3File.findPreview(source, it) }

    /** Whether it is worth looking for one. */
    val mayHavePreview: Boolean get() = contentsEnd != null

    fun withoutPreview() = PhotoFront(orientation, thumbnail, null)

    companion object {
        /** For a file that has nothing to show. */
        val Empty = PhotoFront(1, null, null)

        /** Looks at the content, not the name. Null when it is neither a CR3 nor a JPEG with notes, or damaged. */
        fun read(source: ByteSource): PhotoFront? = runCatching {
            if (String(source.read(0, 16), 4, 8, Charsets.ISO_8859_1) == "ftypcrx ") {
                val file = Cr3File(source)
                return@runCatching PhotoFront(file.orientation, file.thumbnail?.let(file::read), file.contentsEnd)
            }
            val notes = ShotNotes.tiffIn(source, NOTES_AT_MOST) ?: return null
            val small = notes.second?.let { list ->
                val at = list.offsets(JPEG_AT)?.firstOrNull()
                val size = list.int(JPEG_SIZE)
                if (at == null || size == null || size !in 64..NOTES_AT_MOST) null else notes.read(at, size)
            }
            PhotoFront(notes.first.int(ORIENTATION)?.takeIf { it in 1..8 } ?: 1, small, null)
        }.getOrNull()

        private const val NOTES_AT_MOST = 1L shl 16
        private const val ORIENTATION = 0x112
        private const val JPEG_AT = 0x201
        private const val JPEG_SIZE = 0x202
    }
}
