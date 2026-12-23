package com.naryzach.camlink

import com.naryzach.camlink.raw.Area
import com.naryzach.camlink.raw.CameraColors
import com.naryzach.camlink.raw.ChannelSource
import com.naryzach.camlink.raw.ColorNotes
import com.naryzach.camlink.raw.Light
import com.naryzach.camlink.raw.Matrix3
import com.naryzach.camlink.raw.RawException
import com.naryzach.camlink.raw.RawFile
import com.naryzach.camlink.raw.RawPicture
import com.naryzach.camlink.raw.Tiff
import com.naryzach.camlink.raw.WhiteBalance
import com.naryzach.camlink.raw.fullLevel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.MappedByteBuffer
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.channels.ReadableByteChannel
import java.nio.channels.WritableByteChannel
import kotlin.math.abs
import kotlin.math.sin
import kotlin.random.Random

class RawFilesTest {
    private fun decode(file: ByteArray): RawPicture = runBlocking { RawFile.open(Memory(file)).use { it.decode() } }

    private fun refusal(file: ByteArray): String = try {
        decode(file)
        fail("should not open")
        ""
    } catch (e: RawException) {
        e.message!!
    }

    /** Slopes, noise, flat places, and lonely dots at both ends of the scale: something for every part of the code. */
    private fun picture(width: Int, height: Int, most: Int, low: Int = 0, seed: Int = 3): ShortArray {
        val random = Random(seed)
        return ShortArray(width * height) { i ->
            val x = i % width
            val y = i / width
            val v = when {
                random.nextInt(400) == 0 -> if (random.nextBoolean()) most else low
                y in 20..60 && x in 90..200 -> most * 3 / 4
                x > width * 2 / 3 -> most / 2 + (most / 4 * sin(x / 9.0) * sin(y / 7.0)).toInt() + random.nextInt(maxOf(1, most / 200))
                else -> low + (most - low) * x / width / 3 + (y and 1) * most / 20 + (x and 1) * most / 30 + random.nextInt(maxOf(1, most / 900))
            }
            v.coerceIn(low, most).toShort()
        }
    }

    // ---- CR3

    private val exif = TiffMaker(ByteOrder.LITTLE_ENDIAN).apply { text(0x10F, "Canon"); text(0x110, "Canon EOS R6m2"); shorts(0x112, 6) }.bytes()
    private val areas = listOf(72, 8, 311, 199, 0, 0, 63, 207)
    private val jpeg = ByteArray(500) { it.toByte() }

    private fun colorData(version: Int, balance: Int, black: Int, count: Int) = IntArray(count).also {
        it[0] = version
        listOf(2048, 1024, 1024, 1536).forEachIndexed { i, v -> it[balance + i] = v }
        for (i in 0..3) it[black + i] = 2047 + i
    }

    private fun cr3(samples: ShortArray, tileWidth: Int, redAt: Int, wavelet: Boolean, notes: IntArray? = colorData(0x41, 0x69, 0x17F, 3778)) =
        makeCr3(packCrx(samples, 320, 208, tileWidth, redAt, wavelet), jpeg, areas, mapOf("CMT1" to exif), notes)

    @Test
    fun `RAW comes back photosite by photosite, in one tile or two`() {
        for ((tileWidth, redAt) in listOf(320 to 0, 176 to 0, 320 to 1, 320 to 3)) {
            val samples = picture(320, 208, 16383)
            val raw = decode(cr3(samples, tileWidth, redAt, wavelet = false))
            assertArrayEquals("tiles of $tileWidth", samples, raw.samples)
            assertEquals(redAt, raw.redAt)
        }
    }

