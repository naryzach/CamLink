package com.naryzach.camlink.data

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream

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
    /** MediaStore content:// URI when saved to phone gallery/Downloads (empty for backup-only staged originals). */
    val contentUri: String,
    /** Small cached JPEG thumbnail path inside app filesDir for instant grid display. */
    val thumbPath: String = "",
    val backedUpAtSec: Long = 0L,
    val remotePath: String = "",
    /** Temporary local file path in files/backup_staging/ awaiting SFTP upload (auto-deleted after backup). */
    val stagedPath: String = "",
) {
    val isBackedUp: Boolean get() = backedUpAtSec > 0L
    val isOnPhone: Boolean get() = contentUri.isNotEmpty()
    val hasLocalSource: Boolean get() = contentUri.isNotEmpty() || (stagedPath.isNotEmpty() && File(stagedPath).isFile)
}

/**
 * Tracks photos downloaded to this phone and full-quality originals queued/backed up to the user's server.
 * Persisted as JSON in `files/photo_catalog.json`.
 */
object PhotoStore {
    private val _items = MutableStateFlow<List<SavedPhoto>>(emptyList())
    val items: StateFlow<List<SavedPhoto>> = _items.asStateFlow()

    private lateinit var catalogFile: File
    private lateinit var thumbDir: File
    private lateinit var stagingDir: File
    private var initialized = false

    @Synchronized
    fun init(context: Context) {
        if (initialized) return
        val app = context.applicationContext
        catalogFile = File(app.filesDir, "photo_catalog.json")
        thumbDir = File(app.filesDir, "photo_thumbs").apply { mkdirs() }
        stagingDir = File(app.filesDir, "backup_staging").apply { mkdirs() }
        _items.value = load()
        initialized = true
    }

    /** True when the original full-quality camera file [sourceFilename] is already backed up or queued for backup. */
    fun isFullQualityTracked(sourceFilename: String): Boolean =
        _items.value.any {
            it.sourceFilename.equals(sourceFilename, ignoreCase = true) &&
                it.filename.equals(sourceFilename, ignoreCase = true) &&
                (it.isBackedUp || it.hasLocalSource)
        }

    /** True when the original full-quality camera file [sourceFilename] has been verified on the SFTP server. */
    fun isFullQualityBackedUp(sourceFilename: String): Boolean =
        _items.value.any {
            it.sourceFilename.equals(sourceFilename, ignoreCase = true) &&
                it.filename.equals(sourceFilename, ignoreCase = true) &&
                it.isBackedUp
        }

    /**
     * Stages an untouched full-quality original file from the camera in app storage for SFTP backup
     * (without cluttering the phone gallery). Once SFTP upload succeeds, the staging file is deleted automatically.
     */
    fun stageForBackup(
        context: Context,
        sourceFile: File,
        sourceFilename: String,
        mimeType: String,
        formatBadge: String,
        takenEpochSec: Long,
        thumbJpeg: ByteArray? = null,
    ): SavedPhoto? {
        init(context)
        val safeName = sourceFilename.replace("/", "_").replace("\\", "_")
        val id = "orig_${System.currentTimeMillis()}_${safeName.hashCode().toUInt()}"
        val dest = File(stagingDir, "${id}_$safeName")
        val moved = sourceFile.renameTo(dest)
        if (!moved) {
            runCatching {
                FileInputStream(sourceFile).use { input ->
                    FileOutputStream(dest).use { out -> input.copyTo(out, 65_536) }
                }
            }.onFailure {
                dest.delete()
                return null
            }
            sourceFile.delete()
        }
        val savedThumb = saveThumb(id, thumbJpeg, if (mimeType == "image/jpeg") dest else null)
        val photo = SavedPhoto(
            id = id,
            sourceFilename = sourceFilename,
            filename = sourceFilename,
            mimeType = mimeType,
            formatBadge = formatBadge,
            sizeBytes = dest.length(),
            takenEpochSec = takenEpochSec,
            downloadedAtSec = System.currentTimeMillis() / 1000L,
            contentUri = "",
            thumbPath = savedThumb,
            stagedPath = dest.absolutePath,
        )
        addOrUpdate(photo)
        return photo
    }

    /** Saves [sourceFile] into Android's MediaStore (`Pictures/CamLink`, `Movies/CamLink`, or `Download/CamLink`) and records it. */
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
        val savedThumb = saveThumb(id, thumbJpeg, if (mimeType == "image/jpeg") sourceFile else null)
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

    private fun saveThumb(id: String, provided: ByteArray?, jpegFile: File?): String {
        val out = File(thumbDir, "$id.jpg")
        if (provided != null && provided.isNotEmpty()) {
            runCatching { out.writeBytes(provided); return out.absolutePath }
        }
        if (jpegFile != null && jpegFile.isFile) {
            runCatching {
                val opts = BitmapFactory.Options().apply { inSampleSize = 8 }
                val bmp = BitmapFactory.decodeFile(jpegFile.absolutePath, opts) ?: return ""
                FileOutputStream(out).use { bmp.compress(Bitmap.CompressFormat.JPEG, 80, it) }
                bmp.recycle()
                return out.absolutePath
            }
        }
        return ""
    }

    @Synchronized
    fun markBackedUp(id: String, remotePath: String) {
        val now = System.currentTimeMillis() / 1000L
        val next = _items.value.map {
            if (it.id == id) {
                // Delete temporary staging copy once verified on SFTP server so phone storage stays clean
                if (it.stagedPath.isNotEmpty()) runCatching { File(it.stagedPath).delete() }
                it.copy(backedUpAtSec = now, remotePath = remotePath, stagedPath = "")
            } else it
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
                    stagedPath = o.optString("stagedPath", ""),
                )
            }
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
                    put("stagedPath", p.stagedPath)
                },
            )
        }
        runCatching { catalogFile.writeText(arr.toString()) }
    }
}
