package com.naryzach.camlink

import com.naryzach.camlink.canon.CameraPower
import com.naryzach.camlink.data.Hex
import com.naryzach.camlink.gopro.GoProAdvert
import com.naryzach.camlink.gopro.GoProMode
import com.naryzach.camlink.gopro.GoProPackets
import com.naryzach.camlink.gopro.GoProProtocol
import com.naryzach.camlink.gopro.GoProStatus
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneId
import java.time.ZonedDateTime

class GoProProtocolTest {
    private fun hex(bytes: ByteArray) = Hex.encode(bytes)

    @Test
    fun `short commands are one packet with a two-byte length`() {
        assertEquals(listOf("2003010101"), GoProPackets.split(GoProProtocol.shutter(on = true)).map(::hex))
        assertEquals(listOf("2003170100"), GoProPackets.split(GoProProtocol.wifi(on = false)).map(::hex))
        assertEquals(listOf("20035b0142"), GoProPackets.split(GoProProtocol.keepAlive()).map(::hex))
    }

    @Test
    fun `a long message is cut into packets of 20 bytes and comes back whole`() {
        for (size in listOf(1, 17, 18, 19, 36, 37, 38, 100, 400)) {
            val message = ByteArray(size) { it.toByte() }
            val packets = GoProPackets.split(message)
            assertTrue(packets.all { it.size <= 20 })
            val assembler = GoProPackets.Assembler()
            val results = packets.map(assembler::add)
            assertTrue("$size: only the last packet completes it", results.dropLast(1).all { it == null })
            assertArrayEquals(message, results.last())
        }
    }

    @Test
    fun `all three kinds of length the camera may use are understood`() {
        assertEquals("170000", hex(GoProPackets.Assembler().add(Hex.decode("03170000"))!!))
        assertEquals("170000", hex(GoProPackets.Assembler().add(Hex.decode("2003170000"))!!))
        assertEquals("170000", hex(GoProPackets.Assembler().add(Hex.decode("400003170000"))!!))
    }

    @Test
    fun `a message with a packet missing is dropped and the next one is read`() {
        val packets = GoProPackets.split(ByteArray(60) { 7 })
        val assembler = GoProPackets.Assembler()
        assertNull(assembler.add(packets[0]))
        assertNull(assembler.add(packets[2]))
        assertNull(assembler.add(packets[3]))
        assertEquals("0100", hex(assembler.add(Hex.decode("020100"))!!))
    }

    @Test
    fun `the clock is written the way GoPro's documents show`() {
        // their example: "2023-01-31 03:04:05" is 07:e7:01:1f:03:04:05, and two hours behind UTC is ff:88
        val time = ZonedDateTime.of(2023, 1, 31, 3, 4, 5, 0, ZoneId.of("-02:00"))
        assertEquals("0f0a07e7011f030405ff8800", hex(GoProProtocol.setLocalTime(time)))
        assertEquals("0d0707e7011f030405", hex(GoProProtocol.setTime(time)))
    }

    @Test
    fun `summer time is in the offset and in its own flag`() {
        val summer = ZonedDateTime.of(2026, 7, 1, 12, 0, 0, 0, ZoneId.of("America/Los_Angeles"))
        assertEquals("fe5c01", hex(GoProProtocol.setLocalTime(summer)).takeLast(6)) // -420 minutes, summer time on
        val winter = ZonedDateTime.of(2026, 12, 1, 12, 0, 0, 0, ZoneId.of("America/Los_Angeles"))
        assertEquals("fe2000", hex(GoProProtocol.setLocalTime(winter)).takeLast(6)) // -480 minutes, off
    }

    @Test
    fun `reads what the camera is`() {
        fun field(text: String) = byteArrayOf(text.length.toByte()) + text.toByteArray()
        val reply = Hex.decode("3c00") + Hex.decode("040000003e") + field("HERO12 Black") + field("0x05") + field("H23.01.01.99.56") +
            field("C1234567812345") + field("GP12345678") + field("2674f7f65f78") + ByteArray(11)
        val info = GoProProtocol.parseHardwareInfo(reply)!!
        assertEquals("HERO12 Black", info.model)
        assertEquals("H23.01.01.99.56", info.firmware)
        assertNull(GoProProtocol.parseHardwareInfo(reply.copyOf(12)))
        assertNull(GoProProtocol.parseHardwareInfo(Hex.decode("3c02")))
    }

    @Test
    fun `reads statuses of every length`() {
        // battery 87 %, recording, video mode, 70000 seconds left, and a text that is passed over
        val status = GoProStatus() + GoProProtocol.parseStatuses(Hex.decode("5300" + "460157" + "0a0101" + "6004000003e8" + "230400011170" + "1e0a4750313233343536373839".take(24) + ""))
        assertEquals(87, status.batteryPercent)
        assertTrue(status.encoding)
        assertEquals(GoProMode.Video, status.mode)
        assertEquals(70_000, status.videoSecondsLeft)
    }

    @Test
    fun `a status cut short does not lose the ones before it`() {
        assertEquals(mapOf(70 to 50L), GoProProtocol.parseStatuses(Hex.decode("930046013260040000")))
        assertTrue(GoProProtocol.parseStatuses(Hex.decode("9300")).isEmpty())
    }

    @Test
    fun `says what keeps the camera from shooting`() {
        fun problem(vararg values: Pair<Int, Long>) = GoProStatus(mapOf(*values)).problem
        assertNull(problem())
        assertNull(problem(GoProStatus.CARD to 0L))
        assertNull("not known is not missing", problem(GoProStatus.CARD to -1L))
        assertEquals("There is no memory card in the camera", problem(GoProStatus.CARD to 2L))
        assertEquals("The memory card is full", problem(GoProStatus.CARD to 1L))
        assertEquals("The camera is too hot", problem(GoProStatus.OVERHEATING to 1L, GoProStatus.CARD to 0L))
    }

    @Test
    fun `pairing finished says success and names the phone`() {
        val message = GoProProtocol.pairingFinished("Pixel")
        assertEquals("0301" + "0800" + "1205" + "506978656c", hex(message))
        assertTrue(GoProProtocol.pairingFinished("").size > 6)
        assertTrue(GoProProtocol.isPairingReply(Hex.decode("03810801")))
        assertFalse(GoProProtocol.isPairingReply(Hex.decode("02810801")))
    }

    @Test
    fun `the advertisement tells asleep from awake and never guesses`() {
        fun advert(status: Int, version: Int = 2) =
            GoProAdvert.parse(byteArrayOf(version.toByte(), status.toByte(), 62, 0x3F) + ByteArray(8))
        assertEquals(CameraPower.On, advert(0x01)!!.power)
        assertEquals(CameraPower.AutoPowerOff, advert(0x00)!!.power)
        assertEquals("Wi-Fi on and new media do not mean awake", CameraPower.AutoPowerOff, advert(0x12)!!.power)
        assertEquals(CameraPower.On, advert(0x05, version = 3)!!.power)
        assertTrue(advert(0x05)!!.pairing)
        assertEquals(62, advert(0x01)!!.modelId)
        assertNull(advert(0x01, version = 9))
        assertNull(GoProAdvert.parse(byteArrayOf(2, 1)))
        assertNull(GoProAdvert.parse(null))
    }
}
