package com.naryzach.camlink.eos

import android.content.Context
import com.naryzach.camlink.data.CameraPrefs
import com.naryzach.camlink.data.Hex
import com.naryzach.camlink.data.PhotoStore
import com.naryzach.camlink.link.LinkBus
import com.naryzach.camlink.link.WifiHandoffResult
import com.naryzach.camlink.media.Cr3Extractor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File
import java.io.FileOutputStream
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.LinkedBlockingDeque

/** Controls browsing, thumbnail loading, and downloading photos from the camera over Wi-Fi. */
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
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var job: Job? = null
    private var appContext: Context? = null
    private var usedBleHandoff = false

    private val commands = ConcurrentLinkedQueue<(EosCamera) -> Unit>()
    private val thumbQueue = LinkedBlockingDeque<CameraMediaItem>()
    private val thumbRequested = ConcurrentHashMap.newKeySet<Int>()

    private val _ui = MutableStateFlow(UiState())
    val ui: StateFlow<UiState> = _ui.asStateFlow()

    private fun log(line: String) = LinkBus.log("photos: $line")

    fun connect(context: Context) {
        if (job?.isActive == true) return
        val app = context.applicationContext
        appContext = app
        LiveController.disconnect()
        commands.clear()
        thumbQueue.clear()
        thumbRequested.clear()
        _ui.value = UiState(phase = Phase.Connecting, message = "Waking camera Wi-Fi…")
        job = scope.launch { runSession(app) }
    }

    fun disconnect() {
        job?.cancel()
        job = null
        commands.clear()
        thumbQueue.clear()
        thumbRequested.clear()
        if (usedBleHandoff) {
            usedBleHandoff = false
            LinkBus.releaseWifi()
        } else {
            appContext?.let { EosConnector.release(it) }
        }
        _ui.value = UiState()
    }

    fun selectStorage(storageId: Int) {
        if (storageId == _ui.value.selectedStorageId) return
        _ui.update { it.copy(selectedStorageId = storageId, items = emptyList(), notice = "Loading card…") }
        thumbQueue.clear()
        thumbRequested.clear()
        commands.add { camera -> loadStorage(camera, storageId) }
    }

    fun refresh() {
        val sid = _ui.value.selectedStorageId
        if (sid == 0) return
        _ui.update { it.copy(notice = "Refreshing…") }
        commands.add { camera -> loadStorage(camera, sid) }
    }

    fun requestThumbnail(context: Context, item: CameraMediaItem) {
        if (item.handle in _ui.value.thumbPaths) return
        val cached = thumbFile(context, item)
        if (cached.isFile && cached.length() > 64) {
            _ui.update { it.copy(thumbPaths = it.thumbPaths + (item.handle to cached.absolutePath)) }
            return
        }
        if (thumbRequested.add(item.handle)) {
            // LIFO: newest scrolled-into-view tiles load first
            thumbQueue.addFirst(item)
            while (thumbQueue.size > 60) {
                thumbQueue.pollLast()?.let { thumbRequested.remove(it.handle) }
            }
        }
    }

    fun download(context: Context, items: List<CameraMediaItem>, mode: String = CameraPrefs.current.downloadMode) {
        if (items.isEmpty()) return
        val app = context.applicationContext
        commands.add { camera -> runDownloads(app, camera, items, mode) }
    }

    fun deleteFromCamera(item: CameraMediaItem) {
        commands.add { camera ->
            val ok = camera.deleteObject(item.handle)
            if (ok) {
                _ui.update { it.copy(items = it.items.filterNot { m -> m.handle == item.handle }, notice = "Deleted ${item.filename} from camera") }
            } else {
                _ui.update { it.copy(notice = "Could not delete ${item.filename}") }
            }
        }
    }

    private fun thumbFile(context: Context, item: CameraMediaItem): File {
        val dir = File(context.applicationContext.cacheDir, "cam_thumbs").apply { mkdirs() }
        return File(dir, "${item.storageId}_${item.handle}.jpg")
    }

    private fun guid(): ByteArray {
        val existing = CameraPrefs.current.eosGuid
        if (existing.length == 32) return Hex.decode(existing)
        val fresh = ByteArray(16).also { SecureRandom().nextBytes(it) }
        CameraPrefs.update { it.copy(eosGuid = Hex.encode(fresh)) }
        return fresh
    }

    private suspend fun runSession(context: Context) {
        val ipHint = CameraPrefs.current.cameraIp.trim()
        val result = try {
            if (ipHint.isEmpty() && LinkBus.status.value.connected) {
                when (val wifi = LinkBus.acquireWifi { status -> _ui.update { it.copy(phase = Phase.Connecting, message = status) } }) {
                    is WifiHandoffResult.Joined -> {
                        usedBleHandoff = true
                        _ui.update { it.copy(phase = Phase.Connecting, message = "Opening camera session…") }
                        EosConnector.connectOverNetwork(context, wifi.network.network, wifi.network.host, guid(), log = ::log)
                    }
                    is WifiHandoffResult.Failed -> EosConnector.Result.Failed(wifi.reason)
                }
            } else {
                _ui.update { it.copy(phase = Phase.Connecting, message = "Looking for camera over Wi-Fi…") }
                EosConnector.connect(context, ipHint, guid(), "CamLink", log = ::log)
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            EosConnector.Result.Failed("Could not connect: ${e.javaClass.simpleName} ${e.message ?: ""}".trim())
        }

        if (result !is EosConnector.Result.Connected) {
            val reason = (result as EosConnector.Result.Failed).reason
            log("connect failed: $reason")
            _ui.value = UiState(phase = Phase.Failed, message = reason)
            if (usedBleHandoff) {
                usedBleHandoff = false
                LinkBus.releaseWifi()
            }
            return
        }

        val camera = result.camera
        try {
            _ui.update { it.copy(phase = Phase.Connecting, message = "Reading memory cards…", model = camera.model) }
            val storages = camera.listStorages()
            if (storages.isEmpty()) {
                _ui.value = UiState(phase = Phase.Failed, message = "No memory card found in the camera.")
                return
            }
            val firstId = storages.first().id
            _ui.update { it.copy(phase = Phase.Ready, message = "", storages = storages, selectedStorageId = firstId) }
            loadStorage(camera, firstId)

            var lastKeepAlive = System.nanoTime()
            while (currentCoroutineContext().isActive) {
                var didWork = false
                while (true) {
                    val cmd = commands.poll() ?: break
                    didWork = true
                    cmd(camera)
                }
                val thumbItem = thumbQueue.pollFirst()
                if (thumbItem != null) {
                    didWork = true
                    fetchThumb(context, camera, thumbItem)
                }
                val now = System.nanoTime()
                if (now - lastKeepAlive > 4_000_000_000L) {
                    camera.pollEvents()
                    lastKeepAlive = now
                }
                if (!didWork) delay(60)
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            log("session ended: ${e.javaClass.simpleName} ${e.message ?: ""}")
            _ui.update { it.copy(phase = Phase.Failed, message = "Lost connection to camera: ${e.message ?: e.javaClass.simpleName}", download = null) }
        } finally {
            camera.close()
        }
    }

    private fun loadStorage(camera: EosCamera, storageId: Int) {
        val items = camera.listMedia(storageId)
        log("loaded ${items.size} media items from card 0x%x".format(storageId))
        val cachedMap = mutableMapOf<Int, String>()
        val ctx = appContext
        if (ctx != null) {
            for (item in items.take(120)) {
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
                                context, tmpFile, item.filename, item.filename, "application/octet-stream", "CR3", item.epochSeconds, cachedThumb,
                            )
                            if (saved != null) itemSaved = true
                        }
                        jpgTmp.delete()
                    }
                    if (wantRaw) {
                        val saved = PhotoStore.saveToGallery(
                            context, tmpFile, item.filename, item.filename, "application/octet-stream", "CR3", item.epochSeconds, cachedThumb,
                        )
                        if (saved != null) itemSaved = true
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
    }
}
