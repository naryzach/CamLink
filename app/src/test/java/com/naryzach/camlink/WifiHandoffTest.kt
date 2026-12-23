package com.naryzach.camlink

import com.naryzach.camlink.ble.GattTransport
import com.naryzach.camlink.ble.Incoming
import com.naryzach.camlink.canon.CanonProtocol
import com.naryzach.camlink.canon.WifiHandoff
import com.naryzach.camlink.data.Hex
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.UUID

/** The bytes below are what an EOS R6 Mark II really sent on 2026-12-01. */
private const val REAL_ANSWER = "7f1010040201a8c00206ffeeddccbbaa30013c"

private class WifiFake(
    var answer: String? = REAL_ANSWER,
    /** What the camera says after "start": [code, subCode] pairs in order. */
    var statusAfterStart: List<Pair<Int, Int>> = listOf(1 to 3, 2 to 3),
) : GattTransport {
    private val flow = MutableSharedFlow<Incoming>(extraBufferCapacity = 16)
    override val incoming: SharedFlow<Incoming> = flow
    val writes = mutableListOf<String>()
    val reads = mutableMapOf<UUID, ByteArray>()

    override fun hasService(service: UUID) = true
    override suspend fun enableIndications(service: UUID, characteristic: UUID) = true
    override suspend fun read(service: UUID, characteristic: UUID): ByteArray? = reads[characteristic]

    override suspend fun write(service: UUID, characteristic: UUID, value: ByteArray): Boolean {
        writes += Hex.encode(value)
        if (characteristic != CanonProtocol.CHR_WIFI_COMMAND) return true
        if (value.contentEquals(CanonProtocol.WIFI_REQUEST_AP)) answer?.let { flow.emit(Incoming(characteristic, Hex.decode(it))) }
        if (value.contentEquals(CanonProtocol.WIFI_START) || value.contentEquals(CanonProtocol.WIFI_START_WPA2)) {
            for ((code, sub) in statusAfterStart) flow.emit(Incoming(CanonProtocol.CHR_WIFI_STATUS, byteArrayOf(code.toByte(), sub.toByte())))
        }
        return true
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class WifiHandoffTest {
    @Test
    fun `reads the camera's real answer`() {
        val answer = WifiHandoff.parseAnswer(Hex.decode(REAL_ANSWER))!!
        assertEquals("192.168.1.2", answer.ip)
        assertEquals("aa:bb:cc:dd:ee:ff", answer.bssid)
        assertEquals(6000, answer.waitMs)
    }

    @Test
    fun `an answer cut short is not understood`() {
        assertNull(WifiHandoff.parseAnswer(Hex.decode("7f1010040201a8")))
        assertNull(WifiHandoff.parseAnswer(Hex.decode("7f10")))
        assertNull(WifiHandoff.parseAnswer(ByteArray(0)))
    }

    @Test
    fun `reads the security types`() {
        assertEquals(listOf(22, 9), WifiHandoff.parseSecurityTypes(Hex.decode("1600000009000000000000000000000000000000")))
    }

    @Test
    fun `text stops at the first zero`() {
        assertEquals("EOSR6m2-873_Canon0A", WifiHandoff.asciiText("EOSR6m2-873_Canon0A".toByteArray() + byteArrayOf(0)))
        assertEquals("", WifiHandoff.asciiText(ByteArray(8)))
        assertEquals("abcdefgh", WifiHandoff.asciiText("abcdefgh".toByteArray()))
    }

    @Test
    fun `asks for the access point and reads the three characteristics`() = runTest {
        val camera = WifiFake()
        camera.reads[CanonProtocol.CHR_WIFI_SSID] = "EOSR6m2-873_Canon0A".toByteArray() + byteArrayOf(0)
        camera.reads[CanonProtocol.CHR_WIFI_PASSWORD] = "dDKPJKoD".toByteArray()
        camera.reads[CanonProtocol.CHR_WIFI_SECURITY] = Hex.decode("1600000009000000000000000000000000000000")

        val ap = WifiHandoff(camera).requestAccessPoint()!!
        assertEquals(listOf("0a"), camera.writes)
        assertEquals("192.168.1.2", ap.ip)
        assertEquals("EOSR6m2-873_Canon0A", ap.ssid)
        assertEquals("dDKPJKoD", ap.password)
        assertEquals(listOf(22, 9), ap.securityTypes)
        assertTrue(ap.hasCredentials)
    }

    @Test
    fun `keeps the settings the camera gave so a later join can use them`() = runTest {
        val camera = WifiFake()
        camera.reads[CanonProtocol.CHR_WIFI_SSID] = "EOSR6m2-824_Canon0A".toByteArray() + byteArrayOf(0)
        camera.reads[CanonProtocol.CHR_WIFI_PASSWORD] = "abcd1234".toByteArray()
        val handoff = WifiHandoff(camera)
        assertNull(handoff.lastAccessPoint)
        handoff.requestAccessPoint()
        assertEquals("EOSR6m2-824_Canon0A", handoff.lastAccessPoint?.ssid)
        assertEquals("abcd1234", handoff.lastAccessPoint?.password)
        // the camera does not answer a second request; the saved copy stays
        camera.answer = null
        assertNull(handoff.requestAccessPoint(timeoutMs = 1_000))
        assertEquals("EOSR6m2-824_Canon0A", handoff.lastAccessPoint?.ssid)
    }

    @Test
    fun `empty name and password are reported as not yet available`() = runTest {
        val camera = WifiFake()
        camera.reads[CanonProtocol.CHR_WIFI_SSID] = ByteArray(20)
        camera.reads[CanonProtocol.CHR_WIFI_PASSWORD] = ByteArray(8)
        val ap = WifiHandoff(camera).requestAccessPoint()!!
        assertFalse(ap.hasCredentials)
        assertEquals("192.168.1.2", ap.ip)
    }

    @Test
    fun `no answer from the camera gives null after the timeout`() = runTest {
        val camera = WifiFake(answer = null)
        assertNull(WifiHandoff(camera).requestAccessPoint(timeoutMs = 2_000))
    }

    @Test
    fun `start is ready once the camera says 2 3`() = runTest {
        val camera = WifiFake()
        assertEquals(WifiHandoff.StartResult.Ready, WifiHandoff(camera).start())
        assertEquals(listOf("01"), camera.writes)
    }

    @Test
    fun `the wpa2 start sends type 9 least significant byte first`() = runTest {
        val camera = WifiFake()
        WifiHandoff(camera).start(wpa2 = true)
        assertEquals(listOf("0409000000"), camera.writes)
    }

    @Test
    fun `a busy camera refuses with sub code 7`() = runTest {
        val camera = WifiFake(statusAfterStart = listOf(1 to 7))
        assertEquals(WifiHandoff.StartResult.Refused(7), WifiHandoff(camera).start())
    }

    @Test
    fun `keeps asking until the camera has finished with its own Wi-Fi`() = runTest {
        val camera = WifiFake(statusAfterStart = listOf(1 to 7))
        val told = mutableListOf<Long>()
        val result = WifiHandoff(camera).startWhenFree { waited ->
            told += waited
            if (told.size == 4) camera.statusAfterStart = listOf(1 to 3, 2 to 3)
        }
        assertEquals(WifiHandoff.StartResult.Ready, result)
        assertEquals(List(5) { "01" }, camera.writes)
        assertEquals(listOf(0L, 3_500L, 7_000L, 10_500L), told)
    }

    @Test
    fun `finds the network that is still on from the last time`() = runTest {
        val camera = WifiFake(statusAfterStart = listOf(1 to 7))
        val result = WifiHandoff(camera).startWhenFree(onTheAir = { currentTime >= 5_000 })
        assertEquals(WifiHandoff.StartResult.StillOn, result)
        assertEquals(5_000L, currentTime)
        assertEquals(listOf("01", "01"), camera.writes) // and it was never told to switch it off
    }

    @Test
    fun `does not look for the network of a camera that starts it`() = runTest {
        val camera = WifiFake()
        val result = WifiHandoff(camera).startWhenFree(onTheAir = { error("no need to look") }) { error("not busy") }
        assertEquals(WifiHandoff.StartResult.Ready, result)
        assertEquals(listOf("01"), camera.writes)
    }

    @Test
    fun `gives up on a camera that stays busy for a minute`() = runTest {
        val camera = WifiFake(statusAfterStart = listOf(1 to 7))
        assertEquals(WifiHandoff.StartResult.Refused(7), WifiHandoff(camera).startWhenFree())
        assertTrue("after $currentTime ms", currentTime in 60_000..65_000)
    }

    @Test
    fun `stops asking a busy camera once nobody needs its Wi-Fi`() = runTest {
        val camera = WifiFake(statusAfterStart = listOf(1 to 7))
        var told = 0
        assertEquals(WifiHandoff.StartResult.Refused(7), WifiHandoff(camera).startWhenFree(wanted = { told < 2 }) { told++ })
        assertEquals(listOf("01", "01"), camera.writes)
    }

    @Test
    fun `asks only once when the camera refuses for another reason`() = runTest {
        val camera = WifiFake(statusAfterStart = listOf(1 to 4))
        assertEquals(WifiHandoff.StartResult.Refused(4), WifiHandoff(camera).startWhenFree())
        assertEquals(listOf("01"), camera.writes)
    }

    @Test
    fun `a camera that stays silent gives no answer`() = runTest {
        val camera = WifiFake(statusAfterStart = emptyList())
        assertEquals(WifiHandoff.StartResult.NoAnswer, WifiHandoff(camera).start(timeoutMs = 1_000))
    }

    @Test
    fun `stop writes 02`() = runTest {
        val camera = WifiFake()
        assertTrue(WifiHandoff(camera).stop())
        assertEquals(listOf("02"), camera.writes)
    }
}
