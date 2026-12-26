package com.naryzach.camlink

import com.naryzach.camlink.camera.CameraBrand
import com.naryzach.camlink.camera.RemoteCamera
import com.naryzach.camlink.edit.ShotNotes
import com.naryzach.camlink.eos.CameraMediaItem
import com.naryzach.camlink.eos.CameraPicture
import com.naryzach.camlink.eos.CameraPictures
import com.naryzach.camlink.eos.CameraStorage
import com.naryzach.camlink.eos.PictureStore
import com.naryzach.camlink.eos.Sight
import com.naryzach.camlink.map.PlaceBook
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.nio.ByteOrder

/** Pictures of the photos on the camera, with a pretend camera. */
@OptIn(ExperimentalCoroutinesApi::class)
class CameraPicturesTest {
    @get:Rule
    val folder = TemporaryFolder()

    private var clock = 0L
    private var isWanted = false
    private val logged = ArrayList<String>()
    private val cache by lazy { File(folder.root, "pictures") }
    private val book by lazy { PlaceBook(File(folder.root, "places.txt")) }
    private val pictures by lazy { make() }
    private val shown = HashMap<Int, CameraPicture>()

    private fun make(limit: Long = 1L shl 30) = CameraPictures(
        PictureStore(cache, limit), book,
        shrink = { photo, target -> target.writeBytes("screen ".toByteArray() + photo.readBytes().copyOf(400)); true },
        log = { logged += it }, isCameraWanted = { isWanted }, nowMs = { clock },
    )

    private val small = List(200) { pretendJpeg("small $it", 700) }
    private val large = List(200) { pretendJpeg("large $it", 5_000) }

    private val files = HashMap<Int, ByteArray>()

    private fun item(n: Int, name: String, format: Int, bytes: ByteArray): CameraMediaItem {
        files[n] = bytes
        return CameraMediaItem(handle = n, storageId = 1, format = format, sizeBytes = bytes.size.toLong(), parentHandle = 0, filename = name, epochSeconds = 1_766_500_000L - n)
    }

    private fun raw(n: Int, orientation: Int = 1): CameraMediaItem {
        val notes = TiffMaker(ByteOrder.LITTLE_ENDIAN).apply { shorts(0x112, orientation) }.bytes()
        val place = TiffMaker(ByteOrder.LITTLE_ENDIAN).apply { text(1, "N"); ratios(2, 47.0, 0.0, n / 100.0); text(3, "W"); ratios(4, 122.0, 0.0, 0.0) }.bytes()
        val bytes = makeCr3(
            packCrx(ShortArray(16 * 16), 16, 16, 16, 0, wavelet = false), pretendJpeg("full", 100), listOf(0, 0, 15, 15, 0, 0, 0, 0),
            mapOf("CMT1" to notes, "CMT4" to place, "THMB" to thumbnailBox(small[n])), null, previewBoxes(large[n]),
        )
        return item(n, "IMG_%04d.CR3".format(n), 0xB108, bytes)
    }

    private fun jpeg(n: Int, size: Int = 9_000) = item(n, "IMG_%04d.JPG".format(n), 0x3801, photoJpeg(small[n], 1, ByteOrder.LITTLE_ENDIAN, size))

    /** [refuses] may also throw. Every answer takes a few milliseconds. */
    private inner class Camera(override val hasPreviews: Boolean = false, var refuses: (CameraMediaItem) -> Boolean = { false }) : RemoteCamera {
        /** What it was asked for: "thumbnail 1", "read 1", "copy 1". */
        val asked = ArrayList<String>()

        /** Happens once, in the middle of copying a photo. */
        var meanwhile: (() -> Unit)? = null
        override val brand = CameraBrand.Canon
        override val model = "Pretend"
        override val liveViewOn = false
        override val batteryPercent: Int? = null
        override fun startLiveView() = false
        override fun stopLiveView() = Unit
        override fun shoot() = false
        override fun setClock(epochSeconds: Long) = true
        override fun poll(): List<CameraMediaItem> = emptyList()
        override fun listStorages() = emptyList<CameraStorage>()
        override fun readMedia(storageId: Int): List<CameraMediaItem>? = null
        override fun delete(item: CameraMediaItem) = false
        override fun close() = Unit

        private fun gives(what: String, item: CameraMediaItem): Boolean {
            clock += 5
            asked += "$what ${item.handle}"
            return !refuses(item)
        }

        override fun thumbnail(item: CameraMediaItem) = if (gives("thumbnail", item)) small[item.handle] else null
        override fun preview(item: CameraMediaItem) = if (gives("preview", item)) large[item.handle] else null
        override fun read(item: CameraMediaItem, offset: Long, count: Int) =
            if (gives("read", item)) files.getValue(item.handle).copyOfRange(offset.toInt(), offset.toInt() + count) else null

        override fun download(item: CameraMediaItem, output: OutputStream, keepGoing: () -> Boolean, onProgress: (Long, Long) -> Unit): Boolean {
            val bytes = files.getValue(item.handle)
            for (at in bytes.indices step 1_000) {
                if (at > bytes.size / 2) meanwhile?.also { meanwhile = null }?.invoke()
                if (!keepGoing()) return false
                if (!gives("copy", item)) return false
                output.write(bytes, at, minOf(1_000, bytes.size - at))
            }
            return true
        }

        /** The photos it was asked for, each of them once in a row. */
        fun order() = asked.map { it.substringAfter(' ').toInt() }.let { all -> all.filterIndexed { i, n -> i == 0 || all[i - 1] != n } }
    }

