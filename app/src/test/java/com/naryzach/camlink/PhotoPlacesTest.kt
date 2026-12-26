package com.naryzach.camlink

import com.naryzach.camlink.edit.ShotNotes
import com.naryzach.camlink.map.Place
import com.naryzach.camlink.map.PlaceBook
import com.naryzach.camlink.raw.PiecesSource
import com.naryzach.camlink.raw.RawException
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
import java.nio.ByteOrder

class PhotoPlacesTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val file by lazy { File(folder.root, "places.txt") }
    private val little = ByteOrder.LITTLE_ENDIAN

    /** 47° 36' 22.5" and 122° 19' 59.4". */
    private fun TiffMaker.place(northSouth: String = "N", eastWest: String = "W") {
        text(1, northSouth)
        ratios(2, 47.0, 36.0, 22.5)
        text(3, eastWest)
        ratios(4, 122.0, 19.0, 59.4)
    }

    private val seattle = Place(47 + 36 / 60.0 + 22.5 / 3600, -(122 + 19 / 60.0 + 59.4 / 3600))

    private fun tiff(order: ByteOrder = little, place: (TiffMaker.() -> Unit)?) =
        TiffMaker(order).apply { text(0x110, "Camera"); if (place != null) child(0x8825, place) }.bytes()

    private fun jpeg(tiff: ByteArray?, size: Int = 0): ByteArray {
        val start = byteArrayOf(-1, 0xD8.toByte()) + if (tiff == null) ByteArray(0) else byteArrayOf(-1, 0xE1.toByte(), 9, 9) + "Exif\u0000\u0000".toByteArray() + tiff
        return start.copyOf(maxOf(size, start.size))
    }

    private fun cr3(place: (TiffMaker.() -> Unit)?): ByteArray {
        val exif = mapOf("CMT1" to TiffMaker(little).apply { text(0x110, "Camera") }.bytes()) + if (place == null) emptyMap() else mapOf("CMT4" to TiffMaker(little).apply(place).bytes())
        return makeCr3(packCrx(ShortArray(64 * 64), 64, 64, 64, 0, wavelet = false), ByteArray(10), listOf(0, 0, 63, 63, 0, 0, 0, 0), exif, null)
    }

    private fun placeIn(file: ByteArray) = ShotNotes.read(Memory(file))!!.place

    private fun check(wanted: Place, found: Place?) {
        assertEquals(wanted.latitude, found!!.latitude, 1e-9)
        assertEquals(wanted.longitude, found.longitude, 1e-9)
    }

    @Test
    fun `finds out where a photo of any kind was taken`() {
        check(seattle, placeIn(cr3 { place() }))
        for (order in listOf(little, ByteOrder.BIG_ENDIAN)) {
            check(seattle, placeIn(tiff(order) { place() }))
            check(seattle, placeIn(jpeg(tiff(order) { place() })))
        }
    }

    @Test
    fun `every side of the world is where it belongs`() {
        check(Place(seattle.latitude, -seattle.longitude), placeIn(tiff { place("N", "E") }))
        check(Place(-seattle.latitude, -seattle.longitude), placeIn(tiff { place("S", "E") }))
        check(Place(-seattle.latitude, seattle.longitude), placeIn(tiff { place("S", "W") }))
    }

    @Test
    fun `a camera that did not know where it was says so in different ways`() {
        assertNull("no notes about it", placeIn(tiff(place = null)))
        assertNull(placeIn(cr3(place = null)))
        assertNull("only the version", placeIn(tiff { raw(0, 1, byteArrayOf(2, 3, 0, 0)) }))
        assertNull("only half of it", placeIn(tiff { text(1, "N"); ratios(2, 47.0, 36.0, 22.5) }))
        assertNull("zeros", placeIn(tiff { text(1, "N"); ratios(2, 0.0, 0.0, 0.0); text(3, "E"); ratios(4, 0.0, 0.0, 0.0) }))
        assertNull("nonsense", placeIn(tiff { text(1, "N"); ratios(2, 95.0, 0.0, 0.0); text(3, "E"); ratios(4, 10.0, 0.0, 0.0) }))
        check(Place(0.0, 9.5), placeIn(tiff { text(1, "N"); ratios(2, 0.0, 0.0, 0.0); text(3, "E"); ratios(4, 9.0, 30.0) }))
    }

    @Test
    fun `a file that is somewhere else comes in pieces, each of them once`() {
        val bytes = ByteArray(200_000) { (it * 31 / 7).toByte() }
        val asked = ArrayList<Pair<Long, Int>>()
        val source = PiecesSource(bytes.size.toLong()) { offset, count ->
            asked += offset to count
            bytes.copyOfRange(offset.toInt(), offset.toInt() + count)
        }
        assertArrayEquals(bytes.copyOf(16), source.read(0, 16))
        assertArrayEquals(bytes.copyOfRange(65_530, 65_550), source.read(65_530, 20))
        assertArrayEquals(bytes.copyOfRange(10, 131_100), source.read(10, 131_090))
        assertArrayEquals(bytes.copyOfRange(199_990, 200_000), source.read(199_990, 10))
        assertEquals(0, source.read(200_000, 0).size)
        assertEquals(listOf(0L to 65_536, 65_536L to 65_536, 131_072L to 65_536, 196_608L to 3_392), asked)
        assertThrows(RawException::class.java) { source.read(199_990, 11) }
        assertFalse("asking for what is not there is no failure of the camera", source.failed)
    }

    @Test
    fun `a piece that does not arrive spoils the whole look`() {
        for (load in listOf<(Long, Int) -> ByteArray?>({ _, _ -> null }, { _, count -> ByteArray(count - 1) }, { _, _ -> throw IOException("gone") })) {
            val source = PiecesSource(100_000, load = load)
            assertThrows(IOException::class.java) { source.read(0, 16) }
            assertTrue(source.failed)
        }
    }

    @Test
    fun `remembers the places for the next time`() {
        val book = PlaceBook(file)
        val here = jpeg(tiff { place() })
        val nowhere = cr3(place = null)
        val plain = jpeg(null, size = 5000)
        book.look("IMG_0001.JPG", here.size.toLong()) { Memory(here) }
        book.look("IMG_0002.CR3", nowhere.size.toLong()) { Memory(nowhere) }
        book.look("IMG_0003.JPG", plain.size.toLong()) { Memory(plain) }

        val next = PlaceBook(file)
        assertTrue(next.isMissing("IMG_0001.JPG", here.size.toLong()))
        next.load()
        for (known in listOf(book.known.value, next.known.value)) {
            assertEquals(3, known.size)
            check(seattle, known[PlaceBook.keyOf("IMG_0001.JPG", here.size.toLong())])
            assertNull(known[PlaceBook.keyOf("IMG_0002.CR3", nowhere.size.toLong())])
        }
        assertFalse(next.isMissing("IMG_0001.JPG", here.size.toLong()))
        assertFalse("also when there is none", next.isMissing("IMG_0002.CR3", nowhere.size.toLong()))
        assertFalse(next.isMissing("IMG_0003.JPG", plain.size.toLong()))
        assertTrue("another photo of the same name", next.isMissing("IMG_0001.JPG", here.size + 1L))
        next.look("IMG_0001.JPG", here.size.toLong()) { throw AssertionError("it is known") }
    }

    @Test
    fun `a photo that could not be read is looked into again`() {
        val book = PlaceBook(file)
        val photo = jpeg(tiff { place() }, size = 100_000)
        val size = photo.size.toLong()
        book.look("IMG_0001.JPG", size) { throw IOException("busy") }
        assertTrue(book.isMissing("IMG_0001.JPG", size))
        book.look("IMG_0001.JPG", size) { PiecesSource(size) { _, _ -> null } }
        assertTrue(book.isMissing("IMG_0001.JPG", size))
        // it breaks off after the first piece, in which there is nothing
        val late = byteArrayOf(-1, 0xD8.toByte()) + ByteArray(99_998)
        book.look("IMG_0001.JPG", size) { PiecesSource(size) { offset, count -> if (offset == 0L) late.copyOf(count) else null } }
        assertTrue(book.isMissing("IMG_0001.JPG", size))
        book.look("IMG_0001.JPG", size) { PiecesSource(size) { offset, count -> photo.copyOfRange(offset.toInt(), offset.toInt() + count) } }
        check(seattle, book.known.value[PlaceBook.keyOf("IMG_0001.JPG", size)])
    }

    @Test
    fun `no more of a photo on the camera is read than necessary`() {
        val photo = jpeg(tiff { place() }, size = 5_000_000)
        val book = PlaceBook(file)
        var read = 0
        book.look("IMG_0001.JPG", photo.size.toLong()) {
            PiecesSource(photo.size.toLong()) { offset, count ->
                read += count
                photo.copyOfRange(offset.toInt(), offset.toInt() + count)
            }
        }
        assertNotNull(book.known.value.values.single())
        assertEquals(65_536, read)
        // a photo that says nothing is not searched to its end
        val plain = jpeg(null, size = 5_000_000)
        read = 0
        book.look("IMG_0002.JPG", plain.size.toLong()) {
            PiecesSource(plain.size.toLong()) { offset, count ->
                read += count
                plain.copyOfRange(offset.toInt(), offset.toInt() + count)
            }
        }
        assertTrue("$read", read <= 1_200_000)
    }

    @Test
    fun `videos and files of unknown size are left alone`() {
        val book = PlaceBook(file)
        for ((name, size) in listOf("GX010001.MP4" to 100L, "IMG_0001.JPG" to 0L, "notes.txt" to 100L, "GS010001.360" to 100L)) {
            assertFalse(name, book.isMissing(name, size))
            book.look(name, size) { throw AssertionError(name) }
        }
        for (name in listOf("a.CR3", "a.jpg", "a.HIF", "a.gpr", "a.dng", "a.heic")) assertTrue(name, book.isMissing(name, 100))
        assertFalse(file.exists())
    }

    @Test
    fun `a line that was cut off costs only itself`() {
        val photo = jpeg(tiff { place() })
        val book = PlaceBook(file)
        for (name in listOf("a.jpg", "b.jpg")) book.look(name, photo.size.toLong()) { Memory(photo) }
        val whole = file.readText()
        for (cut in whole.length - 1 downTo whole.lastIndexOf('\n')) {
            file.writeText(whole.substring(0, cut))
            PlaceBook(file).apply { load() }.look("c.jpg", photo.size.toLong()) { Memory(photo) }
            val known = PlaceBook(file).apply { load() }.known.value
            check(seattle, known[PlaceBook.keyOf("a.jpg", photo.size.toLong())])
            check(seattle, known[PlaceBook.keyOf("c.jpg", photo.size.toLong())])
        }
    }
}
