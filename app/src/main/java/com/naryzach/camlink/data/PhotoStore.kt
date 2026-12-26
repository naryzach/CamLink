package com.naryzach.camlink.data

import android.content.ContentValues
import android.content.Context
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import com.naryzach.camlink.edit.PhotoFile
import com.naryzach.camlink.edit.PhotoPicture
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream

/** One file saved to this phone by CamLink, plus its backup state. */
data class SavedPhoto(
    val id: String,
    /** Original filename on the camera (e.g. IMG_1234.CR3), used to match camera items. */
    val sourceFilename: String,
    /** Saved filename on the phone (e.g. IMG_1234.JPG or IMG_1234.CR3). */
    val filename: String,
    val mimeType: String,
    val formatBadge: String,
    val sizeBytes: Long,
    val takenEpochSec: Long,
    val downloadedAtSec: Long,
    /** MediaStore content:// URI in the phone's gallery or Downloads. Empty for originals that an older version sent to the server only. */
    val contentUri: String,
    /** Small cached JPEG thumbnail path inside app filesDir for instant grid display. */
    val thumbPath: String = "",
    val backedUpAtSec: Long = 0L,
    val remotePath: String = "",
) {
    val isBackedUp: Boolean get() = backedUpAtSec > 0L
    val isOnPhone: Boolean get() = contentUri.isNotEmpty()
}

/**
 * Tracks the photos that were downloaded to this phone, and which of them are on the user's server. The backup of the camera's own files has
 * [com.naryzach.camlink.sync.BackupLedger]. Persisted as JSON in `files/photo_catalog.json`.
 */
object PhotoStore {
    /** A picture for the list with a longest side of no more than this is the camera's own thumbnail. */
    private const val COARSE = 320

    private val _items = MutableStateFlow<List<SavedPhoto>>(emptyList())
    val items: StateFlow<List<SavedPhoto>> = _items.asStateFlow()

    private lateinit var catalogFile: File
    private lateinit var thumbDir: File
    private var initialized = false

    @Synchronized
    fun init(context: Context) {
        if (initialized) return
        val app = context.applicationContext
        catalogFile = File(app.filesDir, "photo_catalog.json")
        thumbDir = File(app.filesDir, "photo_thumbs").apply { mkdirs() }
        // two folders of older versions. The first stays as long as there is something in it; the second had previews, which are in the cache now
        File(app.filesDir, "backup_staging").delete()
        File(app.filesDir, "nas_previews").deleteRecursively()
        _items.value = load()
        initialized = true
    }

