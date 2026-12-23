package com.naryzach.camlink

import com.naryzach.camlink.ble.GattTransport
import com.naryzach.camlink.ble.Incoming
import com.naryzach.camlink.data.Hex
import com.naryzach.camlink.gopro.GoProMode
import com.naryzach.camlink.gopro.GoProPackets
import com.naryzach.camlink.gopro.GoProProtocol
import com.naryzach.camlink.gopro.GoProSession
import com.naryzach.camlink.gopro.GoProStatus
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.UUID

/** A pretend GoPro: answers over Bluetooth the way GoPro's documents say, in 20-byte packets. */
private class FakeGoPro(
    private val isGoPro: Boolean = true,
    /** How many "are you ready" questions it refuses first, as a camera does while it boots. */
    private var refusals: Int = 0,
    private val knowsTimeZones: Boolean = true,
    private val wifiComesUp: Boolean = true,
    private val reportsChanges: Boolean = true,
) : GattTransport {
    val statuses = sortedMapOf(
        GoProStatus.ENCODING to 0, GoProStatus.BUSY to 0, GoProStatus.CARD to 0, GoProStatus.WIFI_ON to 0, GoProStatus.BATTERY to 80,
        GoProStatus.OVERHEATING to 0,
    )
    private val flow = MutableSharedFlow<Incoming>(extraBufferCapacity = 64)
    override val incoming: SharedFlow<Incoming> = flow
    val subscribed = mutableListOf<UUID>()

    /** Whole messages, as hex, in the order they came in. */
    val received = mutableListOf<String>()
    private val assemblers = HashMap<UUID, GoProPackets.Assembler>()

    override fun hasService(service: UUID) = isGoPro

    override suspend fun enableIndications(service: UUID, characteristic: UUID): Boolean {
        subscribed += characteristic
        return true
    }

    override suspend fun read(service: UUID, characteristic: UUID): ByteArray? = when (characteristic) {
        GoProProtocol.WIFI_NAME -> "GP12345678".toByteArray()
        GoProProtocol.WIFI_PASSWORD -> "scuba-dive-123".toByteArray()
        else -> null
    }

    private suspend fun say(on: UUID, message: ByteArray) = GoProPackets.split(message).forEach { flow.emit(Incoming(on, it)) }

    suspend fun change(id: Int, value: Int) {
        statuses[id] = value
        if (reportsChanges) say(GoProProtocol.QUERY_REPLY, byteArrayOf(0x93.toByte(), 0, id.toByte(), 1, value.toByte()))
    }

    override suspend fun write(service: UUID, characteristic: UUID, value: ByteArray): Boolean {
        val m = assemblers.getOrPut(characteristic) { GoProPackets.Assembler() }.add(value) ?: return true
        received += Hex.encode(m)
        fun answer(status: Int) = byteArrayOf(m[0], status.toByte())
        when (characteristic) {
            GoProProtocol.COMMAND -> when (m[0].toInt()) {
                GoProProtocol.CMD_HARDWARE_INFO -> if (refusals-- > 0) {
                    say(GoProProtocol.COMMAND_REPLY, answer(2))
                } else {
                    fun field(text: String) = byteArrayOf(text.length.toByte()) + text.toByteArray()
                    say(GoProProtocol.COMMAND_REPLY, answer(0) + field("0001") + field("HERO12 Black") + field("0x05") + field("H23.01.02.32.00") + field("C123"))
                }
                GoProProtocol.CMD_SET_LOCAL_TIME -> say(GoProProtocol.COMMAND_REPLY, answer(if (knowsTimeZones) 0 else 1))
                GoProProtocol.CMD_SHUTTER -> {
                    say(GoProProtocol.COMMAND_REPLY, answer(0))
                    change(GoProStatus.ENCODING, m[2].toInt())
                }
                GoProProtocol.CMD_WIFI -> {
                    say(GoProProtocol.COMMAND_REPLY, answer(0))
                    if (wifiComesUp || m[2].toInt() == 0) change(GoProStatus.WIFI_ON, m[2].toInt())
                }
                else -> say(GoProProtocol.COMMAND_REPLY, answer(0))
            }
            GoProProtocol.SETTINGS -> say(GoProProtocol.SETTINGS_REPLY, answer(0))
            GoProProtocol.QUERY -> {
                val asked = m.drop(1).filter { it.toInt() in statuses }
                say(GoProProtocol.QUERY_REPLY, asked.fold(answer(0)) { sum, id -> sum + byteArrayOf(id, 1, statuses.getValue(id.toInt()).toByte()) })
            }
            GoProProtocol.MANAGEMENT -> say(GoProProtocol.MANAGEMENT_REPLY, Hex.decode("03810801"))
        }
        return true
    }

    fun commands(id: Int) = received.filter { it.startsWith("%02x".format(id)) }
}

@OptIn(ExperimentalCoroutinesApi::class)
class GoProSessionTest {
    private val noon = ZonedDateTime.of(2026, 12, 22, 12, 0, 0, 0, ZoneId.of("America/Los_Angeles"))

    private fun TestScope.started(camera: FakeGoPro, paired: Boolean = true, clock: ZonedDateTime? = null): GoProSession {
        val session = GoProSession(camera, paired, "Phone", { clock })
        backgroundScope.launch { session.run() }
        runCurrent()
        return session
    }

    @Test
    fun `connecting reads the model and the state, and nothing is sent to keep the camera awake`() = runTest {
        val camera = FakeGoPro()
        val session = started(camera)
        assertEquals(GoProSession.Stage.Ready, session.stage.value)
        assertEquals("HERO12 Black", session.model)
        assertEquals(80, session.status.value.batteryPercent)
        advanceTimeBy(60_000)
        assertTrue(camera.commands(GoProProtocol.SETTING_KEEP_ALIVE).isEmpty())
        assertTrue("a paired camera is not told about pairing", camera.received.none { it.startsWith("0301") })
        assertTrue("its clock is left alone", camera.commands(GoProProtocol.CMD_SET_LOCAL_TIME).isEmpty())
    }

