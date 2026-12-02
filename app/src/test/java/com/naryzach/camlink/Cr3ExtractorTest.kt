package com.naryzach.camlink

import com.naryzach.camlink.media.Cr3Extractor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

class Cr3ExtractorTest {
    private fun box(type: String, payload: ByteArray): ByteArray {
        val b = ByteBuffer.allocate(8 + payload.size).order(ByteOrder.BIG_ENDIAN)
        b.putInt(8 + payload.size)
        b.put(type.toByteArray(Charsets.US_ASCII))
        b.put(payload)
        return b.array()
    }

    private fun simpleTiff(tag: Int, asciiValue: String): ByteArray {
        val str = (asciiValue + "\u0000").toByteArray(Charsets.US_ASCII)
        val b = ByteBuffer.allocate(8 + 2 + 12 + 4 + str.size).order(ByteOrder.LITTLE_ENDIAN)
        b.put('I'.code.toByte()).put('I'.code.toByte()).putShort(42).putInt(8)
        b.putShort(1) // 1 entry
        b.putShort(tag.toShort()).putShort(2).putInt(str.size)
        if (str.size <= 4) {
            val p = ByteArray(4).also { str.copyInto(it) }
            b.put(p)
        } else {
            b.putInt(8 + 2 + 12 + 4)
        }
        b.putInt(0) // next IFD
        if (str.size > 4) b.put(str)
        return b.array()
    }

    @Test
    fun `extracts full-res track jpeg and injects merged EXIF from CMT1 CMT2 CMT4`() {
        // Fake JPEG payload (100 bytes, starts FF D8 FF DB and ends FF D9)
        val fakeJpeg = ByteArray(100) { 0x42 }.apply {
            this[0] = 0xFF.toByte(); this[1] = 0xD8.toByte(); this[2] = 0xFF.toByte(); this[3] = 0xDB.toByte()
            this[98] = 0xFF.toByte(); this[99] = 0xD9.toByte()
        }

        val ftyp = box("ftyp", "crx \u0000\u0000\u0000\u0000".toByteArray(Charsets.US_ASCII))
        val cmt1 = box("CMT1", simpleTiff(0x010F, "Canon"))
        val cmt2 = box("CMT2", simpleTiff(0x9003, "2026:12:01 20:00:00"))
        val cmt4 = box("CMT4", simpleTiff(0x0001, "N"))
        val canonUuid = byteArrayOf(
            0x85.toByte(), 0xc0.toByte(), 0xb6.toByte(), 0x87.toByte(),
            0x82.toByte(), 0x0f, 0x11, 0xe0.toByte(),
            0x81.toByte(), 0x11, 0xf4.toByte(), 0xce.toByte(),
            0x46, 0x2b, 0x6a, 0x48,
        )
        val metaUuidBox = box("uuid", canonUuid + cmt1 + cmt2 + cmt4)

        // Build moov with placeholder offset first to know exact mdat offset
        fun buildMoov(jpegOffset: Int): ByteArray {
            val stco = box("stco", ByteBuffer.allocate(12).order(ByteOrder.BIG_ENDIAN).putInt(0).putInt(1).putInt(jpegOffset).array())
            val stsz = box("stsz", ByteBuffer.allocate(16).order(ByteOrder.BIG_ENDIAN).putInt(0).putInt(0).putInt(1).putInt(fakeJpeg.size).array())
            val stbl = box("stbl", stco + stsz)
            val minf = box("minf", stbl)
            val mdia = box("mdia", minf)
            val trak = box("trak", mdia)
            return box("moov", metaUuidBox + trak)
        }

        val moov0 = buildMoov(0)
        val mdatPayloadOffset = ftyp.size + moov0.size + 8
        val moov = buildMoov(mdatPayloadOffset)
        val mdat = box("mdat", fakeJpeg)

        val tmp = File.createTempFile("test_canon", ".cr3")
        try {
            tmp.writeBytes(ftyp + moov + mdat)
            val out = ByteArrayOutputStream()
            assertTrue(Cr3Extractor.extractJpeg(tmp, out))
            val jpg = out.toByteArray()
            // Starts with SOI + APP1 Exif
            assertEquals(0xFF.toByte(), jpg[0])
            assertEquals(0xD8.toByte(), jpg[1])
            assertEquals(0xFF.toByte(), jpg[2])
            assertEquals(0xE1.toByte(), jpg[3])
            val text = String(jpg, Charsets.ISO_8859_1)
            assertTrue("contains Exif header", text.contains("Exif\u0000\u0000II"))
            assertTrue("contains Canon make from CMT1", text.contains("Canon"))
            assertTrue("contains timestamp from CMT2", text.contains("2026:12:01 20:00:00"))
            // Ends with EOI
            assertEquals(0xFF.toByte(), jpg[jpg.size - 2])
            assertEquals(0xD9.toByte(), jpg[jpg.size - 1])
        } finally {
            tmp.delete()
        }
    }

    @Test
    fun `returns false on non-CR3 garbage`() {
        val tmp = File.createTempFile("bad", ".cr3")
        try {
            tmp.writeBytes(ByteArray(128) { 1 })
            assertFalse(Cr3Extractor.extractJpeg(tmp, ByteArrayOutputStream()))
        } finally {
            tmp.delete()
        }
    }
}