    /**
     * Saves [sourceFile] into Android's MediaStore (`Pictures/CamLink`, `Movies/CamLink`, or `Download/CamLink`) and records it. [thumbJpeg] is its picture for
     * the list; without one it is made from the photo.
     */
    fun saveToGallery(
        context: Context,
        sourceFile: File,
        sourceFilename: String,
        displayName: String,
        mimeType: String,
        formatBadge: String,
        takenEpochSec: Long,
        thumbJpeg: ByteArray? = null,
    ): SavedPhoto? {
        init(context)
        val resolver = context.applicationContext.contentResolver
        val (collection, relPath) = when {
            mimeType.startsWith("video/") -> MediaStore.Video.Media.EXTERNAL_CONTENT_URI to (Environment.DIRECTORY_MOVIES + "/CamLink")
            mimeType == "image/jpeg" || mimeType == "image/heif" -> MediaStore.Images.Media.EXTERNAL_CONTENT_URI to (Environment.DIRECTORY_PICTURES + "/CamLink")
            else -> MediaStore.Downloads.EXTERNAL_CONTENT_URI to (Environment.DIRECTORY_DOWNLOADS + "/CamLink")
        }
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, displayName)
            put(MediaStore.MediaColumns.MIME_TYPE, mimeType)
            put(MediaStore.MediaColumns.RELATIVE_PATH, relPath)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
            if (takenEpochSec > 0L) put(MediaStore.MediaColumns.DATE_TAKEN, takenEpochSec * 1000L)
        }
        val uri: Uri = resolver.insert(collection, values) ?: return null
        try {
            resolver.openOutputStream(uri)?.use { out ->
                FileInputStream(sourceFile).use { input -> input.copyTo(out, 65_536) }
            } ?: return null
            val done = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
            resolver.update(uri, done, null, null)
        } catch (e: Exception) {
            runCatching { resolver.delete(uri, null, null) }
            return null
        }

        val id = "${System.currentTimeMillis()}_${displayName.hashCode().toUInt()}"
        val savedThumb = saveThumb(id, thumbJpeg ?: PhotoPicture.tile(context, PhotoFile(displayName, sourceFile.length(), takenEpochSec, file = sourceFile)))
        val photo = SavedPhoto(
            id = id,
            sourceFilename = sourceFilename,
            filename = displayName,
            mimeType = mimeType,
            formatBadge = formatBadge,
            sizeBytes = sourceFile.length(),
            takenEpochSec = takenEpochSec,
            downloadedAtSec = System.currentTimeMillis() / 1000L,
            contentUri = uri.toString(),
            thumbPath = savedThumb,
        )
        addOrUpdate(photo)
        return photo
    }

    private fun saveThumb(id: String, jpeg: ByteArray?): String {
        if (jpeg == null || jpeg.isEmpty()) return ""
        val out = File(thumbDir, "$id.jpg")
        return runCatching { out.writeBytes(jpeg); out.absolutePath }.getOrDefault("")
    }

    /** One after the other: each of them needs a lot of memory for a moment. */
    private val renewing = Mutex()

    /**
     * Makes a better picture for the list if a [photo] has only the camera's thumbnail, which older versions took. False when there was nothing to do, or when
     * the photo can't be read: it may have been deleted in the gallery.
     */
    suspend fun renewThumb(context: Context, photo: SavedPhoto): Boolean = withContext(Dispatchers.IO) {
        if (photo.contentUri.isEmpty() || !(photo.mimeType.startsWith("image/") || PhotoFile.canEdit(photo.filename))) return@withContext false
        val now = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        if (photo.thumbPath.isNotEmpty()) BitmapFactory.decodeFile(photo.thumbPath, now)
        if (maxOf(now.outWidth, now.outHeight) > COARSE) return@withContext false
        renewing.withLock {
            val jpeg = PhotoPicture.tile(context, PhotoFile(photo.filename, photo.sizeBytes, photo.takenEpochSec, uri = Uri.parse(photo.contentUri))) ?: return@withLock false
            val out = File(thumbDir, "${photo.id}.jpg")
            val part = File(out.path + ".new")
            val done = runCatching { part.writeBytes(jpeg); part.renameTo(out) }.getOrDefault(false)
            if (done && photo.thumbPath != out.path) setThumb(photo.id, out.path)
            done
        }
    }

    @Synchronized
    private fun setThumb(id: String, path: String) {
        val next = _items.value.map { if (it.id == id) it.copy(thumbPath = path) else it }
        _items.value = next
        save(next)
    }

    @Synchronized
    fun markBackedUp(id: String, remotePath: String) {
        val now = System.currentTimeMillis() / 1000L
        val next = _items.value.map {
            if (it.id == id) it.copy(backedUpAtSec = now, remotePath = remotePath) else it
        }
        _items.value = next
        save(next)
    }

    @Synchronized
    fun remove(id: String) {
        val next = _items.value.filterNot { it.id == id }
        _items.value = next
        save(next)
    }

    @Synchronized
    private fun addOrUpdate(photo: SavedPhoto) {
        val next = listOf(photo) + _items.value.filterNot { it.filename == photo.filename && it.sourceFilename == photo.sourceFilename }
        _items.value = next
        save(next)
    }

    private fun load(): List<SavedPhoto> {
        if (!catalogFile.isFile) return emptyList()
        return runCatching {
            val arr = JSONArray(catalogFile.readText())
            List(arr.length()) { i ->
                val o = arr.getJSONObject(i)
                SavedPhoto(
                    id = o.getString("id"),
                    sourceFilename = o.optString("sourceFilename", o.getString("filename")),
                    filename = o.getString("filename"),
                    mimeType = o.optString("mimeType", "image/jpeg"),
                    formatBadge = o.optString("formatBadge", "JPG"),
                    sizeBytes = o.optLong("sizeBytes", 0L),
                    takenEpochSec = o.optLong("takenEpochSec", 0L),
                    downloadedAtSec = o.optLong("downloadedAtSec", 0L),
                    contentUri = o.optString("contentUri", ""),
                    thumbPath = o.optString("thumbPath", ""),
                    backedUpAtSec = o.optLong("backedUpAtSec", 0L),
                    remotePath = o.optString("remotePath", ""),
                )
            }.filter { it.isOnPhone || it.isBackedUp } // an older version also listed originals here that it had yet to send
        }.getOrDefault(emptyList())
    }

    private fun save(list: List<SavedPhoto>) {
        val arr = JSONArray()
        for (p in list) {
            arr.put(
                JSONObject().apply {
                    put("id", p.id)
                    put("sourceFilename", p.sourceFilename)
                    put("filename", p.filename)
                    put("mimeType", p.mimeType)
                    put("formatBadge", p.formatBadge)
                    put("sizeBytes", p.sizeBytes)
                    put("takenEpochSec", p.takenEpochSec)
                    put("downloadedAtSec", p.downloadedAtSec)
                    put("contentUri", p.contentUri)
                    put("thumbPath", p.thumbPath)
                    put("backedUpAtSec", p.backedUpAtSec)
                    put("remotePath", p.remotePath)
                },
            )
        }
        runCatching { catalogFile.writeText(arr.toString()) }
    }
}
