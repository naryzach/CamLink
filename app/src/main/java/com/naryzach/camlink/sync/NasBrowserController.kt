package com.naryzach.camlink.sync

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import com.naryzach.camlink.data.PhotoStore
import com.naryzach.camlink.eos.CameraWifiHub
import com.naryzach.camlink.eos.EosConnector
import com.naryzach.camlink.link.LinkBus
import com.naryzach.camlink.media.Cr3Extractor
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

data class NasUiState(
    val loading: Boolean = false,
    val loadedOnce: Boolean = false,
    val files: List<RemoteFile> = emptyList(),
    /** filename -> local cached preview/thumbnail JPEG path for fast grid & viewer rendering. */
    val previewPaths: Map<String, String> = emptyMap(),
    val openingFile: String? = null,
    val downloadProgress: Float = 0f,
    val saving: Boolean = false,
    val notice: String = "",
    val error: String = "",
)

/**
 * Browses and views photos backed up to the user's SFTP/NAS folder directly inside CamLink.
 * Uses local thumbnails from [PhotoStore] when available, and caches on-demand JPEG previews
 * (extracting embedded 6000x4000 JPEGs from Canon .CR3 files automatically via [Cr3Extractor]).
 */
object NasBrowserController {
    /** How many originals to keep for the editor. */
    private const val KEPT_ORIGINALS = 3

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _ui = MutableStateFlow(NasUiState())
    val ui: StateFlow<NasUiState> = _ui.asStateFlow()

    private fun previewDir(context: Context): File =
        File(context.applicationContext.filesDir, "nas_previews").apply { mkdirs() }

    private fun previewFileFor(context: Context, filename: String): File {
        val safe = filename.replace("/", "_").replace("\\", "_")
        return File(previewDir(context), "$safe.preview.jpg")
    }

    private fun internetFactoryIfCameraBound(context: Context): javax.net.SocketFactory? {
        val phase = CameraWifiHub.state.value.phase
        return if (phase == CameraWifiHub.PhaseState.Connected || phase == CameraWifiHub.PhaseState.Connecting) {
            EosConnector.findInternetSocketFactory(context, wifiOnly = false)
        } else null
    }

    fun refresh(context: Context) {
        val app = context.applicationContext
        SyncPrefs.init(app)
        PhotoStore.init(app)
        val cfg = SyncPrefs.current
        if (!cfg.isConfigured) {
            _ui.update { it.copy(loading = false, error = "Configure your NAS / SFTP server on the Sync tab first.") }
            return
        }
        if (_ui.value.loading) return
        _ui.update { it.copy(loading = true, error = "", notice = "") }
        scope.launch {
            val sf = internetFactoryIfCameraBound(app)
            when (val res = SftpClient.listFiles(cfg, socketFactory = sf)) {
                is SftpClient.ListResult.Ok -> {
                    if (cfg.hostFingerprint.isEmpty()) {
                        SyncPrefs.save(app, cfg.copy(hostFingerprint = res.fingerprint, remoteDir = res.remoteDir))
                    }
                    val mergedPreviews = buildPreviewIndex(app, res.files)
                    _ui.update {
                        it.copy(
                            loading = false,
                            loadedOnce = true,
                            files = res.files,
                            previewPaths = mergedPreviews,
                            error = "",
                        )
                    }
                }
                is SftpClient.ListResult.Failed -> {
                    LinkBus.log("nas list failed: ${res.reason}")
                    _ui.update { it.copy(loading = false, loadedOnce = true, error = res.reason) }
                }
            }
        }
    }

