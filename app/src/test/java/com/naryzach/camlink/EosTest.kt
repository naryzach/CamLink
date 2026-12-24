package com.naryzach.camlink

import com.naryzach.camlink.data.Hex
import com.naryzach.camlink.eos.CameraMediaItem
import com.naryzach.camlink.eos.Eos
import com.naryzach.camlink.eos.EosCamera
import com.naryzach.camlink.eos.EosEvent
import com.naryzach.camlink.eos.EosEvents
import com.naryzach.camlink.eos.EosValues
import com.naryzach.camlink.eos.LiveView
import com.naryzach.camlink.ptp.PtpIp
import com.naryzach.camlink.ptp.PtpIpClient
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import javax.net.SocketFactory
import kotlin.concurrent.thread

class EosTest {
    private fun le(size: Int) = ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN)

    // ---- the codes, checked against what the R6 Mark II sent and what EOS Utility displayed ----

    @Test
    fun `iso codes`() {
        assertEquals("Auto", EosValues.iso(0))
        assertEquals("100", EosValues.iso(0x48))
        assertEquals("125", EosValues.iso(0x4b))
        assertEquals("160", EosValues.iso(0x4d))
        assertEquals("200", EosValues.iso(0x50))
        assertEquals("400", EosValues.iso(0x58))
        assertEquals("1600", EosValues.iso(0x68))
        assertEquals("102400", EosValues.iso(0x98))
    }

    @Test
    fun `aperture codes`() {
        assertEquals("f/1.4", EosValues.aperture(0x10))
        assertEquals("f/2", EosValues.aperture(0x18))
        assertEquals("f/4", EosValues.aperture(0x28))
        assertEquals("f/4.5", EosValues.aperture(0x2b))
        assertEquals("f/5", EosValues.aperture(0x2d))
        assertEquals("f/5.6", EosValues.aperture(0x30))
        assertEquals("f/8", EosValues.aperture(0x38))
        assertEquals("f/22", EosValues.aperture(0x50))
    }

    @Test
    fun `shutter codes`() {
        assertEquals("30\"", EosValues.shutter(0x10))
        assertEquals("1\"", EosValues.shutter(0x38))
        assertEquals("1/125", EosValues.shutter(0x70))
        assertEquals("1/15", EosValues.shutter(0x58))
        assertEquals("1/1000", EosValues.shutter(0x88)) // 2^-10 s = 1/1024
        assertEquals("Bulb", EosValues.shutter(0x0C))
    }

    @Test
    fun `exposure compensation is a signed byte in eighths of a stop`() {
        assertEquals("0", EosValues.exposureComp(0))
        assertEquals("+1/3", EosValues.exposureComp(0x03))
        assertEquals("+2/3", EosValues.exposureComp(0x05))
        assertEquals("+1", EosValues.exposureComp(0x08))
        assertEquals("+3", EosValues.exposureComp(0x18))
        assertEquals("−1", EosValues.exposureComp(0xF8))
        assertEquals("−3", EosValues.exposureComp(0xE8))
        assertEquals("−2 2/3", EosValues.exposureComp(0xEB))
    }

    // ---- real bytes from the camera's first state dump ----

    @Test
    fun `parses the records the camera really sent`() {
        val propChanged = "1000000089c1000003d1000000000000"
        val isoList = "940000008ac1000003d10000030000002000000000000000480000004b0000004d000000500000005300000055000000580000005b0000005d000000" +
            "600000006300000065000000680000006b0000006d000000700000007300000075000000780000007b0000007d00000080000000" +
            "83000000850000008800000" + "08b0000008d00000090000000930000009500000098000000"
        val end = "0800000000000000"
        val events = EosEvents.parse(Hex.decode(propChanged + isoList + end))
        assertEquals(EosEvent.PropChanged(0xD103, 0), events[0])
        val list = events[1] as EosEvent.AvailList
        assertEquals(0xD103, list.prop)
        assertEquals(32, list.values.size)
        assertEquals(listOf(0, 0x48, 0x4b, 0x4d, 0x50), list.values.take(5))
        assertEquals(0x98, list.values.last())
        assertEquals(2, events.size)
    }

    @Test
    fun `truncated event data does not crash`() {
        assertTrue(EosEvents.parse(Hex.decode("1000000089c10000")).isEmpty())
        assertTrue(EosEvents.parse(ByteArray(3)).isEmpty())
    }

    @Test
    fun `finds the jpeg inside a live view reply`() {
        val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 1, 2, 3, 0xFF.toByte(), 0xD9.toByte())
        val reply = ByteArray(40) { 7 } + jpeg + ByteArray(12) { 9 }
        assertArrayEquals(jpeg, LiveView.jpegOf(reply))
        assertNull(LiveView.jpegOf(ByteArray(50)))
    }

    @Test
    fun `parses Live View TLV coordinate grid and histogram`() {
        val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 1, 2, 0xFF.toByte(), 0xD9.toByte())
        val tlvJpeg = le(8 + jpeg.size).putInt(8 + jpeg.size).putInt(0x01).put(jpeg).array()
        val tlvCoord = le(16).putInt(16).putInt(0x0E).putInt(6000).putInt(4000).array()
        val tlvHist = le(8 + 256 * 4).apply {
            putInt(8 + 256 * 4).putInt(0x11)
            for (i in 0 until 256) putInt(i * 10)
        }.array()
        val frame = LiveView.parseFrame(tlvJpeg + tlvCoord + tlvHist)!!
        assertArrayEquals(jpeg, frame.jpeg)
        assertEquals(6000, frame.coordWidth)
        assertEquals(4000, frame.coordHeight)
        assertEquals(64, frame.histogram?.size)
        assertEquals(1f, frame.histogram!!.last(), 0.001f)
    }

    @Test
    fun `formats expanded R6 Mark II advanced shooting properties`() {
        assertEquals("5000K", EosValues.label(Eos.PROP_COLOR_TEMP, 5000))
        assertEquals("A3", EosValues.label(Eos.PROP_WB_SHIFT_BA, 3))
        assertEquals("B4", EosValues.label(Eos.PROP_WB_SHIFT_BA, -4))
        assertEquals("M2", EosValues.label(Eos.PROP_WB_SHIFT_MG, -2))
        assertEquals("G5", EosValues.label(Eos.PROP_WB_SHIFT_MG, 5))
        assertEquals("Fine Detail", EosValues.label(Eos.PROP_PICTURE_STYLE, 0x88))
        assertEquals("High-speed+", EosValues.label(Eos.PROP_DRIVE_MODE, 0x12))
        assertEquals("Servo AF", EosValues.label(Eos.PROP_FOCUS_MODE, 2))
        assertEquals("Whole Area AF", EosValues.label(Eos.PROP_AF_METHOD, 0x0E))
        assertEquals("1.6× Crop", EosValues.label(Eos.PROP_ASPECT_RATIO, 1))
        assertEquals("±1", EosValues.label(Eos.PROP_AEB, 0x08))
        assertEquals("Adobe RGB", EosValues.label(Eos.PROP_COLOR_SPACE, 2))
    }

    @Test
    fun `property payload layout`() {
        assertEquals("0c0000001cd1000004000000", Hex.encode(Eos.setPropPayload(Eos.PROP_CAPTURE_DEST, Eos.DEST_PC)))
    }

    @Test
    fun `parses real R6 Mark II 0xC1A9 ObjectAddedNew event`() {
        // Real 52-byte 0xC1A9 record captured from EOS R6 Mark II shoot.pcapng
        val raw = Hex.decode(
            "34000000a9c10000e1b7083008b100000000000092f8010100000000e0b708300000000000000000000000000000000006000000" +
                "0800000000000000",
        )
        val events = EosEvents.parse(raw)
        assertEquals(1, events.size)
        val added = events[0] as EosEvent.ObjectAdded
        assertEquals(0x3008B7E1, added.handle)
        assertEquals(0xB108, added.format)
        assertEquals(16_906_386L, added.sizeBytes)
    }

    @Test
    fun `parses canon X_targetId uuid in little-endian guid field order`() {
        val xml = """<root><ns:X_targetId xmlns:ns="urn:schemas-canon-com:schema-upnp">uuid:B663FE5A-1772-0444-9844-4615D7CF4C02</ns:X_targetId></root>"""
        val guid = com.naryzach.camlink.eos.EosConnector.parseTargetGuid(xml)!!
        assertEquals("5afe63b67217440498444615d7cf4c02", Hex.encode(guid))
        val unpaired = """<root><ns:X_targetId>uuid:00000000-0000-0000-0001-FFFFFFFFFFFF</ns:X_targetId></root>"""
        assertNull(com.naryzach.camlink.eos.EosConnector.parseTargetGuid(unpaired))
    }

    // ---- a whole session against a pretend camera ----

    @Test
    fun `session opens, reads settings, sets one, shoots and shows live view`() {
        val server = ServerSocket(0, 5, InetAddress.getByName("127.0.0.1"))
        val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xDB.toByte(), 5, 6, 0xFF.toByte(), 0xD9.toByte())
        val seen = mutableListOf<String>()
        val camera = thread {
            val cmd = server.accept()
            val input = cmd.getInputStream()
            val out = cmd.getOutputStream()
            PtpIp.readPacket(input) // hello
            out.write(PtpIp.encode(PtpIp.INIT_COMMAND_ACK, le(4 + 16 + 10 + 4).putInt(1).put(ByteArray(16)).put("Fake\u0000".toByteArray(Charsets.UTF_16LE)).putInt(0x10000).array()))
            val evt = server.accept()
            PtpIp.readPacket(evt.getInputStream())
            evt.getOutputStream().write(PtpIp.encode(PtpIp.INIT_EVENT_ACK, byteArrayOf()))
            val events = Hex.decode("1000000089c1000003d1000048000000" + "0800000000000000")
            while (true) {
                val request = try { PtpIp.readPacket(input) } catch (e: Exception) { break }
                if (request.type != PtpIp.OPERATION_REQUEST) continue
                val b = ByteBuffer.wrap(request.payload).order(ByteOrder.LITTLE_ENDIAN)
                val phase = b.getInt()
                val op = b.getShort().toInt() and 0xFFFF
                val tx = b.getInt()
                val params = List((request.payload.size - 10) / 4) { b.getInt() }
                var sent = ByteArray(0)
                if (phase == 2) {
                    PtpIp.readPacket(input) // start data
                    val endData = PtpIp.readPacket(input)
                    sent = endData.payload.copyOfRange(4, endData.payload.size)
                }
                seen += "%04x:%s:%s".format(op, params.joinToString(",") { it.toString(16) }, Hex.encode(sent))
                val data: ByteArray? = when (op) {
                    0x1001 -> le(2 + 4 + 2).putShort(100).putInt(0xB).putShort(100).array() + byteArrayOf(1, 0, 0) + le(2).putShort(0).array() +
                        le(4).putInt(0).array() + le(4).putInt(0).array() + le(4).putInt(0).array() + le(4).putInt(0).array() + le(4).putInt(0).array() +
                        ptp("Canon Inc.") + ptp("Canon EOS Fake") + ptp("1") + ptp("2")
                    0x9116 -> events
                    0x9153 -> ByteArray(16) + jpeg + ByteArray(4)
                    0x9174 -> jpeg.copyOf(params[2])
                    else -> null
                }
                if (data != null) {
                    out.write(PtpIp.encode(PtpIp.START_DATA, le(12).putInt(tx).putLong(data.size.toLong()).array()))
                    out.write(PtpIp.encode(PtpIp.END_DATA, le(4 + data.size).putInt(tx).put(data).array()))
                }
                out.write(PtpIp.encode(PtpIp.OPERATION_RESPONSE, le(2 + 4).putShort(0x2001).putInt(tx).array()))
            }
        }
        val client = PtpIpClient(SocketFactory.getDefault(), "127.0.0.1", server.localPort)
        client.connect(ByteArray(16), "CamLink", answerTimeoutMs = 5_000)
        val eos = EosCamera(client)
        eos.open()
        assertEquals(0x48, eos.props.value[Eos.PROP_ISO])
        assertTrue(eos.setProp(Eos.PROP_ISO, 0x50))
        assertTrue(eos.shoot(holdMs = 10))
        assertTrue(eos.startLiveView())
        assertArrayEquals(jpeg, eos.liveViewFrame())
        assertTrue(eos.zoom(5))
        // a part of a file that begins after its first 4 GB
        assertArrayEquals(jpeg.copyOf(3), eos.read(CameraMediaItem(0x3008B7E1, 0x10001, 0xB108, 5_000_000_000, 0, "A.CR3", 0), 0x1_0000_0010, 3))
        eos.close()
        camera.join(3_000)
        server.close()
        assertTrue("session setup ran in order", seen.take(4).map { it.substringBefore(':') } == listOf("1001", "1002", "9114", "9115"))
        assertTrue("iso change sent as data: $seen", seen.any { it == "9110::0c00000003d1000050000000" })
        assertTrue("remote shooting mode first: $seen", seen.any { it == "9114:1:" })
        assertTrue("shutter press: $seen", seen.any { it == "9128:3,0:" })
        assertTrue("shutter release: $seen", seen.any { it == "9129:3:" })
        assertTrue("live view switched on: $seen", seen.any { it == "9110::0c000000b0d1000003000000" })
        assertTrue("zoom: $seen", seen.any { it == "9158:5:" })
        assertTrue("part of a file: $seen", seen.any { it == "9174:3008b7e1,10,3,1,0:" })
    }

    private fun ptp(s: String): ByteArray {
        val chars = (s + "\u0000").toByteArray(Charsets.UTF_16LE)
        return byteArrayOf((chars.size / 2).toByte()) + chars
    }
}
