package com.naryzach.camlink.eos

import android.content.Context
import com.naryzach.camlink.data.CameraPrefs
import com.naryzach.camlink.data.PhotoStore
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
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.ConcurrentHashMap

/** Controls browsing, thumbnail loading, and downloading photos from the camera over the shared [CameraWifiHub] session. */
object PhotosController {
    enum class Phase { Idle, Connecting, Ready, Failed }

    data class DownloadProgress(
        val currentName: String,
        val index: Int,
        val total: Int,
        val bytesDone: Long,
        val bytesTotal: Long,
    )

    data class UiState(
        val phase: Phase = Phase.Idle,
        val message: String = "",
        val model: String = "",
        val storages: List<CameraStorage> = emptyList(),
        val selectedStorageId: Int = 0,
        val items: List<CameraMediaItem> = emptyList(),
        /** Maps object handle -> cached JPEG file path for grid thumbnails. */
        val thumbPaths: Map<Int, String> = emptyMap(),
        val download: DownloadProgress? = null,
        val notice: String = "",
        val connectMode: CameraWifiHub.ConnectMode = CameraWifiHub.ConnectMode.Auto,
        val connectingSinceMs: Long = 0L,
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var appContext: Context? = null
    private var active = false
    private var loadedForSession = false

    /** The user left the Photos tab while a download was running: disconnect once it has finished. */
    @Volatile
    private var leaveWhenDone = false
    private val thumbRequested = ConcurrentHashMap.newKeySet<Int>()

    private val _ui = MutableStateFlow(UiState())
    val ui: StateFlow<UiState> = _ui.asStateFlow()

    init {
        scope.launch {
            CameraWifiHub.state.collect { hub ->
                if (!active) return@collect
                when (hub.phase) {
                    CameraWifiHub.PhaseState.Idle -> {
                        loadedForSession = false
                        _ui.value = UiState()
                    }
                    CameraWifiHub.PhaseState.Connecting -> {
                        loadedForSession = false
                        _ui.update {
                            it.copy(
                                phase = Phase.Connecting,
                                message = hub.message.ifEmpty { "Connecting to camera…" },
                                connectMode = hub.connectMode,
                                connectingSinceMs = hub.connectingSinceMs,
                            )
                        }
                    }
                    CameraWifiHub.PhaseState.Failed -> {
                        loadedForSession = false
                        _ui.update {
                            it.copy(
                                phase = Phase.Failed,
                                message = hub.message,
                                download = null,
                                connectMode = hub.connectMode,
                            )
                        }
                        // the download we were waiting for is not coming
                        if (leaveWhenDone) disconnect()
                    }
                    CameraWifiHub.PhaseState.Connected -> {
                        if (!loadedForSession) {
                            loadedForSession = true
                            _ui.update { it.copy(phase = Phase.Connecting, message = "Reading memory cards…", model = hub.model) }
                            CameraWifiHub.enqueue { cam -> loadInitialCards(cam) }
                        }
                    }
                }
            }
        }
        // Prepend any photo taken while connected so the grid stays live without full card reloads!
        scope.launch {
            CameraWifiHub.newPhotos.collect { item ->
                if (!active || _ui.value.phase != Phase.Ready) return@collect
                val sid = _ui.value.selectedStorageId
                if (item.storageId == 0 || item.storageId == sid) {
                    _ui.update { state ->
                        if (state.items.any { it.handle == item.handle }) state
                        else state.copy(items = listOf(item) + state.items)
                    }
                }
            }
        }
    }

    private fun log(line: String) = LinkBus.log("photos: $line")

    fun connect(context: Context) {
        val app = context.applicationContext
        appContext = app
        active = true
        thumbRequested.clear()
        if (CameraWifiHub.state.value.phase == CameraWifiHub.PhaseState.Connected && _ui.value.items.isNotEmpty()) {
            // Instant reuse of already-loaded card list!
            loadedForSession = true
            _ui.update { it.copy(phase = Phase.Ready, message = "") }
            CameraWifiHub.acquire(app, CameraWifiHub.Consumer.Photos)
            return
        }
        loadedForSession = false
        _ui.value = UiState(phase = Phase.Connecting, message = "Connecting to camera…")
        CameraWifiHub.acquire(app, CameraWifiHub.Consumer.Photos)
    }

    fun retry(context: Context) {
        val app = context.applicationContext
        appContext = app
        active = true
        loadedForSession = false
        thumbRequested.clear()
        _ui.value = UiState(phase = Phase.Connecting, message = "Waking camera Wi-Fi…", connectingSinceMs = System.currentTimeMillis())
        CameraWifiHub.retry(app, CameraWifiHub.Consumer.Photos)
    }

    fun connectViaEosUtility(context: Context, ssid: String, password: String) {
        val app = context.applicationContext
        appContext = app
        active = true
        loadedForSession = false
        thumbRequested.clear()
        _ui.value = UiState(
            phase = Phase.Connecting,
            message = "Joining $ssid…",
            connectMode = CameraWifiHub.ConnectMode.DirectWifi,
            connectingSinceMs = System.currentTimeMillis(),
        )
        CameraWifiHub.connectViaEosUtility(app, CameraWifiHub.Consumer.Photos, ssid, password)
    }

    fun connectOnCurrentWifi(context: Context) {
        val app = context.applicationContext
        appContext = app
        active = true
        loadedForSession = false
        thumbRequested.clear()
        _ui.value = UiState(
            phase = Phase.Connecting,
            message = "Looking for camera on current Wi-Fi…",
            connectMode = CameraWifiHub.ConnectMode.CurrentWifi,
            connectingSinceMs = System.currentTimeMillis(),
        )
        CameraWifiHub.connectOnCurrentWifi(app, CameraWifiHub.Consumer.Photos)
    }

    /**
     * The user left the Photos tab: let go of the camera so it can sleep (or finish switching off). A download that is running is finished
     * first. Live View keeps its own hold on the connection, so it is not affected.
     */
    fun leave() {
        if (!active) return
        if (_ui.value.download != null) leaveWhenDone = true else disconnect()
    }

    /** The user is on the Photos tab (again). */
    fun stay() {
        leaveWhenDone = false
    }

    fun disconnect() {
        active = false
        leaveWhenDone = false
        loadedForSession = false
        thumbRequested.clear()
        CameraWifiHub.clearLowPriority()
        CameraWifiHub.release(CameraWifiHub.Consumer.Photos)
        _ui.value = UiState()
    }

    fun selectStorage(storageId: Int) {
        if (storageId == _ui.value.selectedStorageId) return
        _ui.update { it.copy(selectedStorageId = storageId, items = emptyList(), notice = "Loading card…") }
        thumbRequested.clear()
        CameraWifiHub.clearLowPriority()
        CameraWifiHub.enqueue { cam -> loadStorage(cam, storageId) }
    }

    fun refresh() {
        val sid = _ui.value.selectedStorageId
        if (sid == 0) return
        _ui.update { it.copy(notice = "Refreshing…") }
        CameraWifiHub.enqueue { cam -> loadStorage(cam, sid) }
    }

    fun requestThumbnail(context: Context, item: CameraMediaItem) {
        if (item.handle in _ui.value.thumbPaths) return
        val cached = thumbFile(context, item)
        if (cached.isFile && cached.length() > 64) {
            _ui.update { it.copy(thumbPaths = it.thumbPaths + (item.handle to cached.absolutePath)) }
            return
        }
        if (thumbRequested.add(item.handle)) {
            val app = context.applicationContext
            CameraWifiHub.enqueueLowPriority { cam -> fetchThumb(app, cam, item) }
        }
    }

    fun download(context: Context, items: List<CameraMediaItem>, mode: String = CameraPrefs.current.downloadMode) {
        if (items.isEmpty()) return
        val app = context.applicationContext
        // busy from now, not from when the camera gets to it: leaving the tab in between must not drop the download
        _ui.update { it.copy(download = DownloadProgress(items.first().filename, 1, items.size, 0L, items.first().sizeBytes), notice = "") }
        CameraWifiHub.enqueue { cam -> runDownloads(app, cam, items, mode) }
    }

    fun deleteFromCamera(item: CameraMediaItem) {
        CameraWifiHub.enqueue { cam ->
            val ok = cam.deleteObject(item.handle)
            if (ok) {
                _ui.update { it.copy(items = it.items.filterNot { m -> m.handle == item.handle }, notice = "Deleted ${item.filename} from camera") }
            } else {
                _ui.update { it.copy(notice = "Could not delete ${item.filename}") }
            }
        }
    }

    private fun loadInitialCards(camera: EosCamera) {
        val storages = camera.listStorages()
        if (storages.isEmpty()) {
            _ui.update { it.copy(phase = Phase.Failed, message = "No memory card found in the camera.") }
            return
        }
        val firstId = storages.first().id
        _ui.update { it.copy(phase = Phase.Ready, message = "", storages = storages, selectedStorageId = firstId, notice = "Loading photos…") }
        loadStorage(camera, firstId)
    }

    private fun loadStorage(camera: EosCamera, storageId: Int) {
        val items = camera.listMedia(storageId)
        log("loaded ${items.size} media items from card 0x%x".format(storageId))
        val cachedMap = mutableMapOf<Int, String>()
        val ctx = appContext
        if (ctx != null) {
            for (item in items.take(150)) {
                val f = thumbFile(ctx, item)
                if (f.isFile && f.length() > 64) cachedMap[item.handle] = f.absolutePath
            }
        }
        _ui.update {
            it.copy(
                selectedStorageId = storageId,
                items = items,
                thumbPaths = it.thumbPaths + cachedMap,
                notice = "",
            )
        }
    }

    private fun fetchThumb(context: Context, camera: EosCamera, item: CameraMediaItem) {
        val f = thumbFile(context, item)
        if (!f.isFile || f.length() <= 64) {
            val jpg = camera.getThumbnail(item.handle) ?: return
            runCatching { f.writeBytes(jpg) }
        }
        if (f.isFile && f.length() > 64) {
            _ui.update { it.copy(thumbPaths = it.thumbPaths + (item.handle to f.absolutePath)) }
        }
    }

    private fun runDownloads(context: Context, camera: EosCamera, items: List<CameraMediaItem>, mode: String) {
        val tmpDir = File(context.cacheDir, "dl_tmp").apply { mkdirs() }
        var savedCount = 0
        var failedCount = 0
        items.forEachIndexed { idx, item ->
            _ui.update {
                it.copy(
                    download = DownloadProgress(item.filename, idx + 1, items.size, 0L, item.sizeBytes),
                    notice = "",
                )
            }
            val tmpFile = File(tmpDir, item.filename)
            val ok = try {
                FileOutputStream(tmpFile).use { fos ->
                    camera.downloadObject(item.handle, item.sizeBytes, fos) { done, total ->
                        _ui.update { s -> s.copy(download = DownloadProgress(item.filename, idx + 1, items.size, done, total)) }
                    }
                }
            } catch (e: Exception) {
                log("download ${item.filename} threw: ${e.message}")
                false
            }
            if (!ok || !tmpFile.isFile) {
                tmpFile.delete()
                failedCount++
                return@forEachIndexed
            }

            val cachedThumb = thumbFile(context, item).takeIf { it.isFile }?.readBytes()
            try {
                if (item.kind == MediaKind.Raw && item.filename.uppercase().endsWith(".CR3")) {
                    val baseName = item.filename.substringBeforeLast('.')
                    val wantJpeg = mode == "jpeg" || mode == "both"
                    val wantRaw = mode == "raw" || mode == "both"
                    var itemSaved = false
                    if (wantJpeg) {
                        val jpgTmp = File(tmpDir, "$baseName.JPG")
                        val extracted = FileOutputStream(jpgTmp).use { Cr3Extractor.extractJpeg(tmpFile, it) }
                        if (extracted && jpgTmp.length() > 1024) {
                            val saved = PhotoStore.saveToGallery(
                                context, jpgTmp, item.filename, "$baseName.JPG", "image/jpeg", "JPG", item.epochSeconds, cachedThumb,
                            )
                            if (saved != null) itemSaved = true
                            log("CR3->JPEG ${item.filename}: ${jpgTmp.length()} B -> ${saved?.contentUri}")
                        } else {
                            log("CR3->JPEG failed for ${item.filename}; saving RAW fallback")
                            val saved = PhotoStore.saveToGallery(
                                context, tmpFile, item.filename, item.filename, "application/octet-stream", "RAW", item.epochSeconds, cachedThumb,
                            )
                            if (saved != null) itemSaved = true
                        }
                        jpgTmp.delete()
                    }
                    if (wantRaw) {
                        val saved = PhotoStore.saveToGallery(
                            context, tmpFile, item.filename, item.filename, "application/octet-stream", "RAW", item.epochSeconds, cachedThumb,
                        )
                        if (saved != null) itemSaved = true
                        log("saved original RAW ${item.filename}: ${tmpFile.length()} B -> ${saved?.contentUri}")
                    }
                    if (itemSaved) savedCount++ else failedCount++
                } else {
                    val mime = when (item.kind) {
                        MediaKind.Jpeg -> "image/jpeg"
                        MediaKind.Heif -> "image/heif"
                        MediaKind.Video -> "video/mp4"
                        else -> "application/octet-stream"
                    }
                    val saved = PhotoStore.saveToGallery(
                        context, tmpFile, item.filename, item.filename, mime, item.kind.badge, item.epochSeconds, cachedThumb,
                    )
                    if (saved != null) savedCount++ else failedCount++
                }
            } finally {
                tmpFile.delete()
            }
        }
        val msg = when {
            failedCount == 0 -> "Saved $savedCount ${if (savedCount == 1) "photo" else "photos"} to phone"
            savedCount == 0 -> "Download failed ($failedCount)"
            else -> "Saved $savedCount, failed $failedCount"
        }
        _ui.update { it.copy(download = null, notice = msg) }
        log("download batch done: $msg")
        if (savedCount > 0) com.naryzach.camlink.sync.SyncController.scheduleAutoSync(context)
        // not from here: this runs on the camera session that disconnecting closes
        if (leaveWhenDone) scope.launch { if (leaveWhenDone) disconnect() }
    }

    internal fun thumbFile(context: Context, item: CameraMediaItem): File {
        val dir = File(context.applicationContext.cacheDir, "cam_thumbs").apply { mkdirs() }
        return File(dir, "${item.storageId}_${item.handle}.jpg")
    }
}
