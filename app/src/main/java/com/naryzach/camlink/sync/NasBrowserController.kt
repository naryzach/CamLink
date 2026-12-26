package com.naryzach.camlink.sync

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import com.naryzach.camlink.data.Hex
import com.naryzach.camlink.data.PhotoStore
import com.naryzach.camlink.link.LinkBus
import com.naryzach.camlink.map.PhotoPlaces
import com.naryzach.camlink.media.Cr3Extractor
import com.naryzach.camlink.raw.ChannelSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest

data class NasUiState(
    val loading: Boolean = false,
    val loadedOnce: Boolean = false,
    /** What has been read of the folder on the server so far, newest first. */
    val files: List<RemoteFile> = emptyList(),
    /** There are older photos on the server than the ones in [files]. */
    val more: Boolean = false,
    /** Path on the server -> local picture of it for the grid and the viewer. */
    val previewPaths: Map<String, String> = emptyMap(),
    /** The path on the server of the file that is being fetched for the viewer. */
    val openingFile: String? = null,
    val downloadProgress: Float = 0f,
    val saving: Boolean = false,
    val notice: String = "",
    val error: String = "",
)

/**
 * Browses and views the photos on the user's server right inside CamLink. The backup leaves a small picture of everything it sends; larger ones are
 * fetched when a photo is opened (from a Canon RAW file, the full size JPEG in it).
 */
object NasBrowserController {
    /** How many originals to keep for the editor, and how many large pictures for the viewer. */
    private const val KEPT_ORIGINALS = 3
    private const val KEPT_PREVIEWS = 40

    /** How many small pictures, of about 80 KB each. */
    private const val KEPT_THUMBS = 2_000

    /** How many files to read at a time. */
    private const val PAGE = 200

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _ui = MutableStateFlow(NasUiState())
    val ui: StateFlow<NasUiState> = _ui.asStateFlow()
    private var walk: NasWalk? = null

    /** The backup has added something since the folder was read. */
    @Volatile
    private var outdated = false

    /** The server and folder that the files were read from. */
    private var origin = ""

    /** The name for a local file that belongs to the one at [path] on the server. Photos of different days can have the same name. */
    private fun key(path: String): String = Hex.encode(MessageDigest.getInstance("SHA-256").digest(path.toByteArray()).copyOf(12))

    private fun previewFile(context: Context, path: String) = File(File(context.cacheDir, "nas_previews").apply { mkdirs() }, key(path) + ".jpg")
    private fun thumbFile(context: Context, path: String) = File(File(context.cacheDir, "nas_thumbs").apply { mkdirs() }, key(path) + ".jpg")

    /** Whether [path], from [NasUiState.previewPaths], is good enough for the whole screen. */
    fun isLarge(path: String?): Boolean = path != null && File(path).let { it.isFile && it.parentFile?.name == "nas_previews" }

    /** Keeps the small picture of a photo that has just been sent. */
    fun keepThumb(context: Context, path: String, thumb: File) {
        val kept = thumbFile(context, path)
        thumb.copyTo(kept, overwrite = true)
        tidy(kept.parentFile!!, KEPT_THUMBS)
    }

    fun outdated() {
        outdated = true
    }

    /** Reads the folder again if that is worth it. */
    fun show(context: Context) {
        if (!_ui.value.loading && (!_ui.value.loadedOnce || outdated || origin != originOf(SyncPrefs.current))) refresh(context)
    }

    private fun originOf(config: SftpConfig) = "${config.username}@${config.host}:${config.port}${config.folder}"

    fun refresh(context: Context) = load(context, fromTheStart = true)

    /** Reads on, to older photos. */
    fun loadMore(context: Context) = load(context, fromTheStart = false)

