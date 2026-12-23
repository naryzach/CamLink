package com.naryzach.camlink.gopro

import com.naryzach.camlink.ble.GattTransport
import com.naryzach.camlink.ble.Incoming
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.time.ZonedDateTime
import java.util.UUID

/**
 * One Bluetooth connection to a GoPro: wait until it answers, tell it who we are the first time, set its clock, then work the shutter and switch
 * its Wi-Fi on and off. Bluetooth bonding is the caller's job and must be done before [run].
 */
class GoProSession(
    private val gatt: GattTransport,
    private val alreadyPaired: Boolean,
    private val phoneName: String,
    /** The time to set the camera's clock to, or null to leave its clock alone. */
    private val clock: () -> ZonedDateTime? = { null },
    private val log: (String) -> Unit = {},
) {
    enum class Stage { Starting, Ready }

    sealed interface Failure {
        data object NotAGoPro : Failure

        /** It is a GoPro, but it did not take our subscriptions or never became ready. */
        data class NoAnswer(val why: String) : Failure
    }

    class AccessPoint(val ssid: String, val password: String)

    private val _stage = MutableStateFlow(Stage.Starting)
    val stage: StateFlow<Stage> = _stage.asStateFlow()

    private val _status = MutableStateFlow(GoProStatus())
    val status: StateFlow<GoProStatus> = _status.asStateFlow()

    var model: String = ""
        private set

    /** While true the camera is told to stay on. Only for as long as its Wi-Fi is in use: otherwise its own auto power off decides. */
    private val stayOn = MutableStateFlow(false)

    private class Question(val from: UUID, val isAnswer: (ByteArray) -> Boolean) {
        val answer = CompletableDeferred<ByteArray>()
    }

    private val asking = Mutex()

    @Volatile
    private var question: Question? = null
    private val assemblers = HashMap<UUID, GoProPackets.Assembler>()

    /** Runs the session. Returns only if it could not be set up; otherwise it goes on until it is cancelled. */
    suspend fun run(): Failure? = coroutineScope {
        // start listening before the first write so no answer can be missed
        val listener = launch(start = CoroutineStart.UNDISPATCHED) { gatt.incoming.collect(::onIncoming) }
        val failure = setUp()
        if (failure != null) {
            listener.cancel()
            return@coroutineScope failure
        }
        launch {
            stayOn.collectLatest { on ->
                while (on) {
                    ask(GoProProtocol.SETTINGS, GoProProtocol.keepAlive())
                    delay(GoProProtocol.KEEP_ALIVE_MS)
                }
            }
        }
        awaitCancellation()
    }

    private suspend fun setUp(): Failure? {
        if (!gatt.hasService(GoProProtocol.CONTROL_SERVICE)) return Failure.NotAGoPro
        // the camera forgets these with every connection
        for (reply in listOf(GoProProtocol.COMMAND_REPLY, GoProProtocol.SETTINGS_REPLY, GoProProtocol.QUERY_REPLY)) {
            if (!gatt.enableIndications(GoProProtocol.CONTROL_SERVICE, reply)) return Failure.NoAnswer("could not subscribe to the camera's answers")
        }
        val canFinishPairing = gatt.hasService(GoProProtocol.MANAGEMENT_SERVICE) &&
            gatt.enableIndications(GoProProtocol.MANAGEMENT_SERVICE, GoProProtocol.MANAGEMENT_REPLY)

        val info = withTimeoutOrNull(READY_TIMEOUT_MS) {
            var answer: ByteArray?
            while (true) {
                answer = ask(GoProProtocol.COMMAND, GoProProtocol.hardwareInfo())
                if (answer.succeeded()) break
                delay(500)
            }
            answer
        } ?: return Failure.NoAnswer("the camera did not become ready")
        GoProProtocol.parseHardwareInfo(info)?.let {
            model = it.model
            log("camera is a ${it.model}, firmware ${it.firmware}")
        }

        if (!alreadyPaired && canFinishPairing) {
            // the camera works without this, but its screen stays on "pairing"
            val told = ask(GoProProtocol.MANAGEMENT, GoProProtocol.pairingFinished(phoneName))
            log("told the camera pairing is finished: ${told != null}")
        }
        clock()?.let { now ->
            // older models know no time zones and refuse the first form
            val set = ask(GoProProtocol.COMMAND, GoProProtocol.setLocalTime(now)).succeeded() ||
                ask(GoProProtocol.COMMAND, GoProProtocol.setTime(now)).succeeded()
            log("clock set from the phone: $set")
        }
        // the answer holds the current values; changes follow by themselves
        val watching = ask(GoProProtocol.QUERY, GoProProtocol.query(GoProProtocol.QUERY_WATCH_STATUS, GoProStatus.WATCHED))
        if (watching.succeeded()) takeStatuses(watching!!) else log("the camera did not agree to report its status")
        _stage.value = Stage.Ready
        return null
    }

    /**
     * Presses the shutter: takes a photo, or starts recording in the video and time lapse modes; if the camera is recording, stops it.
     * Null when it worked, otherwise what went wrong.
     */
    suspend fun pressShutter(): String? {
        if (_stage.value != Stage.Ready) return "the camera is not ready yet"
        // do not trust a status that may have been missed: starting and stopping are opposites
        refresh(listOf(GoProStatus.ENCODING, GoProStatus.BUSY, GoProStatus.CARD, GoProStatus.OVERHEATING))
        val stop = _status.value.encoding
        if (!stop) {
            _status.value.problem?.let { return it }
            // it takes no commands while it is busy (saving the last shot, for example)
            waitForStatus(BUSY_TIMEOUT_MS, listOf(GoProStatus.BUSY)) { !it.busy } ?: return "the camera is busy"
        }
        val answer = ask(GoProProtocol.COMMAND, GoProProtocol.shutter(on = !stop))
        return when {
            answer.succeeded() -> null
            answer == null -> "the camera did not answer"
            else -> "the camera refused"
        }
    }

    /** Switches the camera's Wi-Fi on, keeps the camera awake for it, and gives the network's name and password. Null when that failed. */
    suspend fun startWifi(): AccessPoint? {
        val ssid = readText(GoProProtocol.WIFI_NAME)
        val password = readText(GoProProtocol.WIFI_PASSWORD)
        if (ssid.isEmpty() || password.isEmpty()) {
            log("the camera did not give its Wi-Fi name and password")
            return null
        }
        stayOn.value = true
        if (!ask(GoProProtocol.COMMAND, GoProProtocol.wifi(on = true)).succeeded()) {
            log("the camera did not accept the Wi-Fi command")
            stayOn.value = false
            return null
        }
        if (waitForStatus(WIFI_TIMEOUT_MS, listOf(GoProStatus.WIFI_ON)) { it.wifiOn } == null) {
            log("the camera's Wi-Fi did not come up")
            stopWifi()
            return null
        }
        return AccessPoint(ssid, password)
    }

    /** Switches the camera's Wi-Fi off and lets the camera sleep again. */
    suspend fun stopWifi(): Boolean {
        stayOn.value = false
        return ask(GoProProtocol.COMMAND, GoProProtocol.wifi(on = false)).succeeded()
    }

    /** Switches the camera off, unless it is recording: then somebody is using it after all. */
    suspend fun sleep() {
        stopWifi()
        if (_status.value.encoding) return
        log("sending the camera back to sleep")
        ask(GoProProtocol.COMMAND, GoProProtocol.sleep())
    }

    private suspend fun readText(characteristic: UUID): String =
        gatt.read(GoProProtocol.WIFI_SERVICE, characteristic)?.let { String(it, Charsets.UTF_8).trimEnd('\u0000') }.orEmpty()

    private suspend fun refresh(ids: List<Int>) {
        val answer = ask(GoProProtocol.QUERY, GoProProtocol.query(GoProProtocol.QUERY_STATUS, ids))
        if (answer.succeeded()) takeStatuses(answer!!)
    }

    /** Waits for the camera's status to match, asking for [ids] now and then in case a change was not reported. Null when it took too long. */
    private suspend fun waitForStatus(timeoutMs: Long, ids: List<Int>, matches: (GoProStatus) -> Boolean): GoProStatus? = withTimeoutOrNull(timeoutMs) {
        while (true) {
            val seen = withTimeoutOrNull(STATUS_ASK_MS) { _status.first(matches) }
            if (seen != null) return@withTimeoutOrNull seen
            refresh(ids)
        }
        @Suppress("UNREACHABLE_CODE")
        null
    }

    private fun takeStatuses(message: ByteArray) {
        val news = GoProProtocol.parseStatuses(message)
        if (news.isNotEmpty()) _status.update { it + news }
    }

    private fun ByteArray?.succeeded(): Boolean = this != null && size >= 2 && this[1].toInt() == GoProProtocol.STATUS_OK

    /** Sends [message] and waits for its answer. One at a time: the answers carry only the command's id. Null when none came. */
    private suspend fun ask(to: UUID, message: ByteArray): ByteArray? = asking.withLock {
        val service = if (to == GoProProtocol.MANAGEMENT) GoProProtocol.MANAGEMENT_SERVICE else GoProProtocol.CONTROL_SERVICE
        val pending = when (to) {
            GoProProtocol.MANAGEMENT -> Question(GoProProtocol.MANAGEMENT_REPLY, GoProProtocol::isPairingReply)
            GoProProtocol.SETTINGS -> Question(GoProProtocol.SETTINGS_REPLY) { it[0] == message[0] }
            GoProProtocol.QUERY -> Question(GoProProtocol.QUERY_REPLY) { it[0] == message[0] }
            else -> Question(GoProProtocol.COMMAND_REPLY) { it[0] == message[0] }
        }
        question = pending
        try {
            for (packet in GoProPackets.split(message)) if (!gatt.write(service, to, packet)) return@withLock null
            withTimeoutOrNull(ANSWER_TIMEOUT_MS) { pending.answer.await() }
        } finally {
            question = null
        }
    }

    private fun onIncoming(packet: Incoming) {
        val message = assemblers.getOrPut(packet.characteristic) { GoProPackets.Assembler() }.add(packet.value) ?: return
        if (packet.characteristic == GoProProtocol.QUERY_REPLY && (message[0].toInt() and 0xFF) == GoProProtocol.QUERY_STATUS_CHANGED) {
            takeStatuses(message)
            return
        }
        question?.let { if (it.from == packet.characteristic && it.isAnswer(message)) it.answer.complete(message) }
    }

    private companion object {
        const val ANSWER_TIMEOUT_MS = 4_000L

        /** A camera woken from sleep has to boot first. */
        const val READY_TIMEOUT_MS = 25_000L
        const val BUSY_TIMEOUT_MS = 5_000L
        const val WIFI_TIMEOUT_MS = 20_000L
        const val STATUS_ASK_MS = 1_000L
    }
}
