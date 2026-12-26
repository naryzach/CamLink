package com.naryzach.camlink

import com.naryzach.camlink.eos.CameraMediaItem
import com.naryzach.camlink.eos.EosCamera
import com.naryzach.camlink.ptp.PtpIp
import com.naryzach.camlink.ptp.PtpIpClient
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Collections
import javax.net.SocketFactory
import kotlin.concurrent.thread

/** A pretend Canon on this computer. [answer] gets the code of an operation and its parameters, and gives the code of the response and the data. */
private class FakeCanon(private val answer: (code: Int, params: List<Int>) -> Pair<Int, ByteArray>) : AutoCloseable {
    private val server = ServerSocket(0, 5, InetAddress.getLoopbackAddress())
    val port = server.localPort
    val asked: MutableList<Int> = Collections.synchronizedList(mutableListOf())

    private fun le(size: Int) = ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN)

    init {
        thread(isDaemon = true) { runCatching(::serve) }
    }

    private fun serve() {
        val command = server.accept()
        val input = command.getInputStream()
        val output = command.getOutputStream()
        PtpIp.readPacket(input)
        output.write(PtpIp.encode(PtpIp.INIT_COMMAND_ACK, le(26).putInt(1).array()))
        val events = server.accept()
        PtpIp.readPacket(events.getInputStream())
        events.getOutputStream().write(PtpIp.encode(PtpIp.INIT_EVENT_ACK, ByteArray(0)))
        while (true) {
            val request = ByteBuffer.wrap(PtpIp.readPacket(input).payload).order(ByteOrder.LITTLE_ENDIAN)
            val sendsData = request.getInt() == 2
            val code = request.getShort().toInt() and 0xFFFF
            val transaction = request.getInt()
            val params = List(request.remaining() / 4) { request.getInt() }
            if (sendsData) repeat(2) { PtpIp.readPacket(input) }
            asked += code
            val (response, data) = answer(code, params)
            if (data.isNotEmpty()) {
                output.write(PtpIp.encode(PtpIp.START_DATA, le(12).putInt(transaction).putLong(data.size.toLong()).array()))
                output.write(PtpIp.encode(PtpIp.END_DATA, le(4 + data.size).putInt(transaction).put(data).array()))
            }
            output.write(PtpIp.encode(PtpIp.OPERATION_RESPONSE, le(6).putShort(response.toShort()).putInt(transaction).array()))
        }
    }

    override fun close() = server.close()
}

/** The Canon end of the connection. */
class EosCameraTest {
    private val busy = 0x2019 to ByteArray(0)
    private val fine = 0x2001 to ByteArray(0)
    private var news = ArrayDeque<ByteArray>()
    private var info: (Int) -> Pair<Int, ByteArray> = { busy }
    private var picture: (Int) -> Pair<Int, ByteArray> = { busy }
    private val logged = ArrayList<String>()

    private val canon = FakeCanon { code, params ->
        when (code) {
            0x9116 -> 0x2001 to (news.removeFirstOrNull() ?: ByteArray(0))
            0x1008 -> info(params[0])
            0x910A, 0x100A -> picture(code)
            else -> fine
        }
    }
    private val camera by lazy {
        val client = PtpIpClient(SocketFactory.getDefault(), "127.0.0.1", canon.port)
        client.connect(ByteArray(16), "CamLink", answerTimeoutMs = 5_000)
        EosCamera(client) { logged += it }.also { it.open() }
    }

    @After
    fun close() {
        camera.close()
        canon.close()
    }

    private fun le(size: Int) = ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN)

    /** The camera's news that there are new files on its card. */
    private fun added(vararg handles: Int): ByteArray =
        handles.map { le(52).putInt(52).putInt(0xC1A9).putInt(it).putShort(0xB108.toShort()).putShort(0).putInt(0).putLong(25_000_000).array() }.reduce(ByteArray::plus) + ByteArray(8)

    private fun text(s: String) = byteArrayOf((s.length + 1).toByte()) + (s + "\u0000").toByteArray(Charsets.UTF_16LE)

    private fun infoOf(name: String) = 0x2001 to le(52).putInt(0x10001).putShort(0xB108.toShort()).putShort(0).putInt(25_000_000).array() + text(name) + text("20261226T101500") + text("") + text("")

    @Test
    fun `a shot that the camera is still writing shows up when that is done`() {
        camera
        news += added(7, 8)
        info = { if (it == 7) infoOf("IMG_0007.CR3") else busy }
        assertEquals(listOf("IMG_0007.CR3"), camera.poll().map { it.filename })
        repeat(5) { assertEquals(emptyList<CameraMediaItem>(), camera.poll()) }
        info = { infoOf("IMG_000$it.CR3") }
        assertEquals(listOf("IMG_0008.CR3"), camera.poll().map { it.filename })
        assertEquals("each of them once", emptyList<CameraMediaItem>(), camera.poll())
    }

    @Test
    fun `a shot is not lost when somebody else was there to hear about it`() {
        camera
        news += added(7)
        info = { infoOf("IMG_000$it.CR3") }
        camera.pollEvents()
        val shot = camera.poll().single()
        assertEquals("IMG_0007.CR3", shot.filename)
        assertEquals(25_000_000, shot.sizeBytes)
        // the camera may tell the same news again
        news += added(9)
        news += added(9)
        info = { busy }
        repeat(2) { camera.poll() }
        info = { infoOf("IMG_000$it.CR3") }
        assertEquals(1, camera.poll().size)
    }

    @Test
    fun `it does not ask forever about a file that the camera says nothing about`() {
        camera
        news += added(7)
        repeat(100) { camera.poll() }
        assertEquals(40, canon.asked.count { it == 0x1008 })
    }

    @Test
    fun `the same refusal is noted once`() {
        val shot = CameraMediaItem(7, 0x10001, 0xB108, 25_000_000, 0, "IMG_0007.CR3", 0)
        repeat(3) { assertNull(camera.thumbnail(shot)) }
        assertNull(camera.thumbnail(shot.copy(handle = 8)))
        assertEquals(listOf("the camera refused the thumbnail of 0x7: 0x2019", "the camera refused the thumbnail of 0x8: 0x2019"), logged.filter { "refused" in it })
        // the older way to ask is there for cameras that do not know the newer one
        val small = pretendJpeg("small", 500)
        picture = { if (it == 0x100A) 0x2001 to small else 0x2005 to ByteArray(0) }
        assertArrayEquals(small, camera.thumbnail(shot))
    }
}
