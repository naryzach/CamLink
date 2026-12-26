package com.naryzach.camlink

import com.naryzach.camlink.media.PhotoFront
import com.naryzach.camlink.raw.Cr3File
import com.naryzach.camlink.raw.PiecesSource
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteOrder

/** The pictures in the beginning of a photo. */
class PhotoFrontTest {
    private val little = ByteOrder.LITTLE_ENDIAN
    private val small = pretendJpeg("small", 6_000)
    private val large = pretendJpeg("large", 500_000)

    private fun cr3(exif: Map<String, ByteArray>, behind: ByteArray = ByteArray(0)) =
        makeCr3(packCrx(ShortArray(64 * 64), 64, 64, 64, 0, wavelet = false), pretendJpeg("full", 90_000), listOf(0, 0, 63, 63, 0, 0, 0, 0), exif, null, behind)

    private fun notes(orientation: Int) = mapOf("CMT1" to TiffMaker(little).apply { shorts(0x112, orientation) }.bytes())

    @Test
    fun `a CR3 has a small picture and a sharper one at its beginning`() {
        val file = cr3(notes(8) + ("THMB" to thumbnailBox(small)), previewBoxes(large))
        val asked = ArrayList<Pair<Long, Int>>()
        fun source(piece: Int) = PiecesSource(file.size.toLong(), piece) { offset, count ->
            asked += offset to count
            file.copyOfRange(offset.toInt(), offset.toInt() + count)
        }
        val front = PhotoFront.read(source(1 shl 16))!!
        assertEquals(8, front.orientation)
        assertArrayEquals(small, front.thumbnail)
        assertEquals("one look is enough", listOf(0L to 65_536), asked)
        asked.clear()
        assertTrue(front.mayHavePreview)
        val preview = front.findPreview(source(1 shl 12))!!
        assertEquals(1620, preview.width)
        assertEquals(1080, preview.height)
        assertArrayEquals(large, file.copyOfRange(preview.offset.toInt(), preview.offset.toInt() + preview.size))
        assertTrue("a few bytes are enough to find it: $asked", asked.sumOf { it.second } <= 4 * 4096)
        assertFalse(front.withoutPreview().mayHavePreview)
        assertNull(front.withoutPreview().findPreview(Memory(file)))
    }

    @Test
    fun `the editor finds all pictures of a CR3, the largest first`() {
        val file = Cr3File(Memory(cr3(notes(1) + ("THMB" to thumbnailBox(small)), previewBoxes(large))))
        assertEquals("the photo itself is tiny in this test", listOf(1620, 320), file.previews.map { it.width })
        assertArrayEquals(large, file.read(file.previews[0]))
        assertArrayEquals(small, file.read(file.thumbnail!!))
        assertEquals(1, Cr3File(Memory(cr3(notes(1)))).previews.size)
    }

    @Test
    fun `a CR3 may have neither`() {
        val file = cr3(notes(6))
        val front = PhotoFront.read(Memory(file))!!
        assertEquals(6, front.orientation)
        assertNull(front.thumbnail)
        assertNull(front.findPreview(Memory(file)))
    }

    @Test
    fun `a damaged preview is none`() {
        val behind = previewBoxes(large)
        // says that it is longer than the box around it
        val length = behind.size - large.size - 4
        val tooLong = behind.copyOf().also { it[length] = 0x7F }
        assertNull(PhotoFront.read(Memory(cr3(notes(1), tooLong)))!!.findPreview(Memory(cr3(notes(1), tooLong))))
        // the file ends in the middle of it
        val cut = cr3(notes(1), behind).copyOf(100_000)
        assertNull(PhotoFront.read(Memory(cut))!!.findPreview(Memory(cut)))
        // zeros where the next box should be must not keep it busy forever
        val zeros = cr3(notes(1), ByteArray(300))
        assertNull(PhotoFront.read(Memory(zeros))!!.findPreview(Memory(zeros)))
    }

    @Test
    fun `a JPEG has a small picture among its notes`() {
        for (order in listOf(little, ByteOrder.BIG_ENDIAN)) {
            val front = PhotoFront.read(Memory(photoJpeg(small, 6, order)))!!
            assertEquals(6, front.orientation)
            assertArrayEquals(small, front.thumbnail)
            assertFalse("the photo itself is the only sharper one", front.mayHavePreview)
        }
        val without = PhotoFront.read(Memory(photoJpeg(null, 3, little)))!!
        assertEquals(3, without.orientation)
        assertNull(without.thumbnail)
    }

    @Test
    fun `it is soon clear that a JPEG has no notes`() {
        fun block(kind: Int, size: Int) = byteArrayOf(-1, kind.toByte(), (size shr 8).toByte(), size.toByte()) + ByteArray(size - 2) { 'E'.code.toByte() }
        val start = byteArrayOf(-1, 0xD8.toByte())
        val picture = block(0xDA, 12) + ByteArray(900_000) { (it * 7).toByte() }
        val asked = ArrayList<Long>()
        fun read(jpeg: ByteArray) = PhotoFront.read(PiecesSource(jpeg.size.toLong()) { offset, count -> asked += offset; jpeg.copyOfRange(offset.toInt(), offset.toInt() + count) })
        assertNull(read(start + block(0xE0, 16) + block(0xDB, 132) + picture))
        assertEquals(listOf(0L), asked)
        // the notes may come after other blocks, and with something in between
        val notes = photoJpeg(small, 8, little).drop(2).toByteArray()
        assertEquals(8, read(start + block(0xE0, 16) + block(0xE2, 60_000) + block(0xE2, 60_000) + byteArrayOf(-1, -1) + notes)!!.orientation)
        assertEquals(6, read(start + ByteArray(40) + photoJpeg(small, 6, little).drop(2))!!.orientation)
    }

    @Test
    fun `other files have nothing to show`() {
        assertNull(PhotoFront.read(Memory(pretendJpeg("no notes", 5_000))))
        assertNull(PhotoFront.read(Memory(ByteArray(5_000))))
        assertNull(PhotoFront.read(Memory(ByteArray(3))))
        assertNull("cut off", PhotoFront.read(Memory(cr3(notes(1)).copyOf(60))))
    }
}

/** Begins and ends like a JPEG, and [name] tells it from others. */
internal fun pretendJpeg(name: String, size: Int): ByteArray =
    (byteArrayOf(-1, 0xD8.toByte(), -1, 0xDB.toByte()) + name.toByteArray()).copyOf(size).also { it[size - 2] = -1; it[size - 1] = 0xD9.toByte() }

/** A camera's JPEG of [size] bytes with notes that say which way up it is, with a small picture among them, and where it was taken. */
internal fun photoJpeg(small: ByteArray?, orientation: Int, order: ByteOrder, size: Int = 40_000, more: TiffMaker.() -> Unit = {}): ByteArray {
    val tiff = TiffMaker(order).apply {
        shorts(0x112, orientation)
        more()
        if (small != null) add(small).let { at -> next { longs(0x201, at); longs(0x202, small.size) } }
    }.bytes()
    val notes = "Exif\u0000\u0000".toByteArray() + tiff
    val start = byteArrayOf(-1, 0xD8.toByte(), -1, 0xE1.toByte(), ((notes.size + 2) shr 8).toByte(), (notes.size + 2).toByte()) + notes + byteArrayOf(-1, 0xDB.toByte())
    return start.copyOf(maxOf(size, start.size + 2)).also { it[it.size - 2] = -1; it[it.size - 1] = 0xD9.toByte() }
}