    private fun TestScope.look(item: CameraMediaItem, sight: Sight = Sight.Tile, order: Int = item.handle, from: CameraPictures = pictures): Job =
        backgroundScope.launch { from.watch(item, sight, order) { shown[item.handle] = it } }.also { runCurrent() }

    /** What the connection to the camera does all the time. */
    private fun TestScope.work(camera: Camera, forMs: Long = 60_000, until: () -> Boolean = { false }) {
        val end = clock + forMs
        while (clock < end && !until()) {
            if (!pictures.step(camera)) clock += 50
            runCurrent()
        }
    }

    private fun contentOf(file: File?) = file!!.readBytes()
    private fun isSharp(n: Int) = shown[n]?.large != null

    @Test
    fun `what fills the screen comes first, then something for every photo in sight, then the sharp ones`() = runTest {
        val camera = Camera()
        val photos = List(7) { raw(it) }
        look(photos[0])
        look(photos[1])
        look(photos[4], Sight.Beside)
        look(photos[5], Sight.Open)
        backgroundScope.launch { pictures.expect(listOf(photos[6], photos[2])) }
        work(camera, 2_000)
        // 5 and 4 with both of their pictures, then the small ones of 0 and 1, then their sharp ones, and the ones out of sight at last
        assertEquals(listOf(5, 4, 0, 1, 0, 1, 6, 2), camera.order())
        for (n in listOf(0, 1, 4, 5)) {
            assertArrayEquals(small[n], contentOf(shown[n]!!.small))
            assertArrayEquals(large[n], contentOf(shown[n]!!.large))
            assertEquals(shown[n]!!.large, shown[n]!!.best)
            assertFalse(shown[n]!!.more)
        }
        assertNotNull("small, for when it comes into sight", pictures.known(photos[6]).small)
        assertNull(pictures.known(photos[6]).large)
        assertTrue("the camera's own thumbnail is not needed", camera.asked.none { it.startsWith("thumbnail") })
        val before = camera.asked.size
        work(camera, 5_000)
        assertEquals("then it is left alone", before, camera.asked.size)
        // on the way it was found out where they were taken
        assertEquals(47 + 0.05 / 3600, book.known.value[PlaceBook.keyOf(photos[5].filename, photos[5].sizeBytes)]!!.latitude, 1e-9)
    }

    @Test
    fun `a camera that is busy for a while leaves no empty boxes`() = runTest {
        val camera = Camera(refuses = { clock < 6_000 })
        val photos = List(30) { raw(it) }
        photos.forEach { look(it) }
        work(camera, 6_000)
        assertTrue("not asked too often: ${camera.asked.size}", camera.asked.size in 10..40)
        assertTrue(shown.values.none { it.best != null })
        work(camera, 1_000) { photos.all { shown[it.handle]?.small != null } }
        assertTrue("all of them have a picture a second later", photos.all { shown[it.handle]?.small != null })
        work(camera, 2_000)
        assertTrue("and soon a sharp one", photos.all { isSharp(it.handle) })
        assertTrue(shown.values.none { it.missing })
        assertEquals(listOf("the camera is busy; it is asked again", "the camera answers again"), logged)
    }

