package com.naryzach.camlink

import com.naryzach.camlink.eos.MediaKind
import com.naryzach.camlink.gopro.GoProCamera
import com.naryzach.camlink.gopro.GoProHttp
import com.naryzach.camlink.gopro.GoProMedia
import com.naryzach.camlink.gopro.GoProMode
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.time.ZoneId
import java.util.Collections
import kotlin.concurrent.thread

/** A pretend GoPro's web server on this computer. */
private class FakeWebServer(private val answer: (path: String) -> Answer) : AutoCloseable {
    /** [claims] is the length it announces, which a broken transfer does not reach. */
    class Answer(val code: Int, val body: ByteArray = ByteArray(0), val claims: Int = body.size) {
        constructor(json: String) : this(200, json.toByteArray())
    }

    private val socket = ServerSocket(0, 20, InetAddress.getLoopbackAddress())
    val host = "127.0.0.1:${socket.localPort}"
    val asked: MutableList<String> = Collections.synchronizedList(mutableListOf())

    /** The part of the file that the last request was about, if it said so. */
    @Volatile
    var range: IntRange? = null

    init {
        thread(isDaemon = true) {
            while (!socket.isClosed) {
                val client = runCatching { socket.accept() }.getOrNull() ?: break
                client.use {
                    val input = it.getInputStream().bufferedReader()
                    val path = input.readLine()?.split(' ')?.getOrNull(1) ?: return@use
                    val headers = generateSequence { input.readLine()?.ifEmpty { null } }.toList()
                    range = headers.firstOrNull { h -> h.startsWith("Range: bytes=") }?.substringAfter('=')?.split('-')?.let { (from, to) -> from.toInt()..to.toInt() }
                    asked += path
                    val a = answer(path)
                    val out = it.getOutputStream()
                    out.write("HTTP/1.1 ${a.code} X\r\nContent-Length: ${a.claims}\r\nConnection: close\r\n\r\n".toByteArray())
                    out.write(a.body)
                    out.flush()
                }
            }
        }
    }

    override fun close() = socket.close()
}

class GoProCameraTest {
    private val zone = ZoneId.of("America/Los_Angeles")
    private var status = """{"8":0,"10":0,"33":0,"38":2,"39":1,"54":1000,"70":66,"96":1000,"117":2000,"30":"GP12345678"}"""
    private var files = """{"n":"GX010001.MP4","cre":"1696600109","mod":"1696600109","glrv":"817767","ls":"-1","s":"2806303"}"""
    private var special: (String) -> FakeWebServer.Answer? = { null }

    private val server = FakeWebServer { path ->
        special(path) ?: when (path.substringBefore('?')) {
            "/gopro/camera/info" -> FakeWebServer.Answer("""{"model_number":62,"model_name":"HERO12 Black","firmware_version":"H23.01.01.10.00"}""")
            "/gopro/camera/state" -> FakeWebServer.Answer("""{"status":$status,"settings":{"2":1}}""")
            "/gopro/media/list" -> FakeWebServer.Answer("""{"id":"1","media":[{"d":"100GOPRO","fs":[$files]}]}""")
            else -> FakeWebServer.Answer("{}")
        }
    }

    private fun camera() = GoProCamera(GoProHttp(server.host) { it.openConnection() }, preview = null, zone = { zone }).apply { open() }

    @After
    fun stop() = server.close()

    @Test
    fun `reads the model, the state and the card`() {
        val camera = camera()
        assertEquals("HERO12 Black", camera.model)
        assertEquals(66, camera.status.batteryPercent)
        assertEquals(GoProMode.Video, camera.status.mode)
        val card = camera.listStorages().single()
        assertEquals(1000L * 1024, card.freeBytes)
        assertEquals(2000L * 1024, card.maxCapacityBytes)
        status = """{"33":2}"""
        assertTrue(camera.listStorages().isEmpty())
    }

    @Test
    fun `older firmware puts the model in an info object`() {
        special = { if (it == "/gopro/camera/info") FakeWebServer.Answer("""{"info":{"model_name":"HERO9 Black"}}""") else null }
        assertEquals("HERO9 Black", camera().model)
    }

