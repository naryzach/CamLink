package com.naryzach.camlink.canon

import com.naryzach.camlink.ble.GattTransport
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The camera's Wi-Fi hand-off over Bluetooth, the way Camera Connect does it (read from its code, then confirmed against an EOS R6 Mark II
 * on 2026-12-01): ask for the access point settings with 0a, read the camera network's name, password and security types, and later
 * start the camera's own network. Needs a link set up with [CanonSession]'s reconnect path (no identity re-sent), or the camera ignores it.
 */
class WifiHandoff(private val gatt: GattTransport, private val log: (String) -> Unit = {}) {

    /** What the camera said in answer to "0a": where it will be on its own network. */
    data class Answer(val ip: String, val bssid: String, val waitMs: Int)

    /** The camera's own network. [ssid] and [password] stay empty until the camera has actually made the network (not seen filled yet). */
    data class AccessPoint(
        val ip: String,
        val bssid: String,
        /** How long Camera Connect waits after "start" before joining. */
        val waitMs: Int,
        val ssid: String,
        val password: String,
        /** For example 22 and 9 (WPA3) on the R6 Mark II. */
        val securityTypes: List<Int>,
    ) {
        val hasCredentials: Boolean get() = ssid.isNotEmpty() && password.isNotEmpty()
    }

    sealed interface StartResult {
        /** The camera started its network and says it is ready. */
        data object Ready : StartResult

        /** The camera refuses, but only because its network is still on from the last time. It can be joined as it is. */
        data object StillOn : StartResult

        /** The camera said no; [subCode] 7 ([BUSY]) means its Wi-Fi is busy, see [startWhenFree]. */
        data class Refused(val subCode: Int) : StartResult

        /** No answer at all (the camera ignores the command until the reconnect steps have been done). */
        data object NoAnswer : StartResult
    }

    /**
     * What the camera told us at the start of this connection. The camera answers "0a" only once per connection (a second one gets no answer),
     * so everything that needs the settings later (the join) must use this copy.
     */
    @Volatile
    var lastAccessPoint: AccessPoint? = null
        private set

    /** Asks the camera for its access point settings and reads them. Null when the camera does not answer. */
    suspend fun requestAccessPoint(timeoutMs: Long = 4_000): AccessPoint? = coroutineScope {
        // listen before writing so the answer, which can arrive before the write is even acknowledged, is never missed
        val reply = async(start = CoroutineStart.UNDISPATCHED) {
            withTimeoutOrNull(timeoutMs) { gatt.incoming.first { it.characteristic == CanonProtocol.CHR_WIFI_COMMAND }.value }
        }
        if (!gatt.write(CanonProtocol.WIFI_SERVICE, CanonProtocol.CHR_WIFI_COMMAND, CanonProtocol.WIFI_REQUEST_AP)) {
            reply.cancel()
            log("wifi: could not ask the camera for its network")
            return@coroutineScope null
        }
        val bytes = reply.await()
        if (bytes == null) {
            log("wifi: the camera did not answer")
            return@coroutineScope null
        }
        val answer = parseAnswer(bytes)
        if (answer == null) {
            log("wifi: could not understand the camera's answer: ${bytes.toHex()}")
            return@coroutineScope null
        }
        val ssid = gatt.read(CanonProtocol.WIFI_SERVICE, CanonProtocol.CHR_WIFI_SSID)?.let(::asciiText).orEmpty()
        val password = gatt.read(CanonProtocol.WIFI_SERVICE, CanonProtocol.CHR_WIFI_PASSWORD)?.let(::asciiText).orEmpty()
        val security = gatt.read(CanonProtocol.WIFI_SERVICE, CanonProtocol.CHR_WIFI_SECURITY)?.let(::parseSecurityTypes).orEmpty()
        // never log the password itself
        log("wifi: camera at ${answer.ip} (${answer.bssid}), network '${ssid}', password ${password.length} characters, security $security")
        AccessPoint(answer.ip, answer.bssid, answer.waitMs, ssid, password, security).also { lastAccessPoint = it }
    }

    /** Just reads the three characteristics again: the network name, the password and the security types. */
    suspend fun readNetwork(): Triple<String, String, List<Int>> {
        val ssid = gatt.read(CanonProtocol.WIFI_SERVICE, CanonProtocol.CHR_WIFI_SSID)?.let(::asciiText).orEmpty()
        val password = gatt.read(CanonProtocol.WIFI_SERVICE, CanonProtocol.CHR_WIFI_PASSWORD)?.let(::asciiText).orEmpty()
        val security = gatt.read(CanonProtocol.WIFI_SERVICE, CanonProtocol.CHR_WIFI_SECURITY)?.let(::parseSecurityTypes).orEmpty()
        return Triple(ssid, password, security)
    }

