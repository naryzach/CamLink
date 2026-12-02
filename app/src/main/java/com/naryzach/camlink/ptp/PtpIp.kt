package com.naryzach.camlink.ptp

import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import javax.net.SocketFactory

/**
 * PTP/IP, the network flavor of the Picture Transfer Protocol that Canon EOS cameras speak on port 15740 (and that Camera Connect's
 * EDSDK uses). Public documentation: the PTP/IP part of CIPA DC-005 and libgphoto2's ptpip.c. All numbers are little endian.
 */
object PtpIp {
    const val PORT = 15740

    const val INIT_COMMAND_REQUEST = 1
    const val INIT_COMMAND_ACK = 2
    const val INIT_EVENT_REQUEST = 3
    const val INIT_EVENT_ACK = 4
    const val INIT_FAIL = 5
    const val OPERATION_REQUEST = 6
    const val OPERATION_RESPONSE = 7
    const val EVENT = 8
    const val START_DATA = 9
    const val DATA = 10
    const val CANCEL = 11
    const val END_DATA = 12

    const val OP_GET_DEVICE_INFO = 0x1001
    const val OP_OPEN_SESSION = 0x1002
    const val OP_CLOSE_SESSION = 0x1003
    const val RESPONSE_OK = 0x2001

    class Packet(val type: Int, val payload: ByteArray)

    fun le(): (Int) -> ByteBuffer = { ByteBuffer.allocate(it).order(ByteOrder.LITTLE_ENDIAN) }

    fun encode(type: Int, payload: ByteArray): ByteArray {
        val buffer = ByteBuffer.allocate(8 + payload.size).order(ByteOrder.LITTLE_ENDIAN)
        buffer.putInt(8 + payload.size).putInt(type).put(payload)
        return buffer.array()
    }

    /** The first packet on the command connection: who we are. The camera may ask its user to approve this name before it answers. */
    fun initCommandRequest(guid: ByteArray, friendlyName: String): ByteArray {
        require(guid.size == 16) { "the GUID is 16 bytes" }
        val name = (friendlyName + "\u0000").toByteArray(Charsets.UTF_16LE)
        val payload = ByteBuffer.allocate(16 + name.size + 4).order(ByteOrder.LITTLE_ENDIAN)
        payload.put(guid).put(name).putInt(0x00010000)
        return encode(INIT_COMMAND_REQUEST, payload.array())
    }

    fun initEventRequest(connectionNumber: Int): ByteArray = encode(INIT_EVENT_REQUEST, le()(4).putInt(connectionNumber).array())

    /** An operation with no data to send: OpenSession, GetDeviceInfo, and so on. */
    fun operationRequest(opcode: Int, transactionId: Int, vararg params: Int): ByteArray = operationRequestWithPhase(opcode, transactionId, 1, params)

    /** [phase] 1 = no data or data comes back, 2 = the PC sends data after this packet (a Start Data and an End Data packet follow). */
    fun operationRequestWithPhase(opcode: Int, transactionId: Int, phase: Int, params: IntArray): ByteArray {
        require(params.size <= 5) { "at most five parameters" }
        val payload = ByteBuffer.allocate(4 + 2 + 4 + 4 * params.size).order(ByteOrder.LITTLE_ENDIAN)
        payload.putInt(phase).putShort(opcode.toShort()).putInt(transactionId)
        params.forEach { payload.putInt(it) }
        return encode(OPERATION_REQUEST, payload.array())
    }

    /** The two packets that carry [data] from us to the camera for operation [transactionId] (small data only: one End Data packet). */
    fun dataOut(transactionId: Int, data: ByteArray): ByteArray {
        val start = encode(START_DATA, le()(12).putInt(transactionId).putLong(data.size.toLong()).array())
        val end = encode(END_DATA, le()(4 + data.size).putInt(transactionId).put(data).array())
        return start + end
    }

    fun readPacket(input: InputStream): Packet {
        val header = ByteArray(8)
        readFully(input, header)
        val head = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
        val length = head.getInt()
        val type = head.getInt()
        if (length < 8 || length > MAX_PACKET) throw IOException("bad PTP/IP packet length $length")
        val payload = ByteArray(length - 8)
        readFully(input, payload)
        return Packet(type, payload)
    }

