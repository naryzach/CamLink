package com.naryzach.camlink.sync

import android.content.Context
import android.net.Uri
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.naryzach.camlink.data.PhotoStore
import com.naryzach.camlink.eos.CameraWifiHub
import com.naryzach.camlink.eos.EosConnector
import com.naryzach.camlink.link.LinkBus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.File
import java.io.FileInputStream
import java.util.concurrent.TimeUnit

data class SyncUiState(
    val running: Boolean = false,
    val testing: Boolean = false,
    val currentFile: String = "",
    val doneCount: Int = 0,
    val totalCount: Int = 0,
    val bytesDone: Long = 0L,
    val bytesTotal: Long = 0L,
    val statusMessage: String = "",
    val isError: Boolean = false,
)

/** Runs SFTP connection tests, on-demand uploads, live dual-network uploads, and WorkManager background auto-sync. */
object SyncController {
    private const val WORK_NAME = "camlink_photo_sync"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var job: Job? = null

    private val _ui = MutableStateFlow(SyncUiState())
    val ui: StateFlow<SyncUiState> = _ui.asStateFlow()

    fun testConnection(context: Context, config: SftpConfig) {
        if (_ui.value.testing || _ui.value.running) return
        val app = context.applicationContext
        _ui.update { it.copy(testing = true, statusMessage = "Connecting to ${config.host}:${config.port}…", isError = false) }
        scope.launch {
            val sf = internetFactoryIfCameraBound(app, wifiOnly = false)
            val res = SftpClient.testConnection(config, socketFactory = sf)
            when (res) {
                is SftpClient.TestResult.Ok -> {
                    SyncPrefs.save(app, config.copy(hostFingerprint = res.fingerprint, remoteDir = res.remoteDir))
                    val msg = "Connected! Folder ${res.remoteDir} ready (${res.fileCount} files). Host key pinned."
                    LinkBus.log("sync: $msg")
                    _ui.update { it.copy(testing = false, statusMessage = msg, isError = false) }
                    NasBrowserController.refresh(app)
                }
                is SftpClient.TestResult.Failed -> {
                    LinkBus.log("sync test failed: ${res.reason}")
                    _ui.update { it.copy(testing = false, statusMessage = res.reason, isError = true) }
                }
            }
        }
    }

    fun syncNow(context: Context) {
        if (_ui.value.running) return
        val app = context.applicationContext
        job = scope.launch { runSyncPass(app, forceCellular = true) }
    }

    /**
     * Tries to upload pending items immediately over an active internet/VPN network (e.g. cellular/Tailscale while
     * shooting on camera Wi-Fi), and always schedules WorkManager fallback if offline or wifiOnly waits for home Wi-Fi.
     */
    fun tryImmediateUpload(context: Context) {
        val app = context.applicationContext
        SyncPrefs.init(app)
        val cfg = SyncPrefs.current
        if (!cfg.isConfigured) return
        val sf = EosConnector.findInternetSocketFactory(app, wifiOnly = cfg.wifiOnly)
        if (sf != null && !_ui.value.running) {
            job = scope.launch {
                val ok = runSyncPass(app, forceCellular = !cfg.wifiOnly)
                if (!ok) scheduleAutoSync(app, force = true)
            }
        } else {
            scheduleAutoSync(app, force = true)
        }
    }

    fun scheduleAutoSync(context: Context, force: Boolean = false) {
        val app = context.applicationContext
        SyncPrefs.init(app)
        val cfg = SyncPrefs.current
        if (!cfg.isConfigured) return
        if (!force && !cfg.autoSync && !cfg.autoBackupWhileShooting) return
        val constraints = Constraints.Builder()
            .setRequiredNetworkType(if (cfg.wifiOnly) NetworkType.UNMETERED else NetworkType.CONNECTED)
            .build()
        val req = OneTimeWorkRequestBuilder<PhotoSyncWorker>()
            .setConstraints(constraints)
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
            .build()
        WorkManager.getInstance(app).enqueueUniqueWork(WORK_NAME, ExistingWorkPolicy.REPLACE, req)
        LinkBus.log("sync: scheduled background SFTP backup (wifiOnly=${cfg.wifiOnly})")
    }

    private fun internetFactoryIfCameraBound(context: Context, wifiOnly: Boolean): javax.net.SocketFactory? {
        val cameraActive = CameraWifiHub.state.value.phase == CameraWifiHub.PhaseState.Connected ||
            CameraWifiHub.state.value.phase == CameraWifiHub.PhaseState.Connecting
        return if (cameraActive) EosConnector.findInternetSocketFactory(context, wifiOnly = wifiOnly) else null
    }

