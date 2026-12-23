package com.naryzach.camlink.gopro

import java.io.ByteArrayOutputStream
import java.time.ZonedDateTime
import java.util.UUID

/**
 * GoPro's published Bluetooth protocol ("Open GoPro", https://gopro.github.io/OpenGoPro/docs/ble): the ids and message layouts CamLink uses.
 * Numbers are big endian. A message is cut into packets of at most 20 bytes (see [GoProPackets]).
 */
object GoProProtocol {
    /** GoPro's own 128-bit ids differ only in these four hex digits. */
    private fun gp(id: String): UUID = UUID.fromString("b5f9$id-aa8d-11e3-9046-0002a5d5c51b")

    /** Every GoPro advertises this one, asleep or awake. It also holds the command, settings and query characteristics. */
    val CONTROL_SERVICE: UUID = UUID.fromString("0000fea6-0000-1000-8000-00805f9b34fb")
    val COMMAND: UUID = gp("0072")
    val COMMAND_REPLY: UUID = gp("0073")
    val SETTINGS: UUID = gp("0074")
    val SETTINGS_REPLY: UUID = gp("0075")
    val QUERY: UUID = gp("0076")
    val QUERY_REPLY: UUID = gp("0077")

    val WIFI_SERVICE: UUID = gp("0001")
    val WIFI_NAME: UUID = gp("0002")
    val WIFI_PASSWORD: UUID = gp("0003")

    val MANAGEMENT_SERVICE: UUID = gp("0090")
    val MANAGEMENT: UUID = gp("0091")
    val MANAGEMENT_REPLY: UUID = gp("0092")

    const val CMD_SHUTTER = 0x01
    const val CMD_SLEEP = 0x05
    const val CMD_SET_TIME = 0x0D
    const val CMD_SET_LOCAL_TIME = 0x0F
    const val CMD_WIFI = 0x17
    const val CMD_HARDWARE_INFO = 0x3C
    const val SETTING_KEEP_ALIVE = 0x5B

    const val QUERY_STATUS = 0x13
    const val QUERY_WATCH_STATUS = 0x53
    const val QUERY_STATUS_CHANGED = 0x93

    const val STATUS_OK = 0

    /** Answer to the first commands while the camera is still starting up: ask again. */
    const val STATUS_NOT_READY = 2

    /** GoPro asks for a sign of life this often; without one the camera follows its own auto power off. */
    const val KEEP_ALIVE_MS = 3_000L

    fun shutter(on: Boolean): ByteArray = byteArrayOf(CMD_SHUTTER.toByte(), 1, if (on) 1 else 0)

    /** The camera switches itself off, as with its button, and ends the connection. */
    fun sleep(): ByteArray = byteArrayOf(CMD_SLEEP.toByte())

    fun wifi(on: Boolean): ByteArray = byteArrayOf(CMD_WIFI.toByte(), 1, if (on) 1 else 0)

    fun hardwareInfo(): ByteArray = byteArrayOf(CMD_HARDWARE_INFO.toByte())

    fun keepAlive(): ByteArray = byteArrayOf(SETTING_KEEP_ALIVE.toByte(), 1, 0x42)

    fun query(id: Int, statuses: List<Int>): ByteArray = byteArrayOf(id.toByte()) + ByteArray(statuses.size) { statuses[it].toByte() }

    /**
     * The camera's clock: local time, how far that is from UTC in minutes (summer time included, the way GoPro's own code computes it), and whether
     * summer time is on.
     */
    fun setLocalTime(now: ZonedDateTime): ByteArray {
        val offset = now.offset.totalSeconds / 60
        val summer = now.zone.rules.isDaylightSavings(now.toInstant())
        return byteArrayOf(CMD_SET_LOCAL_TIME.toByte(), 10) + dateTime(now) + byteArrayOf((offset shr 8).toByte(), offset.toByte(), if (summer) 1 else 0)
    }

    /** The same without the time zone, for cameras that do not take [setLocalTime]. */
    fun setTime(now: ZonedDateTime): ByteArray = byteArrayOf(CMD_SET_TIME.toByte(), 7) + dateTime(now)

    private fun dateTime(now: ZonedDateTime): ByteArray = byteArrayOf(
        (now.year shr 8).toByte(), now.year.toByte(), now.monthValue.toByte(), now.dayOfMonth.toByte(),
        now.hour.toByte(), now.minute.toByte(), now.second.toByte(),
    )

    private const val FEATURE_NETWORK = 0x03
    private const val ACTION_PAIRING = 0x01