    @Test
    fun `C-RAW is put together again from its wavelet bands`() {
        for (seed in 1..3) {
            val samples = picture(320, 208, 16383, seed = seed)
            assertArrayEquals(samples, decode(cr3(samples, 320, 0, wavelet = true)).samples)
        }
        // planes of an odd size, where one of the halves is a photosite longer
        val samples = picture(314, 202, 16383)
        val file = makeCr3(packCrx(samples, 314, 202, 314, 0, wavelet = true), jpeg, listOf(0, 0, 313, 201, 0, 0, 0, 0), emptyMap(), null)
        assertArrayEquals(samples, decode(file).samples)
    }

    @Test
    fun `a flat picture is nothing but runs`() {
        val samples = ShortArray(320 * 208) { 8192 }
        assertArrayEquals(samples, decode(cr3(samples, 320, 0, wavelet = false)).samples)
        assertArrayEquals(samples, decode(cr3(samples, 320, 0, wavelet = true)).samples)
    }

    @Test
    fun `what a CR3 says about the photo`() {
        val samples = picture(320, 208, 16383)
        // the covered edge sees only the sensor's own zero, a little different in every place
        for (y in 0 until 208) for (x in 0 until 72) samples[y * 320 + x] = (2040 + 2 * (y and 1) + (x and 1) + (x / 2 + y / 2) % 3).toShort()
        val file = Memory(cr3(samples, 320, 0, wavelet = false))
        RawFile.open(file).use { raw ->
            assertEquals("Canon EOS R6m2", raw.camera)
            assertEquals(6, raw.orientation)
            assertEquals(320 to 200, raw.previews.single().let { it.width to it.height })
            assertArrayEquals(jpeg, raw.read(raw.previews[0]))
            val picture = runBlocking { raw.decode() }
            assertEquals(Area(72, 8, 240, 192), picture.crop)
            for (i in 0..3) assertEquals(2041f + i, picture.black[i], 0.1f)
            assertArrayEquals(floatArrayOf(2f, 1f, 1.5f), picture.asShot, 1e-6f)
            assertArrayEquals(CameraColors.find("Canon EOS R6 Mark II"), picture.fromXyz, 0.0)
        }
        assertTrue(file.isClosed)
    }

    @Test
    fun `the white balance is found in the notes of every generation of cameras`() {
        for ((count, version, places) in listOf(
            Triple(1820, 14, 0x47 to 0x149), Triple(2024, 32, 0x55 to 0x157), Triple(3656, 33, 0x55 to 0x157), Triple(3973, 48, 0x69 to 0x16B),
            Triple(3778, 64, 0x69 to 0x16B), Triple(3778, 65, 0x69 to 0x17F), Triple(4528, 67, 0x69 to 0x17F),
        )) {
            val notes = ColorNotes.parse(colorData(version, places.first, places.second, count))!!
            assertArrayEquals(floatArrayOf(2f, 1f, 1.5f), notes.asShot, 1e-6f)
            assertArrayEquals(floatArrayOf(2047f, 2048f, 2049f, 2050f), notes.black, 0f)
        }
        assertNull(ColorNotes.parse(IntArray(1234)))
        assertNull(ColorNotes.parse(IntArray(3778)))
        // without them the photo still opens
        assertNull(decode(cr3(picture(320, 208, 16383), 320, 0, wavelet = false, notes = null)).asShot)
    }

    @Test
    fun `a file that isn't what it seems is refused in plain words`() {
        assertTrue(refusal(ByteArray(100)).contains("isn't a kind of RAW file"))
        assertTrue(refusal(box("ftyp", "crx ".toByteArray(), ByteArray(8))).contains("no list of contents"))
        val whole = cr3(picture(320, 208, 16383), 320, 0, wavelet = false)
        refusal(whole.copyOf(whole.size / 2))
        assertFalse(RawFile.canOpen("IMG_1.JPG") || RawFile.canOpen("IMG_1.CR2") || RawFile.canOpen("cr3"))
        assertTrue(RawFile.canOpen("IMG_1.CR3") && RawFile.canOpen("a.b.dng") && RawFile.canOpen("GOPR0001.GPR"))
    }

