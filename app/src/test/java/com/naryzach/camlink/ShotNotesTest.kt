package com.naryzach.camlink

import com.naryzach.camlink.edit.ShotNotes
import com.naryzach.camlink.raw.Tiff
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.ByteOrder

class ShotNotesTest {
    private val orders = listOf(ByteOrder.LITTLE_ENDIAN, ByteOrder.BIG_ENDIAN)

    private fun TiffMaker.camera() { text(0x10F, "Canon"); text(0x110, "Canon EOS R6m2"); shorts(0x112, 6); text(0x131, "Firmware 1.0"); text(0x132, "2026:12:01 20:00:00") }
    private fun TiffMaker.exposure() { ratios(0x829A, 0.004); shorts(0x8827, 6400); text(0x9003, "2026:12:01 20:00:00"); longs(0xA002, 6000); text(0xA434, "RF50mm F1.8 STM"); raw(0x927C, 7, ByteArray(5000)) }
    private fun TiffMaker.place() { raw(0, 1, byteArrayOf(2, 3, 0, 0)); text(1, "N"); ratios(2, 47.0, 36.0, 22.5) }

    private fun whole(order: ByteOrder) = TiffMaker(order).apply { camera(); child(0x8769) { exposure() }; child(0x8825) { place() } }.bytes()

    private fun check(notes: ShotNotes?) {
        val block = notes!!.toJpegBlock(3000, 2000, withPlace = true)
        assertArrayEquals(byteArrayOf(-1, 0xE1.toByte()), block.copyOf(2))
        assertEquals(block.size - 2, (block[2].toInt() and 0xFF shl 8) or (block[3].toInt() and 0xFF))
        assertEquals("Exif\u0000\u0000II*\u0000", String(block, 4, 10, Charsets.ISO_8859_1))
        val main = Tiff(block.copyOfRange(10, block.size)).first
        assertEquals("Canon EOS R6m2", main.text(0x110))
        assertEquals("the copy is stored the right way up", 1, main.int(0x112))
        assertEquals("CamLink", main.text(0x131))
        val exposure = main.children(0x8769).single()
        assertEquals(0.004, exposure.number(0x829A)!!, 0.0)
        assertEquals(6400, exposure.int(0x8827))
        assertEquals("2026:12:01 20:00:00", exposure.text(0x9003))
        assertEquals("RF50mm F1.8 STM", exposure.text(0xA434))
        assertEquals(3000 to 2000, exposure.int(0xA002) to exposure.int(0xA003))
        assertFalse("the maker's notes stay behind", 0x927C in exposure)
        val place = main.children(0x8825).single()
        assertEquals("N", place.text(1))
        assertArrayEquals(doubleArrayOf(47.0, 36.0, 22.5), place.numbers(2), 0.0)

        val without = Tiff(notes.toJpegBlock(3000, 2000, withPlace = false).let { it.copyOfRange(10, it.size) }).first
        assertFalse("nothing tells the place when it shouldn't", 0x8825 in without)
        assertNotNull(without.children(0x8769).single().text(0xA434))
    }

    @Test
    fun `the notes of a CR3 are kept`() {
        fun one(fill: TiffMaker.() -> Unit) = TiffMaker(ByteOrder.LITTLE_ENDIAN).apply(fill).bytes()
        val raw = packCrx(ShortArray(64 * 64), 64, 64, 64, 0, wavelet = false)
        val file = makeCr3(raw, ByteArray(10), listOf(0, 0, 63, 63, 0, 0, 0, 0), mapOf("CMT1" to one { camera() }, "CMT2" to one { exposure() }, "CMT4" to one { place() }), null)
        check(ShotNotes.read(Memory(file)))
    }

    @Test
    fun `the notes of a DNG, JPEG, PNG and HEIF are kept, in both byte orders`() {
        for (order in orders) {
            val tiff = whole(order)
            check(ShotNotes.read(Memory(tiff)))
            check(ShotNotes.read(Memory(byteArrayOf(-1, 0xD8.toByte(), -1, 0xE1.toByte(), 9, 9) + "Exif\u0000\u0000".toByteArray() + tiff)))
            check(ShotNotes.read(Memory(byteArrayOf(0x89.toByte()) + "PNG\r\n......IHDR....eXIf".toByteArray() + tiff)))
            // the list of a HEIF has the name too, but not the notes
            val heif = box("ftyp", "heic".toByteArray()) + "infe....Exif\u0000\u0000\u0000\u0000".toByteArray() + ByteArray(300_000) { 7 }
            check(ShotNotes.read(Memory(heif + byteArrayOf(0, 0, 0, 6) + "Exif\u0000\u0000".toByteArray() + tiff)))
            check(ShotNotes.read(Memory(heif + byteArrayOf(0, 0, 0, 0) + tiff)))
        }
    }

    @Test
    fun `notes are found wherever a block of the file ends`() {
        val tiff = whole(ByteOrder.BIG_ENDIAN)
        for (before in (1 shl 18) - 30..(1 shl 18) + 5) check(ShotNotes.read(Memory(box("ftyp", "heic".toByteArray()) + ByteArray(before) { 7 } + "Exif\u0000\u0000".toByteArray() + tiff)))
    }

    @Test
    fun `a photo without notes, or with damaged ones, can still be saved`() {
        assertNull(ShotNotes.read(Memory(byteArrayOf(-1, 0xD8.toByte()) + ByteArray(5000))))
        assertNull(ShotNotes.read(Memory(ByteArray(3))))
        val tiff = whole(ByteOrder.LITTLE_ENDIAN)
        for (cut in 20..tiff.size step 37) ShotNotes.read(Memory(tiff.copyOf(cut)))?.toJpegBlock(10, 10, withPlace = true)
    }

    @Test
    fun `however much a camera writes, it fits into a JPEG`() {
        val long = ByteArray(5000) { 'a'.code.toByte() }
        val tiff = TiffMaker(ByteOrder.LITTLE_ENDIAN).apply {
            for (tag in listOf(0x10E, 0x10F, 0x110, 0x132, 0x13B, 0x8298)) raw(tag, 2, long.copyOf(800))
            child(0x8769) { for (tag in 0x829A..0xA435) if (tag < 0x9000 && tag % 7 < 3 || tag in 0x9000..0x9300 || tag > 0xA400) raw(tag, 7, long.copyOf(800)) }
            child(0x8825) { for (tag in 0..31) raw(tag, 7, if (tag == 7) long else long.copyOf(800)) }
        }.bytes()
        val block = ShotNotes.read(Memory(tiff))!!.toJpegBlock(10, 10, withPlace = true)
        assertTrue("${block.size}", block.size in 50_000..65_537)
        assertFalse("what is too long is left out", 7 in Tiff(block.copyOfRange(10, block.size)).first.children(0x8825).single())
    }

    @Test
    fun `the notes go to the start of the picture`() {
        val out = ByteArrayOutputStream()
        ShotNotes.insert(byteArrayOf(-1, -40, 1, 2, 3), byteArrayOf(9, 9), out)
        assertArrayEquals(byteArrayOf(-1, -40, 9, 9, 1, 2, 3), out.toByteArray())
        val plain = ByteArrayOutputStream().also { ShotNotes.insert(byteArrayOf(-1, -40, 1, 2, 3), null, it) }
        assertArrayEquals(byteArrayOf(-1, -40, 1, 2, 3), plain.toByteArray())
    }
}