    /** Tells a newly paired camera that pairing is finished, which ends its "waiting for the app" screen. A protobuf message (RequestPairingFinish). */
    fun pairingFinished(phoneName: String): ByteArray {
        val name = phoneName.ifBlank { "CamLink" }.toByteArray(Charsets.UTF_8).let { if (it.size <= 100) it else "CamLink".toByteArray() }
        // field 1, the result: 0 = success; field 2, the phone's name: must not be empty
        return byteArrayOf(FEATURE_NETWORK.toByte(), ACTION_PAIRING.toByte(), 0x08, 0, 0x12, name.size.toByte()) + name
    }

    fun isPairingReply(message: ByteArray): Boolean =
        message.size >= 2 && message[0].toInt() == FEATURE_NETWORK && (message[1].toInt() and 0xFF) == (ACTION_PAIRING or 0x80)

    class HardwareInfo(val model: String, val firmware: String)

    /** Reads the answer to [hardwareInfo]: after the id and result, fields of [length][bytes] in a fixed order. Null when it is cut short. */
    fun parseHardwareInfo(reply: ByteArray): HardwareInfo? {
        val fields = ArrayList<ByteArray>()
        var at = 2
        while (at < reply.size && fields.size < 4) {
            val length = reply[at].toInt() and 0xFF
            if (at + 1 + length > reply.size) return null
            fields += reply.copyOfRange(at + 1, at + 1 + length)
            at += 1 + length
        }
        if (fields.size < 4) return null
        fun text(i: Int) = String(fields[i], Charsets.UTF_8).trim { it <= ' ' }
        return HardwareInfo(model = text(1), firmware = text(3))
    }

    /** Reads the [id][length][value] entries of a status answer or a "status changed" message (which start after the query id and result). */
    fun parseStatuses(reply: ByteArray): Map<Int, Long> {
        val out = LinkedHashMap<Int, Long>()
        var at = 2
        while (at + 2 <= reply.size) {
            val id = reply[at].toInt() and 0xFF
            val length = reply[at + 1].toInt() and 0xFF
            val start = at + 2
            if (start + length > reply.size) break
            // longer ones are texts (such as the network's name), which nothing here needs
            if (length in 1..8) out[id] = (start until start + length).fold(0L) { sum, i -> (sum shl 8) or (reply[i].toLong() and 0xFF) }
            at = start + length
        }
        return out
    }
}

/** Cuts messages into Bluetooth packets and puts the camera's packets back together. */
object GoProPackets {
    private const val PACKET = 20
    private const val CONTINUES = 0x80
    private const val LENGTH_13 = 0x20
    private const val LENGTH_16 = 0x40

    /** Always with the two-byte length, which GoPro recommends because it fits every message we may send. */
    fun split(message: ByteArray): List<ByteArray> {
        require(message.size < 0x2000) { "too long for one message" }
        val first = minOf(message.size, PACKET - 2)
        val out = mutableListOf(byteArrayOf((LENGTH_13 or (message.size shr 8)).toByte(), message.size.toByte()) + message.copyOfRange(0, first))
        var at = first
        var count = 0
        while (at < message.size) {
            val end = minOf(message.size, at + PACKET - 1)
            out += byteArrayOf((CONTINUES or (count and 0x0F)).toByte()) + message.copyOfRange(at, end)
            count++
            at = end
        }
        return out
    }

    /** Collects the packets of one characteristic. Each needs its own, because their messages can arrive interleaved. */
    class Assembler {
        private var wanted = -1
        private var next = 0
        private val body = ByteArrayOutputStream()

        /** The whole message once [packet] completes it, otherwise null. A message with a packet missing is dropped. */
        fun add(packet: ByteArray): ByteArray? {
            if (packet.isEmpty()) return null
            val head = packet[0].toInt() and 0xFF
            val from: Int
            if (head and CONTINUES != 0) {
                if (wanted < 0) return null
                if (head and 0x0F != next) {
                    wanted = -1
                    return null
                }
                next = (next + 1) and 0x0F
                from = 1
            } else {
                body.reset()
                next = 0
                fun byte(i: Int) = if (i < packet.size) packet[i].toInt() and 0xFF else 0
                when (head and 0x60) {
                    0 -> { wanted = head and 0x1F; from = 1 }
                    LENGTH_13 -> { wanted = ((head and 0x1F) shl 8) or byte(1); from = 2 }
                    LENGTH_16 -> { wanted = (byte(1) shl 8) or byte(2); from = 3 }
                    else -> { wanted = -1; return null }
                }
            }
            if (from < packet.size) body.write(packet, from, packet.size - from)
            if (body.size() < wanted) return null
            val message = body.toByteArray().copyOf(wanted)
            wanted = -1
            return message.takeIf { it.isNotEmpty() }
        }
    }
}