    @Test
    fun `photos that are refused every time do not hold up the others`() = runTest {
        val stubborn = setOf(0, 1, 2, 7, 11)
        val camera = Camera(refuses = { it.handle in stubborn })
        List(24) { raw(it) }.forEach { look(it) }
        work(camera, 6_000)
        assertTrue("the others are all there", (0 until 24).all { it in stubborn || isSharp(it) })
        assertTrue(stubborn.all { shown[it]!!.missing && shown[it]!!.best == null && shown[it]!!.more })
        // now and then they are asked for again, and one of them is there at last
        camera.asked.clear()
        camera.refuses = { it.handle in stubborn - 7 }
        work(camera, 12_000)
        assertTrue(isSharp(7))
        assertFalse(shown[7]!!.missing)
        assertTrue("but not all the time: ${camera.asked.size}", camera.asked.size < 40)
    }

    @Test
    fun `if the beginning of a photo is refused the thumbnail may still work, and the other way round`() = runTest {
        val camera = object : RemoteCamera by Camera() {
            override fun read(item: CameraMediaItem, offset: Long, count: Int): ByteArray? = null
        }
        look(raw(1))
        repeat(20) { pictures.step(camera); clock += 100; runCurrent() }
        assertArrayEquals(small[1], contentOf(shown[1]!!.best))
        // of a file whose beginning is unreadable the camera's thumbnail has to do
        val odd = Camera()
        look(item(2, "IMG_0002.CR3", 0xB108, ByteArray(90_000)))
        look(item(3, "IMG_0003.HIF", 0xB10B, ByteArray(90_000)))
        look(item(4, "MVI_0004.MP4", 0xB982, ByteArray(90_000)))
        work(odd, 3_000)
        for (n in 2..4) {
            assertArrayEquals(small[n], contentOf(shown[n]!!.best))
            assertFalse("nothing better to come", shown[n]!!.more)
        }
    }

    @Test
    fun `a photo that breaks the connection is left alone after the second time`() = runTest {
        val camera = Camera(refuses = { if (it.handle == 3) throw IOException("gone") else false })
        look(raw(3), Sight.Open)
        look(raw(4))
        assertThrows(IOException::class.java) { pictures.step(camera) }
        clock += 3_000 // the connection is made again
        assertThrows(IOException::class.java) { pictures.step(camera) }
        work(camera, 20_000)
        assertTrue(isSharp(4))
        assertTrue(shown[3]!!.missing)
        assertFalse("nothing more to wait for", shown[3]!!.more)
        assertEquals(2, camera.asked.count { it.endsWith(" 3") })
        // until somebody wants to try it all again
        camera.refuses = { false }
        pictures.startOver()
        work(camera, 1_000)
        assertTrue(isSharp(3))
    }

    @Test
    fun `a photo that the app stumbles over does not end the connection`() = runTest {
        val camera = Camera(refuses = { if (it.handle == 3) throw IllegalStateException("strange") else false })
        look(raw(3))
        look(raw(4))
        work(camera, 10_000)
        assertTrue(isSharp(4))
        assertTrue(shown[3]!!.missing)
    }

    @Test
    fun `nothing is fetched for a photo that nobody looks at anymore`() = runTest {
        val camera = Camera()
        val first = look(raw(1))
        look(raw(2))
        val twice = look(raw(2))
        first.cancel()
        twice.cancel()
        runCurrent()
        work(camera, 1_000)
        assertEquals("somebody else still looks at the second one", listOf(2), camera.order())
    }

    @Test
    fun `a look at the same photos later needs no camera`() = runTest {
        val camera = Camera()
        val photo = raw(1)
        look(photo)
        work(camera, 1_000)
        val later = make()
        assertArrayEquals(small[1], contentOf(later.known(photo).small))
        assertArrayEquals(large[1], contentOf(later.known(photo).large))
        assertNull("the camera begins to count anew when its card is formatted", later.known(photo.copy(sizeBytes = photo.sizeBytes + 1)).best)
        assertNotNull("the number that the camera has for it does not matter", later.known(photo.copy(handle = 99)).best)
        look(photo, from = later)
        assertFalse(later.step(camera))
        runCurrent()
        assertFalse(shown[1]!!.more)
    }

