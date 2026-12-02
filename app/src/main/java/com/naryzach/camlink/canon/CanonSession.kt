package com.naryzach.camlink.canon

import com.naryzach.camlink.ble.GattTransport
import com.naryzach.camlink.ble.Incoming
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** How we introduce ourselves to the camera. The camera remembers the id, so keep the same one for the life of a pairing. */
class PhoneIdentity(val name: String, val id: ByteArray) {
    init {
        require(id.size == ID_BYTES) { "the id must be $ID_BYTES bytes" }
        require(name.isNotEmpty() && name.toByteArray(Charsets.UTF_8).size <= MAX_NAME_BYTES) { "name must be 1..$MAX_NAME_BYTES bytes" }
    }

    companion object {
        const val ID_BYTES = 16

        // one byte of prefix + the name must fit in a single 20-byte write
        const val MAX_NAME_BYTES = 18

        /** "CamLink-1a2b3": a short, recognizable name for the camera's list of paired phones. */
        fun fromId(id: ByteArray): PhoneIdentity {
            val hex = id.joinToString("") { "%02x".format(it.toInt() and 0xFF) }
            return PhoneIdentity("CamLink-" + hex.take(5), id)
        }
    }
}

/**
 * One connection to a Canon camera in "smartphone" mode: introduce ourselves, get the user's OK on the camera (first time only),
 * and answer the camera's request for location. Bluetooth bonding itself (the encryption keys) is the caller's job and must be
 * done before [run].
 *
 * The order of writes follows furble's CanonEOSSmart::_connect, the only known working implementation.
 */
