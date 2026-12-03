package com.naryzach.camlink.eos

import android.content.Context
import androidx.compose.ui.graphics.ImageBitmap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn

/** Live view, touch-to-focus, manual focus drive, and full shooting controls over [CameraWifiHub]. */
object LiveController {
    enum class Phase { Idle, Connecting, Connected, Failed }

    data class UiState(
        val phase: Phase = Phase.Idle,
        val message: String = "",
        val model: String = "",
        val liveView: Boolean = false,
        val frame: ImageBitmap? = null,
        val coordWidth: Int = 6000,
        val coordHeight: Int = 4000,
        val histogram: FloatArray? = null,
        val zoomLevel: Int = 1,
        val props: Map<Int, Int> = emptyMap(),
        val available: Map<Int, List<Int>> = emptyMap(),
        val shots: Int = 0,
        val connectMode: CameraWifiHub.ConnectMode = CameraWifiHub.ConnectMode.Auto,
        val connectingSinceMs: Long = 0L,
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    val ui: StateFlow<UiState> = CameraWifiHub.state
        .map { s ->
            UiState(
                phase = when (s.phase) {
                    CameraWifiHub.PhaseState.Idle -> Phase.Idle
                    CameraWifiHub.PhaseState.Connecting -> Phase.Connecting
                    CameraWifiHub.PhaseState.Connected -> Phase.Connected
                    CameraWifiHub.PhaseState.Failed -> Phase.Failed
                },
                message = s.message,
                model = s.model,
                liveView = s.liveViewOn,
                frame = s.frame,
                coordWidth = s.coordWidth,
                coordHeight = s.coordHeight,
                histogram = s.histogram,
                zoomLevel = s.zoomLevel,
                props = s.props,
                available = s.available,
                shots = s.shots,
                connectMode = s.connectMode,
                connectingSinceMs = s.connectingSinceMs,
            )
        }
        .stateIn(scope, SharingStarted.Eagerly, UiState())

    fun connect(context: Context) {
        CameraWifiHub.acquire(context, CameraWifiHub.Consumer.LiveView, autoStartLiveView = true)
    }

    fun retry(context: Context) {
        CameraWifiHub.retry(context, CameraWifiHub.Consumer.LiveView, autoStartLiveView = true)
    }

    fun connectViaEosUtility(context: Context, ssid: String, password: String) {
        CameraWifiHub.connectViaEosUtility(context, CameraWifiHub.Consumer.LiveView, ssid, password, autoStartLiveView = true)
    }

    fun connectOnCurrentWifi(context: Context) {
        CameraWifiHub.connectOnCurrentWifi(context, CameraWifiHub.Consumer.LiveView, autoStartLiveView = true)
    }

    fun disconnect() {
        CameraWifiHub.release(CameraWifiHub.Consumer.LiveView)
    }

    fun shoot() = CameraWifiHub.enqueue { camera ->
        if (camera.shoot()) {
            CameraWifiHub.incrementShots()
        } else {
            CameraWifiHub.setNotice("The camera did not take the photo")
        }
    }

    fun setProp(prop: Int, value: Int) = CameraWifiHub.enqueue { camera ->
        val ok = camera.setProp(prop, value)
        camera.pollEvents()
        CameraWifiHub.publishProps(camera)
        if (!ok) {
            CameraWifiHub.setNotice("Camera refused setting (check mode dial / lens)")
        } else {
            CameraWifiHub.setNotice("")
        }
    }

    fun setLiveView(on: Boolean) = CameraWifiHub.setLiveView(on)

    fun zoom(level: Int) = CameraWifiHub.enqueue { camera ->
        if (camera.zoom(level)) {
            CameraWifiHub.setZoomLevel(level)
            CameraWifiHub.setNotice("")
        } else {
            CameraWifiHub.setNotice("Zoom ${level}× not available in current AF/mode")
        }
    }

    /**
     * Taps to focus at normalized image coordinates ([normX], [normY]) in `0f..1f`.
     * Scales to the camera's Live View coordinate space (e.g. 6000×4000), moves the AF point
     * (and zoom window if magnified), and triggers autofocus.
     */
    fun touchFocus(normX: Float, normY: Float) = CameraWifiHub.enqueue { camera ->
        val s = CameraWifiHub.state.value
        val x = (normX.coerceIn(0.02f, 0.98f) * s.coordWidth).toInt()
        val y = (normY.coerceIn(0.02f, 0.98f) * s.coordHeight).toInt()
        if (s.zoomLevel > 1) {
            camera.setZoomPosition(x, y)
        }
        camera.touchAf(x, y)
    }

    fun doAf() = CameraWifiHub.enqueue { camera -> camera.doAf() }

    fun cancelAf() = CameraWifiHub.enqueue { camera -> camera.cancelAf() }

    fun driveLens(step: Int) = CameraWifiHub.enqueue { camera -> camera.driveLens(step) }

    fun syncClock() = CameraWifiHub.enqueue { camera ->
        val ok = camera.setClock(System.currentTimeMillis() / 1000)
        CameraWifiHub.setNotice(if (ok) "Camera clock synced from phone" else "Camera refused clock update")
    }
}
