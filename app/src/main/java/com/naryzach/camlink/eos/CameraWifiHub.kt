package com.naryzach.camlink.eos

import android.content.Context
import android.graphics.BitmapFactory
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import com.naryzach.camlink.camera.CameraBrand
import com.naryzach.camlink.camera.RemoteCamera
import com.naryzach.camlink.data.CameraPrefs
import com.naryzach.camlink.data.Hex
import com.naryzach.camlink.gopro.GoProCamera
import com.naryzach.camlink.gopro.GoProConnector
import com.naryzach.camlink.gopro.GoProStatus
import com.naryzach.camlink.link.CameraNetwork
import com.naryzach.camlink.link.CameraWifi
import com.naryzach.camlink.link.Join
import com.naryzach.camlink.link.LinkBus
import com.naryzach.camlink.link.Phase
import com.naryzach.camlink.link.WifiHandoffResult
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.security.SecureRandom
import java.util.Collections
import java.util.concurrent.ConcurrentLinkedQueue

/**
 * Single shared coordinator for the camera's Wi-Fi session: PTP/IP on a Canon, HTTP on a GoPro.
 *
 * Canon EOS cameras allow only ONE PTP/IP session at a time. Sharing this session across
 * Live View, Photos, and the backup eliminates session collisions (the Live View hang)
 * and makes switching between Live View and Photos instant (0 ms).
 */
object CameraWifiHub {
    enum class Consumer { LiveView, Photos, AutoBackup }
    enum class PhaseState { Idle, Connecting, Connected, Failed }
    enum class ConnectMode { Auto, DirectWifi, CurrentWifi }

    /**
     * When to offer another way to connect. A normal automatic connect takes 15 to 20 seconds on the R6 II (13 to 16 for the camera's
     * Wi-Fi to come up and be joined, a few more to wake a sleeping camera), so asking earlier interrupted connects that would have worked.
     */
    const val SLOW_PROMPT_MS = 35_000L

    /** How long "Keep waiting" puts the offer away for. */
    const val SLOW_PROMPT_AGAIN_MS = 30_000L

    /** How long to wait for the Bluetooth link to a camera that was asleep or switched off. */
    private const val BLUETOOTH_WAIT_MS = 30_000L

    /** How often a camera may hang up on the way before that counts as a try that failed. */
    private const val MAX_HANG_UPS = 2