    @Test
    fun `lists photos and videos newest first, with the time put right`() {
        files += """,{"n":"GOPR0002.JPG","cre":1696600200,"mod":1696600200,"s":5000},{"n":"GL010001.LRV","cre":"1696600300","s":"5"}"""
        val items = camera().listMedia(GoProMedia.STORAGE_ID)
        assertEquals(listOf("GOPR0002.JPG", "GX010001.MP4"), items.map { it.filename })
        assertEquals(listOf(MediaKind.Jpeg, MediaKind.Video), items.map { it.kind })
        // 1696600109 read as UTC is 6 Oct 2023 13:48:29; the camera means that time in Los Angeles, 7 hours behind
        assertEquals(1696600109L + 7 * 3600, items[1].epochSeconds)
        assertEquals("100GOPRO/GX010001.MP4", items[1].path)
        assertEquals(2806303L, items[1].sizeBytes)
    }

    @Test
    fun `a burst is spread out into its photos, without the deleted ones`() {
        files = """{"n":"G0010010.JPG","g":"1","b":"10","l":"13","cre":"1696600109","s":"40000","t":"b","m":["11"]}"""
        val items = camera().listMedia(GoProMedia.STORAGE_ID)
        assertEquals(listOf("G0010013.JPG", "G0010012.JPG", "G0010010.JPG"), items.map { it.filename })
        assertTrue("the size given is the whole burst's", items.all { it.sizeBytes == 0L })
        assertEquals(3, items.map { it.handle }.toSet().size)
    }

    @Test
    fun `raw photos appear only when the camera hands them out`() {
        files = """{"n":"GOPR0002.JPG","cre":"1696600200","s":"5000","raw":"1"}"""
        assertEquals(listOf("GOPR0002.JPG", "GOPR0002.GPR"), camera().listMedia(0).map { it.filename })
        special = { if (it.endsWith(".GPR")) FakeWebServer.Answer(404) else null }
        assertEquals(listOf("GOPR0002.JPG"), camera().listMedia(0).map { it.filename })
    }

    @Test
    fun `hands out parts of a file, also when it does not know what a part is`() {
        val body = ByteArray(9000) { (it / 7).toByte() }
        val item = camera().listMedia(0).single()
        for (knows in listOf(true, false)) {
            special = { path ->
                if (path != "/videos/DCIM/100GOPRO/GX010001.MP4") null
                else server.range!!.let { if (knows) FakeWebServer.Answer(206, body.copyOfRange(it.first, minOf(it.last + 1, body.size))) else FakeWebServer.Answer(200, body) }
            }
            assertArrayEquals(body.copyOf(16), camera().read(item, 0, 16))
            assertEquals(0..15, server.range)
            assertArrayEquals(body.copyOfRange(4000, 8096), camera().read(item, 4000, 4096))
            assertNull("less than it was asked for", camera().read(item, 8990, 16))
        }
        special = { if (it.startsWith("/videos")) FakeWebServer.Answer(404) else null }
        assertNull(camera().read(item, 0, 16))
    }

    @Test
    fun `a file keeps its number from one connection to the next`() {
        val first = camera().listMedia(0).single().handle
        files = """{"n":"GX010009.MP4","cre":"1696700000","s":"1"},$files"""
        val again = camera().listMedia(0)
        assertEquals(first, again.single { it.filename == "GX010001.MP4" }.handle)
        assertNotEquals(first, again.single { it.filename == "GX010009.MP4" }.handle)
    }

    @Test
    fun `new shots are reported once, and not while the camera is still recording`() {
        val camera = camera()
        assertTrue("what was on the card before is not new", camera.poll().isEmpty())
        files += """,{"n":"GX010003.MP4","cre":"1696600500","s":"9"}"""
        status = """{"8":0,"10":1,"38":2,"39":2}"""
        assertTrue(camera.poll().isEmpty())
        status = """{"8":0,"10":0,"38":2,"39":2}"""
        assertEquals(listOf("GX010003.MP4"), camera.poll().map { it.filename })
        val lists = server.asked.count { it.startsWith("/gopro/media/list") }
        assertTrue(camera.poll().isEmpty())
        assertEquals("the card is read again only when the counts change", lists, server.asked.count { it.startsWith("/gopro/media/list") })
    }

