package com.naryzach.camlink.link

import android.util.Log
import com.naryzach.camlink.canon.CameraPower
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withTimeoutOrNull
import java.time.LocalTime
import kotlin.math.roundToInt

/** Where the link to the camera is, in the words the screen and the notification use. */
enum class Phase(val title: String, val hint: String) {
    Off("Off", "CamLink is turned off. Tap Resume to connect to the camera again."),
    Paused("Paused", "CamLink is not using Bluetooth or GPS. Tap Resume to connect to the camera again."),
    Asleep("Camera asleep", "CamLink is leaving it alone. GPS comes back by itself when you wake the camera."),
    SwitchedOff("Camera switched off", "GPS comes back by itself when you switch the camera on."),
    NoCamera("No camera paired", "Pair your camera to get started."),
    BluetoothOff("Bluetooth is off", "Turn Bluetooth on. The link resumes by itself."),
    NeedsPermission("Permission needed", "Open Setup below and allow what is missing."),
    Searching("Looking for your camera", "Make sure the camera is on."),
    Waiting("Waiting for your camera", "Turn the camera on. It connects by itself, even with the screen off."),
    Connecting("Connecting", "Talking to the camera."),
    ConfirmOnCamera("Confirm on the camera", "Press OK when the camera asks to pair with this phone."),
    Connected("Connected", "Waiting for the camera to ask for location. If it never does, turn on location info in the camera's Bluetooth settings."),
    WaitingForFix("Waiting for GPS", "Looking for a position fix. It helps to be outside."),
    Sending("Sending GPS to the camera", ""),
    NeedsRepair("Pair again", "The camera does not know this phone any more."),
    ;

    /** The camera is in reach but not on, so CamLink leaves it alone until it wakes or the user asks for it. */
    val resting: Boolean get() = this == Asleep || this == SwitchedOff
}

class SentFix(
    val latitude: Double,
    val longitude: Double,
    val altitudeM: Double,
    val accuracyM: Float?,
    /** SystemClock.elapsedRealtime() when it was written to the camera. */
    val atElapsedMs: Long,
)

data class LinkStatus(
    val phase: Phase = Phase.Off,
    /** Overrides the phase's hint when there is something more specific to say. */
    val message: String = "",
    val sentCount: Int = 0,
    val lastSent: SentFix? = null,
    val log: List<String> = emptyList(),
    /** What the backup is doing at the moment, for the notification. Empty when it is doing nothing. */
    val backup: String = "",
) {
    val detail: String get() = message.ifEmpty { phase.hint }

    /** True while there is a working link to the camera, so a command can reach it. */
    val connected: Boolean get() = phase == Phase.Connected || phase == Phase.WaitingForFix || phase == Phase.Sending
}

/**
 * What the camera last said about itself while nothing was connected to it. Times are SystemClock.elapsedRealtime(). [onAtMs] is when it last said that it
 * is on, 0 for never. [signal] is how strong it comes in, in dBm. That goes up and down by ten from one time to the next, so it is an average.
 */
class Heard(val power: CameraPower, val sinceMs: Long, val atMs: Long, val onAtMs: Long, val signal: Int)

/** Result of asking the Bluetooth service to wake and join the camera's Wi-Fi network. */
sealed interface WifiHandoffResult {
    class Joined(val network: CameraNetwork) : WifiHandoffResult

    /** [tried] when it is no use to try again right away: that has been done long enough. [hungUp] when the camera ended the Bluetooth link meanwhile. */
    class Failed(val reason: String, val tried: Boolean = false, val hungUp: Boolean = false) : WifiHandoffResult
}

/** Things the screen asks the service to do with the camera. */
sealed interface CameraCommand {
    data object TakePhoto : CameraCommand

    /** Wake the camera's Wi-Fi over Bluetooth, join it, and return the bound network. Nobody needs it anymore when [result] is no longer active. */
    class AcquireWifi(
        val onStatus: (String) -> Unit,
        val result: CompletableDeferred<WifiHandoffResult>,
    ) : CameraCommand

    /** Leave the camera's Wi-Fi network and tell the camera to switch its Wi-Fi off. */
    data object ReleaseWifi : CameraCommand

    /** The backup, for which the camera was woken up, is done with it. */
    data object Rest : CameraCommand

    /** Research only (sent by the debug build's receiver): read everything readable and subscribe to everything that notifies. */
    data object DebugExplore : CameraCommand

    /** Research only: write raw bytes to one of Canon's characteristics (the service is the characteristic id with 0000 as its last half). */
    class DebugWrite(val characteristic: java.util.UUID, val value: ByteArray) : CameraCommand

    /** Research only: drive the camera's Wi-Fi hand-off by hand. [action] is "ap", "start", "startwpa2", "stop", "join", "joinwpa2", "leave". */
    class DebugWifi(val action: String) : CameraCommand
}

/** The one place the service writes what it is doing and the screen and notification read it. */
object LinkBus {
    private val _status = MutableStateFlow(LinkStatus())
    val status: StateFlow<LinkStatus> = _status.asStateFlow()

    private val _commands = MutableSharedFlow<CameraCommand>(extraBufferCapacity = 8)