    /**
     * Ensures a viewable JPEG preview exists locally for [file] and returns its local path,
     * downloading from the NAS (and extracting the embedded JPEG for .CR3 RAW files) on first open.
     */
    suspend fun loadPreview(context: Context, file: RemoteFile): Result<String> = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        val cached = previewFileFor(app, file.filename)
        if (cached.isFile && cached.length() > 1024) {
            _ui.update { it.copy(previewPaths = it.previewPaths + (file.filename to cached.absolutePath)) }
            return@withContext Result.success(cached.absolutePath)
        }
        if (file.isVideo) {
            return@withContext Result.failure(IllegalStateException("Video previews aren't rendered inline — tap Save to phone to play it."))
        }
        val cfg = SyncPrefs.current
        if (!cfg.isConfigured) return@withContext Result.failure(IllegalStateException("NAS not configured."))

        _ui.update { it.copy(openingFile = file.filename, downloadProgress = 0f, notice = "") }
        val tmpDir = File(app.cacheDir, "nas_dl_tmp").apply { mkdirs() }
        val tmpFile = File(tmpDir, file.filename.replace("/", "_"))
        try {
            val sf = internetFactoryIfCameraBound(app)
            val dl = SftpClient.downloadFile(cfg, file.remotePath, tmpFile, socketFactory = sf) { done, total ->
                val p = if (total > 0) (done.toFloat() / total).coerceIn(0f, 1f) else 0f
                _ui.update { it.copy(downloadProgress = p) }
            }
            when (dl) {
                is SftpClient.DownloadResult.Failed -> return@withContext Result.failure(IllegalStateException(dl.reason))
                is SftpClient.DownloadResult.Ok -> {
                    val ready = if (file.extLower == "cr3") {
                        FileOutputStream(cached).use { out -> Cr3Extractor.extractJpeg(tmpFile, out) }
                    } else if (file.isJpeg || file.isHeif) {
                        decodeAndSavePreview(tmpFile, cached)
                    } else {
                        false
                    }
                    if (!ready || !cached.isFile || cached.length() < 1024) {
                        cached.delete()
                        return@withContext Result.failure(IllegalStateException("Could not decode preview for ${file.filename}."))
                    }
                    _ui.update { it.copy(previewPaths = it.previewPaths + (file.filename to cached.absolutePath)) }
                    Result.success(cached.absolutePath)
                }
            }
        } finally {
            tmpFile.delete()
            _ui.update { it.copy(openingFile = null, downloadProgress = 0f) }
        }
    }

    /** Fetches the untouched original of [file] for the photo editor. The last few stay in the cache, so that opening one of them again is quick. */
    suspend fun fetchOriginal(context: Context, file: RemoteFile): Result<File> = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        val dir = File(app.cacheDir, "nas_originals").apply { mkdirs() }
        val local = File(dir, "${file.sizeBytes}_" + file.filename.replace("/", "_").replace("\\", "_"))
        if (local.isFile && local.length() == file.sizeBytes) {
            local.setLastModified(System.currentTimeMillis())
            return@withContext Result.success(local)
        }
        val cfg = SyncPrefs.current
        if (!cfg.isConfigured) return@withContext Result.failure(IllegalStateException("NAS not configured."))
        if (_ui.value.saving) return@withContext Result.failure(IllegalStateException("Another download is still running."))
        _ui.update { it.copy(saving = true, downloadProgress = 0f, notice = "") }
        val part = File(local.path + ".part")
        try {
            dir.listFiles().orEmpty().sortedByDescending { it.lastModified() }.drop(KEPT_ORIGINALS - 1).forEach { it.delete() }
            val dl = SftpClient.downloadFile(cfg, file.remotePath, part, socketFactory = internetFactoryIfCameraBound(app)) { done, total ->
                val p = if (total > 0) (done.toFloat() / total).coerceIn(0f, 1f) else 0f
                _ui.update { it.copy(downloadProgress = p) }
            }
            when (dl) {
                is SftpClient.DownloadResult.Failed -> Result.failure(IllegalStateException(dl.reason))
                is SftpClient.DownloadResult.Ok -> if (part.renameTo(local)) Result.success(local) else Result.failure(IllegalStateException("The phone's storage is full."))
            }
        } finally {
            part.delete()
            _ui.update { it.copy(saving = false, downloadProgress = 0f) }
        }
    }

    /** Says something about the last action, where the outcome of saving is shown. */
    fun tell(notice: String) = _ui.update { it.copy(notice = notice) }

    /** Downloads [file] from the NAS and saves it to the phone's gallery/Downloads (JPEG extracted or original). */
    fun saveToPhone(context: Context, file: RemoteFile, convertRawToJpeg: Boolean) {
        if (_ui.value.saving) return
        val app = context.applicationContext
        val cfg = SyncPrefs.current
        if (!cfg.isConfigured) return
        _ui.update { it.copy(saving = true, downloadProgress = 0f, notice = "Downloading ${file.filename} from NAS…") }
        scope.launch {
            val tmpDir = File(app.cacheDir, "nas_save_tmp").apply { mkdirs() }
            val rawTmp = File(tmpDir, file.filename.replace("/", "_"))
            val jpgTmp = File(tmpDir, file.filename.substringBeforeLast('.') + ".JPG")
            try {
                val sf = internetFactoryIfCameraBound(app)
                val dl = SftpClient.downloadFile(cfg, file.remotePath, rawTmp, socketFactory = sf) { done, total ->
                    val p = if (total > 0) (done.toFloat() / total).coerceIn(0f, 1f) else 0f
                    _ui.update { it.copy(downloadProgress = p) }
                }
                when (dl) {
                    is SftpClient.DownloadResult.Failed -> {
                        _ui.update { it.copy(saving = false, notice = "Download failed: ${dl.reason}") }
                    }
                    is SftpClient.DownloadResult.Ok -> {
                        val saved = if (file.extLower == "cr3" && convertRawToJpeg) {
                            val ok = FileOutputStream(jpgTmp).use { out -> Cr3Extractor.extractJpeg(rawTmp, out) }
                            if (ok) {
                                // Also populate preview cache for instant viewing later
                                runCatching { jpgTmp.copyTo(previewFileFor(app, file.filename), overwrite = true) }
                                PhotoStore.saveToGallery(
                                    context = app,
                                    sourceFile = jpgTmp,
                                    sourceFilename = file.filename,
                                    displayName = jpgTmp.name,
                                    mimeType = "image/jpeg",
                                    formatBadge = "JPG",
                                    takenEpochSec = file.mtimeEpochSec,
                                )
                            } else null
                        } else {
                            PhotoStore.saveToGallery(
                                context = app,
                                sourceFile = rawTmp,
                                sourceFilename = file.filename,
                                displayName = file.filename,
                                mimeType = file.mimeType,
                                formatBadge = file.formatBadge,
                                takenEpochSec = file.mtimeEpochSec,
                            )
                        }
                        if (saved != null) {
                            PhotoStore.markBackedUp(saved.id, file.remotePath)
                            val updatedPreviews = buildPreviewIndex(app, _ui.value.files)
                            _ui.update {
                                it.copy(
                                    saving = false,
                                    previewPaths = updatedPreviews,
                                    notice = "Saved ${saved.filename} to phone.",
                                )
                            }
                        } else {
                            _ui.update { it.copy(saving = false, notice = "Could not save ${file.filename} to phone.") }
                        }
                    }
                }
            } finally {
                rawTmp.delete()
                jpgTmp.delete()
            }
        }
    }

    private fun buildPreviewIndex(context: Context, remoteFiles: List<RemoteFile>): Map<String, String> {
        val localThumbs = PhotoStore.items.value
            .filter { it.thumbPath.isNotEmpty() && File(it.thumbPath).isFile }
            .associateBy({ it.filename.lowercase() }, { it.thumbPath })
        val out = mutableMapOf<String, String>()
        for (rf in remoteFiles) {
            val cached = previewFileFor(context, rf.filename)
            when {
                cached.isFile && cached.length() > 1024 -> out[rf.filename] = cached.absolutePath
                else -> localThumbs[rf.filename.lowercase()]?.let { out[rf.filename] = it }
            }
        }
        return out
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
