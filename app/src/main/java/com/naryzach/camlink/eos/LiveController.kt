package com.naryzach.camlink.eos

import android.content.Context
import android.graphics.BitmapFactory
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import com.naryzach.camlink.data.CameraPrefs
import com.naryzach.camlink.data.Hex
import com.naryzach.camlink.link.LinkBus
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
import java.security.SecureRandom
import java.util.concurrent.ConcurrentLinkedQueue

/** The camera over Wi-Fi, for the live view screen. One session at a time; every camera command runs on the session's own loop, in order. */
object LiveController {
    enum class Phase { Idle, Connecting, Connected, Failed }

    data class UiState(
        val phase: Phase = Phase.Idle,
        val message: String = "",
        val model: String = "",
        val liveView: Boolean = false,
        val frame: ImageBitmap? = null,
        val props: Map<Int, Int> = emptyMap(),
        val available: Map<Int, List<Int>> = emptyMap(),
        val shots: Int = 0,
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var job: Job? = null
    private val queue = ConcurrentLinkedQueue<(EosCamera) -> Unit>()
    private val _ui = MutableStateFlow(UiState())
    val ui: StateFlow<UiState> = _ui.asStateFlow()

    private fun log(line: String) = LinkBus.log("wifi: $line")

    private var appContext: Context? = null

    fun connect(context: Context) {
        if (job?.isActive == true) return
        val app = context.applicationContext
        appContext = app
        _ui.value = UiState(phase = Phase.Connecting, message = "Looking for the camera…")
        job = scope.launch { session(app) }
    }

    private var usedBleHandoff = false

    fun disconnect() {
        job?.cancel()
        job = null
        queue.clear()
        if (usedBleHandoff) {
            usedBleHandoff = false
            LinkBus.releaseWifi()
        } else {
            appContext?.let { EosConnector.release(it) }
        }
        _ui.value = UiState()
    }

    fun shoot() = enqueue { camera ->
        if (camera.shoot()) _ui.update { it.copy(shots = it.shots + 1) } else _ui.update { it.copy(message = "The camera did not take the photo") }
    }

    fun setProp(prop: Int, value: Int) = enqueue { it.setProp(prop, value); it.pollEvents(); publish(it) }

    fun setLiveView(on: Boolean) = enqueue { camera ->
        if (on) camera.startLiveView() else camera.stopLiveView()
        _ui.update { it.copy(liveView = camera.liveViewOn, frame = if (camera.liveViewOn) it.frame else null) }
    }

    fun zoom(level: Int) = enqueue { it.zoom(level) }

    fun syncClock() = enqueue { camera ->
        val ok = camera.setClock(System.currentTimeMillis() / 1000)
        _ui.update { it.copy(message = if (ok) "Camera clock set from the phone" else "The camera refused the clock") }
    }

    private fun enqueue(command: (EosCamera) -> Unit) {
        queue.add(command)
    }

    private fun publish(camera: EosCamera) {
        _ui.update { it.copy(props = camera.props.value, available = camera.available.value) }
    }

    private fun guid(): ByteArray {
        val existing = CameraPrefs.current.eosGuid
        if (existing.length == 32) return Hex.decode(existing)
        val fresh = ByteArray(16).also { SecureRandom().nextBytes(it) }
        CameraPrefs.update { it.copy(eosGuid = Hex.encode(fresh)) }
        return fresh
    }

    /** How long to keep looking before giving up: long enough to join the camera's network after opening the screen. */
    private const val GIVE_UP_AFTER_MS = 120_000L

    /** Keeps trying to reach the camera, and reconnects by itself if the link drops, until the user leaves the screen. */
    private suspend fun session(context: Context) {
        var lastReason = ""
        var attempt = 0
        var searchStarted = System.currentTimeMillis()
        while (currentCoroutineContext().isActive) {
            attempt++
            val result = try {
                val ipHint = CameraPrefs.current.cameraIp.trim()
                if (ipHint.isEmpty() && LinkBus.status.value.connected) {
                    _ui.update { it.copy(phase = Phase.Connecting, message = "Waking camera Wi-Fi…") }
                    when (val wifi = LinkBus.acquireWifi { status -> _ui.update { it.copy(phase = Phase.Connecting, message = status) } }) {
                        is com.naryzach.camlink.link.WifiHandoffResult.Joined -> {
                            usedBleHandoff = true
                            _ui.update { it.copy(phase = Phase.Connecting, message = "Opening camera session…") }
                            EosConnector.connectOverNetwork(context, wifi.network.network, wifi.network.host, guid(), log = ::log)
                        }
                        is com.naryzach.camlink.link.WifiHandoffResult.Failed -> {
                            log("BLE Wi-Fi handoff: ${wifi.reason}")
                            // fall back to checking if the phone is already on the camera's Wi-Fi
                            _ui.update { it.copy(phase = Phase.Connecting, message = wifi.reason) }
                            EosConnector.Result.Failed(wifi.reason)
                        }
                    }
                } else {
                    _ui.update { it.copy(phase = Phase.Connecting, message = if (attempt == 1) "Looking for the camera…" else "Looking for the camera… (try $attempt)") }
                    EosConnector.connect(context, ipHint, guid(), "CamLink", log = ::log)
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                // never let a surprise in the network code take the whole app down
                EosConnector.Result.Failed("Could not start the connection: ${e.javaClass.simpleName} ${e.message ?: ""}".trim())
            }
            when (result) {
                is EosConnector.Result.Connected -> {
                    attempt = 0
                    run(result.camera) // returns when the link is lost
                    searchStarted = System.currentTimeMillis()
                    lastReason = "Lost the camera."
                    _ui.update { it.copy(phase = Phase.Connecting, message = "Lost the camera. Reconnecting…", liveView = false, frame = null) }
                }
                is EosConnector.Result.Failed -> {
                    lastReason = result.reason
                    log("try $attempt: ${result.reason}")
                    if (attempt >= 3 || System.currentTimeMillis() - searchStarted > GIVE_UP_AFTER_MS) {
                        _ui.value = UiState(phase = Phase.Failed, message = lastReason)
                        return
                    }
                }
            }
            delay(2_500)
        }
    }

    private suspend fun run(camera: EosCamera) {
        try {
            _ui.value = UiState(phase = Phase.Connected, model = camera.model, props = camera.props.value, available = camera.available.value)
            if (CameraPrefs.current.autoTime) {
                val ok = camera.setClock(System.currentTimeMillis() / 1000)
                log("clock set from the phone: $ok")
            }
            var lastEvents = 0L
            while (currentCoroutineContext().isActive) {
                while (true) {
                    val command = queue.poll() ?: break
                    command(camera)
                }
                if (camera.liveViewOn) {
                    camera.liveViewFrame()?.let { jpeg ->
                        BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size)?.let { bitmap -> _ui.update { it.copy(frame = bitmap.asImageBitmap()) } }
                    }
                } else {
                    delay(80)
                }
                val now = System.nanoTime()
                if (now - lastEvents > 300_000_000L) {
                    camera.pollEvents()
                    publish(camera)
                    lastEvents = now
                }
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            log("session ended: ${e.javaClass.simpleName} ${e.message ?: ""}")
        } finally {
            camera.close()
        }
    }
}
