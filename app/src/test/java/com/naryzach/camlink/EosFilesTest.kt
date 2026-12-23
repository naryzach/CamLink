package com.naryzach.camlink

import com.naryzach.camlink.data.Hex
import com.naryzach.camlink.eos.EosFiles
import com.naryzach.camlink.eos.MediaKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset

class EosFilesTest {
    @Test
    fun `parses real R6 Mark II storage IDs`() {
        val ids = EosFiles.parseStorageIds(Hex.decode("020000000100010001000200"))
        assertEquals(listOf(0x00010001, 0x00020001), ids)
    }

    @Test
    fun `parses real R6 Mark II storage info`() {
        // Real 38-byte reply from R6 Mark II SD1 and SD2
        val sd1 = EosFiles.parseStorageInfo(
            0x10001,
            Hex.decode("040003000000000060c31d0000000000e08d0b000000ffffffff045300440031000000000000"),
        )
        assertEquals("SD1", sd1.label)
        assertTrue(sd1.maxCapacityBytes > 0)
        assertTrue(sd1.freeBytes > 0)

        val sd2 = EosFiles.parseStorageInfo(
            0x20001,
            Hex.decode("040003000000000060c31d000000000060b117000000ffffffff045300440032000000000000"),
        )
        assertEquals("SD2", sd2.label)
    }

    @Test
    fun `parses real R6 Mark II 0x9173 object list records`() {
        // Real 124-byte reply from R6 Mark II (DCIM + MISC folders)
        val raw = Hex.decode(
            "02000000" +
                "3c000000000000500100010001300000010000001100000000000000000000000000000000000050" +
                "4443494d0000000000000000000000009046bb68" +
                "3c000000000008600100010001300000010000001100000000000000000000000000000000000860" +
                "4d4953430000000000000000000000009046bb68",
        )
        val items = EosFiles.parseObjectListEx64(raw, ZoneOffset.UTC)
        assertEquals(2, items.size)
        assertEquals("DCIM", items[0].filename)
        assertEquals(0x50000000, items[0].handle)
        assertTrue(items[0].isFolder)
        assertFalse(items[0].isMedia)
        assertEquals(0x68bb4690L, items[0].epochSeconds)
        assertEquals("MISC", items[1].filename)
    }

    @Test
    fun `the list's times are the camera's clock, not UTC`() {
        val clock = Instant.parse("2026-12-22T18:30:05Z").epochSecond.toInt() // 18:30:05 on the camera
        val record = ByteBuffer.allocate(4 + 60).order(ByteOrder.LITTLE_ENDIAN)
        record.putInt(1).putInt(60).putInt(0x51900001).putInt(0x10001).putShort(0xB108.toShort())
        "IMG_0001.CR3".toByteArray().copyInto(record.array(), 4 + 40)
        record.putInt(4 + 56, clock)
        val item = EosFiles.parseObjectListEx64(record.array(), ZoneId.of("America/Denver")).single()
        assertEquals(Instant.parse("2026-12-23T01:30:05Z").epochSecond, item.epochSeconds)
    }

    @Test
    fun `parses CR3 and JPG media records with 64-bit size`() {
        val buf = ByteBuffer.allocate(4 + 60 * 2).order(ByteOrder.LITTLE_ENDIAN)
        buf.putInt(2)
        // Record 1: IMG_0001.CR3, 28_500_000 bytes
        val r1 = ByteBuffer.allocate(60).order(ByteOrder.LITTLE_ENDIAN)
        r1.putInt(60).putInt(0x51900001).putInt(0x10001).putShort(0xB108.toShort()).putShort(0)
            .putInt(1).putInt(0x11).putLong(28_500_000L).putInt(0x51900000).putInt(0x51900001)
        val name1 = ByteArray(16).also { "IMG_0001.CR3".toByteArray().copyInto(it) }
        r1.put(name1).putInt(1_760_000_000)
        buf.put(r1.array())
        // Record 2: IMG_0001.JPG, 4_200_000 bytes
        val r2 = ByteBuffer.allocate(60).order(ByteOrder.LITTLE_ENDIAN)
        r2.putInt(60).putInt(0x51900002).putInt(0x10001).putShort(0x3801.toShort()).putShort(0)
            .putInt(1).putInt(0x11).putLong(4_200_000L).putInt(0x51900000).putInt(0x51900002)
        val name2 = ByteArray(16).also { "IMG_0001.JPG".toByteArray().copyInto(it) }
        r2.put(name2).putInt(1_760_000_001)
        buf.put(r2.array())

        val items = EosFiles.parseObjectListEx64(buf.array())
        assertEquals(2, items.size)
        assertEquals("IMG_0001.CR3", items[0].filename)
        assertEquals(MediaKind.Raw, items[0].kind)
        assertEquals(28_500_000L, items[0].sizeBytes)
        assertTrue(items[0].isMedia)
        assertEquals("IMG_0001.JPG", items[1].filename)
        assertEquals(MediaKind.Jpeg, items[1].kind)
        assertEquals(4_200_000L, items[1].sizeBytes)
    }

    @Test
    fun `parses standard PTP GetObjectInfo 0x1008 dataset`() {
        val nameUtf16 = "L59A4261.CR3\u0000".toByteArray(Charsets.UTF_16LE)
        val dateUtf16 = "20261201T210530\u0000".toByteArray(Charsets.UTF_16LE)
        val buf = ByteBuffer.allocate(52 + 1 + nameUtf16.size + 1 + dateUtf16.size).order(ByteOrder.LITTLE_ENDIAN)
        buf.putInt(0, 0x10001)
        buf.putShort(4, 0xB108.toShort())
        buf.putInt(8, 16_906_386)
        buf.putInt(38, 0x51900000)
        buf.position(52)
        buf.put((nameUtf16.size / 2).toByte()).put(nameUtf16)
        buf.put((dateUtf16.size / 2).toByte()).put(dateUtf16)

        val item = EosFiles.parseObjectInfo(0x3008B7E1, buf.array(), fallbackSizeBytes = 16_906_386L)!!
        assertEquals(0x3008B7E1, item.handle)
        assertEquals(0x10001, item.storageId)
        assertEquals("L59A4261.CR3", item.filename)
        assertEquals(MediaKind.Raw, item.kind)
        assertEquals(16_906_386L, item.sizeBytes)
        assertTrue(item.epochSeconds > 1_700_000_000L)
    }
}
