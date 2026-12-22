package com.naryzach.camlink

import com.naryzach.camlink.gopro.NalUnits
import com.naryzach.camlink.gopro.TsDemuxer
import com.naryzach.camlink.gopro.VideoCodec
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The streams in resources/gopro were made with FFmpeg (libx264 and libx265): 12 pictures of 1920x1080 at 30 a second, with every sixth one, from
 * the first, able to start a decoder. They are not from a GoPro.
 */
class MpegTsTest {
    private class Picture(val codec: VideoCodec, val timeUs: Long, val data: ByteArray)

    private fun stream(name: String) = javaClass.getResourceAsStream("/gopro/$name")!!.readBytes()

    /** Feeds [data] the way it arrives: seven transport packets to a datagram. */
    private fun demux(data: ByteArray, before: ByteArray = ByteArray(0)): List<Picture> {
        val out = mutableListOf<Picture>()
        val demuxer = TsDemuxer { codec, time, picture -> out += Picture(codec, time, picture) }
        demuxer.feed(before)
        for (at in data.indices step DATAGRAM) demuxer.feed(data.copyOfRange(at, minOf(at + DATAGRAM, data.size)))
        return out
    }

    private fun check(name: String, codec: VideoCodec, sets: Int) {
        val pictures = demux(stream(name))
        // a picture is known to be complete when the next one begins, so the very last one stays inside
        assertTrue("${pictures.size}", pictures.size in 11..12)
        assertTrue(pictures.all { it.codec == codec })
        val steps = pictures.zipWithNext { a, b -> b.timeUs - a.timeUs }
        assertTrue("$steps", steps.all { it in 33_300..33_400 })
        val starts = pictures.indices.filter { NalUnits.formatOf(codec, pictures[it].data) != null }
        assertEquals(listOf(0, 6), starts)
        val format = NalUnits.formatOf(codec, pictures[0].data)!!
        assertEquals(1920 to 1080, format.width to format.height)
        assertEquals(sets, format.parameterSets.size)
        assertTrue(format.parameterSets.all { it.copyOf(4).contentEquals(byteArrayOf(0, 0, 0, 1)) })
    }

    @Test
    fun `takes H264 pictures out of a stream`() = check("h264_1080.ts", VideoCodec.H264, sets = 2)

    @Test
    fun `takes H265 pictures out of a stream`() = check("hevc_1080.ts", VideoCodec.H265, sets = 1)

    @Test
    fun `a lost datagram costs only the pictures it held a part of`() {
        val whole = stream("h264_1080.ts")
        val good = demux(whole)
        val lost = 2 * DATAGRAM // inside the first picture, the largest
        val rest = demux(whole.copyOfRange(0, lost) + whole.copyOfRange(lost + DATAGRAM, whole.size))
        assertTrue(rest.size < good.size)
        assertNotNull("the next starting picture is untouched", rest.firstOrNull { NalUnits.formatOf(it.codec, it.data) != null })
        for (p in rest) assertArrayEquals(good.single { it.timeUs == p.timeUs }.data, p.data)
    }

    @Test
    fun `joining in the middle and rubbish in between do no harm`() {
        val whole = stream("hevc_1080.ts")
        val good = demux(whole).map { it.timeUs }
        assertEquals("a datagram that is not video", good, demux(whole, before = ByteArray(700) { it.toByte() }).map { it.timeUs })
        assertTrue(demux(ByteArray(2000) { 0x47 }).isEmpty())
        // the tables that say which packets are video come again before each starting picture
        val late = demux(whole.copyOfRange(20 * 188, whole.size)).map { it.timeUs }
        assertTrue("$late", late.isNotEmpty() && late == good.takeLast(late.size))
    }

    @Test
    fun `units are found with short and long start codes`() {
        val data = byteArrayOf(0, 0, 0, 1, 9, 8, 0, 0, 1, 7, 0, 0, 0, 1, 5)
        assertEquals(listOf(4..5, 9..9, 14..14), NalUnits.ranges(data))
        assertTrue(NalUnits.ranges(byteArrayOf(0, 0, 1)).isEmpty())
        assertNull(NalUnits.formatOf(VideoCodec.H264, data))
    }

    private companion object {
        const val DATAGRAM = 7 * 188
    }
}