    @Test
    fun `damage never does worse than not opening the photo`() {
        val random = Random(8)
        val pristine = listOf(
            cr3(picture(320, 208, 16383), 176, 0, wavelet = false), cr3(picture(320, 208, 16383), 320, 0, wavelet = true),
            dng(ByteOrder.LITTLE_ENDIAN, tiled = true), dng(ByteOrder.BIG_ENDIAN, bits = 12),
        )
        for ((n, file) in pristine.withIndex()) repeat(60) {
            val damaged = file.copyOf()
            // half the time in the lists at the start or the end, where it hurts most
            repeat(1 + random.nextInt(4)) {
                val at = if (random.nextBoolean()) random.nextInt(file.size) else if (n < 2) random.nextInt(1500) else file.size - 1 - random.nextInt(400)
                damaged[at] = random.nextInt(256).toByte()
            }
            try {
                decode(damaged)
            } catch (e: Exception) {
                // an error such as running out of memory would get through
            }
        }
    }

    // ---- DNG

    private val warm = doubleArrayOf(1.1, -0.4, -0.1, -0.5, 1.4, 0.1, -0.1, 0.2, 0.6)
    private val day = doubleArrayOf(0.9, -0.3, -0.1, -0.4, 1.3, 0.1, -0.05, 0.15, 0.7)

    private fun dng(
        order: ByteOrder, samples: ShortArray = picture(320, 208, 1023), bits: Int = 16, tiled: Boolean = false, predictor: Int = 1, colors: Int = 1, extra: TiffMaker.() -> Unit = {},
    ): ByteArray = TiffMaker(order).apply {
        val values = IntArray(samples.size) { samples[it].toInt() and 0xFFFF }
        val perLine = 320 * colors
        raw(0xC612, 1, byteArrayOf(1, 4, 0, 0))
        longs(0x100, 320); longs(0x101, 208); shorts(0x102, *IntArray(colors) { bits }); shorts(0x103, if (tiled) 7 else 1); shorts(0x115, colors)
        shorts(0x106, if (colors == 1) 32803 else 34892)
        if (colors == 1) { shorts(0x828D, 2, 2); raw(0x828E, 1, byteArrayOf(1, 0, 2, 1)) } // green, red, blue, green
        text(0x110, "Test Camera"); shorts(0x112, 8)
        if (tiled) {
            val places = ArrayList<Pair<Int, Int>>()
            for (top in 0 until 208 step 96) for (left in 0 until 320 step 128) {
                // tiles stick out over the edge; two photosites next to each other are stored as "colors" of one
                val tile = IntArray(128 * 96) { i -> values[minOf(top + i / 128, 207) * 320 + minOf(left + i % 128, 319)] }
                val packed = losslessJpeg(tile, 64, 96, 2, 10, predictor, restart = if (predictor % 2 == 0) 128 else 0)
                places += add(packed) to packed.size
            }
            longs(0x142, 128); longs(0x143, 96); longs(0x144, *places.map { it.first }.toIntArray()); longs(0x145, *places.map { it.second }.toIntArray())
        } else {
            val strips = List(3) { packBits(values.copyOfRange(it * 80 * perLine, minOf(208, (it + 1) * 80) * perLine), perLine, bits, order) }
            longs(0x111, *strips.map { add(it) }.toIntArray()); longs(0x117, *strips.map { it.size }.toIntArray()); longs(0x116, 80)
        }
        ratios(0xC621, *warm); ratios(0xC622, *day); shorts(0xC65A, 17); shorts(0xC65B, 21)
        shorts(0xC61D, 1023); ratios(0xC628, 0.5, 1.0, 0.8)
        extra()
    }.bytes()

