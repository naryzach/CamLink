package com.naryzach.camlink.eos

import android.content.Context
import android.os.SystemClock
import com.naryzach.camlink.camera.CameraBrand
import com.naryzach.camlink.camera.RemoteCamera
import com.naryzach.camlink.data.CameraPrefs
import com.naryzach.camlink.data.PhotoStore
import com.naryzach.camlink.edit.PhotoFile
import com.naryzach.camlink.edit.PhotoPicture
import com.naryzach.camlink.link.LinkBus
import com.naryzach.camlink.map.PhotoPlaces
import com.naryzach.camlink.media.Cr3Extractor
import com.naryzach.camlink.raw.PiecesSource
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
import java.io.IOException

/** Controls browsing and downloading photos from the camera over the shared [CameraWifiHub] session. */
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
        val download: DownloadProgress? = null,
        val notice: String = "",
        val connectMode: CameraWifiHub.ConnectMode = CameraWifiHub.ConnectMode.Auto,
        val connectingSinceMs: Long = 0L,
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var active = false
    private var loadedForSession = false

    /** The user left the Photos tab while a download was running: disconnect once it has finished. */
    @Volatile
    private var leaveWhenDone = false

    /** The pictures of the camera's photos. The screens say which ones they show. */
    lateinit var pictures: CameraPictures
        private set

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

    /** Called once when the app starts. */
    fun init(context: Context) {
        val app = context.applicationContext
        pictures = CameraPictures(
            PictureStore(File(app.cacheDir, "camera_pictures"), PICTURES_LIMIT), PhotoPlaces.book, shrink = PhotoPicture::shrink, log = ::log,
            isCameraWanted = { CameraWifiHub.isWaitedFor },
        )
        CameraWifiHub.whenIdle = { camera -> active && _ui.value.phase == Phase.Ready && pictures.step(camera) }
        scope.launch { File(app.cacheDir, "cam_thumbs").deleteRecursively() } // of older versions, which knew photos by the camera's number only
    }

    fun connect(context: Context) {
        val app = context.applicationContext
        active = true
        pictures.startOver()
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
        active = true
        loadedForSession = false
        pictures.startOver()
        _ui.value = UiState(phase = Phase.Connecting, message = "Waking camera Wi-Fi…", connectingSinceMs = System.currentTimeMillis())
        CameraWifiHub.retry(app, CameraWifiHub.Consumer.Photos)
    }

    fun connectViaEosUtility(context: Context, ssid: String, password: String) {
        val app = context.applicationContext
        active = true
        loadedForSession = false
        pictures.startOver()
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
        active = true
        loadedForSession = false
        pictures.startOver()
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
        CameraWifiHub.release(CameraWifiHub.Consumer.Photos)
        _ui.value = UiState()
    }

    fun selectStorage(storageId: Int) {
        if (storageId == _ui.value.selectedStorageId) return
        _ui.update { it.copy(selectedStorageId = storageId, items = emptyList(), notice = "Loading card…") }
        CameraWifiHub.enqueue { cam -> loadStorage(cam, storageId) }
    }

    fun refresh() {
        val sid = _ui.value.selectedStorageId
        if (sid == 0) return
        _ui.update { it.copy(notice = "Refreshing…") }
        pictures.startOver()
        CameraWifiHub.enqueue { cam -> loadStorage(cam, sid) }
    }

    private fun findPlace(camera: RemoteCamera, item: CameraMediaItem) =
        PhotoPlaces.look(item.filename, item.sizeBytes) { PiecesSource(item.sizeBytes) { offset, count -> camera.read(item, offset, count) } }

    /** Finds out where all of [items] were taken, the first ones first, for as long as it is not canceled. [onLeft] hears how many are still to come. */
    suspend fun findPlaces(items: List<CameraMediaItem>, onLeft: (Int) -> Unit) {
        val missing = items.filter { PhotoPlaces.isMissing(it.filename, it.sizeBytes) }
        var left = missing.size
        onLeft(left)
        // a few at a time: they are quick, and the camera is there for others in between
        for (some in missing.chunked(8)) {
            try {
                CameraWifiHub.run { cam -> some.forEach { findPlace(cam, it) } }
            } catch (e: IOException) {
                log("stopped looking for places: ${e.message}")
                break
            }
            left -= some.size
            onLeft(left)
        }
        onLeft(0)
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
            val ok = cam.delete(item)
            if (ok) {
                _ui.update { it.copy(items = it.items.filterNot { m -> m.handle == item.handle }, notice = "Deleted ${item.filename} from camera") }
            } else {
                _ui.update { it.copy(notice = "Could not delete ${item.filename}") }
            }
        }
    }

    private fun loadInitialCards(camera: RemoteCamera) {
        // right after it was woken up the camera may still be reading its card
        val storages = askUntil({ it.isNotEmpty() }) { camera.listStorages() }
        if (storages.isEmpty()) {
            _ui.update { it.copy(phase = Phase.Failed, message = "No memory card found in the camera.") }
            return
        }
        // after a lost connection the same card as before
        val card = (storages.firstOrNull { it.id == _ui.value.selectedStorageId } ?: storages.first()).id
        _ui.update { it.copy(phase = Phase.Ready, message = "", storages = storages, selectedStorageId = card, notice = "Loading photos…") }
        loadStorage(camera, card)
    }

    /** Asks the camera up to three times, with a break in between, until the answer is [good]. */
    private fun <T> askUntil(good: (T) -> Boolean, ask: () -> T): T {
        repeat(2) {
            ask().let { if (good(it)) return it }
            Thread.sleep(1_000)
        }
        return ask()
    }

    private fun loadStorage(camera: RemoteCamera, storageId: Int) {
        val items = askUntil({ it != null }) { camera.readMedia(storageId) }
        if (items == null) {
            log("the camera did not list card 0x%x".format(storageId))
            _ui.update { it.copy(notice = "The camera did not say what is on its card. Refresh to ask again.") }
            return
        }
        log("loaded ${items.size} media items from card 0x%x".format(storageId))
        _ui.update { it.copy(selectedStorageId = storageId, items = items, notice = "") }
    }

    /**
     * To be called between two parts of a file that is copied from the camera: whoever looks at other photos meanwhile should not have to wait for theirs. Nothing
     * stays empty for the sake of the file, and sharpening what is in sight takes up to about half of the time. A GoPro sends a file in one go, so it can't be
     * asked for anything else.
     */
    fun showInBetween(camera: RemoteCamera) {
        if (camera.brand == CameraBrand.GoPro) return
        val start = SystemClock.elapsedRealtime()
        do {
            val took = SystemClock.elapsedRealtime() - start
        } while (took < BLANK_MS && pictures.step(camera, most = if (took < SHARPEN_MS) CameraPictures.IN_SIGHT else CameraPictures.BLANK))
    }

    private fun runDownloads(context: Context, camera: RemoteCamera, items: List<CameraMediaItem>, mode: String) {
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
                    camera.download(item, fos, keepGoing = { showInBetween(camera); true }) { done, total ->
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

            // for the list of photos on the phone. Made from the photo itself, because the camera's thumbnail is too coarse; of a video there is nothing else
            val tile = PhotoPicture.tile(context, PhotoFile(item.filename, tmpFile.length(), item.epochSeconds, file = tmpFile)) ?: pictures.known(item).best?.readBytes()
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
                                context, jpgTmp, item.filename, "$baseName.JPG", "image/jpeg", "JPG", item.epochSeconds, tile,
                            )
                            if (saved != null) itemSaved = true
                            log("CR3->JPEG ${item.filename}: ${jpgTmp.length()} B -> ${saved?.contentUri}")
                        } else {
                            log("CR3->JPEG failed for ${item.filename}; saving RAW fallback")
                            val saved = PhotoStore.saveToGallery(
                                context, tmpFile, item.filename, item.filename, "application/octet-stream", "RAW", item.epochSeconds, tile,
                            )
                            if (saved != null) itemSaved = true
                        }
                        jpgTmp.delete()
                    }
                    if (wantRaw) {
                        val saved = PhotoStore.saveToGallery(
                            context, tmpFile, item.filename, item.filename, "application/octet-stream", "RAW", item.epochSeconds, tile,
                        )
                        if (saved != null) itemSaved = true
                        log("saved original RAW ${item.filename}: ${tmpFile.length()} B -> ${saved?.contentUri}")
                    }
                    if (itemSaved) savedCount++ else failedCount++
                } else {
                    val saved = PhotoStore.saveToGallery(
                        context, tmpFile, item.filename, item.filename, item.mimeType, item.kind.badge, item.epochSeconds, tile,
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
        if (savedCount > 0) com.naryzach.camlink.sync.BackupSender.kick()
        // not from here: this runs on the camera session that disconnecting closes
        if (leaveWhenDone) scope.launch { if (leaveWhenDone) disconnect() }
    }

    /** What the pictures of photos on the camera may take up on the phone: enough for some 350 of the sharp ones. */
    private const val PICTURES_LIMIT = 200_000_000L

    /** How long a file may have to wait for the pictures of other photos: for sharp ones about as long as copying the next part takes, and longer for photos without any. */
    private const val SHARPEN_MS = 250L
    private const val BLANK_MS = 1_500L
}