    @Test
    fun `the pictures say which way up they are`() = runTest {
        look(raw(1, orientation = 6))
        look(raw(2, orientation = 8))
        look(raw(3, orientation = 1))
        work(Camera(), 1_000)
        fun orientationOf(file: File?) = ShotNotes.tiffIn(Memory(contentOf(file)), 1000)!!.first.int(0x112)
        assertEquals(6, orientationOf(shown[1]!!.small))
        assertEquals(6, orientationOf(shown[1]!!.large))
        assertEquals(8, orientationOf(shown[2]!!.large))
        assertArrayEquals(large[3], contentOf(shown[3]!!.large))
    }

    @Test
    fun `a sharp picture of a JPEG is made from the whole photo, when there is time for it`() = runTest {
        val camera = Camera()
        look(jpeg(1))
        look(raw(2))
        // in the middle of it a photo without a picture comes into sight
        camera.meanwhile = {
            assertTrue("first the ones that are quick", isSharp(2) && !isSharp(1))
            look(raw(3))
        }
        work(camera, 3_000)
        assertEquals("small 1 and 2, sharp 2, sharp 1 begun, 3, sharp 1", listOf(1, 2, 1, 3, 1), camera.order())
        assertTrue(String(contentOf(shown[1]!!.large)).startsWith("screen "))
        assertEquals("nothing is left of the copies", setOf("jpg"), cache.listFiles()!!.map { it.extension }.toSet())
    }

    @Test
    fun `a photo that is always refused does not stop the copy of a JPEG again and again`() = runTest {
        val camera = Camera(refuses = { it.handle == 9 })
        look(raw(9))
        look(jpeg(1, size = 1_500_000)) // takes longer than the camera is left in peace about the other one
        work(camera, 20_000)
        assertTrue(isSharp(1))
        assertEquals("not more than one copy", 1_500, camera.asked.count { it == "copy 1" })
    }

    @Test
    fun `the copy of a JPEG makes room when the camera is needed for something else`() = runTest {
        val camera = Camera()
        look(jpeg(1), Sight.Open)
        camera.meanwhile = { isWanted = true }
        work(camera, 1_000) { isWanted }
        assertFalse(isSharp(1))
        val before = camera.asked.size
        assertFalse("there is nothing to do right now", pictures.step(camera))
        assertEquals(before, camera.asked.size)
        isWanted = false
        work(camera, 1_000)
        assertTrue(isSharp(1))
        // and nobody has to wait for the end of a copy that nobody wants to see anymore
        val other = look(jpeg(2), Sight.Open)
        camera.meanwhile = { other.cancel(); testScheduler.runCurrent() }
        work(camera, 1_000)
        assertNull(pictures.known(jpeg(2)).large)
    }

    @Test
    fun `a JPEG without a small picture is copied`() = runTest {
        val photo = item(1, "IMG_0001.JPG", 0x3801, pretendJpeg("from a computer", 9_000))
        val camera = object : RemoteCamera by Camera() {
            override fun thumbnail(item: CameraMediaItem): ByteArray? = null
        }
        look(photo)
        repeat(400) { if (!pictures.step(camera)) clock += 50; runCurrent() }
        assertNull(shown[1]!!.small)
        assertTrue(isSharp(1))
        assertFalse(shown[1]!!.missing)
    }

    @Test
    fun `very large JPEGs are only copied for the whole screen`() = runTest {
        val photo = jpeg(1).copy(sizeBytes = 20_000_000)
        files[1] = ByteArray(20_000_000).also { files.getValue(1).copyInto(it) }
        val camera = Camera()
        val tile = look(photo)
        work(camera, 1_000)
        assertFalse(shown[1]!!.more)
        assertTrue(camera.asked.none { it.startsWith("copy") })
        look(photo, Sight.Open)
        tile.cancel()
        assertTrue(pictures.step(camera))
        runCurrent()
        assertTrue(isSharp(1))
    }

    @Test
    fun `a picture that can't be shown is fetched once more and then left alone`() = runTest {
        val camera = Camera()
        val photo = raw(1)
        look(photo)
        work(camera, 1_000)
        val file = shown[1]!!.large!!
        camera.asked.clear()
        pictures.spoiled(photo, file)
        pictures.spoiled(photo, file) // two screens have noticed
        runCurrent()
        assertNull(shown[1]!!.large)
        assertFalse(file.exists())
        work(camera, 1_000)
        assertTrue(isSharp(1))
        assertTrue(camera.asked.isNotEmpty())
        camera.asked.clear()
        pictures.spoiled(photo, file)
        work(camera, 10_000)
        assertEquals(emptyList<String>(), camera.asked)
        assertEquals("the small one has to do", shown[1]!!.small, shown[1]!!.best)
        assertFalse(shown[1]!!.more)
    }