    @Test
    fun `DNG files in every packing give the same photosites`() {
        val samples = picture(320, 208, 1023)
        for (order in listOf(ByteOrder.LITTLE_ENDIAN, ByteOrder.BIG_ENDIAN)) {
            for (bits in listOf(10, 12, 14, 16)) assertArrayEquals("$bits bits, $order", samples, decode(dng(order, samples, bits)).samples)
            for (predictor in 1..7) assertArrayEquals("predictor $predictor", samples, decode(dng(order, samples, tiled = true, predictor = predictor)).samples)
        }
    }

    @Test
    fun `what a DNG says about the photo`() {
        val file = dng(ByteOrder.BIG_ENDIAN) {
            text(0xC614, "Unique Camera"); shorts(0xC619, 2, 2); shorts(0xC61A, 60, 61, 62, 63); ratios(0xC62A, 0.5)
            shorts(0xC68D, 3, 5, 207, 319); shorts(0xC61F, 8, 6); shorts(0xC620, 280, 180)
            val small = ByteArray(77) { it.toByte() }
            child(0x14A) { longs(0xFE, 1); longs(0x100, 160); longs(0x101, 104); shorts(0x103, 7); shorts(0x106, 6); longs(0x111, 0x7FFFFFFF); longs(0x117, 50) }
            shorts(0x9999, small.size)
        }
        RawFile.open(Memory(file)).use { raw ->
            assertEquals("Unique Camera", raw.camera)
            assertEquals(8, raw.orientation)
            assertEquals("a preview that points out of the file is left out", 0, raw.previews.size)
            val picture = runBlocking { raw.decode() }
            assertEquals(Area(13, 9, 280, 180), picture.crop)
            // red is second in the first row of the active area, which starts in an odd row and an odd column
            assertEquals(2, picture.redAt)
            assertArrayEquals(floatArrayOf(63f, 62f, 61f, 60f), picture.black, 0f)
            assertArrayEquals(floatArrayOf(2f, 1f, 1.25f), picture.asShot, 1e-3f)
            assertEquals(0.5f, picture.baseExposure)
        }
    }

    @Test
    fun `a table for the values is used, and so are the levels before it`() {
        val table = IntArray(1024) { it * it / 32 }
        val samples = picture(320, 208, 1023)
        val raw = decode(dng(ByteOrder.LITTLE_ENDIAN, samples) { shorts(0xC618, *table); shorts(0xC61D, 32704) })
        for (i in samples.indices step 7) assertEquals(table[samples[i].toInt()], raw.samples[i].toInt() and 0xFFFF)
        assertEquals(32704f, raw.white, 32f)
    }

    @Test
    fun `a picture that is a mosaic no more is made into one`() {
        val colors = ShortArray(3 * 320 * 208) { (it % 3 * 300 + it / 3 % 50).toShort() }
        val raw = decode(dng(ByteOrder.LITTLE_ENDIAN, colors, colors = 3))
        assertEquals(0, raw.redAt)
        for (y in 0 until 208 step 5) for (x in 0 until 320 step 3) {
            val color = if (x and 1 != y and 1) 1 else if (y and 1 == 0) 0 else 2
            assertEquals(color * 300 + (y * 320 + x) % 50, raw.samples[y * 320 + x].toInt())
        }
    }

    @Test
    fun `the darker corners of a lens are made brighter as the file says`() {
        fun gains(top: Int, left: Int) = bigEndian {
            writeInt(9); writeInt(0x01030000); writeInt(0); writeInt(76 + 4 * 4)
            intArrayOf(top, left, 208, 320, 0, 1, 2, 2, 2, 2).forEach { writeInt(it) }
            writeDouble(1.0); writeDouble(1.0); writeDouble(0.0); writeDouble(0.0); writeInt(1)
            floatArrayOf(1f, 2f, 1f, 2f).forEach { writeFloat(it) }
        }
        val samples = ShortArray(320 * 208) { 300 }
        val raw = decode(dng(ByteOrder.LITTLE_ENDIAN, samples) { raw(0xC741, 7, bigEndian { writeInt(2) } + gains(0, 0) + gains(1, 1)); shorts(0xC61A, 100) })
        for (y in 0 until 208 step 3) for (x in 0 until 320) {
            val expected = if (x and 1 == y and 1) 100 + 200 * (1 + x / 320f) else 300f
            assertEquals("$x, $y", expected, raw.samples[y * 320 + x].toFloat(), 0.51f)
        }
    }

