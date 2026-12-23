package com.naryzach.camlink

import com.naryzach.camlink.link.CameraCommand
import com.naryzach.camlink.link.LinkBus
import com.naryzach.camlink.link.Phase
import com.naryzach.camlink.link.WifiHandoffResult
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
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** What becomes of a request for the camera's Wi-Fi when the screen that made it is closed. */
@OptIn(ExperimentalCoroutinesApi::class)
class LinkBusTest {
    @Before
    fun connected() = LinkBus.setPhase(Phase.Connected)

    @After
    fun off() = LinkBus.setPhase(Phase.Off)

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
    fun `a request without an answer ends after a while`() = runTest {
        val command = next<CameraCommand.AcquireWifi>()
        val result = LinkBus.acquireWifi()
        assertTrue(result is WifiHandoffResult.Failed)
        assertFalse(command.await().result.isActive)
    }
}