    private fun load(context: Context, fromTheStart: Boolean) {
        val app = context.applicationContext
        val config = SyncPrefs.current
        if (!config.isConfigured) {
            _ui.update { it.copy(loading = false, error = "Set up your server on the Sync page first.") }
            return
        }
        if (_ui.value.loading) return
        val other = origin != originOf(config)
        origin = originOf(config)
        _ui.update { it.copy(loading = true, error = "", notice = "", files = if (other) emptyList() else it.files, more = it.more && !other) }
        scope.launch {
            try {
                if (fromTheStart) {
                    outdated = false
                    walk = NasWalk(config.folder)
                }
                val going = walk ?: return@launch
                val found = open(app).use { going.next(it, PAGE) }
                val files = if (fromTheStart) found else _ui.value.files + found
                _ui.update { it.copy(files = files, more = !going.finished, previewPaths = previews(app, files)) }
            } catch (e: Exception) {
                val why = SftpClient.explain(e)
                LinkBus.log("nas list failed: $why")
                if (fromTheStart) outdated = true
                _ui.update { it.copy(error = why) }
            } finally {
                _ui.update { it.copy(loading = false, loadedOnce = true) }
            }
        }
    }

    private fun open(context: Context): SftpSession {
        val config = SyncPrefs.current
        if (!config.isConfigured) throw IOException("Set up your server on the Sync page first.")
        return SftpSession.open(config, BackupSender.factory()).also { session ->
            if (config.hostFingerprint.isEmpty()) SyncPrefs.update(context) { it.copy(hostFingerprint = session.fingerprint) }
        }
    }

    /** Copies [file] to [to] and shows how far it is. */
    private fun fetch(context: Context, file: RemoteFile, to: File) = open(context).use { session ->
        to.parentFile?.mkdirs()
        to.outputStream().use { out ->
            session.fetch(file.remotePath, out) { done, total -> _ui.update { it.copy(downloadProgress = if (total > 0) (done.toFloat() / total).coerceIn(0f, 1f) else 0f) } }
        }
        PhotoPlaces.look(file.filename, file.sizeBytes) { ChannelSource(to) }
    }

    private fun tidy(dir: File, keep: Int) = dir.listFiles().orEmpty().sortedByDescending { it.lastModified() }.drop(keep).forEach { it.delete() }