    private fun readFully(input: InputStream, into: ByteArray) {
        var done = 0
        while (done < into.size) {
            val n = input.read(into, done, into.size - done)
            if (n < 0) throw IOException("the camera closed the connection")
            done += n
        }
    }

    private const val MAX_PACKET = 16 * 1024 * 1024

    /** What an operation returned: the response code, its parameters and any data that came before it. */
    class Reply(val code: Int, val params: List<Int>, val data: ByteArray) {
        val ok: Boolean get() = code == RESPONSE_OK
    }

    class DeviceInfo(
        val vendorExtensionId: Int,
        val vendorDescription: String,
        val operations: List<Int>,
        val events: List<Int>,
        val properties: List<Int>,
        val manufacturer: String,
        val model: String,
        val deviceVersion: String,
        val serialNumber: String,
    )

    /** Reads the DeviceInfo dataset (PTP 1.0, chapter 5.5.1). Returns null if it is cut short. */
    fun parseDeviceInfo(data: ByteArray): DeviceInfo? = try {
        val b = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
        b.getShort() // standard version
        val vendorId = b.getInt()
        b.getShort() // vendor extension version
        val vendorDesc = readString(b)
        b.getShort() // functional mode
        val ops = readShortArray(b)
        val events = readShortArray(b)
        val props = readShortArray(b)
        readShortArray(b) // capture formats
        readShortArray(b) // image formats
        DeviceInfo(vendorId, vendorDesc, ops, events, props, readString(b), readString(b), readString(b), readString(b))
    } catch (e: java.nio.BufferUnderflowException) {
        null
    }

    private fun readString(b: ByteBuffer): String {
        val chars = b.get().toInt() and 0xFF
        val raw = ByteArray(chars * 2)
        b.get(raw)
        return String(raw, Charsets.UTF_16LE).trimEnd('\u0000')
    }

    private fun readShortArray(b: ByteBuffer): List<Int> {
        val count = b.getInt()
        if (count < 0 || count > 65_535) throw java.nio.BufferUnderflowException()
        return List(count) { b.getShort().toInt() and 0xFFFF }
    }
}

