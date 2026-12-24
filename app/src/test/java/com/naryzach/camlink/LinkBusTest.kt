package com.naryzach.camlink

import com.naryzach.camlink.canon.CameraPower
import com.naryzach.camlink.link.CameraCommand
import com.naryzach.camlink.link.LinkBus
import com.naryzach.camlink.link.Phase
import com.naryzach.camlink.link.WifiHandoffResult
import com.naryzach.camlink.sync.BackupTrigger
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** What becomes of a request for the camera's Wi-Fi when the screen that made it is closed. */
@OptIn(ExperimentalCoroutinesApi::class)
class LinkBusTest {
    @Before
    fun connected() = LinkBus.setPhase(Phase.Connected)

    @After
    fun off() {
        LinkBus.setPhase(Phase.Off)
        LinkBus.endQuiet()
        LinkBus.stoppedListening()
    }

    private inline fun <reified T : CameraCommand> TestScope.next() =
        async(start = CoroutineStart.UNDISPATCHED) { LinkBus.commands.filterIsInstance<T>().first() }

    @Test
    fun `the answer reaches the screen`() = runTest {
        val command = next<CameraCommand.AcquireWifi>()
        val screen = async { LinkBus.acquireWifi() }
        command.await().result.complete(WifiHandoffResult.Failed("no"))
        assertEquals("no", (screen.await() as WifiHandoffResult.Failed).reason)
    }

    @Test
    fun `a closed screen ends its request`() = runTest {
        val command = next<CameraCommand.AcquireWifi>()
        val release = next<CameraCommand.ReleaseWifi>()
        val screen = launch { LinkBus.acquireWifi() }
        val request = command.await().result
        assertTrue(request.isActive)
        screen.cancelAndJoin()
        assertFalse(request.isActive)
        // the service sees that and leaves the network by itself
        assertFalse(request.complete(WifiHandoffResult.Failed("too late")))
        runCurrent()
        assertFalse(release.isCompleted)
        release.cancel()
    }

    @Test
    fun `a network that came at the moment the screen was closed is let go of`() = runTest {
        val command = next<CameraCommand.AcquireWifi>()
        val release = next<CameraCommand.ReleaseWifi>()
        val screen = launch { LinkBus.acquireWifi() }
        command.await().result.complete(WifiHandoffResult.Failed("stands for a network here"))
        screen.cancelAndJoin()
        runCurrent()
        assertTrue(release.isCompleted)
    }

    @Test
    fun `a link for the backup stays quiet until somebody else wants the camera`() {
        LinkBus.wake(quietly = true)
        assertFalse("somebody is connected to it already", LinkBus.quiet.value)
        LinkBus.setPhase(Phase.Asleep)
        LinkBus.wake(quietly = true)
        assertTrue(LinkBus.quiet.value)
        LinkBus.setPhase(Phase.Connected)
        LinkBus.wake(quietly = true)
        assertTrue("the second step of the same run", LinkBus.quiet.value)
        LinkBus.wake()
        assertFalse(LinkBus.quiet.value)
    }

    @Test
    fun `knows since when the camera says the same thing`() {
        LinkBus.heard(CameraPower.On, 1_000, -60)
        LinkBus.heard(CameraPower.SwitchedOff, 5_000, -60)
        LinkBus.heard(CameraPower.SwitchedOff, 9_000, -60)
        val heard = LinkBus.heard.value!!
        assertEquals(CameraPower.SwitchedOff, heard.power)
        assertEquals(5_000L, heard.sinceMs)
        assertEquals(9_000L, heard.atMs)
        assertEquals("it was on before that", 1_000L, heard.onAtMs)
        LinkBus.stoppedListening()
        assertNull(LinkBus.heard.value)
        LinkBus.heard(CameraPower.SwitchedOff, 12_000, -60)
        assertEquals("not since CamLink has been listening again", 0L, LinkBus.heard.value!!.onAtMs)
        LinkBus.stoppedListening()
    }

    @Test
    fun `one strong signal does not make a camera that is far away a near one`() {
        fun hears(vararg signals: Int): Int {
            LinkBus.stoppedListening()
            signals.forEachIndexed { i, signal -> LinkBus.heard(CameraPower.SwitchedOff, i * 10_000L, signal) }
            return LinkBus.heard.value!!.signal
        }
        assertEquals(-91, hears(-91))
        assertTrue(hears(-92, -90, -94, -80) < BackupTrigger.NEAR_DBM)
        assertTrue("nor a weak one a near one far away", hears(-60, -64, -58, -88) > BackupTrigger.NEAR_DBM)
        assertTrue("brought next to it", hears(-92, -90, -55, -52) > BackupTrigger.NEAR_DBM)
        LinkBus.stoppedListening()
    }

    @Test
    fun `a request without an answer ends after a while`() = runTest {
        val command = next<CameraCommand.AcquireWifi>()
        val result = LinkBus.acquireWifi()
        assertTrue(result is WifiHandoffResult.Failed)
        assertFalse(command.await().result.isActive)
    }
}