    /** Uploads all un-backed-up photos (both gallery downloads and staged full-quality originals). */
    fun runSyncPass(context: Context, forceCellular: Boolean = false): Boolean {
        val app = context.applicationContext
        SyncPrefs.init(app)
        PhotoStore.init(app)
        val cfg = SyncPrefs.current
        if (!cfg.isConfigured) {
            _ui.update { it.copy(running = false, statusMessage = "Configure your SFTP server first.", isError = true) }
            return false
        }
        val pending = PhotoStore.items.value.filter { !it.isBackedUp && it.hasLocalSource }
        if (pending.isEmpty()) {
            val msg = "All photos are already backed up."
            SyncPrefs.recordSyncResult(app, msg)
            _ui.update { it.copy(running = false, statusMessage = msg, isError = false) }
            return true
        }

        val cameraActive = CameraWifiHub.state.value.phase == CameraWifiHub.PhaseState.Connected
        val socketFactory = if (cameraActive) {
            EosConnector.findInternetSocketFactory(app, wifiOnly = !forceCellular && cfg.wifiOnly)
                ?: run {
                    val msg = "Queued ${pending.size} photo(s) — will upload once back on ${if (cfg.wifiOnly) "Wi-Fi" else "internet"}."
                    _ui.update { it.copy(running = false, statusMessage = msg, isError = false) }
                    return false
                }
        } else null

        _ui.value = SyncUiState(running = true, totalCount = pending.size, statusMessage = "Backing up ${pending.size} photo(s)…")
        var uploaded = 0
        var failed = 0
        var lastError = ""
        var activeConfig = cfg

        pending.forEachIndexed { idx, photo ->
            _ui.update {
                it.copy(
                    currentFile = photo.filename,
                    doneCount = idx,
                    bytesDone = 0L,
                    bytesTotal = photo.sizeBytes,
                    statusMessage = "Uploading ${photo.filename} (${idx + 1}/${pending.size})…",
                )
            }
            val stream = openSourceStream(app, photo)
            if (stream == null) {
                failed++
                lastError = "Local file missing for ${photo.filename}"
                LinkBus.log("sync: $lastError")
                return@forEachIndexed
            }
            val result = stream.use { input ->
                SftpClient.uploadStream(activeConfig, photo.filename, input, photo.sizeBytes, socketFactory = socketFactory) { done, total ->
                    _ui.update { it.copy(bytesDone = done, bytesTotal = total) }
                }
            }
            when (result) {
                is SftpClient.UploadResult.Ok -> {
                    if (activeConfig.hostFingerprint.isEmpty()) {
                        activeConfig = activeConfig.copy(hostFingerprint = result.fingerprint)
                        SyncPrefs.save(app, activeConfig)
                    }
                    PhotoStore.markBackedUp(photo.id, result.remotePath)
                    uploaded++
                    LinkBus.log("sync: uploaded ${photo.filename} -> ${result.remotePath}")
                }
                is SftpClient.UploadResult.Failed -> {
                    failed++
                    lastError = result.reason
                    LinkBus.log("sync: failed ${photo.filename}: ${result.reason}")
                }
            }
        }

        val summary = when {
            failed == 0 -> "Backed up $uploaded ${if (uploaded == 1) "file" else "files"} to ${activeConfig.host}"
            uploaded == 0 -> "Backup failed: $lastError"
            else -> "Backed up $uploaded, failed $failed ($lastError)"
        }
        SyncPrefs.recordSyncResult(app, summary)
        if (uploaded > 0) NasBrowserController.refresh(app)
        _ui.value = SyncUiState(
            running = false,
            doneCount = uploaded,
            totalCount = pending.size,
            statusMessage = summary,
            isError = failed > 0,
        )
        return failed == 0
    }

    private fun openSourceStream(context: Context, photo: com.naryzach.camlink.data.SavedPhoto): java.io.InputStream? {
        if (photo.stagedPath.isNotEmpty()) {
            val f = File(photo.stagedPath)
            if (f.isFile) return runCatching { FileInputStream(f) }.getOrNull()
        }
        if (photo.contentUri.isNotEmpty()) {
            return runCatching { context.contentResolver.openInputStream(Uri.parse(photo.contentUri)) }.getOrNull()
        }
        return null
    }
}

class PhotoSyncWorker(appContext: Context, params: WorkerParameters) : CoroutineWorker(appContext, params) {
    override suspend fun doWork(): Result {
        val ok = SyncController.runSyncPass(applicationContext)
        return if (ok) Result.success() else Result.retry()
    }
}
