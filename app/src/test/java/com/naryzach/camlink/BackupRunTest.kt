package com.naryzach.camlink

import com.naryzach.camlink.camera.CameraBrand
import com.naryzach.camlink.camera.RemoteCamera
import com.naryzach.camlink.eos.CameraMediaItem
import com.naryzach.camlink.eos.CameraStorage
import com.naryzach.camlink.eos.EosValues
import com.naryzach.camlink.eos.SessionQueue
import com.naryzach.camlink.sync.BackupLedger
import com.naryzach.camlink.sync.BackupQueue
import com.naryzach.camlink.sync.BackupRun
import com.naryzach.camlink.sync.BackupRun.Stop
import com.naryzach.camlink.sync.Shot
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.io.OutputStream

/** A whole look at the cards, with a pretend camera. */
@OptIn(ExperimentalCoroutinesApi::class)
class BackupRunTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val today = 1_766_500_000L
    private val day = 24 * 3600L
    private val ledger by lazy { BackupLedger(File(folder.root, "ledger.txt")) }
    private val queue by lazy { BackupQueue(File(folder.root, "queue")) }

    private fun photo(n: Int, at: Long = today + n, card: Int = 1, size: Long = 5_000L + n, name: String = "L59A%04d.CR3".format(n)) =
        CameraMediaItem(handle = card * 10_000 + n, storageId = card, format = 0xB108, sizeBytes = size, parentHandle = 0, filename = name, epochSeconds = at)

    private fun bytesOf(item: CameraMediaItem) = ByteArray(item.sizeBytes.toInt()) { (it * 7 + item.filename.hashCode()).toByte() }

    /** [cards]: what is on them. [trouble] may throw or give false before a file is handed over. */
    private inner class PretendCamera(
        val cards: MutableMap<Int, List<CameraMediaItem>?>,
        var trouble: (CameraMediaItem) -> Boolean = { true },
        override var batteryPercent: Int? = 100,
    ) : RemoteCamera {
        val handedOver = ArrayList<String>()
        override val brand = CameraBrand.Canon
        override val model = "Pretend"
        override val liveViewOn = false
        override fun startLiveView() = false
        override fun stopLiveView() = Unit
        override fun shoot() = false
        override fun setClock(epochSeconds: Long) = true
        override fun poll(): List<CameraMediaItem> = emptyList()
        override fun listStorages() = cards.keys.map { CameraStorage(it, "SD$it", 0, 0) }
        override fun readMedia(storageId: Int) = cards[storageId]
        override fun thumbnail(item: CameraMediaItem) = byteArrayOf(9)
        override fun delete(item: CameraMediaItem) = false
        override fun close() = Unit

        override fun download(item: CameraMediaItem, output: OutputStream, keepGoing: () -> Boolean, onProgress: (Long, Long) -> Unit): Boolean {
            if (!trouble(item)) return false
            val bytes = bytesOf(item)
            for (at in bytes.indices step 1000) {
                if (!keepGoing()) return false
                output.write(bytes, at, minOf(1000, bytes.size - at))
                onProgress(minOf(at + 1000L, item.sizeBytes), item.sizeBytes)
            }
            handedOver += item.filename
            return true
        }
    }

    private class Direct(val camera: RemoteCamera) : BackupRun.Session {
        var connects = 0
        override suspend fun ready() {
            connects++
        }

        override suspend fun <T> run(block: (RemoteCamera) -> T): T = block(camera)
    }

    private suspend fun look(
        camera: PretendCamera,
        since: Long = today - day,
        session: BackupRun.Session = Direct(camera),
        room: () -> Long = { 100_000_000_000 },
        progress: (BackupRun.Progress) -> Unit = {},
        newStart: Boolean = false,
        stop: (Int?) -> Stop? = { null },
    ) = BackupRun(session, queue, ledger, since, videos = false, room, stop, progress, nowSec = { today + 100 }, newStart = newStart).go()

    @Test
    fun `fetches what is new, newest first, and leaves old photos alone`() = runTest {
        val old = (100..110).map { photo(it, at = today - 90 * day + it) }
        val camera = PretendCamera(mutableMapOf(1 to old + listOf(photo(1), photo(2), photo(3))))
        val result = look(camera)
        assertTrue(result.complete)
        assertEquals(3, result.fetched)
        assertEquals(0, result.missing)
        assertEquals(11, result.leftOut)
        assertEquals(old.sumOf { it.sizeBytes }, result.leftOutBytes)
        assertEquals(listOf("L59A0003.CR3", "L59A0002.CR3", "L59A0001.CR3"), camera.handedOver)
        val waiting = queue.items()
        assertEquals(3, waiting.size)
        assertArrayEquals(bytesOf(photo(3)), waiting.first().file.readBytes())
        assertEquals(Shot("L59A0003.CR3", 5003, today + 3), waiting.first().shot)
        assertArrayEquals(byteArrayOf(9), waiting.first().thumb.readBytes())
    }

    @Test
    fun `the small picture is made from the photo itself if the phone can do that`() = runTest {
        val camera = PretendCamera(mutableMapOf(1 to listOf(photo(1), photo(2))))
        BackupRun(Direct(camera), queue, ledger, today - day, videos = false, { 100_000_000_000 }, { null }, nowSec = { today + 100 }, picture = { file, item ->
            assertArrayEquals(bytesOf(item), file.readBytes())
            if (item.filename == "L59A0001.CR3") byteArrayOf(1, 2) else null
        }).go()
        val pictures = queue.items().associate { it.shot.name to it.thumb.readBytes().toList() }
        assertEquals(mapOf("L59A0001.CR3" to listOf<Byte>(1, 2), "L59A0002.CR3" to listOf<Byte>(9)), pictures)
    }

    @Test
    fun `the next look fetches only what has been added since`() = runTest {
        val camera = PretendCamera(mutableMapOf(1 to listOf(photo(1), photo(2))))
        look(camera)
        // one of the two is on the server by now, the other one is still waiting on the phone
        val sent = queue.items().last()
        ledger.add(BackupLedger.Entry(sent.shot, "/photos/x/${sent.shot.name}", today))
        queue.remove(sent)
        camera.handedOver.clear()
        camera.cards[1] = listOf(photo(1), photo(2), photo(4))
        val result = look(camera)
        assertEquals(listOf("L59A0004.CR3"), camera.handedOver)
        assertEquals(1, result.fetched)
        assertTrue(result.complete)
        camera.handedOver.clear()
        assertEquals(0, look(camera).fetched)
    }

    @Test
    fun `a photo that is on both cards is fetched once`() = runTest {
        val camera = PretendCamera(mutableMapOf(1 to listOf(photo(1), photo(2)), 2 to listOf(photo(1, card = 2), photo(2, card = 2))))
        val result = look(camera)
        assertEquals(2, result.fetched)
        assertEquals(0, result.missing)
        assertEquals(2, queue.items().size)
        camera.handedOver.clear()
        look(camera)
        assertEquals(emptyList<String>(), camera.handedOver)
    }

    @Test
    fun `everything means the old photos too, also the ones left out before`() = runTest {
        val camera = PretendCamera(mutableMapOf(1 to (1..5).map { photo(it, at = today - 90 * day + it) }))
        assertEquals(5, look(camera).leftOut)
        val result = look(camera, since = 0)
        assertEquals(5, result.fetched)
        assertEquals(0, result.leftOut)
    }

    @Test
    fun `goes by the start date, and does not fetch what is on the server already`() = runTest {
        val camera = PretendCamera(mutableMapOf(1 to (1..6).map { photo(it, at = today - it * day) }))
        // another phone has sent two of them, and more from before
        ledger.add((2..5).map { photo(it, at = today - it * day) }.map { BackupLedger.Entry(Shot(it.filename, it.sizeBytes, it.epochSeconds), "/photos/${it.filename}", today) })
        assertEquals(1, look(camera, since = today - 2 * day, newStart = true).fetched)
        assertEquals(listOf("L59A0001.CR3"), camera.handedOver)
        assertEquals("known from now on", BackupLedger.Amount(1, photo(6).sizeBytes), ledger.leftAlone(0))
        assertEquals(1, look(camera, since = today - 6 * day, newStart = true).fetched)
        assertEquals(listOf("L59A0001.CR3", "L59A0006.CR3"), camera.handedOver)
    }

    @Test
    fun `goes on after the connection was lost in the middle of a file`() = runTest {
        var losses = 1
        val camera = PretendCamera(mutableMapOf(1 to listOf(photo(1), photo(2), photo(3))), trouble = {
            if (it.filename == "L59A0002.CR3" && losses-- > 0) throw IOException("Connection reset")
            true
        })
        val session = Direct(camera)
        val result = look(camera, session = session)
        assertTrue(result.complete)
        assertEquals(3, result.fetched)
        assertEquals("the cards, three files and one more try", 5, session.connects)
        assertEquals(listOf("L59A0003.CR3", "L59A0002.CR3", "L59A0001.CR3"), camera.handedOver)
    }

    @Test
    fun `gives up when the connection does not last`() = runTest {
        val camera = PretendCamera(mutableMapOf(1 to listOf(photo(1), photo(2))), trouble = { if (it.filename == "L59A0001.CR3") throw IOException("Connection reset") else true })
        val result = look(camera)
        assertFalse(result.complete)
        assertEquals("Connection reset", result.problem)
        assertEquals("what has been fetched counts", 1, result.fetched)
        assertEquals(1, result.missing)
        assertEquals(1, queue.items().size)
    }

    @Test
    fun `one file that cannot be copied does not hold up the others`() = runTest {
        val camera = PretendCamera(mutableMapOf(1 to (1..5).map { photo(it) }), trouble = { it.filename != "L59A0003.CR3" })
        val result = look(camera)
        assertEquals(4, result.fetched)
        assertFalse("it has to be tried again", result.complete)
        assertEquals("The camera did not hand over 1 of 5 files.", result.problem)
        assertNull(result.stop)
    }

    @Test
    fun `stops trying when the camera hands over nothing at all`() = runTest {
        var asked = 0
        val camera = PretendCamera(mutableMapOf(1 to (1..50).map { photo(it) }), trouble = { asked++; false })
        val result = look(camera)
        assertEquals(3, asked)
        assertEquals(50, result.missing)
        assertFalse(result.complete)
    }

    @Test
    fun `stops in the middle of a file when it has to, and keeps no half of it`() = runTest {
        val camera = PretendCamera(mutableMapOf(1 to (1..3).map { photo(it) }))
        var bytes = 0L
        var name = ""
        val result = look(camera, progress = { bytes = it.bytes; name = it.name }, stop = { if (name == "L59A0002.CR3" && bytes >= 2000) Stop.PhoneInUse else null })
        assertEquals(Stop.PhoneInUse, result.stop)
        assertNull(result.problem)
        assertFalse(result.complete)
        assertEquals(1, result.fetched)
        assertEquals(2, result.missing)
        assertEquals(listOf("L59A0003.CR3"), queue.items().map { it.shot.name })
        queue.clean()
        assertEquals(2, File(folder.root, "queue").list()!!.size) // the photo and its small picture
    }

    @Test
    fun `asks about the battery with what the camera says`() = runTest {
        val camera = PretendCamera(mutableMapOf(1 to (1..3).map { photo(it) }), batteryPercent = 25)
        val result = look(camera, stop = { if ((it ?: 100) <= 25) Stop.CameraBattery else null })
        assertEquals(Stop.CameraBattery, result.stop)
        assertEquals(0, result.fetched)
        assertEquals(3, result.missing)
    }

    @Test
    fun `leaves room on the phone`() = runTest {
        val camera = PretendCamera(mutableMapOf(1 to (1..3).map { photo(it) }))
        var free = 3_000_009_000L
        val result = look(camera, room = { free.also { free -= 5_000 } })
        assertEquals(Stop.PhoneFull, result.stop)
        assertEquals(1, result.fetched)
    }

    @Test
    fun `says so when the camera does not list its card, and takes nothing for old`() = runTest {
        val camera = PretendCamera(mutableMapOf(1 to null))
        val result = look(camera)
        assertEquals("The camera did not say what is on its memory card.", result.problem)
        assertEquals("The camera shows no memory card.", look(PretendCamera(mutableMapOf())).problem)
        // it is ready a moment later
        val slow = PretendCamera(mutableMapOf(1 to null))
        val session = object : BackupRun.Session {
            var asked = 0
            override suspend fun ready() = Unit
            override suspend fun <T> run(block: (RemoteCamera) -> T): T {
                if (++asked == 2) slow.cards[1] = listOf(photo(1))
                return block(slow)
            }
        }
        assertEquals(1, look(slow, session = session).fetched)
    }

    @Test
    fun `a file that arrives with another size is not kept`() = runTest {
        val short = object : BackupRun.Session {
            val camera = PretendCamera(mutableMapOf(1 to listOf(photo(1))))
            override suspend fun ready() = Unit
            override suspend fun <T> run(block: (RemoteCamera) -> T): T = block(object : RemoteCamera by camera {
                override fun download(item: CameraMediaItem, output: OutputStream, keepGoing: () -> Boolean, onProgress: (Long, Long) -> Unit): Boolean {
                    output.write(ByteArray(10))
                    return true
                }
            })
        }
        val result = look(short.camera, session = short)
        assertEquals(0, result.fetched)
        assertFalse(result.complete)
        assertEquals(0, queue.items().size)
    }

    @Test
    fun `the camera that cannot be reached is a problem in words`() = runTest {
        val gone = object : BackupRun.Session {
            override suspend fun ready() = throw IOException("The camera didn't answer over Bluetooth.")
            override suspend fun <T> run(block: (RemoteCamera) -> T): T = error("not connected")
        }
        assertEquals("The camera didn't answer over Bluetooth.", look(PretendCamera(mutableMapOf()), session = gone).problem)
    }

    @Test
    fun `knows Canon's battery steps`() {
        assertEquals(listOf(5, 50, 100, null, 75, 25), (0..5).map(EosValues::batteryPercent))
    }

    // --- the work of the camera's session

    @Test
    fun `gives the outcome to whoever waits for it`() = runTest {
        val queue = SessionQueue<String>()
        queue.begin()
        val answer = async { queue.run { it.length } }
        runCurrent()
        queue.poll()!!("camera")
        assertEquals(6, answer.await())
        assertNull(queue.poll())
    }

    @Test
    fun `an error reaches both the one who asked and the session`() = runTest {
        val queue = SessionQueue<String>()
        val session = queue.begin()
        val answer = async { runCatching { queue.run { throw IOException("broken") } } }
        runCurrent()
        assertTrue(runCatching { queue.poll()!!("camera") }.exceptionOrNull() is IOException)
        runCurrent()
        assertFalse("not before it is known what becomes of the session", answer.isCompleted)
        queue.end(session)
        assertEquals("broken", answer.await().exceptionOrNull()!!.message)
    }

    @Test
    fun `whoever waits hears that the session has ended`() = runTest {
        val queue = SessionQueue<String>()
        assertTrue("there is none yet", runCatching { queue.run { 1 } }.exceptionOrNull() is IOException)
        val first = queue.begin()
        val lost = async { runCatching { queue.run { 1 } } }
        runCurrent()
        queue.end(first)
        assertTrue(lost.await().exceptionOrNull() is IOException)
        // what is left of it in the queue does nothing in the next session
        val second = queue.begin()
        queue.poll()!!("camera")
        val answer = async { queue.run { 2 } }
        runCurrent()
        queue.end(first) // the old one is late
        queue.poll()!!("camera")
        assertEquals(2, answer.await())
        queue.end(second)
        assertTrue(runCatching { queue.run { 3 } }.exceptionOrNull() is IOException)
    }

    @Test
    fun `what nobody waits for anymore is not done`() = runTest {
        val queue = SessionQueue<String>()
        queue.begin()
        val done = CompletableDeferred<Unit>()
        val answer = async { queue.run { done.complete(Unit) } }
        runCurrent()
        answer.cancel()
        runCurrent()
        queue.poll()!!("camera")
        assertFalse(done.isCompleted)
    }

    @Test
    fun `clearing drops everything`() = runTest {
        val queue = SessionQueue<String>()
        queue.begin()
        queue.add { error("must not run") }
        val answer = async { runCatching { queue.run { 1 } } }
        runCurrent()
        queue.clear()
        assertTrue(answer.await().exceptionOrNull() is IOException)
        assertNull(queue.poll())
    }
}