class CanonSession(
    private val gatt: GattTransport,
    private val identity: PhoneIdentity,
    /** True when the camera already knows this phone, so we do not wait for the user to press OK on the camera. */
    private val alreadyPaired: Boolean,
    private val confirmTimeoutMs: Long = 60_000,
    private val log: (String) -> Unit = {},
    /**
     * Reconnect the way Camera Connect does for a camera that already knows the phone (read from its code): no identity, no mode write;
     * read the pairing state, subscribe to everything, ask for the Wi-Fi settings, then say "success". Only used with [alreadyPaired].
     * The older path below re-sent the identity on every reconnect, which the camera probably does not like (links dropped after 44 s).
     */
    private val initPath: Boolean = false,
) {
    /** The camera's Wi-Fi hand-off. Only answers on the reconnect path. */
    val wifi = WifiHandoff(gatt, log)

    private var modeWritten = false

    enum class Stage { Starting, Identifying, ConfirmOnCamera, Paired, LocationOn }

    sealed interface Failure {
        /** The camera does not offer the Canon pairing service (wrong device, or not in smartphone mode). */
        data object NotACanonCamera : Failure

        data class WriteFailed(val step: String) : Failure

        /** The user pressed Cancel on the camera. */
        data object Rejected : Failure

        /** Nobody answered the camera's prompt in time. */
        data object NoConfirmation : Failure
    }

    private val _stage = MutableStateFlow(Stage.Starting)
    val stage: StateFlow<Stage> = _stage.asStateFlow()

    private val _locationOn = MutableStateFlow(false)

    /** True once the camera has asked for location and confirmed it is switched on; [sendLocation] works from then. */
    val locationOn: StateFlow<Boolean> = _locationOn.asStateFlow()

    private val pairResult = MutableStateFlow(NO_ANSWER)

    /**
     * Runs the handshake. Returns the reason if it fails; otherwise it keeps answering the camera until the caller cancels it
     * (when the link drops).
     */
    suspend fun run(): Failure? = coroutineScope {
        val scope: CoroutineScope = this
        // start listening before the first write so no answer can be missed
        val listener = launch(start = CoroutineStart.UNDISPATCHED) { gatt.incoming.collect { onIncoming(it, scope) } }

        val failure = handshake()
        if (failure != null) {
            listener.cancel()
            return@coroutineScope failure
        }
        awaitCancellation()
    }

    /**
     * Takes one photo: presses the shutter button and lets go [holdMs] later. The camera focuses and shoots as it would for a full press.
     * False when the camera is not paired yet or a write failed.
     */
    suspend fun takePhoto(holdMs: Long = 150): Boolean {
        if (_stage.value != Stage.Paired && _stage.value != Stage.LocationOn) return false
        if (!modeWritten) {
            // the reconnect path leaves the mode alone until the first shot, as Camera Connect does when remote control starts
            if (!gatt.write(CanonProtocol.MODE_SERVICE, CanonProtocol.CHR_MODE, CanonProtocol.MODE_SHOOT)) return false
            modeWritten = true
        }
        if (!gatt.write(CanonProtocol.MODE_SERVICE, CanonProtocol.CHR_SHUTTER, CanonProtocol.SHUTTER_PRESS)) return false
        delay(holdMs)
        // if the release is lost the camera would think the button is still down, so try twice
        return gatt.write(CanonProtocol.MODE_SERVICE, CanonProtocol.CHR_SHUTTER, CanonProtocol.SHUTTER_RELEASE) ||
            gatt.write(CanonProtocol.MODE_SERVICE, CanonProtocol.CHR_SHUTTER, CanonProtocol.SHUTTER_RELEASE)
    }

    /** Gives the camera a position. False when location is not switched on yet or the write failed. */
    suspend fun sendLocation(fix: GeoFix): Boolean {
        if (!_locationOn.value) return false
        return gatt.write(CanonProtocol.GEO_SERVICE, CanonProtocol.CHR_GEO, CanonGeo.encode(fix))
    }

    /** Camera Connect's order for a camera that already knows this phone. */
    private suspend fun reconnect(): Failure? {
        log("reconnecting the way Camera Connect does (no identity)")
        val state = gatt.read(CanonProtocol.PAIRING_SERVICE, CanonProtocol.CHR_PAIRING_STATE)
        log("pairing state: ${state?.joinToString("") { "%02x".format(it.toInt() and 0xFF) } ?: "unreadable"}")
        for ((service, characteristic) in CanonProtocol.RECONNECT_SUBSCRIPTIONS) {
            if (gatt.hasService(service)) gatt.enableIndications(service, characteristic)
        }
        gatt.read(CanonProtocol.WIFI_SERVICE, CanonProtocol.CHR_WIFI_CAPS)
        // Camera Connect's last setup step. The answer (and the Wi-Fi settings) come back only on this kind of connection.
        wifi.requestAccessPoint()
        log("saying success")
        if (!gatt.write(CanonProtocol.PAIRING_SERVICE, CanonProtocol.CHR_IDENTITY, CanonProtocol.PAIRING_DONE)) return Failure.WriteFailed("success")
        _stage.value = Stage.Paired
        return null
    }

    /**
     * Camera Connect's exact first-time pairing sequence (verified from com.canon.eos.p.B / g.b / t0.c):
     * 1. Write 01+name to CHR_NAME (00010006) and wait for the user to press OK on the camera (0x02 indication).
     * 2. Read pairing state, subscribe to all Canon characteristics (including Wi-Fi & GPS), read Wi-Fi caps.
     * 3. Write UUID (03), nickname (04), and device type SMARTPHONE (05 02) to CHR_IDENTITY (0001000a).
     * 4. Request Wi-Fi access point config (0a on 00020002) BEFORE writing SUCCESS (01) to 0001000a.
     */
    private suspend fun pairLikeCameraConnect(): Failure? {
        log("pairing from scratch the way Camera Connect does")
        if (!gatt.enableIndications(CanonProtocol.PAIRING_SERVICE, CanonProtocol.CHR_NAME)) log("could not subscribe to the pairing answer")
        val name = identity.name.toByteArray(Charsets.UTF_8)
        log("writing name")
        if (!gatt.write(CanonProtocol.PAIRING_SERVICE, CanonProtocol.CHR_NAME, prefixed(CanonProtocol.STEP_NAME, name))) {
            return Failure.WriteFailed("name")
        }
        if (pairResult.value == NO_ANSWER) {
            _stage.value = Stage.ConfirmOnCamera
            log("waiting for the user to confirm on the camera")
            withTimeoutOrNull(confirmTimeoutMs) { pairResult.first { it != NO_ANSWER } }
        }
        when (pairResult.value) {
            CanonProtocol.PAIR_ACCEPT -> Unit
            NO_ANSWER -> return Failure.NoConfirmation
            else -> return Failure.Rejected
        }
        val state = gatt.read(CanonProtocol.PAIRING_SERVICE, CanonProtocol.CHR_PAIRING_STATE)
        log("pairing state: ${state?.joinToString("") { "%02x".format(it.toInt() and 0xFF) } ?: "unreadable"}")
        for ((service, characteristic) in CanonProtocol.RECONNECT_SUBSCRIPTIONS) {
            if (gatt.hasService(service)) gatt.enableIndications(service, characteristic)
        }
        if (gatt.hasService(CanonProtocol.WIFI_SERVICE)) {
            gatt.read(CanonProtocol.WIFI_SERVICE, CanonProtocol.CHR_WIFI_CAPS)
        }
        val identitySteps = listOf(
            "id" to prefixed(CanonProtocol.STEP_UUID, identity.id),
            "name again" to prefixed(CanonProtocol.STEP_NAME_AGAIN, name),
            "device type" to byteArrayOf(CanonProtocol.STEP_ASK_USER.toByte(), 0x02),
        )
        for ((label, bytes) in identitySteps) {
            log("writing $label")
            if (!gatt.write(CanonProtocol.PAIRING_SERVICE, CanonProtocol.CHR_IDENTITY, bytes)) return Failure.WriteFailed(label)
        }
        if (gatt.hasService(CanonProtocol.WIFI_SERVICE)) {
            wifi.requestAccessPoint()
        }
        log("saying success")
        if (!gatt.write(CanonProtocol.PAIRING_SERVICE, CanonProtocol.CHR_IDENTITY, CanonProtocol.PAIRING_DONE)) return Failure.WriteFailed("success")
        _stage.value = Stage.Paired
        return null
    }

    private suspend fun handshake(): Failure? {
        if (!gatt.hasService(CanonProtocol.PAIRING_SERVICE)) return Failure.NotACanonCamera
        if (initPath) {
            _stage.value = Stage.Identifying
            return if (alreadyPaired) reconnect() else pairLikeCameraConnect()
        }

        _stage.value = Stage.Identifying
        if (!gatt.enableIndications(CanonProtocol.PAIRING_SERVICE, CanonProtocol.CHR_NAME)) log("could not subscribe to the pairing answer")
        if (alreadyPaired) pairResult.value = CanonProtocol.PAIR_ACCEPT

        val name = identity.name.toByteArray(Charsets.UTF_8)
        val steps = buildList {
            add(Triple("name", CanonProtocol.CHR_NAME, prefixed(CanonProtocol.STEP_NAME, name)))
            add(Triple("id", CanonProtocol.CHR_IDENTITY, prefixed(CanonProtocol.STEP_UUID, identity.id)))
            add(Triple("name again", CanonProtocol.CHR_IDENTITY, prefixed(CanonProtocol.STEP_NAME_AGAIN, name)))
            // Only for a first pairing. Sent again to a camera that already knows us (as furble does), the R6 II seems to start a new
            // "pair?" prompt and hangs up about 45 s later when nobody presses OK (seen on 2026-11-30: the link dropped every ~47 s).
            if (!alreadyPaired) add(Triple("ask user", CanonProtocol.CHR_IDENTITY, byteArrayOf(CanonProtocol.STEP_ASK_USER.toByte(), 0x02)))
        }
        for ((label, characteristic, bytes) in steps) {
            log("writing $label")
            if (!gatt.write(CanonProtocol.PAIRING_SERVICE, characteristic, bytes)) return Failure.WriteFailed(label)
        }

        if (pairResult.value == NO_ANSWER) {
            _stage.value = Stage.ConfirmOnCamera
            log("waiting for the user to confirm on the camera")
            withTimeoutOrNull(confirmTimeoutMs) { pairResult.first { it != NO_ANSWER } }
        }
        when (pairResult.value) {
            CanonProtocol.PAIR_ACCEPT -> Unit
            NO_ANSWER -> return Failure.NoConfirmation
            else -> return Failure.Rejected
        }

        _stage.value = Stage.Paired
        if (gatt.hasService(CanonProtocol.GEO_SERVICE)) {
            if (!gatt.enableIndications(CanonProtocol.GEO_SERVICE, CanonProtocol.CHR_GEO_STATUS)) log("could not subscribe to location requests")
        } else {
            log("the camera has no location service")
        }

        log("pairing done")
        if (!gatt.write(CanonProtocol.PAIRING_SERVICE, CanonProtocol.CHR_IDENTITY, CanonProtocol.PAIRING_DONE)) return Failure.WriteFailed("pairing done")
        log("switching to shoot mode")
        if (!gatt.write(CanonProtocol.MODE_SERVICE, CanonProtocol.CHR_MODE, CanonProtocol.MODE_SHOOT)) return Failure.WriteFailed("mode")
        modeWritten = true
        return null
    }

    private fun onIncoming(message: Incoming, scope: CoroutineScope) {
        val first = message.value.firstOrNull()?.toInt()?.and(0xFF) ?: return
        when (message.characteristic) {
            CanonProtocol.CHR_NAME -> {
                log("camera answered pairing: 0x%02x".format(first))
                pairResult.value = first
            }
            CanonProtocol.CHR_GEO_STATUS -> when (first) {
                CanonProtocol.GEO_REQUEST -> {
                    log("camera asked for location")
                    scope.launch {
                        if (!gatt.write(CanonProtocol.GEO_SERVICE, CanonProtocol.CHR_GEO, CanonProtocol.GEO_ENABLE)) log("could not switch location on")
                    }
                }
                CanonProtocol.GEO_SUCCESS -> {
                    log("location is on")
                    _locationOn.value = true
                    _stage.value = Stage.LocationOn
                }
            }
        }
    }

    private fun prefixed(step: Int, data: ByteArray): ByteArray = byteArrayOf(step.toByte()) + data

    private companion object {
        const val NO_ANSWER = 0
    }
}
