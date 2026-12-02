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

/** Live view & remote shooting controls, backed by the shared [CameraWifiHub] session. */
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
                props = s.props,
                available = s.available,
                shots = s.shots,
            )
        }
        .stateIn(scope, SharingStarted.Eagerly, UiState())

    fun connect(context: Context) {
        CameraWifiHub.acquire(context, CameraWifiHub.Consumer.LiveView, autoStartLiveView = true)
    }

    fun retry(context: Context) {
        CameraWifiHub.retry(context, CameraWifiHub.Consumer.LiveView, autoStartLiveView = true)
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
        camera.setProp(prop, value)
        camera.pollEvents()
        CameraWifiHub.publishProps(camera)
    }

    fun setLiveView(on: Boolean) = CameraWifiHub.setLiveView(on)

    fun zoom(level: Int) = CameraWifiHub.enqueue { it.zoom(level) }

    fun syncClock() = CameraWifiHub.enqueue { camera ->
        val ok = camera.setClock(System.currentTimeMillis() / 1000)
        CameraWifiHub.setNotice(if (ok) "Camera clock set from the phone" else "The camera refused the clock")
    }
}
