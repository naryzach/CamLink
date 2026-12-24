package com.naryzach.camlink

import com.naryzach.camlink.camera.CameraBrand
import com.naryzach.camlink.data.KnownWifi
import com.naryzach.camlink.data.KnownWifis
import com.naryzach.camlink.data.SavedCamera
import com.naryzach.camlink.data.Settings
import com.naryzach.camlink.link.Join
import com.naryzach.camlink.link.Sight
import com.naryzach.camlink.link.awaitMissed
import com.naryzach.camlink.link.joinPatiently
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Getting into the camera's network. */
@OptIn(ExperimentalCoroutinesApi::class)
class CameraWifiTest {
    private val said = mutableListOf<String>()

    /** Joins with [answers] in this order, the time each one takes in front of it. After the last one it goes on like that. */
    private suspend fun TestScope.join(
        vararg answers: Pair<Long, Join<String>>,
        patienceMs: Long = 110_000,
        wanted: () -> Boolean = { true },
        inSight: () -> Boolean = { true },
    ): String? {
        var n = 0
        return joinPatiently(
            patienceMs, { currentTime }, wanted,
            again = {
                delay(5_000)
                inSight().also { sees -> said += if (sees) "again" else "gone" }
            },
        ) { left ->
            said += "join, ${left / 1000} s left"
            val (takes, answer) = answers[minOf(n++, answers.lastIndex)]
            delay(minOf(takes, left))
            answer
        }
    }

    private val joined = Join.Joined("the network")
    private val failed = Join.Failed(final = false, why = "the network was not found")

    @Test
    fun `gets in at the first try`() = runTest {
        assertEquals("the network", join(3_000L to joined))
        assertEquals(listOf("join, 110 s left"), said)
    }

    @Test
    fun `tries again when the camera's network was not ready yet`() = runTest {
        assertEquals("the network", join(20_000L to failed, 3_000L to joined))
        assertEquals(listOf("join, 110 s left", "again", "join, 85 s left"), said)
    }

    @Test
    fun `asks once more when Android has missed the answer`() = runTest {
        val missed = Join.Failed(final = false, missed = true, why = "")
        assertEquals("the network", join(21_000L to missed, 8_000L to joined))
    }

    @Test
    fun `leaves it at a no`() = runTest {
        assertNull(join(4_000L to Join.Failed(final = true, why = "the user said no")))
        assertEquals(listOf("join, 110 s left"), said)
    }

    @Test
    fun `gives up when the network has gone`() = runTest {
        assertNull(join(10_000L to failed, inSight = { false }))
        assertEquals(listOf("join, 110 s left", "gone"), said)
    }

    @Test
    fun `does not go on for nobody`() = runTest {
        assertNull(join(10_000L to failed, wanted = { currentTime < 5_000 }))
        assertEquals("the page was closed while Android was at it", listOf("join, 110 s left"), said)
        said.clear()
        val began = currentTime
        assertNull(join(10_000L to failed, wanted = { currentTime < began + 12_000 }))
        assertEquals("the page was closed while looking for the network", listOf("join, 110 s left", "again"), said)
    }

    @Test
    fun `ends in time and does not try forever`() = runTest {
        assertNull(join(110_000L to failed))
        assertTrue("took $currentTime ms", currentTime <= 116_000)
        said.clear()
        assertNull(join(1_000L to failed))
        assertEquals(5, said.count { it.startsWith("join") })
    }

    @Test
    fun `notices that the phone is in the network without being told`() = runTest {
        awaitMissed { currentTime >= 10_000 }
        assertTrue("noticed at $currentTime ms", currentTime in 12_500..14_500)
    }

    @Test
    fun `a moment in the network is not a miss`() = runTest {
        // Android says so within a second or so when it knows that CamLink is waiting
        awaitMissed { currentTime in 2_000..4_000 || currentTime >= 20_000 }
        assertTrue("noticed at $currentTime ms", currentTime > 22_000)
    }

    // --- what the user has agreed to

    private val wifi = KnownWifi("EOSR6m2-872_Canon0A", "AA:BB:CC:00:11:22", wpa3 = true)

    @Test
    fun `Android asks again when anything about the network has changed`() {
        assertTrue(wifi.isThis("EOSR6m2-872_Canon0A", "aa:bb:cc:00:11:22", wpa3 = true))
        assertTrue("a GoPro does not say its hardware address", wifi.isThis("EOSR6m2-872_Canon0A", null, wpa3 = true))
        assertFalse("the camera makes up a new name now and then", wifi.isThis("EOSR6m2-824_Canon0A", "AA:BB:CC:00:11:22", wpa3 = true))
        assertFalse(wifi.isThis("EOSR6m2-872_Canon0A", "AA:BB:CC:00:11:23", wpa3 = true))
        assertFalse(wifi.isThis("EOSR6m2-872_Canon0A", "AA:BB:CC:00:11:22", wpa3 = false))
    }

    @Test
    fun `remembers the networks`() {
        val all = mapOf("AA:BB" to wifi, "CC:DD" to KnownWifi("GP\"24\" ü", "d4:32:60:00:00:01", wpa3 = false))
        assertEquals(all, KnownWifis.decode(KnownWifis.encode(all)))
        assertEquals(emptyMap<String, KnownWifi>(), KnownWifis.decode(""))
        assertEquals(emptyMap<String, KnownWifi>(), KnownWifis.decode("not what it should be"))
        assertEquals("one that cannot be read", setOf("AA:BB"), KnownWifis.decode("""{"AA:BB":{"ssid":"a","bssid":"b","wpa3":true},"CC:DD":{"ssid":"a"}}""").keys)
    }

    @Test
    fun `a network is only given up when the phone could look for it`() {
        assertFalse(Sight("AA:BB:CC:00:11:22", sure = true).isNotThere)
        assertTrue(Sight(null, sure = true).isNotThere)
        assertFalse("Android did not let CamLink look", Sight(null, sure = false).isNotThere)
        assertTrue("too far away", Sight("AA:BB:CC:00:11:22", sure = true, level = -86).isWeak)
        assertFalse(Sight("AA:BB:CC:00:11:22", sure = true, level = -66).isWeak)
        assertFalse(Sight(null, sure = false).isWeak)
    }

    @Test
    fun `forgets the network with its camera`() {
        fun camera(address: String) = SavedCamera(address, "Camera", 1, "00", paired = true, brand = CameraBrand.Canon)
        val settings = Settings(camera = camera("AA:BB"), otherCameras = listOf(camera("CC:DD")), agreedWifi = mapOf("AA:BB" to wifi, "CC:DD" to wifi))
        assertEquals(setOf("CC:DD"), settings.withoutCamera("AA:BB").agreedWifi.keys)
        assertEquals(setOf("AA:BB"), settings.withoutCamera("CC:DD").agreedWifi.keys)
    }
}
