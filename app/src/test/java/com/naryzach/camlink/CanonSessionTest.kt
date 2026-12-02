package com.naryzach.camlink

import com.naryzach.camlink.ble.GattTransport
import com.naryzach.camlink.ble.Incoming
import com.naryzach.camlink.canon.CanonGeo
import com.naryzach.camlink.canon.CanonProtocol
import com.naryzach.camlink.canon.CanonSession
import com.naryzach.camlink.canon.GeoFix
import com.naryzach.camlink.canon.PhoneIdentity
import com.naryzach.camlink.data.Hex
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.UUID

/** A pretend Canon camera: answers the way furble's notes say a real one does. */
private class FakeCamera(
    private val services: Set<UUID> = setOf(
        CanonProtocol.PAIRING_SERVICE, CanonProtocol.GEO_SERVICE, CanonProtocol.MODE_SERVICE, CanonProtocol.WIFI_SERVICE,
    ),
    /** What the camera answers to "ask the user"; null = nobody presses anything. */
    private val answer: Int? = CanonProtocol.PAIR_ACCEPT,
    private val asksForLocation: Boolean = true,
    private val failWritesTo: UUID? = null,
    /** Answers "0a" the way the R6 Mark II did on 2026-12-01. */
    private val answersWifiRequest: Boolean = true,
    /** Camera Connect answers pairing on CHR_NAME (01+name); older furble fake answered on STEP_ASK_USER (05 02). */
    private val answerOnNameWrite: Boolean = false,
) : GattTransport {
    val reads = mutableMapOf<UUID, ByteArray>(
        CanonProtocol.CHR_PAIRING_STATE to Hex.decode("01"),
        CanonProtocol.CHR_WIFI_CAPS to Hex.decode("7f000000"),
        CanonProtocol.CHR_WIFI_SECURITY to Hex.decode("1600000009000000000000000000000000000000"),
    )

    override suspend fun read(service: UUID, characteristic: UUID): ByteArray? = reads[characteristic]

    private val flow = MutableSharedFlow<Incoming>(extraBufferCapacity = 16)
    override val incoming: SharedFlow<Incoming> = flow

    class Write(val characteristic: UUID, val bytes: ByteArray) {
        val hex: String get() = Hex.encode(bytes)
    }

    val writes = mutableListOf<Write>()
    val subscribed = mutableListOf<UUID>()

    override fun hasService(service: UUID) = service in services

    override suspend fun enableIndications(service: UUID, characteristic: UUID): Boolean {
        subscribed += characteristic
        return true
    }

    override suspend fun write(service: UUID, characteristic: UUID, value: ByteArray): Boolean {
        if (characteristic == failWritesTo) return false
        writes += Write(characteristic, value)
        if (answersWifiRequest && characteristic == CanonProtocol.CHR_WIFI_COMMAND && value.contentEquals(CanonProtocol.WIFI_REQUEST_AP)) {
            flow.emit(Incoming(CanonProtocol.CHR_WIFI_COMMAND, Hex.decode("7f1010040201a8c00206ffeeddccbbaa30013c")))
        }
        val first = value.firstOrNull()?.toInt() ?: return true
        if (answerOnNameWrite && characteristic == CanonProtocol.CHR_NAME && first == CanonProtocol.STEP_NAME) {
            answer?.let { flow.emit(Incoming(CanonProtocol.CHR_NAME, byteArrayOf(it.toByte()))) }
        }
        if (!answerOnNameWrite && characteristic == CanonProtocol.CHR_IDENTITY && first == CanonProtocol.STEP_ASK_USER) {
            answer?.let { flow.emit(Incoming(CanonProtocol.CHR_NAME, byteArrayOf(it.toByte()))) }
        }
        if (characteristic == CanonProtocol.CHR_IDENTITY && value.size == 1 && first == 0x01 && asksForLocation) {
            flow.emit(Incoming(CanonProtocol.CHR_GEO_STATUS, byteArrayOf(CanonProtocol.GEO_REQUEST.toByte())))
        }
        if (characteristic == CanonProtocol.CHR_GEO && value.contentEquals(CanonProtocol.GEO_ENABLE)) {
            flow.emit(Incoming(CanonProtocol.CHR_GEO_STATUS, byteArrayOf(CanonProtocol.GEO_SUCCESS.toByte())))
        }
        return true
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class CanonSessionTest {
    private val id = ByteArray(16) { (it + 1).toByte() }
    private val identity = PhoneIdentity.fromId(id)
    private val fix = GeoFix(39.5296, -119.8138, 1373.0, 1_751_690_373)

    private fun session(camera: FakeCamera, alreadyPaired: Boolean = false, confirmMs: Long = 60_000, initPath: Boolean = false) =
        CanonSession(camera, identity, alreadyPaired, confirmMs, initPath = initPath)

    @Test
    fun `the reconnect path asks for wifi and says success but never re-sends the identity or the mode`() = runTest {
        val camera = FakeCamera()
        val session = session(camera, alreadyPaired = true, initPath = true)
        backgroundScope.launch { session.run() }
        runCurrent()

        val expected = listOf(
            CanonProtocol.CHR_WIFI_COMMAND to "0a",
            CanonProtocol.CHR_IDENTITY to "01",
            CanonProtocol.CHR_GEO to "01",
        )
        assertEquals(expected, camera.writes.map { it.characteristic to it.hex })
        assertTrue(camera.subscribed.containsAll(listOf(CanonProtocol.CHR_WIFI_STATUS, CanonProtocol.CHR_WIFI_COMMAND, CanonProtocol.CHR_GEO_STATUS)))
        assertTrue(session.locationOn.value)
    }

    @Test
    fun `the reconnect path writes the shoot mode only before the first photo`() = runTest {
        val camera = FakeCamera()
        val session = session(camera, alreadyPaired = true, initPath = true)
        backgroundScope.launch { session.run() }
        runCurrent()
        assertTrue(camera.writes.none { it.characteristic == CanonProtocol.CHR_MODE })

        assertTrue(session.takePhoto())
        assertTrue(session.takePhoto())
        val after = camera.writes.filter { it.characteristic == CanonProtocol.CHR_MODE || it.characteristic == CanonProtocol.CHR_SHUTTER }.map { it.hex }
        assertEquals(listOf("02", "0001", "0002", "0001", "0002"), after)
    }

    @Test
    fun `the reconnect path still works when the camera does not answer the wifi request`() = runTest {
        val camera = FakeCamera(answersWifiRequest = false)
        val session = session(camera, alreadyPaired = true, initPath = true)
        backgroundScope.launch { session.run() }
        advanceTimeBy(10_000)
        runCurrent()
        assertTrue(session.locationOn.value)
    }

    @Test
    fun `first pairing with initPath follows Camera Connect order and provisions Wi-Fi before success`() = runTest {
        val camera = FakeCamera(answerOnNameWrite = true)
        val session = session(camera, alreadyPaired = false, initPath = true)
        backgroundScope.launch { session.run() }
        runCurrent()

        val name = identity.name.toByteArray()
        val expected = listOf(
            CanonProtocol.CHR_NAME to "01" + Hex.encode(name),
            CanonProtocol.CHR_IDENTITY to "03" + Hex.encode(id),
            CanonProtocol.CHR_IDENTITY to "04" + Hex.encode(name),
            CanonProtocol.CHR_IDENTITY to "0502",
            CanonProtocol.CHR_WIFI_COMMAND to "0a",
            CanonProtocol.CHR_IDENTITY to "01",
            CanonProtocol.CHR_GEO to "01",
        )
        assertEquals(expected, camera.writes.map { it.characteristic to it.hex })
        assertTrue(camera.subscribed.containsAll(listOf(CanonProtocol.CHR_NAME, CanonProtocol.CHR_WIFI_STATUS, CanonProtocol.CHR_WIFI_COMMAND, CanonProtocol.CHR_GEO_STATUS)))
        assertTrue(session.locationOn.value)
        assertEquals("192.168.1.2", session.wifi.lastAccessPoint?.ip)
    }

    @Test
    fun `new pairing writes the steps in furble's order and then asks for location`() = runTest {
        val camera = FakeCamera()
        val session = session(camera)
        backgroundScope.launch { session.run() }
        // runCurrent, not advanceUntilIdle: the session runs in backgroundScope, and advanceUntilIdle returns at once when only background work is queued
        runCurrent()

        val name = identity.name.toByteArray()
        val expected = listOf(
            CanonProtocol.CHR_NAME to "01" + Hex.encode(name),
            CanonProtocol.CHR_IDENTITY to "03" + Hex.encode(id),
            CanonProtocol.CHR_IDENTITY to "04" + Hex.encode(name),
            CanonProtocol.CHR_IDENTITY to "0502",
            CanonProtocol.CHR_IDENTITY to "01",
            CanonProtocol.CHR_MODE to "02",
            CanonProtocol.CHR_GEO to "01",
        )
        assertEquals(expected, camera.writes.map { it.characteristic to it.hex })
        assertEquals(listOf(CanonProtocol.CHR_NAME, CanonProtocol.CHR_GEO_STATUS), camera.subscribed)
        assertEquals(CanonSession.Stage.LocationOn, session.stage.value)
        assertTrue(session.locationOn.value)
    }

    @Test
    fun `a name fits in one write`() {
        assertTrue(identity.name.length <= PhoneIdentity.MAX_NAME_BYTES)
        assertEquals("CamLink-01020", identity.name)
    }

    @Test
    fun `location packets are written once the camera confirms`() = runTest {
        val camera = FakeCamera()
        val session = session(camera)
        backgroundScope.launch { session.run() }
        // runCurrent, not advanceUntilIdle: the session runs in backgroundScope, and advanceUntilIdle returns at once when only background work is queued
        runCurrent()

        assertTrue(session.sendLocation(fix))
        val last = camera.writes.last()
        assertEquals(CanonProtocol.CHR_GEO, last.characteristic)
        assertEquals(CanonGeo.encode(fix).toList(), last.bytes.toList())
    }

    @Test
    fun `no location is sent before the camera asks for it`() = runTest {
        val camera = FakeCamera(asksForLocation = false)
        val session = session(camera)
        backgroundScope.launch { session.run() }
        // runCurrent, not advanceUntilIdle: the session runs in backgroundScope, and advanceUntilIdle returns at once when only background work is queued
        runCurrent()

        assertEquals(CanonSession.Stage.Paired, session.stage.value)
        assertFalse(session.locationOn.value)
        assertFalse(session.sendLocation(fix))
        assertTrue(camera.writes.none { it.characteristic == CanonProtocol.CHR_GEO })
    }

    @Test
    fun `a phone the camera already knows does not wait for the user`() = runTest {
        val camera = FakeCamera(answer = null) // nobody would ever press OK
        val session = session(camera, alreadyPaired = true)
        backgroundScope.launch { session.run() }
        // runCurrent, not advanceUntilIdle: the session runs in backgroundScope, and advanceUntilIdle returns at once when only background work is queued
        runCurrent()

        assertTrue(session.locationOn.value)
    }

    @Test
    fun `a phone the camera already knows never sends the ask-the-user step again`() = runTest {
        val camera = FakeCamera()
        val session = session(camera, alreadyPaired = true)
        backgroundScope.launch { session.run() }
        runCurrent()

        assertTrue(camera.writes.none { it.hex == "0502" })
        assertTrue(session.locationOn.value)
    }

    @Test
    fun `new pairing shows the confirm stage while the camera waits for OK`() = runTest {
        val camera = FakeCamera(answer = null)
        val session = session(camera)
        backgroundScope.launch { session.run() }
        // runCurrent, not advanceUntilIdle: the session runs in backgroundScope, and advanceUntilIdle returns at once when only background work is queued
        runCurrent()

        assertEquals(CanonSession.Stage.ConfirmOnCamera, session.stage.value)
    }

    @Test
    fun `cancel on the camera is reported as rejected`() = runTest {
        val camera = FakeCamera(answer = CanonProtocol.PAIR_REJECT)
        assertEquals(CanonSession.Failure.Rejected, session(camera).run())
    }

    @Test
    fun `nobody answering ends as no confirmation after the timeout`() = runTest {
        val camera = FakeCamera(answer = null)
        assertEquals(CanonSession.Failure.NoConfirmation, session(camera, confirmMs = 30_000).run())
    }

    @Test
    fun `a device without the pairing service is not a Canon camera`() = runTest {
        val camera = FakeCamera(services = setOf(UUID.randomUUID()))
        assertEquals(CanonSession.Failure.NotACanonCamera, session(camera).run())
        assertTrue(camera.writes.isEmpty())
    }

    @Test
    fun `a failed write is reported with the step that failed`() = runTest {
        val camera = FakeCamera(failWritesTo = CanonProtocol.CHR_NAME)
        assertEquals(CanonSession.Failure.WriteFailed("name"), session(camera).run())
    }

    @Test
    fun `a camera without a location service still pairs`() = runTest {
        // a camera with no location service never asks for location (the fake would otherwise answer anyway)
        val camera = FakeCamera(services = setOf(CanonProtocol.PAIRING_SERVICE, CanonProtocol.MODE_SERVICE), asksForLocation = false)
        val session = session(camera)
        backgroundScope.launch { session.run() }
        // runCurrent, not advanceUntilIdle: the session runs in backgroundScope, and advanceUntilIdle returns at once when only background work is queued
        runCurrent()

        assertEquals(CanonSession.Stage.Paired, session.stage.value)
        assertFalse(session.sendLocation(fix))
    }

    @Test
    fun `take photo presses then releases the shutter`() = runTest {
        val camera = FakeCamera()
        val session = session(camera)
        backgroundScope.launch { session.run() }
        runCurrent()

        assertTrue(session.takePhoto())
        val shutter = camera.writes.filter { it.characteristic == CanonProtocol.CHR_SHUTTER }.map { it.hex }
        assertEquals(listOf("0001", "0002"), shutter)
    }

    @Test
    fun `take photo does nothing before the camera is paired`() = runTest {
        val camera = FakeCamera(answer = null)
        val session = session(camera)
        backgroundScope.launch { session.run() }
        runCurrent()

        assertFalse(session.takePhoto())
        assertTrue(camera.writes.none { it.characteristic == CanonProtocol.CHR_SHUTTER })
    }

    @Test
    fun `a successful run never returns by itself`() = runTest {
        val camera = FakeCamera()
        var returned = false
        backgroundScope.launch {
            session(camera).run()
            returned = true
        }
        // runCurrent, not advanceUntilIdle: the session runs in backgroundScope, and advanceUntilIdle returns at once when only background work is queued
        runCurrent()
        assertFalse(returned)
        assertNull(null)
    }
}