    data class State(
        val phase: PhaseState = PhaseState.Idle,
        val message: String = "",
        val model: String = "",
        val liveViewOn: Boolean = false,
        val frame: ImageBitmap? = null,
        val coordWidth: Int = 6000,
        val coordHeight: Int = 4000,
        val histogram: FloatArray? = null,
        val zoomLevel: Int = 1,
        val props: Map<Int, Int> = emptyMap(),
        val available: Map<Int, List<Int>> = emptyMap(),
        val shots: Int = 0,
        val activeConsumers: Set<Consumer> = emptySet(),
        val connectMode: ConnectMode = ConnectMode.Auto,
        val connectingSinceMs: Long = 0L,
        val brand: CameraBrand = CameraBrand.Canon,
        /** A GoPro's state; null while there is no GoPro connected. */
        val goPro: GoProStatus? = null,
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val consumers = Collections.synchronizedSet(mutableSetOf<Consumer>())
    private var sessionJob: Job? = null
    private var appContext: Context? = null
    private var usedBleHandoff = false
    private var directNetwork: CameraNetwork? = null
    private var requestedMode: ConnectMode = ConnectMode.Auto

    @Volatile
    private var liveViewWanted = false

    /** The backup has come for new photos without anybody asking for it. */
    @Volatile
    private var quietBackup = false

    private val commands = SessionQueue<RemoteCamera>()
    private val lowPriority = ConcurrentLinkedQueue<(RemoteCamera) -> Unit>()

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    private val _newPhotos = MutableSharedFlow<CameraMediaItem>(extraBufferCapacity = 32)
    /** Emits every photo/video newly written to the camera's card while connected. */
    val newPhotos: SharedFlow<CameraMediaItem> = _newPhotos.asSharedFlow()

    private fun log(line: String) = LinkBus.log("camwifi: $line")

    /** The phone is in the camera's network, or on its way into it or out of it: nothing else gets through. */
    val busy: Boolean get() = _state.value.phase.let { it == PhaseState.Connecting || it == PhaseState.Connected }

    /** Whether anything besides [consumer] uses the session. */
    fun othersThan(consumer: Consumer): Boolean = synchronized(consumers) { consumers.any { it != consumer } }

    /** Nobody but the backup needs the camera, and nobody has asked for the backup (see [LinkBus.quiet]). */
    private fun quiet(): Boolean = quietBackup && !othersThan(Consumer.AutoBackup)

    private fun add(consumer: Consumer) {
        consumers.add(consumer)
        if (!quiet()) LinkBus.endQuiet()
    }

    /**
     * Ensures the shared Wi-Fi + PTP/IP session is active for [consumer].
     * If already connected, returns immediately with zero reconnect delay.
     * [quiet] is for the backup when it comes by itself.
     */
    @Synchronized
    fun acquire(context: Context, consumer: Consumer, autoStartLiveView: Boolean = false, quiet: Boolean = false) {
        val app = context.applicationContext
        appContext = app
        if (consumer == Consumer.AutoBackup) quietBackup = quiet
        add(consumer)
        if (autoStartLiveView) liveViewWanted = true
        _state.update { it.copy(activeConsumers = consumers.toSet()) }

        val cur = _state.value.phase
        if (sessionJob?.isActive == true && (cur == PhaseState.Connected || cur == PhaseState.Connecting)) {
            if (autoStartLiveView && cur == PhaseState.Connected) {
                enqueue { cam ->
                    if (!cam.liveViewOn) {
                        cam.startLiveView()
                        _state.update { it.copy(liveViewOn = cam.liveViewOn) }
                    }
                }
            }
            return
        }
        startSession(app)
    }

    /**
     * Releases [consumer]. Turns off Live View if [consumer] was LiveView, and tears down
     * the camera Wi-Fi link once no consumers remain.
     */
    @Synchronized
    fun release(consumer: Consumer) {
        consumers.remove(consumer)
        if (consumer == Consumer.LiveView) {
            liveViewWanted = false
            enqueue { cam ->
                if (cam.liveViewOn) {
                    cam.stopLiveView()
                    _state.update { it.copy(liveViewOn = false, frame = null) }
                }
            }
        }
        _state.update { it.copy(activeConsumers = consumers.toSet()) }
        if (consumers.isEmpty()) {
            teardownLocked()
        }
    }

    /** Forces a reconnect on the primary BLE -> 5 GHz Wi-Fi path. */
    @Synchronized
    fun retry(context: Context, consumer: Consumer, autoStartLiveView: Boolean = false) {
        val app = context.applicationContext
        appContext = app
        add(consumer)
        if (autoStartLiveView) liveViewWanted = true
        requestedMode = ConnectMode.Auto
        teardownLocked(keepConsumers = true)
        startSession(app)
    }

    /**
     * Explicitly connects via EOS Utility / Direct Wi-Fi using the user-supplied [ssid] and [password].
     * Never triggered automatically — only when the user chooses it from the slow-connection prompt or failed state.
     */
    @Synchronized
    fun connectViaEosUtility(
        context: Context,
        consumer: Consumer,
        ssid: String,
        password: String,
        autoStartLiveView: Boolean = false,
    ) {
        val app = context.applicationContext
        appContext = app
        CameraPrefs.update { it.copy(wifiSsid = ssid.trim(), wifiPass = password) }
        add(consumer)
        if (autoStartLiveView) liveViewWanted = true
        requestedMode = ConnectMode.DirectWifi
        teardownLocked(keepConsumers = true)
        startSession(app)
    }

    /** Explicitly connects to a camera on the phone's currently joined Wi-Fi network (manual Wi-Fi join). */
    @Synchronized
    fun connectOnCurrentWifi(
        context: Context,
        consumer: Consumer,
        autoStartLiveView: Boolean = false,
    ) {
        val app = context.applicationContext
        appContext = app
        add(consumer)
        if (autoStartLiveView) liveViewWanted = true
        requestedMode = ConnectMode.CurrentWifi
        teardownLocked(keepConsumers = true)
        startSession(app)
    }

    /** Tears down the entire session regardless of active consumers. */
    @Synchronized
    fun disconnectAll() {
        consumers.clear()
        liveViewWanted = false
        teardownLocked()
    }

    fun setLiveView(on: Boolean) {
        liveViewWanted = on
        enqueue { cam ->
            if (on) cam.startLiveView() else cam.stopLiveView()
            _state.update { it.copy(liveViewOn = cam.liveViewOn, frame = if (cam.liveViewOn) it.frame else null) }
        }
    }

    /** Enqueues a high-priority camera command (runs ahead of background thumbnails). */
    fun enqueue(command: (RemoteCamera) -> Unit) {
        commands.add(command)
    }

    /**
     * Like [enqueue], but waits for the outcome. Throws an IOException when nothing is connected or the connection is lost meanwhile. An exception from
     * [command] also ends the session, and the hub connects again.
     */
    suspend fun <T> run(command: (RemoteCamera) -> T): T = commands.run(command)

    /** Like [enqueue], for what only a Canon can do. Dropped when another make is connected. */
    fun enqueueEos(command: (EosCamera) -> Unit) = enqueue { (it as? EosCamera)?.let(command) }

    /** Like [enqueue], for what only a GoPro can do. Dropped when another make is connected. */
    fun enqueueGoPro(command: (GoProCamera) -> Unit) = enqueue { (it as? GoProCamera)?.let(command) }

    /** Enqueues a low-priority task (e.g., thumbnail fetch) that runs when no user command or Live View frame needs the link. */
    fun enqueueLowPriority(command: (RemoteCamera) -> Unit) {
        lowPriority.add(command)
    }

    fun clearLowPriority() {
        lowPriority.clear()
    }

    fun setZoomLevel(level: Int) {
        _state.update { it.copy(zoomLevel = level) }
    }

    /** Shows the screens what the camera last said about its settings. */
    fun publish(camera: RemoteCamera) {
        when (camera) {
            is EosCamera -> _state.update { it.copy(props = camera.props.value, available = camera.available.value) }
            is GoProCamera -> _state.update { it.copy(goPro = camera.status) }
        }
    }

    fun incrementShots() {
        _state.update { it.copy(shots = it.shots + 1) }
    }

    fun setNotice(message: String) {
        _state.update { it.copy(message = message) }
    }

    @Synchronized
    private fun startSession(app: Context) {
        sessionJob?.cancel()
        commands.clear()
        lowPriority.clear()
        val mode = requestedMode
        _state.value = State(
            phase = PhaseState.Connecting,
            message = when (mode) {
                ConnectMode.Auto -> "Waking camera Wi-Fi…"
                ConnectMode.DirectWifi -> "Joining camera Wi-Fi…"
                ConnectMode.CurrentWifi -> "Looking for camera on current Wi-Fi…"
            },
            activeConsumers = consumers.toSet(),
            connectMode = mode,
            connectingSinceMs = System.currentTimeMillis(),
            brand = brand(),
        )
        sessionJob = scope.launch { runLoop(app, mode) }
    }

    @Synchronized
    private fun teardownLocked(keepConsumers: Boolean = false) {
        sessionJob?.cancel()
        sessionJob = null
        commands.clear()
        lowPriority.clear()
        directNetwork?.close()
        directNetwork = null
        if (usedBleHandoff) {
            usedBleHandoff = false
            LinkBus.releaseWifi()
        } else {
            appContext?.let { EosConnector.release(it) }
        }
        if (!keepConsumers) requestedMode = ConnectMode.Auto
        _state.value = State(activeConsumers = if (keepConsumers) consumers.toSet() else emptySet())
    }

    private fun brand(): CameraBrand = CameraPrefs.current.camera?.brand ?: CameraBrand.Canon

    /** How one try to connect ended, whatever the make. */
    private sealed interface Attempt {
        class Connected(val camera: RemoteCamera) : Attempt
        class Failed(val reason: String, val tried: Boolean = false, val hungUp: Boolean = false) : Attempt
    }

    private fun EosConnector.Result.asAttempt(): Attempt = when (this) {
        is EosConnector.Result.Connected -> Attempt.Connected(camera)
        is EosConnector.Result.Failed -> Attempt.Failed(reason)
    }

    private fun guid(): ByteArray {
        val existing = CameraPrefs.current.eosGuid
        if (existing.length == 32) return Hex.decode(existing)
        // Prefer the paired BLE identity UUID (matches Camera Connect's single EOSCore UUID)
        val bleId = CameraPrefs.current.camera?.idHex?.takeIf { it.length == 32 }
        if (bleId != null) {
            CameraPrefs.update { it.copy(eosGuid = bleId) }
            return Hex.decode(bleId)
        }
        val fresh = ByteArray(16).also { SecureRandom().nextBytes(it) }
        CameraPrefs.update { it.copy(eosGuid = Hex.encode(fresh)) }
        return fresh
    }

    private suspend fun runLoop(context: Context, mode: ConnectMode) {
        val maxAttempts = if (mode == ConnectMode.Auto) 2 else 1
        var attempt = 0
        var hangUps = 0
        while (currentCoroutineContext().isActive && consumers.isNotEmpty()) {
            attempt++
            val result = try {
                connectOnce(context, mode)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Attempt.Failed("Could not connect: ${e.javaClass.simpleName} ${e.message ?: ""}".trim())
            }

            when (result) {
                is Attempt.Connected -> {
                    attempt = 0
                    hangUps = 0
                    runConnected(result.camera)
                    if (!currentCoroutineContext().isActive || consumers.isEmpty()) return
                    releaseNetworkOnly(context)
                    delay(1_500)
                }
                is Attempt.Failed -> {
                    log("try $attempt ($mode) failed: ${result.reason}")
                    releaseNetworkOnly(context)
                    if (result.hungUp && hangUps++ < MAX_HANG_UPS) attempt-- // the camera has to be woken up again; that was no real try
                    // Don't retry immediately when blocked by VPN/EPERM or paused Bluetooth — surface the actionable message right away
                    val nonRetryable = result.tried ||
                        result.reason.contains("VPN", ignoreCase = true) ||
                        result.reason.contains("EPERM", ignoreCase = true) ||
                        result.reason.contains("paused", ignoreCase = true) ||
                        result.reason.contains("No camera paired", ignoreCase = true)
                    if (attempt >= maxAttempts || nonRetryable) {
                        _state.update {
                            it.copy(
                                phase = PhaseState.Failed,
                                message = result.reason,
                                liveViewOn = false,
                                frame = null,
                            )
                        }
                        return
                    }
                    // Give the camera's SoftAP time to finish tearing down before requesting it again (avoids subCode=7 busy)
                    _state.update { it.copy(phase = PhaseState.Connecting, message = "Camera Wi-Fi resetting… retrying shortly") }
                    delay(4_500)
                }
            }
        }
    }

    private fun releaseNetworkOnly(context: Context) {
        directNetwork?.close()
        directNetwork = null
        if (usedBleHandoff) {
            usedBleHandoff = false
            LinkBus.releaseWifi()
        } else {
            EosConnector.release(context)
        }
    }

    private suspend fun connectOnce(context: Context, mode: ConnectMode): Attempt {
        val settings = CameraPrefs.current
        // the ways in besides Bluetooth (a network name typed in, an address) are all Canon's
        if (brand() == CameraBrand.GoPro) return connectOverBluetooth(context, CameraBrand.GoPro)

        when (mode) {
            ConnectMode.DirectWifi -> {
                val ssid = settings.wifiSsid.trim()
                if (ssid.isEmpty()) {
                    return Attempt.Failed("Enter the camera's EOS Utility Wi-Fi name (SSID) and password first.")
                }
                _state.update { it.copy(phase = PhaseState.Connecting, message = "Joining $ssid (approve the Wi-Fi popup)…") }
                val bssid = CameraWifi.find(context, ssid, null, timeoutMs = 12_000, maxAgeMs = 10_000).bssid
                val join = CameraWifi.join(context, ssid, settings.wifiPass, timeoutMs = 45_000, log = ::log, bssid = bssid)
                if (join is Join.Joined) {
                    val net = join.network
                    directNetwork = net
                    net.bindProcess()
                    _state.update { it.copy(phase = PhaseState.Connecting, message = "Opening camera session (confirm on camera if asked)…") }
                    return EosConnector.connectOverNetwork(context, net.network, net.host, guid(), answerTimeoutMs = 30_000, log = ::log).asAttempt()
                }
                return Attempt.Failed("Could not join '$ssid'. Make sure the camera is showing the EOS Utility Wi-Fi screen with that exact name and password.")
            }

            ConnectMode.CurrentWifi -> {
                _state.update { it.copy(phase = PhaseState.Connecting, message = "Looking for camera on current Wi-Fi…") }
                return EosConnector.connect(context, "", guid(), answerTimeoutMs = 20_000, log = ::log).asAttempt()
            }

            ConnectMode.Auto -> {
                // 1. Explicit manual IP takes priority if set
                val ipHint = settings.cameraIp.trim()
                if (ipHint.isNotEmpty()) {
                    _state.update { it.copy(phase = PhaseState.Connecting, message = "Connecting to $ipHint…") }
                    return EosConnector.connect(context, ipHint, guid(), log = ::log).asAttempt()
                }

                // 2. Primary path: zero-tap BLE -> Wi-Fi handoff. Never auto-falls back to EOS Utility Wi-Fi!
                return connectOverBluetooth(context, CameraBrand.Canon)
            }
        }
    }

    /** Asks the camera over Bluetooth to switch its Wi-Fi on, joins it, and opens a session. */
    private suspend fun connectOverBluetooth(context: Context, brand: CameraBrand): Attempt {
        if (brand == CameraBrand.GoPro && GoProConnector.pretendHost != null) return connectGoPro(null)
        val settings = CameraPrefs.current
        val otherWay = if (brand == CameraBrand.Canon) ", or use EOS Utility Wi-Fi below" else ""
        if (settings.camera == null) {
            return Attempt.Failed("No camera paired over Bluetooth. Pair your camera on the Home tab$otherWay.")
        }
        if (settings.paused) {
            return Attempt.Failed("Bluetooth is paused. Resume on the Home tab to wake camera Wi-Fi automatically.")
        }

        // If BLE is still waking up/searching, wait for it rather than falling back to a dead SSID
        if (!LinkBus.status.value.connected) {
            _state.update { it.copy(phase = PhaseState.Connecting, message = "Waiting for camera Bluetooth…") }
            // The camera may be asleep or switched off (it can still hand over its pictures then), and CamLink leaves such a camera
            // alone. So ask it to connect anyway, whatever it last heard from the camera, and keep asking: the request is only
            // heard while the link is waiting for the camera. For a backup that came by itself this happens without buzzing and GPS.
            val deadline = System.currentTimeMillis() + BLUETOOTH_WAIT_MS
            while (!LinkBus.status.value.connected && System.currentTimeMillis() < deadline) {
                val ph = LinkBus.status.value.phase
                if (ph == Phase.Off) return Attempt.Failed("CamLink is turned off. Tap Resume on the Home tab, then try again.")
                if (ph == Phase.BluetoothOff || ph == Phase.NeedsPermission || ph == Phase.NeedsRepair) {
                    return Attempt.Failed("Camera Bluetooth isn't active (${ph.title}). Check the Home tab$otherWay.")
                }
                LinkBus.wake(quiet())
                delay(500)
            }
            if (!LinkBus.status.value.connected) {
                return Attempt.Failed("The camera didn't answer over Bluetooth. Make sure it is nearby, with its battery in.")
            }
        }

        _state.update { it.copy(phase = PhaseState.Connecting, message = "Waking camera Wi-Fi…") }
        return when (val wifi = LinkBus.acquireWifi { status -> _state.update { it.copy(phase = PhaseState.Connecting, message = status) } }) {
            is WifiHandoffResult.Joined -> {
                usedBleHandoff = true
                _state.update { it.copy(phase = PhaseState.Connecting, message = "Opening camera session…") }
                when (brand) {
                    CameraBrand.Canon -> EosConnector.connectOverNetwork(context, wifi.network.network, wifi.network.host, guid(), log = ::log).asAttempt()
                    CameraBrand.GoPro -> connectGoPro(wifi.network.network)
                }
            }
            is WifiHandoffResult.Failed -> {
                log("BLE handoff failed: ${wifi.reason}")
                Attempt.Failed(wifi.reason, wifi.tried, wifi.hungUp)
            }
        }
    }

    private fun connectGoPro(network: android.net.Network?): Attempt {
        // the viewfinder takes the shape of the picture, which depends on the camera's mode
        val result = GoProConnector.connect(network, onPreviewSize = { w, h -> _state.update { it.copy(coordWidth = w, coordHeight = h) } }, log = ::log)
        return when (result) {
            is GoProConnector.Result.Connected -> Attempt.Connected(result.camera)
            is GoProConnector.Result.Failed -> Attempt.Failed(result.reason)
        }
    }

    private suspend fun runConnected(camera: RemoteCamera) {
        val session = commands.begin()
        try {
            _state.update {
                it.copy(
                    phase = PhaseState.Connected,
                    message = "",
                    model = camera.model,
                    brand = camera.brand,
                    liveViewOn = camera.liveViewOn,
                )
            }
            publish(camera)
            if (CameraPrefs.current.autoTime) {
                val ok = camera.setClock(System.currentTimeMillis() / 1000)
                log("clock synced from phone: $ok")
            }
            if (liveViewWanted && !camera.liveViewOn) {
                val ok = camera.startLiveView()
                publish(camera)
                _state.update { it.copy(liveViewOn = ok) }
                log("auto-started live view: $ok")
            }

            var lastEventsNs = 0L
            while (currentCoroutineContext().isActive && consumers.isNotEmpty()) {
                var didWork = false

                // 1. Drain high-priority user commands
                while (true) {
                    val cmd = commands.poll() ?: break
                    didWork = true
                    cmd(camera)
                }

                // 2. Sync desired Live View state
                if (liveViewWanted && !camera.liveViewOn) {
                    val ok = camera.startLiveView()
                    _state.update { it.copy(liveViewOn = ok) }
                } else if (!liveViewWanted && camera.liveViewOn) {
                    camera.stopLiveView()
                    _state.update { it.copy(liveViewOn = false, frame = null) }
                }

                // 3. Stream Live View frame OR run one low-priority thumbnail task
                if (camera is EosCamera && camera.liveViewOn) {
                    didWork = true
                    camera.liveViewFrameData()?.let { lv ->
                        BitmapFactory.decodeByteArray(lv.jpeg, 0, lv.jpeg.size)?.let { bitmap ->
                            _state.update {
                                it.copy(
                                    frame = bitmap.asImageBitmap(),
                                    coordWidth = lv.coordWidth,
                                    coordHeight = lv.coordHeight,
                                    histogram = lv.histogram ?: it.histogram,
                                )
                            }
                        }
                    } ?: delay(35)
                } else {
                    val thumbCmd = lowPriority.poll()
                    if (thumbCmd != null) {
                        didWork = true
                        thumbCmd(camera)
                    }
                }

                // 4. Poll the camera (setting updates + newly shot photos!)
                val nowNs = System.nanoTime()
                val pollIntervalNs = if (camera is EosCamera && camera.liveViewOn) 300_000_000L else 1_200_000_000L
                if (nowNs - lastEventsNs >= pollIntervalNs) {
                    val added = camera.poll()
                    publish(camera)
                    for (item in added) {
                        log("new shot detected on camera: ${item.filename} (${item.kind.badge}, ${item.sizeBytes} B)")
                        _newPhotos.tryEmit(item)
                    }
                    lastEventsNs = nowNs
                }

                if (!didWork) delay(50)
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            log("session ended: ${e.javaClass.simpleName} ${e.message ?: ""}")
        } finally {
            // first the news, then the ones who wait for the camera: from the news they learn that it is coming back
            if (currentCoroutineContext().isActive && consumers.isNotEmpty()) {
                _state.update {
                    it.copy(
                        phase = PhaseState.Connecting,
                        message = "Camera connection dropped. Reconnecting…",
                        liveViewOn = false,
                        frame = null,
                        goPro = null,
                        connectingSinceMs = System.currentTimeMillis(),
                    )
                }
            }
            commands.end(session)
            runCatching { camera.close() }
        }
    }
}
