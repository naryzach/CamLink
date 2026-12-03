package com.naryzach.camlink.sync

import android.content.Context
import com.naryzach.camlink.data.PhotoStore
import com.naryzach.camlink.eos.CameraMediaItem
import com.naryzach.camlink.eos.CameraWifiHub
import com.naryzach.camlink.eos.EosCamera
import com.naryzach.camlink.eos.MediaKind
import com.naryzach.camlink.link.LinkBus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.ConcurrentHashMap

data class AutoBackupUiState(
    val liveWatching: Boolean = false,
    val pulling: Boolean = false,
    val currentFile: String = "",
    val doneCount: Int = 0,
    val totalCount: Int = 0,
    val bytesDone: Long = 0L,
    val bytesTotal: Long = 0L,
    val sessionCount: Int = 0,
    val statusMessage: String = "",
)

/**
 * Pulls untouched full-quality originals (.CR3, .JPG, .HIF, .MP4) straight from the camera over 5 GHz Wi-Fi
 * and queues/uploads them to the user's SFTP server:
 * 1. Automatically as you shoot (listening to EOS ObjectAdded events on the shared [CameraWifiHub]).
 * 2. On-demand full-card catch-up ("Back up entire card in full quality"), skipping anything already backed up.
 */
object AutoBackupController {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var appContext: Context? = null
    private val inflightHandles = ConcurrentHashMap.newKeySet<Int>()

    @Volatile
    private var cardBackupCancel = false

    private val _ui = MutableStateFlow(AutoBackupUiState())
    val ui: StateFlow<AutoBackupUiState> = _ui.asStateFlow()

    init {
        // React immediately whenever the camera emits a newly captured photo/video over PTP/IP
        scope.launch {
            CameraWifiHub.newPhotos.collect { item ->
                val ctx = appContext ?: return@collect
                if (!SyncPrefs.current.autoBackupWhileShooting) return@collect
                if (PhotoStore.isFullQualityTracked(item.filename)) return@collect
                if (!inflightHandles.add(item.handle)) return@collect
                LinkBus.log("autobackup: queueing new full-quality shot ${item.filename}")
                CameraWifiHub.enqueue { cam ->
                    try {
                        pullOneOriginal(ctx, cam, item, 1, 1)
                        _ui.update { it.copy(pulling = false, sessionCount = it.sessionCount + 1, statusMessage = "Pulled ${item.filename} (full quality)") }
                        SyncController.tryImmediateUpload(ctx)
                    } finally {
                        inflightHandles.remove(item.handle)
                    }
                }
            }
        }
    }

    /** Turns live "auto-backup while shooting" ON or OFF and persists the setting. */
    fun setLiveAutoBackup(context: Context, enabled: Boolean) {
        val app = context.applicationContext
        appContext = app
        SyncPrefs.update(app) { it.copy(autoBackupWhileShooting = enabled) }
        if (enabled) {
            _ui.update { it.copy(liveWatching = true, statusMessage = "Connecting to camera for live full-quality backup…") }
            CameraWifiHub.acquire(app, CameraWifiHub.Consumer.AutoBackup)
        } else {
            cardBackupCancel = true
            _ui.update { it.copy(liveWatching = false, pulling = false, statusMessage = "") }
            CameraWifiHub.release(CameraWifiHub.Consumer.AutoBackup)
        }
    }

    /** Restores live watching on app start if the user left it enabled. */
    fun init(context: Context) {
        val app = context.applicationContext
        appContext = app
        if (SyncPrefs.current.autoBackupWhileShooting) {
            _ui.update { it.copy(liveWatching = true, statusMessage = "Live full-quality backup enabled") }
        }
    }