/** One PTP/IP connection (a command socket plus an event socket) to a camera. */
class PtpIpClient(
    private val factory: SocketFactory,
    private val host: String,
    private val port: Int = PtpIp.PORT,
    private val log: (String) -> Unit = {},
) : Closeable {
    private var command: Socket? = null
    private var events: Socket? = null
    private var transaction = 0

    sealed interface Connected {
        data class Yes(val connectionNumber: Int, val cameraName: String) : Connected
        data class Refused(val reason: Int) : Connected
    }

    /** Introduces us. [answerTimeoutMs] is long because the camera may wait for its user to press OK. */
    fun connect(guid: ByteArray, name: String, connectTimeoutMs: Int = 5_000, answerTimeoutMs: Int = 60_000): Connected {
        val cmd = factory.createSocket().also { command = it }
        cmd.connect(InetSocketAddress(host, port), connectTimeoutMs)
        cmd.soTimeout = answerTimeoutMs
        cmd.getOutputStream().write(PtpIp.initCommandRequest(guid, name))
        val answer = PtpIp.readPacket(cmd.getInputStream())
        log("camera answered the introduction with packet type ${answer.type}")
        if (answer.type == PtpIp.INIT_FAIL) {
            val reason = if (answer.payload.size >= 4) ByteBuffer.wrap(answer.payload).order(ByteOrder.LITTLE_ENDIAN).getInt() else -1
            return Connected.Refused(reason)
        }
        if (answer.type != PtpIp.INIT_COMMAND_ACK || answer.payload.size < 4 + 16) throw IOException("unexpected answer type ${answer.type}")
        val buffer = ByteBuffer.wrap(answer.payload).order(ByteOrder.LITTLE_ENDIAN)
        val connection = buffer.getInt()
        buffer.position(buffer.position() + 16)
        val nameBytes = ByteArray(maxOf(0, buffer.remaining() - 4))
        buffer.get(nameBytes)
        val cameraName = String(nameBytes, Charsets.UTF_16LE).trimEnd('\u0000')

        val evt = factory.createSocket().also { events = it }
        evt.connect(InetSocketAddress(host, port), connectTimeoutMs)
        evt.soTimeout = connectTimeoutMs * 2
        evt.getOutputStream().write(PtpIp.initEventRequest(connection))
        val eventAnswer = PtpIp.readPacket(evt.getInputStream())
        log("event channel answered with packet type ${eventAnswer.type}")
        if (eventAnswer.type != PtpIp.INIT_EVENT_ACK) throw IOException("event channel refused (type ${eventAnswer.type})")
        cmd.soTimeout = 15_000
        return Connected.Yes(connection, cameraName)
    }

    /** Runs one operation and collects its data and response. */
    fun operation(opcode: Int, vararg params: Int): PtpIp.Reply = run(opcode, null, params)

    /** Like [operation], but sends [dataOut] to the camera as well (setting a camera property, for instance). */
    fun operationOut(opcode: Int, dataOut: ByteArray, vararg params: Int): PtpIp.Reply = run(opcode, dataOut, params)

    /**
     * Runs one operation and streams its incoming data packets straight into [sink], avoiding large in-memory buffers
     * during multi-megabyte photo/RAW transfers. Returns the PTP response code and parameters (with empty data array).
     */
    @Synchronized
    fun operationToStream(
        opcode: Int,
        sink: java.io.OutputStream,
        onBytes: (Long) -> Unit = {},
        vararg params: Int,
    ): PtpIp.Reply {
        val cmd = command ?: throw IOException("not connected")
        val id = transaction++
        cmd.getOutputStream().write(PtpIp.operationRequestWithPhase(opcode, id, 1, params))
        var received = 0L
        while (true) {
            val packet = PtpIp.readPacket(cmd.getInputStream())
            when (packet.type) {
                PtpIp.START_DATA -> Unit
                PtpIp.DATA, PtpIp.END_DATA -> {
                    val len = packet.payload.size - 4
                    if (len > 0) {
                        sink.write(packet.payload, 4, len)
                        received += len
                        onBytes(received)
                    }
                }
                PtpIp.OPERATION_RESPONSE -> {
                    val b = ByteBuffer.wrap(packet.payload).order(ByteOrder.LITTLE_ENDIAN)
                    val code = b.getShort().toInt() and 0xFFFF
                    b.getInt() // transaction id
                    val rest = List(b.remaining() / 4) { b.getInt() }
                    return PtpIp.Reply(code, rest, ByteArray(0))
                }
                else -> log("ignored packet type ${packet.type} during streamed operation 0x%04x".format(opcode))
            }
        }
    }

    @Synchronized
    private fun run(opcode: Int, dataOut: ByteArray?, params: IntArray): PtpIp.Reply {
        val cmd = command ?: throw IOException("not connected")
        val id = transaction++
        val out = cmd.getOutputStream()
        if (dataOut == null) {
            out.write(PtpIp.operationRequestWithPhase(opcode, id, 1, params))
        } else {
            out.write(PtpIp.operationRequestWithPhase(opcode, id, 2, params) + PtpIp.dataOut(id, dataOut))
        }
        val data = ByteArrayOutputStream()
        while (true) {
            val packet = PtpIp.readPacket(cmd.getInputStream())
            when (packet.type) {
                PtpIp.START_DATA -> Unit
                PtpIp.DATA, PtpIp.END_DATA -> data.write(packet.payload, 4, packet.payload.size - 4) // skip the transaction id
                PtpIp.OPERATION_RESPONSE -> {
                    val b = ByteBuffer.wrap(packet.payload).order(ByteOrder.LITTLE_ENDIAN)
                    val code = b.getShort().toInt() and 0xFFFF
                    b.getInt() // transaction id
                    val rest = List(b.remaining() / 4) { b.getInt() }
                    return PtpIp.Reply(code, rest, data.toByteArray())
                }
                else -> log("ignored packet type ${packet.type} during operation 0x%04x".format(opcode))
            }
        }
    }

    override fun close() {
        runCatching { command?.close() }
        runCatching { events?.close() }
        command = null
        events = null
    }
}