    @Test
    fun `a camera that is still starting up is asked again`() = runTest {
        val session = started(FakeGoPro(refusals = 5))
        assertEquals(GoProSession.Stage.Starting, session.stage.value)
        advanceTimeBy(3_000)
        assertEquals(GoProSession.Stage.Ready, session.stage.value)
    }

    @Test
    fun `a camera that never gets ready and a device that is no GoPro are told apart`() = runTest {
        val never = async { GoProSession(FakeGoPro(refusals = 10_000), true, "Phone").run() }
        advanceTimeBy(40_000)
        assertTrue(never.await() is GoProSession.Failure.NoAnswer)
        assertEquals(GoProSession.Failure.NotAGoPro, GoProSession(FakeGoPro(isGoPro = false), true, "Phone").run())
    }

    @Test
    fun `a new camera is told that pairing is finished`() = runTest {
        val camera = FakeGoPro()
        started(camera, paired = false)
        assertEquals(1, camera.received.count { it.startsWith("0301") })
    }

    @Test
    fun `the clock falls back to the older command`() = runTest {
        val modern = FakeGoPro()
        started(modern, clock = noon)
        assertEquals(1, modern.commands(GoProProtocol.CMD_SET_LOCAL_TIME).size)
        assertTrue(modern.commands(GoProProtocol.CMD_SET_TIME).isEmpty())
        val old = FakeGoPro(knowsTimeZones = false)
        started(old, clock = noon)
        assertEquals(listOf("0d0707ea0c160c0000"), old.commands(GoProProtocol.CMD_SET_TIME))
    }

    @Test
    fun `the shutter starts a recording and then stops it`() = runTest {
        val camera = FakeGoPro()
        val session = started(camera)
        assertNull(session.pressShutter())
        assertTrue(session.status.value.encoding)
        assertNull(session.pressShutter())
        assertEquals(listOf("010101", "010100"), camera.commands(GoProProtocol.CMD_SHUTTER))
    }

    @Test
    fun `the shutter asks for the state first, so a change it did not hear about does no harm`() = runTest {
        val camera = FakeGoPro(reportsChanges = false)
        val session = started(camera)
        camera.statuses[GoProStatus.ENCODING] = 1 // started with the button on the camera
        assertNull(session.pressShutter())
        assertEquals(listOf("010100"), camera.commands(GoProProtocol.CMD_SHUTTER))
    }

    @Test
    fun `the shutter waits while the camera is busy and says why it cannot shoot`() = runTest {
        val camera = FakeGoPro()
        val session = started(camera)
        camera.change(GoProStatus.BUSY, 1)
        val shot = async { session.pressShutter() }
        advanceTimeBy(1_500)
        assertTrue(camera.commands(GoProProtocol.CMD_SHUTTER).isEmpty())
        camera.change(GoProStatus.BUSY, 0)
        assertNull(shot.await())
        camera.change(GoProStatus.ENCODING, 0)
        camera.change(GoProStatus.CARD, 2)
        assertEquals("There is no memory card in the camera", session.pressShutter())
        assertEquals(1, camera.commands(GoProProtocol.CMD_SHUTTER).size)
    }

    @Test
    fun `wifi gives the network and keeps the camera awake only while it is in use`() = runTest {
        val camera = FakeGoPro()
        val session = started(camera)
        val ap = session.startWifi()!!
        assertEquals("GP12345678", ap.ssid)
        assertEquals("scuba-dive-123", ap.password)
        advanceTimeBy(9_500)
        assertEquals(4, camera.commands(GoProProtocol.SETTING_KEEP_ALIVE).size)
        assertTrue(session.stopWifi())
        assertEquals(listOf("170101", "170100"), camera.commands(GoProProtocol.CMD_WIFI))
        advanceTimeBy(30_000)
        assertEquals(4, camera.commands(GoProProtocol.SETTING_KEEP_ALIVE).size)
    }

    @Test
    fun `wifi is noticed even when the camera does not report the change`() = runTest {
        assertNotNull(started(FakeGoPro(reportsChanges = false)).startWifi())
    }

    @Test
    fun `wifi that does not come up is switched off again`() = runTest {
        val camera = FakeGoPro(wifiComesUp = false)
        val session = started(camera)
        assertNull(session.startWifi())
        assertEquals(listOf("170101", "170100"), camera.commands(GoProProtocol.CMD_WIFI))
        val sent = camera.commands(GoProProtocol.SETTING_KEEP_ALIVE).size
        advanceTimeBy(30_000)
        assertEquals(sent, camera.commands(GoProProtocol.SETTING_KEEP_ALIVE).size)
    }

    @Test
    fun `after the backup the camera goes back to sleep, unless it is recording`() = runTest {
        val camera = FakeGoPro()
        val session = started(camera)
        assertNotNull(session.startWifi())
        session.sleep()
        assertEquals("its Wi-Fi goes off first", listOf("170100", "05"), camera.received.takeLast(2))

        val recording = FakeGoPro()
        val other = started(recording)
        recording.change(GoProStatus.ENCODING, 1)
        runCurrent()
        other.sleep()
        assertTrue(recording.commands(GoProProtocol.CMD_SLEEP).isEmpty())
    }

    @Test
    fun `the preset groups are the three modes`() {
        assertEquals(listOf(1000, 1001, 1002), GoProMode.entries.map { it.presetGroup })
    }
}
