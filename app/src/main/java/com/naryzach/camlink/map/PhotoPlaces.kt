package com.naryzach.camlink.map

import android.content.Context
import com.naryzach.camlink.edit.EditStore
import com.naryzach.camlink.edit.ShotNotes
import com.naryzach.camlink.raw.ByteSource
import com.naryzach.camlink.raw.PiecesSource
import com.naryzach.camlink.raw.RawFile
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.File

/** Where the photos were taken, wherever they are: on the camera, on the phone or on the server. */
object PhotoPlaces {
    internal lateinit var book: PlaceBook
        private set

    /** See [PlaceBook.known]. */
    val known: StateFlow<Map<String, Place?>> get() = book.known

    fun init(context: Context) {
        book = PlaceBook(File(context.applicationContext.filesDir, "photo_places.txt"))
        CoroutineScope(Dispatchers.IO).launch { book.load() }
    }

    fun keyOf(name: String, sizeBytes: Long): String = PlaceBook.keyOf(name, sizeBytes)

    fun isMissing(name: String, sizeBytes: Long): Boolean = book.isMissing(name, sizeBytes)

    fun look(name: String, sizeBytes: Long, open: () -> ByteSource) = book.look(name, sizeBytes, open)
}

/**
 * Remembers in [file] where photos were taken. Every photo says so itself, but looking into it takes time when it is on the camera or on the server. Each
 * one is a line at the end of the file, so nothing is lost when the app is killed while it writes.
 */
class PlaceBook(private val file: File) {
    private val _known = MutableStateFlow<Map<String, Place?>>(emptyMap())

    /** By [keyOf]. Null for a photo that says nothing about its place; one that nobody has looked into yet is missing. */
    val known: StateFlow<Map<String, Place?>> = _known.asStateFlow()

    /** Reads what was noted before. What has been noted since then counts more. */
    fun load() {
        val text = runCatching { file.readText() }.getOrNull() ?: return
        val before = HashMap<String, Place?>()
        for (line in text.lineSequence()) {
            val f = line.split('\t')
            if (f.size != 3 || f[0].isEmpty()) continue // cut off
            val latitude = f[1].toDoubleOrNull()
            val longitude = f[2].toDoubleOrNull()
            before[f[0]] = if (latitude != null && longitude != null) Place.of(latitude, longitude) else null
        }
        _known.update { before + it }
    }

    /** Whether a look into this photo is worthwhile. In videos CamLink does not find the place, and some cameras do not tell the size of every file. */
    fun isMissing(name: String, sizeBytes: Long): Boolean {
        val canSay = RawFile.canOpen(name) || extension(name) in PICTURES
        return canSay && sizeBytes > 0 && keyOf(name, sizeBytes) !in _known.value
    }

    /** Looks into a photo if that is worthwhile. Nothing is noted when the file cannot be read, so that it can be tried again. */
    fun look(name: String, sizeBytes: Long, open: () -> ByteSource) {
        if (!isMissing(name, sizeBytes)) return
        val source = runCatching(open).getOrNull() ?: return
        val notes = source.use { ShotNotes.read(it, MOST) }
        if ((source as? PiecesSource)?.failed == true) return
        // a HEIF may have its notes further back
        if (notes == null && sizeBytes > MOST && extension(name) in HEIF) return
        note(keyOf(name, sizeBytes), notes?.place)
    }

    @Synchronized
    private fun note(key: String, place: Place?) {
        _known.update { it + (key to place) }
        // the line break comes first: a line that was cut off must not spoil the next one
        runCatching { file.appendText("\n$key\t${place?.latitude ?: ""}\t${place?.longitude ?: ""}") }
    }

    companion object {
        /** The same file has the same key wherever it is. */
        fun keyOf(name: String, sizeBytes: Long): String = EditStore.keyOf(name, sizeBytes)

        /** How much of a file is searched. All cameras known to CamLink have their notes in the first 64 KB. */
        private const val MOST = 1L shl 20
        private val HEIF = setOf("heic", "heif", "hif")
        private val PICTURES = HEIF + setOf("jpg", "jpeg", "png")

        private fun extension(name: String) = name.substringAfterLast('.', "").lowercase()
    }
}