    /** Pulls every un-backed-up original file from all cards in the camera in full quality and backs them up via SFTP. */
    fun backupEntireCard(context: Context) {
        val app = context.applicationContext
        appContext = app
        if (_ui.value.pulling) return
        if (!SyncPrefs.current.isConfigured) {
            _ui.update { it.copy(statusMessage = "Configure your SFTP server first.") }
            return
        }
        cardBackupCancel = false
        val keepAliveAfter = SyncPrefs.current.autoBackupWhileShooting
        _ui.update { it.copy(pulling = true, doneCount = 0, totalCount = 0, statusMessage = "Connecting to camera to scan cards…") }
        CameraWifiHub.acquire(app, CameraWifiHub.Consumer.AutoBackup)
        CameraWifiHub.enqueue { cam ->
            try {
                // Also inspect the NAS folder (if reachable) so reinstalls never re-upload files already on the NAS
                val cfg = SyncPrefs.current
                val remoteNames: Set<String> = runCatching {
                    val sf = com.naryzach.camlink.eos.EosConnector.findInternetSocketFactory(app, wifiOnly = false)
                    when (val listed = SftpClient.listFiles(cfg, socketFactory = sf)) {
                        is SftpClient.ListResult.Ok -> listed.files.map { it.filename.lowercase() }.toSet()
                        else -> emptySet()
                    }
                }.getOrDefault(emptySet())

                val storages = cam.listStorages()
                val allItems = storages.flatMap { s -> cam.listMedia(s.id) }
                val missing = allItems.filter { item ->
                    !PhotoStore.isFullQualityTracked(item.filename) &&
                        item.filename.lowercase() !in remoteNames
                }
                if (missing.isEmpty()) {
                    _ui.update { it.copy(pulling = false, statusMessage = "Everything on the camera (${allItems.size} files) is already on your NAS or queued.") }
                    return@enqueue
                }
                LinkBus.log("autobackup: full-card backup starting (${missing.size} of ${allItems.size} files)")
                var pulled = 0
                for ((idx, item) in missing.withIndex()) {
                    if (cardBackupCancel) break
                    if (pullOneOriginal(app, cam, item, idx + 1, missing.size)) {
                        pulled++
                        // Kick off SFTP upload in parallel over cellular/Tailscale if available, or queue for Wi-Fi
                        if (pulled % 3 == 0 || idx == missing.lastIndex) {
                            SyncController.tryImmediateUpload(app)
                        }
                    }
                }
                val finalMsg = if (cardBackupCancel) {
                    "Stopped card backup after $pulled of ${missing.size} files."
                } else {
                    "Pulled $pulled full-quality files from camera — uploading to server."
                }
                _ui.update { it.copy(pulling = false, sessionCount = it.sessionCount + pulled, statusMessage = finalMsg) }
                SyncController.tryImmediateUpload(app)
            } catch (e: Exception) {
                LinkBus.log("autobackup card error: ${e.message}")
                _ui.update { it.copy(pulling = false, statusMessage = "Card backup interrupted: ${e.message ?: e.javaClass.simpleName}") }
            } finally {
                if (!keepAliveAfter && !SyncPrefs.current.autoBackupWhileShooting) {
                    CameraWifiHub.release(CameraWifiHub.Consumer.AutoBackup)
                }
            }
        }
    }

    fun cancelCardBackup() {
        cardBackupCancel = true
    }

    private fun pullOneOriginal(
        context: Context,
        camera: EosCamera,
        item: CameraMediaItem,
        index: Int,
        total: Int,
    ): Boolean {
        _ui.update {
            it.copy(
                pulling = true,
                currentFile = item.filename,
                doneCount = index - 1,
                totalCount = total,
                bytesDone = 0L,
                bytesTotal = item.sizeBytes,
                statusMessage = "Pulling full-quality ${item.filename} ($index/$total)…",
            )
        }
        val tmpDir = File(context.cacheDir, "backup_pull_tmp").apply { mkdirs() }
        val tmpFile = File(tmpDir, item.filename)
        val ok = try {
            FileOutputStream(tmpFile).use { fos ->
                camera.downloadObject(item.handle, item.sizeBytes, fos) { done, size ->
                    _ui.update { s -> s.copy(bytesDone = done, bytesTotal = size) }
                }
            }
        } catch (e: Exception) {
            LinkBus.log("autobackup pull ${item.filename} threw: ${e.message}")
            false
        }
        if (!ok || !tmpFile.isFile) {
            tmpFile.delete()
            return false
        }
        val thumb = runCatching { camera.getThumbnail(item.handle) }.getOrNull()
        val mime = when (item.kind) {
            MediaKind.Jpeg -> "image/jpeg"
            MediaKind.Heif -> "image/heif"
            MediaKind.Video -> "video/mp4"
            else -> "application/octet-stream"
        }
        val badge = if (item.kind == MediaKind.Raw) "RAW" else item.kind.badge
        val staged = PhotoStore.stageForBackup(context, tmpFile, item.filename, mime, badge, item.epochSeconds, thumb)
        if (staged == null) {
            tmpFile.delete()
            return false
        }
        _ui.update { it.copy(doneCount = index) }
        LinkBus.log("autobackup: staged ${item.filename} (${staged.sizeBytes} B, full quality)")
        return true
    }
}