    @Test
    fun `a DNG this app can't read says so`() {
        assertTrue(refusal(dng(ByteOrder.LITTLE_ENDIAN) { shorts(0x103, 52546) }).contains("compressed in a way that isn't supported"))
        assertTrue(refusal(dng(ByteOrder.LITTLE_ENDIAN) { shorts(0x828D, 6, 6) }).contains("color pattern"))
        assertTrue(refusal(TiffMaker(ByteOrder.LITTLE_ENDIAN).apply { shorts(0x100, 10); text(0x110, "Some other camera") }.bytes()).contains("not this kind of RAW"))
    }

    // ---- what they share

    @Test
    fun `tags are read in both byte orders and copied in one`() {
        for (order in listOf(ByteOrder.LITTLE_ENDIAN, ByteOrder.BIG_ENDIAN)) {
            val ifd = Tiff(TiffMaker(order).apply { shorts(1, 258, 3, 4); longs(2, 70000); ratios(3, -1.5); text(4, "four"); raw(5, 7, byteArrayOf(9, 8)) }.bytes()).first
            assertArrayEquals(intArrayOf(258, 3, 4), ifd.ints(1))
            assertEquals(70000, ifd.int(2))
            assertEquals(-1.5, ifd.number(3)!!, 0.0)
            assertEquals("four", ifd.text(4))
            assertNull(ifd.int(6))
            assertArrayEquals(byteArrayOf(2, 1, 3, 0, 4, 0), ifd.copy(1)!!.bytes)
            assertArrayEquals(byteArrayOf(0x70, 0x11, 1, 0), ifd.copy(2)!!.bytes)
            assertArrayEquals(byteArrayOf(9, 8), ifd.copy(5)!!.bytes)
            assertEquals(setOf(1, 2, 3, 4, 5), ifd.tags)
        }
    }

    @Test
    fun `a sensor that is full before the end of the scale is noticed`() {
        val random = Random(4)
        val samples = ShortArray(400 * 300) { if (it % 400 > 300) (15100 + random.nextInt(20)).toShort() else random.nextInt(3000).toShort() }
        val all = Area(0, 0, 400, 300)
        assertEquals(15100f, fullLevel(samples, 400, all, 16383).toFloat(), 40f)
        assertEquals("nothing is blown out", 16383, fullLevel(ShortArray(400 * 300) { random.nextInt(15000).toShort() }, 400, all, 16383))
    }

    /** A file that notes how much is asked of it at once, and never gives more than [most] bytes, as files may. */
    private class Watched(private val file: FileChannel, private val most: Int) : FileChannel() {
        var asked = 0

        override fun read(dst: ByteBuffer, position: Long): Int {
            asked = maxOf(asked, dst.remaining())
            val part = dst.slice()
            part.limit(minOf(part.remaining(), most))
            return file.read(part, position).also { if (it > 0) dst.position(dst.position() + it) }
        }

        override fun size(): Long = file.size()
        override fun implCloseChannel() = file.close()