    /** Starts the camera's own network. Plain 01 uses the camera's default (WPA3 on R6 II); [wpa2] sends security type 9 (WPA2-PSK). */
    suspend fun start(wpa2: Boolean = false, timeoutMs: Long = 8_000): StartResult = coroutineScope {
        val outcome = async(start = CoroutineStart.UNDISPATCHED) {
            withTimeoutOrNull(timeoutMs) {
                gatt.incoming.first { message ->
                    if (message.characteristic != CanonProtocol.CHR_WIFI_STATUS || message.value.size < 2) return@first false
                    val code = message.value[0].toInt() and 0xFF
                    val sub = message.value[1].toInt() and 0xFF
                    (code == 2 && sub == 3) || (code == 1 && sub in 4..9)
                }.value
            }
        }
        val command = if (wpa2) CanonProtocol.WIFI_START_WPA2 else CanonProtocol.WIFI_START
        if (!gatt.write(CanonProtocol.WIFI_SERVICE, CanonProtocol.CHR_WIFI_COMMAND, command)) {
            outcome.cancel()
            return@coroutineScope StartResult.NoAnswer
        }
        val status = outcome.await() ?: return@coroutineScope StartResult.NoAnswer
        if ((status[0].toInt() and 0xFF) == 2) StartResult.Ready else StartResult.Refused(status[1].toInt() and 0xFF)
    }

    /**
     * Like [start], but does not give up on a camera whose Wi-Fi is busy. On the R6 Mark II that has one of two reasons:
     * - It uses it itself. When it sends its photos to image.canon by itself, it refuses from about 12 seconds after it is switched on, for 10 to
     *   40 seconds. So this asks again and again, but for no longer than [patienceMs], and only as long as the network is [wanted].
     * - Its network is still on from the last time. That happens when no app got through to it then: it ignores [stop] and waits for one for some
     *   three minutes. [onTheAir] tells whether the phone sees that network.
     */
    suspend fun startWhenFree(
        wpa2: Boolean = false,
        patienceMs: Long = 60_000,
        wanted: () -> Boolean = { true },
        onTheAir: () -> Boolean = { false },
        onBusy: (waitedMs: Long) -> Unit = {},
    ): StartResult {
        var result = start(wpa2)
        var waited = 0L
        while (result == StartResult.Refused(BUSY) && waited < patienceMs && wanted()) {
            onBusy(waited)
            repeat((ASK_AGAIN_MS / LOOK_MS).toInt()) {
                if (onTheAir()) return StartResult.StillOn
                delay(LOOK_MS)
            }
            waited += ASK_AGAIN_MS
            if (wanted()) result = start(wpa2)
        }
        return result
    }

    /** Turns the camera's network off again. The R6 Mark II only does that once an app has got through to it over the network. */
    suspend fun stop(): Boolean = gatt.write(CanonProtocol.WIFI_SERVICE, CanonProtocol.CHR_WIFI_COMMAND, CanonProtocol.WIFI_STOP)

    companion object {
        /** What [StartResult.Refused] says when the camera's Wi-Fi is busy. */
        const val BUSY = 7
        private const val ASK_AGAIN_MS = 3_500L
        private const val LOOK_MS = 500L

        private const val TYPE_IP = 0x10
        private const val TYPE_BSSID = 0x02
        private const val TYPE_WAIT = 0x30

        /**
         * The camera's answer to "0a": two header bytes, then fields of [type, length, value...]. The IP address and hardware address come
         * with their bytes in reverse order, the wait time is in units of 100 ms. Example from the R6 Mark II:
         * 7f10 10040201a8c0 0206ffeeddccbbaa 30013c = 192.168.1.2, aa:bb:cc:dd:ee:ff, 6000 ms.
         */
        fun parseAnswer(bytes: ByteArray): Answer? {
            var ip: String? = null
            var bssid: String? = null
            var waitMs = 0
            var i = 2
            while (i + 2 <= bytes.size) {
                val type = bytes[i].toInt() and 0xFF
                val length = bytes[i + 1].toInt() and 0xFF
                if (i + 2 + length > bytes.size) return null
                val value = bytes.copyOfRange(i + 2, i + 2 + length)
                when (type) {
                    TYPE_IP -> if (length == 4) ip = value.reversedArray().joinToString(".") { (it.toInt() and 0xFF).toString() }
                    TYPE_BSSID -> if (length == 6) bssid = value.reversedArray().joinToString(":") { "%02x".format(it.toInt() and 0xFF) }
                    TYPE_WAIT -> if (length == 1) waitMs = (value[0].toInt() and 0xFF) * 100
                }
                i += 2 + length
            }
            return if (ip != null && bssid != null) Answer(ip, bssid, waitMs) else null
        }

        /** Text up to the first zero byte. */
        fun asciiText(bytes: ByteArray): String {
            val end = bytes.indexOfFirst { it.toInt() == 0 }.let { if (it < 0) bytes.size else it }
            return String(bytes, 0, end, Charsets.US_ASCII).trim()
        }

        /** Up to five little-endian 32-bit numbers, zeros dropped. */
        fun parseSecurityTypes(bytes: ByteArray): List<Int> =
            (0 until bytes.size / 4).map { n ->
                (0 until 4).sumOf { k -> (bytes[n * 4 + k].toInt() and 0xFF) shl (8 * k) }
            }.filter { it != 0 }

        private fun ByteArray.toHex() = joinToString("") { "%02x".format(it.toInt() and 0xFF) }
    }
}