    @Test
    fun `the shutter starts, or stops a recording`() {
        val camera = camera()
        assertTrue(camera.shoot())
        status = """{"10":1}"""
        assertTrue(camera.shoot())
        assertEquals(listOf("/gopro/camera/shutter/start", "/gopro/camera/shutter/stop"), server.asked.filter { "shutter" in it })
    }

    @Test
    fun `a busy camera is asked again, a refusal is not`() {
        val camera = camera()
        var left = 2
        special = { if ("set_group" in it && left-- > 0) FakeWebServer.Answer(503) else null }
        assertTrue(camera.setMode(GoProMode.Photo))
        assertEquals(3, server.asked.count { it == "/gopro/camera/presets/set_group?id=1001" })
        special = { if ("zoom" in it) FakeWebServer.Answer(403) else null }
        assertFalse(camera.setZoom(150))
        assertEquals(1, server.asked.count { it == "/gopro/camera/digital_zoom?percent=100" })
    }

    @Test
    fun `the clock is sent as local time and retried without the time zone`() {
        special = { if ("tzone" in it) FakeWebServer.Answer(400) else null }
        assertTrue(camera().setClock(1782932645)) // 1 July 2026 12:04:05 in Los Angeles
        assertEquals(
            listOf(
                "/gopro/camera/set_date_time?date=2026_07_01&time=12_04_05&tzone=-420&dst=1",
                "/gopro/camera/set_date_time?date=2026_07_01&time=12_04_05",
            ),
            server.asked.filter { "set_date_time" in it },
        )
    }

    @Test
    fun `downloads the whole file and reports a broken transfer`() {
        val content = ByteArray(3_000_000) { (it * 31).toByte() }
        special = { if (it == "/videos/DCIM/100GOPRO/GX010001.MP4") FakeWebServer.Answer(200, content) else null }
        val camera = camera()
        val item = camera.listMedia(0).single()
        val out = ByteArrayOutputStream()
        val seen = mutableListOf<Pair<Long, Long>>()
        assertTrue(camera.download(item, out) { done, total -> seen += done to total })
        assertArrayEquals(content, out.toByteArray())
        assertEquals(3_000_000L to 3_000_000L, seen.last())
        assertTrue(seen.size > 1)

        special = { if (it.startsWith("/videos")) FakeWebServer.Answer(200, content.copyOf(1000), claims = 5000) else null }
        val broken = runCatching { camera.download(item, ByteArrayOutputStream()) { _, _ -> } }
        assertTrue(broken.isFailure || broken.getOrNull() == false)
        special = { if (it.startsWith("/videos")) FakeWebServer.Answer(404) else null }
        assertFalse(camera.download(item, ByteArrayOutputStream()) { _, _ -> })
    }

    @Test
    fun `thumbnails and deletes name the file, and a raw file shows its photo`() {
        files = """{"n":"GOPR0002.JPG","cre":"1696600200","s":"5000","raw":"1"}"""
        special = { if ("thumbnail" in it) FakeWebServer.Answer(200, byteArrayOf(1, 2, 3)) else null }
        val camera = camera()
        val raw = camera.listMedia(0).single { it.kind == MediaKind.RawGpr }
        assertArrayEquals(byteArrayOf(1, 2, 3), camera.thumbnail(raw))
        assertTrue("/gopro/media/thumbnail?path=100GOPRO/GOPR0002.JPG" in server.asked)
        assertTrue(camera.delete(raw))
        assertTrue("/gopro/media/delete/file?path=100GOPRO/GOPR0002.GPR" in server.asked)
        special = { if ("thumbnail" in it) FakeWebServer.Answer(404) else null }
        assertNull(camera.thumbnail(raw))
        // the larger ones have a name of their own
        special = { if ("screennail" in it) FakeWebServer.Answer(200, byteArrayOf(4, 5)) else null }
        assertTrue(camera.hasPreviews)
        assertArrayEquals(byteArrayOf(4, 5), camera.preview(raw))
        assertTrue("/gopro/media/screennail?path=100GOPRO/GOPR0002.JPG" in server.asked)
    }

    @Test
    fun `one lost answer is forgiven, a camera that is gone is not`() {
        val camera = camera()
        server.close()
        assertTrue(camera.poll().isEmpty())
        assertTrue(camera.poll().isEmpty())
        assertThrows(IOException::class.java) { camera.poll() }
    }
}