        private fun no(): Nothing = throw UnsupportedOperationException()
        override fun read(dst: ByteBuffer): Int = no()
        override fun read(dsts: Array<out ByteBuffer>, offset: Int, length: Int): Long = no()
        override fun write(src: ByteBuffer): Int = no()
        override fun write(srcs: Array<out ByteBuffer>, offset: Int, length: Int): Long = no()
        override fun write(src: ByteBuffer, position: Long): Int = no()
        override fun position(): Long = no()
        override fun position(newPosition: Long): FileChannel = no()
        override fun truncate(size: Long): FileChannel = no()
        override fun force(metaData: Boolean) = no()
        override fun transferTo(position: Long, count: Long, target: WritableByteChannel): Long = no()
        override fun transferFrom(src: ReadableByteChannel, position: Long, count: Long): Long = no()
        override fun map(mode: MapMode, position: Long, size: Long): MappedByteBuffer = no()
        override fun lock(position: Long, size: Long, shared: Boolean): FileLock = no()
        override fun tryLock(position: Long, size: Long, shared: Boolean): FileLock = no()
    }

    /** Android keeps a buffer as large as the largest read for each thread that reads. With several megabytes for a dozen threads there was no room for the next photo. */
    @Test
    fun `a file is read in small steps`() {
        val file = File.createTempFile("camlink", ".raw")
        try {
            val bytes = Random(1).nextBytes(3 shl 20)
            file.writeBytes(bytes)
            val watched = Watched(RandomAccessFile(file, "r").channel, most = 50_000)
            ChannelSource(watched).use { source ->
                assertArrayEquals(bytes.copyOfRange(1000, bytes.size), source.read(1000, bytes.size - 1000))
                assertArrayEquals(bytes.copyOf(7), source.read(0, 7))
                assertEquals(0, source.read(bytes.size.toLong(), 0).size)
                assertTrue("${watched.asked} at once", watched.asked in 7..(1 shl 18))
                assertThrows(RawException::class.java) { source.read(bytes.size - 3L, 4) }
            }
        } finally {
            file.delete()
        }
    }

    @Test
    fun `cameras are known by all of their names`() {
        for ((name, short) in listOf(
            "Canon EOS R6m2" to "R6 MARK II", "Canon EOS R6 Mark II" to "R6 MARK II", "Canon EOS-1D X Mark III" to "1D X MARK III", "Canon EOS R5m2" to "R5 MARK II",
            "Canon PowerShot G7 X Mark III" to "G7 X MARK III", "Canon EOS Kiss X10" to "KISS X10", "Canon EOS R" to "R", "Canon EOS Kiss M2" to "KISS M2",
        )) {
            assertEquals(short, CameraColors.shortName(name))
        }
        assertFalse(CameraColors.find("Canon EOS R6").contentEquals(CameraColors.find("Canon EOS R6m2")))
        assertNotNull(CameraColors.find(null))
    }

    @Test
    fun `daylight has the temperature and tint it has in other programs`() {
        val screen = Matrix3.inverse(Matrix3.SRGB_TO_XYZ)
        val light = WhiteBalance.light(floatArrayOf(1f, 1f, 1f), screen)
        assertEquals(6500.0, light.temperature, 30.0)
        assertEquals(10.0, light.tint, 3.0)
    }

    @Test
    fun `from light to multipliers and back`() {
        val camera = CameraColors.find("Canon EOS R6m2")
        for (temperature in listOf(2000.0, 2850.0, 4000.0, 5500.0, 7500.0, 15000.0)) for (tint in listOf(-100.0, 0.0, 10.0, 80.0)) {
            val m = WhiteBalance.multipliers(Light(temperature, tint), camera)
            assertEquals(1f, m[1], 0f)
            assertTrue(m.all { it in 0.02f..50f })
            // candle light that is greener than any candle has no blue left for a camera to see
            if (temperature > 2000 || tint < 80) {
                val back = WhiteBalance.light(m, camera)
                assertTrue("$temperature, $tint gives $back", abs(back.temperature / temperature - 1) < 0.01 && abs(back.tint - tint) < 1.5)
            }
        }
        val warm = WhiteBalance.multipliers(Light(3000.0, 0.0), camera)
        val cold = WhiteBalance.multipliers(Light(9000.0, 0.0), camera)
        assertTrue("warm light needs more blue, cold light more red", warm[2] > cold[2] && warm[0] < cold[0])
    }
}