    /** A picture of [file] large enough for the viewer, fetched from the server the first time. Gives its local path. */
    suspend fun loadPreview(context: Context, file: RemoteFile): Result<String> = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        val preview = previewFile(app, file.remotePath)
        if (preview.length() > 1024) {
            preview.setLastModified(System.currentTimeMillis())
            _ui.update { it.copy(previewPaths = it.previewPaths + (file.remotePath to preview.absolutePath)) }
            return@withContext Result.success(preview.absolutePath)
        }
        if (file.isVideo) return@withContext Result.failure(IOException("Videos are not played here. Save it to the phone to watch it."))
        _ui.update { it.copy(openingFile = file.remotePath, downloadProgress = 0f, notice = "") }
        val original = File(app.cacheDir, "nas_dl_tmp/" + key(file.remotePath))
        try {
            fetch(app, file, original)
            val ready = when {
                file.extLower == "cr3" -> preview.outputStream().use { Cr3Extractor.extractJpeg(original, it) }
                file.isJpeg || file.isHeif -> decodeAndSavePreview(original, preview)
                else -> false
            }
            if (!ready || preview.length() < 1024) {
                preview.delete()
                return@withContext Result.failure(IOException("There is no picture to show for ${file.filename}."))
            }
            tidy(preview.parentFile!!, KEPT_PREVIEWS)
            _ui.update { it.copy(previewPaths = it.previewPaths + (file.remotePath to preview.absolutePath)) }
            Result.success(preview.absolutePath)
        } catch (e: Exception) {
            Result.failure(IOException(SftpClient.explain(e), e))
        } finally {
            original.delete()
            _ui.update { it.copy(openingFile = null, downloadProgress = 0f) }
        }
    }

    /** Fetches the untouched original of [file] for the photo editor. The last few stay in the cache, so that opening one of them again is quick. */
    suspend fun fetchOriginal(context: Context, file: RemoteFile): Result<File> = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        val dir = File(app.cacheDir, "nas_originals").apply { mkdirs() }
        val local = File(dir, "${key(file.remotePath)}_${file.sizeBytes}_" + SftpSession.safeName(file.filename))
        if (local.isFile && local.length() == file.sizeBytes) {
            local.setLastModified(System.currentTimeMillis())
            return@withContext Result.success(local)
        }
        if (_ui.value.saving) return@withContext Result.failure(IOException("Another download is still running."))
        _ui.update { it.copy(saving = true, downloadProgress = 0f, notice = "") }
        val part = File(local.path + ".part")
        try {
            tidy(dir, KEPT_ORIGINALS - 1)
            fetch(app, file, part)
            if (part.renameTo(local)) Result.success(local) else Result.failure(IOException("The phone's storage is full."))
        } catch (e: Exception) {
            Result.failure(IOException(SftpClient.explain(e), e))
        } finally {
            part.delete()
            _ui.update { it.copy(saving = false, downloadProgress = 0f) }
        }
    }

    /** Says something about the last action, where the outcome of saving is shown. */
    fun tell(notice: String) = _ui.update { it.copy(notice = notice) }

    /** Saves [file] to the phone's gallery or downloads, as it is or as the JPEG in it. */
    fun saveToPhone(context: Context, file: RemoteFile, convertRawToJpeg: Boolean) {
        if (_ui.value.saving) return
        val app = context.applicationContext
        _ui.update { it.copy(saving = true, downloadProgress = 0f, notice = "Fetching ${file.filename}…") }
        scope.launch {
            val dir = File(app.cacheDir, "nas_save_tmp")
            val original = File(dir, SftpSession.safeName(file.filename))
            val jpeg = File(dir, original.nameWithoutExtension + ".JPG")
            val asJpeg = file.extLower == "cr3" && convertRawToJpeg
            val notice = try {
                fetch(app, file, original)
                val ready = !asJpeg || FileOutputStream(jpeg).use { Cr3Extractor.extractJpeg(original, it) }
                val saved = if (!ready) null else PhotoStore.saveToGallery(
                    context = app,
                    sourceFile = if (asJpeg) jpeg else original,
                    sourceFilename = file.filename,
                    displayName = if (asJpeg) jpeg.name else file.filename,
                    mimeType = if (asJpeg) "image/jpeg" else file.mimeType,
                    formatBadge = if (asJpeg) "JPG" else file.formatBadge,
                    takenEpochSec = file.mtimeEpochSec,
                )
                // it comes from the server, so it does not have to go there
                saved?.let { PhotoStore.markBackedUp(it.id, file.remotePath) }
                if (saved != null) "Saved ${saved.filename} to phone." else "Could not save ${file.filename} to phone."
            } catch (e: Exception) {
                "Could not save ${file.filename}: ${SftpClient.explain(e)}"
            } finally {
                original.delete()
                jpeg.delete()
            }
            _ui.update { it.copy(saving = false, notice = notice, previewPaths = previews(app, it.files)) }
        }
    }

    /** The best picture there is on the phone for each of [files]. */
    private fun previews(context: Context, files: List<RemoteFile>): Map<String, String> {
        val saved = PhotoStore.items.value.filter { it.remotePath.isNotEmpty() && it.thumbPath.isNotEmpty() }.associate { it.remotePath to it.thumbPath }
        return buildMap {
            for (file in files) {
                val path = file.remotePath
                val local = listOf(previewFile(context, path), thumbFile(context, path)).firstOrNull { it.length() > 64 }?.path ?: saved[path]?.takeIf { File(it).isFile }
                if (local != null) put(path, local)
            }
        }
    }

    private fun decodeAndSavePreview(source: File, dest: File): Boolean = runCatching {
        // Re-encode down to <=2048px JPEG so viewer stays crisp & memory-safe
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(source.absolutePath, bounds)
        val maxDim = maxOf(bounds.outWidth, bounds.outHeight)
        var sample = 1
        while (maxDim / sample > 2048) sample *= 2
        val opts = BitmapFactory.Options().apply { inSampleSize = sample }
        val bmp = BitmapFactory.decodeFile(source.absolutePath, opts) ?: return false
        try {
            FileOutputStream(dest).use { bmp.compress(Bitmap.CompressFormat.JPEG, 90, it) }
        } finally {
            bmp.recycle()
        }
        true
    }.getOrDefault(false)
}