    /** Commands for the camera; the service listens only while it has a link, so a command with no link is dropped. */
    val commands: SharedFlow<CameraCommand> = _commands.asSharedFlow()

    fun send(command: CameraCommand) {
        _commands.tryEmit(command)
    }

    /** Asks [LinkService] to wake and join the camera's Wi-Fi over Bluetooth. Waits briefly if BLE is mid-reconnect. */
    suspend fun acquireWifi(onStatus: (String) -> Unit = {}): WifiHandoffResult {
        // opening live view or the photos is using the camera: it may be woken, and then the link takes a few seconds to come up
        val wasAsleep = _status.value.phase.resting
        if (wasAsleep) onStatus("Waking the camera…")
        wake(quietly = _quiet.value)
        if (!_status.value.connected) {
            val phase = _status.value.phase
            if (phase == Phase.Searching || phase == Phase.Connecting || phase == Phase.Waiting || phase.resting) {
                onStatus("Waiting for Bluetooth camera link…")
                val up = withTimeoutOrNull(if (wasAsleep) 15_000 else 6_000) {
                    _status.first { it.connected }
                }
                if (up == null) {
                    return WifiHandoffResult.Failed("Camera is not connected over Bluetooth.")
                }
            } else {
                return WifiHandoffResult.Failed("Camera is not connected over Bluetooth.")
            }
        }
        val answer = CompletableDeferred<WifiHandoffResult>()
        var result: WifiHandoffResult? = null
        try {
            _commands.tryEmit(CameraCommand.AcquireWifi(onStatus, answer))
            // the camera may need a minute until its Wi-Fi is free, and joining it takes up to another two
            result = withTimeoutOrNull(200_000) { answer.await() }
            return result ?: WifiHandoffResult.Failed("Timed out waiting for the camera's Wi-Fi.")
        } finally {
            // The screen was closed, or the time is up. The service must not join the network for nobody: the phone would stay in it, cut off from
            // the internet. If it has joined it at this very moment, it has to leave it again.
            if (result == null && !answer.completeExceptionally(CancellationException("not needed anymore"))) releaseWifi()
        }
    }

    fun releaseWifi() {
        _commands.tryEmit(CameraCommand.ReleaseWifi)
    }

    private val _wake = MutableSharedFlow<Unit>(extraBufferCapacity = 1)

    /** Requests to connect even though the camera is asleep. Only the service listens, and only while it waits for the camera. */
    val wakeRequests: SharedFlow<Unit> = _wake.asSharedFlow()

    /**
     * The camera is needed now: if CamLink is leaving a sleeping camera alone, it connects anyway, which wakes it. [quietly] when it is not the user
     * who needs it (see [quiet]).
     */
    fun wake(quietly: Boolean = false) {
        if (!quietly) _quiet.value = false else if (!_status.value.connected) _quiet.value = true
        _wake.tryEmit(Unit)
    }

    private val _quiet = MutableStateFlow(false)

    /**
     * The link is up only because the backup fetches photos by itself. Nobody is watching: no GPS for the camera, no vibration, and no question on the
     * phone's screen.
     */
    val quiet: StateFlow<Boolean> = _quiet.asStateFlow()

    /** Somebody is using the camera after all, or the link has ended. */
    fun endQuiet() {
        _quiet.value = false
    }

    private val _heard = MutableStateFlow<Heard?>(null)

    /** Changes with everything the camera says while nothing is connected to it; null while CamLink is not listening. */
    val heard: StateFlow<Heard?> = _heard.asStateFlow()

    fun heard(power: CameraPower, nowMs: Long, signal: Int) {
        _heard.update { before ->
            Heard(
                power,
                sinceMs = if (before?.power == power) before.sinceMs else nowMs,
                atMs = nowMs,
                onAtMs = if (power == CameraPower.On) nowMs else before?.onAtMs ?: 0,
                signal = if (before == null) signal else ((before.signal * 3 + signal) / 4f).roundToInt(),
            )
        }
    }

    fun stoppedListening() {
        _heard.value = null
    }

    fun setBackup(doing: String) {
        _status.update { it.copy(backup = doing) }
    }

    private val _nearby = MutableSharedFlow<Unit>(extraBufferCapacity = 1)

    /** Fires when Android reports that the camera has appeared (switched on or woken up). */
    val nearby: SharedFlow<Unit> = _nearby.asSharedFlow()

    fun cameraNearby() {
        _nearby.tryEmit(Unit)
    }

    fun setPhase(phase: Phase, message: String = "") {
        if (_status.value.phase != phase) log("state: ${phase.title}")
        _status.update { it.copy(phase = phase, message = message) }
    }

    fun sent(fix: SentFix) {
        _status.update { it.copy(phase = Phase.Sending, message = "", lastSent = fix, sentCount = it.sentCount + 1) }
    }

    /** Where log lines are also written, so a run survives the phone losing its debugging connection. Set once by the Application. */
    @Volatile
    var fileSink: ((String) -> Unit)? = null

    fun log(line: String) {
        Log.i("CamLink", line)
        val stamped = "${LocalTime.now().withNano(0)}  $line"
        _status.update { it.copy(log = (it.log + stamped).takeLast(MAX_LOG_LINES)) }
        fileSink?.invoke(stamped)
    }

    private const val MAX_LOG_LINES = 80
}