    @Test
    fun `a phone without any room left keeps its connection to the camera`() = runTest {
        cache.writeText("in the way of the folder")
        val camera = Camera()
        look(raw(1))
        look(jpeg(2), Sight.Open)
        work(camera, 10_000)
        assertNull(shown[1]!!.best)
        assertTrue(shown[1]!!.missing)
        assertTrue("it is not the camera's fault", logged.none { "busy" in it })
    }

    @Test
    fun `during a download only the pictures of what is in sight come in between`() = runTest {
        val camera = Camera()
        look(raw(1))
        look(raw(2), Sight.Open)
        look(jpeg(3))
        backgroundScope.launch { pictures.expect(listOf(raw(4))) }
        while (pictures.step(camera, CameraPictures.BLANK)) runCurrent()
        assertTrue("what fills the screen, and no empty boxes", isSharp(2) && listOf(1, 3).all { shown[it]!!.run { small != null && large == null } })
        while (pictures.step(camera, CameraPictures.IN_SIGHT)) runCurrent()
        assertTrue(isSharp(1) && isSharp(2))
        assertNull("it would take a copy of the whole file", shown[3]!!.large)
        assertNull(pictures.known(raw(4)).small)
        work(camera, 1_000)
        assertNotNull(pictures.known(raw(4)).small)
        work(camera, 3_000)
        assertTrue(isSharp(3))
    }

    @Test
    fun `between two files of a backup no copy of a JPEG is begun for a list`() = runTest {
        val camera = Camera()
        look(jpeg(1))
        while (pictures.step(camera, CameraPictures.IN_SIGHT)) runCurrent()
        clock += 500
        assertFalse(pictures.step(camera))
        look(jpeg(2), Sight.Open)
        work(camera, 500)
        assertTrue("what fills the screen does not wait", isSharp(2) && !isSharp(1))
        work(camera, 3_000)
        assertTrue(isSharp(1))
    }

    @Test
    fun `a GoPro makes the larger pictures itself`() = runTest {
        val camera = Camera(hasPreviews = true)
        val photo = jpeg(1)
        look(photo)
        look(item(2, "GX010002.MP4", 0xB982, ByteArray(9_000)))
        work(camera, 1_000)
        assertArrayEquals(large[1], contentOf(shown[1]!!.large))
        assertEquals(listOf("thumbnail 1", "thumbnail 2", "preview 1"), camera.asked.filterNot { it.startsWith("read") })
        assertFalse("there is none of a video", shown[2]!!.more)
        assertTrue(PlaceBook.keyOf(photo.filename, photo.sizeBytes) in book.known.value)
        // if it does not, the photo itself is copied
        val other = object : RemoteCamera by Camera(hasPreviews = true) {
            override fun preview(item: CameraMediaItem): ByteArray? = null
        }
        look(jpeg(3))
        repeat(200) { if (!pictures.step(other)) clock += 50; runCurrent() }
        assertTrue(String(contentOf(shown[3]!!.large)).startsWith("screen "))
    }

    @Test
    fun `when there are too many pictures the ones that were not used for the longest time go`() {
        val store = PictureStore(cache, 3_000)
        val photos = List(4) { raw(it) }
        fun keep(n: Int, large: Boolean = false) = store.keep(photos[n], large) { it.writeBytes(ByteArray(1_000) { 1 }); true }
        keep(0)
        keep(1)
        keep(1, large = true)
        store.find(photos[0], large = false)
        keep(2)
        assertNull(store.find(photos[1], large = false))
        assertNotNull(store.find(photos[0], large = false))
        assertNotNull(store.find(photos[1], large = true))
        assertEquals(3, cache.listFiles()!!.size)
        // the same picture again does not count twice
        keep(2)
        keep(2)
        assertNotNull(store.find(photos[0], large = false))
        // what could not be finished leaves nothing behind
        assertNull(store.keep(photos[3], false) { it.writeText("half"); false })
        assertNull(store.keep(photos[3], false) { it.writeText("half"); throw IOException("full") })
        assertNull(store.find(photos[3], large = false))
        assertEquals(3, cache.listFiles()!!.size)
        // not even when the app was killed meanwhile
        File(cache, "left.jpg.7").writeText("half")
        assertNotNull(PictureStore(cache, 3_000).find(photos[2], large = false))
        assertEquals(3, cache.listFiles()!!.size)
    }
}
