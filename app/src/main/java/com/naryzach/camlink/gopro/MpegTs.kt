package com.naryzach.camlink.gopro

import java.io.ByteArrayOutputStream

enum class VideoCodec(val mime: String) { H264("video/avc"), H265("video/hevc") }

/**
 * Takes the pictures out of an MPEG transport stream, which is how a GoPro sends its preview. Only what that needs: find the video track in the
 * program tables, put its packets back together, and hand over one compressed picture at a time. Sound is ignored.
 */
class TsDemuxer(private val onPicture: (codec: VideoCodec, timeUs: Long, data: ByteArray) -> Unit) {
    private var pmtPid = -1
    private var videoPid = -1
    private var codec = VideoCodec.H264
    private var lastCounter = -1

    private val pes = ByteArrayOutputStream(64 * 1024)
    private var collecting = false

    /** The length the picture's own header gives; 0 when it does not say, -1 when not read yet. */
    private var declared = -1

    /** [length] bytes of whole 188-byte packets, as they come in one datagram. */
    fun feed(data: ByteArray, length: Int = data.size) {
        var at = 0
        while (at + PACKET <= length) {
            if (data[at] != SYNC) {
                at++
                continue
            }
            packet(data, at)
            at += PACKET
        }
    }

    private fun packet(d: ByteArray, at: Int) {
        val b1 = d[at + 1].toInt()
        val pid = ((b1 and 0x1F) shl 8) or (d[at + 2].toInt() and 0xFF)
        val b3 = d[at + 3].toInt()
        val starts = b1 and 0x40 != 0
        var from = at + 4
        if (b3 and 0x20 != 0) from += 1 + (d[at + 4].toInt() and 0xFF)
        val end = at + PACKET
        if (b3 and 0x10 == 0 || from >= end) return // carries no data
        when (pid) {
            0 -> if (starts) readPat(d, from, end)
            pmtPid -> if (starts) readPmt(d, from, end)
            videoPid -> {
                val counter = b3 and 0x0F
                if (lastCounter == counter) return // sent twice
                // a packet went missing: this picture is damaged, wait for the next one
                if (lastCounter >= 0 && counter != (lastCounter + 1) and 0x0F) collecting = false
                lastCounter = counter
                if (starts) {
                    finishPicture()
                    collecting = true
                    pes.reset()
                }
                if (collecting) {
                    pes.write(d, from, end - from)
                    if (isComplete()) finishPicture()
                }
            }
        }
    }

    private fun u8(d: ByteArray, i: Int) = d[i].toInt() and 0xFF
    private fun u16(d: ByteArray, i: Int) = (u8(d, i) shl 8) or u8(d, i + 1)

    /** Program association table: which packets describe the program. */
    private fun readPat(d: ByteArray, from: Int, end: Int) {
        val t = from + 1 + u8(d, from)
        if (t + 12 > end || u8(d, t) != 0) return
        val stop = minOf(end, t + 3 + (u16(d, t + 1) and 0x0FFF) - 4)
        var i = t + 8
        while (i + 4 <= stop) {
            if (u16(d, i) != 0) {
                pmtPid = u16(d, i + 2) and 0x1FFF
                return
            }
            i += 4
        }
    }

    /** Program map table: which packets are the video, and how it is compressed. */
    private fun readPmt(d: ByteArray, from: Int, end: Int) {
        val t = from + 1 + u8(d, from)
        if (t + 12 > end || u8(d, t) != 2) return
        val stop = minOf(end, t + 3 + (u16(d, t + 1) and 0x0FFF) - 4)
        var i = t + 12 + (u16(d, t + 10) and 0x0FFF)
        while (i + 5 <= stop) {
            val found = when (u8(d, i)) {
                0x1B -> VideoCodec.H264
                0x24 -> VideoCodec.H265
                else -> null
            }
            if (found != null) {
                val pid = u16(d, i + 1) and 0x1FFF
                if (pid != videoPid || found != codec) {
                    videoPid = pid
                    codec = found
                    lastCounter = -1
                    collecting = false
                }
                return
            }
            i += 5 + (u16(d, i + 3) and 0x0FFF)
        }
    }

    /** Some cameras say how long a picture is; then there is no need to wait for the next one to know it is over. */
    private fun isComplete(): Boolean {
        if (pes.size() < 9) return false
        if (declared < 0) declared = pes.toByteArray().let { u16(it, 4) }
        return declared > 0 && pes.size() >= declared + 6
    }

    private fun finishPicture() {
        val wanted = collecting
        collecting = false
        declared = -1
        if (!wanted || pes.size() < 9) return
        val p = pes.toByteArray()
        if (p[0].toInt() != 0 || p[1].toInt() != 0 || p[2].toInt() != 1) return
        val from = 9 + u8(p, 8)
        if (from >= p.size) return
        val timeUs = if (u8(p, 7) and 0x80 != 0 && p.size >= 14) {
            val ticks = ((p[9].toLong() and 0x0E) shl 29) or ((u16(p, 10).toLong() shr 1) shl 15) or (u16(p, 12).toLong() shr 1)
            ticks * 100 / 9
        } else {
            0L
        }
        onPicture(codec, timeUs, p.copyOfRange(from, p.size))
    }

    private companion object {
        const val PACKET = 188
        const val SYNC: Byte = 0x47
    }
}

/** What a decoder has to know before the first picture: the size and the stream's parameter sets. */
class VideoFormat(val codec: VideoCodec, val width: Int, val height: Int, val parameterSets: List<ByteArray>)

/** Reads the start-code separated units ("NAL units") a compressed picture is made of. */
object NalUnits {
    private val START = byteArrayOf(0, 0, 0, 1)

    /** The [from, until) ranges of the units in [data], without their start codes. */
    fun ranges(data: ByteArray): List<IntRange> {
        val starts = ArrayList<Int>() // index just after each 00 00 01
        var i = 0
        while (i + 2 < data.size) {
            if (data[i + 2].toInt() > 1 || data[i + 2].toInt() < 0) {
                i += 3
            } else if (data[i].toInt() == 0 && data[i + 1].toInt() == 0 && data[i + 2].toInt() == 1) {
                starts += i + 3
                i += 3
            } else {
                i++
            }
        }
        return starts.mapIndexedNotNull { n, start ->
            var end = if (n + 1 < starts.size) starts[n + 1] - 3 else data.size
            while (end > start && data[end - 1].toInt() == 0) end-- // padding, or the first zero of a four-byte start code
            if (end > start) start until end else null
        }
    }

    private fun typeOf(codec: VideoCodec, first: Byte): Int = when (codec) {
        VideoCodec.H264 -> first.toInt() and 0x1F
        VideoCodec.H265 -> (first.toInt() shr 1) and 0x3F
    }

    /** The format, if [picture] carries it. Decoding can only begin at such a picture. */
    fun formatOf(codec: VideoCodec, picture: ByteArray): VideoFormat? {
        val wanted = if (codec == VideoCodec.H264) listOf(7, 8) else listOf(32, 33, 34)
        val found = HashMap<Int, ByteArray>()
        for (r in ranges(picture)) {
            val type = typeOf(codec, picture[r.first])
            if (type in wanted && type !in found) found[type] = picture.copyOfRange(r.first, r.last + 1)
            if (found.size == wanted.size) break
        }
        if (found.size < wanted.size) return null
        val sizeUnit = found.getValue(if (codec == VideoCodec.H264) 7 else 33)
        val (width, height) = runCatching { if (codec == VideoCodec.H264) h264Size(sizeUnit) else h265Size(sizeUnit) }.getOrNull() ?: return null
        if (width !in 16..8192 || height !in 16..8192) return null
        val sets = wanted.map { START + found.getValue(it) }
        // Android wants H.264's two sets apart and H.265's three together
        return VideoFormat(codec, width, height, if (codec == VideoCodec.H264) sets else listOf(sets.reduce { a, b -> a + b }))
    }

    /** Bit by bit reader that skips the "03" bytes put in so that no start code appears by accident. */
    private class Bits(unit: ByteArray, from: Int) {
        private val d: ByteArray
        private var at = 0

        init {
            val out = ByteArrayOutputStream(unit.size)
            var zeros = 0
            for (i in from until unit.size) {
                val b = unit[i].toInt()
                if (zeros >= 2 && b == 3) {
                    zeros = 0
                    continue
                }
                zeros = if (b == 0) zeros + 1 else 0
                out.write(b)
            }
            d = out.toByteArray()
        }

        fun bit(): Int {
            val v = (d[at shr 3].toInt() shr (7 - (at and 7))) and 1
            at++
            return v
        }

        fun bits(n: Int): Int = (0 until n).fold(0) { v, _ -> (v shl 1) or bit() }

        fun skip(n: Int) {
            at += n
        }

        /** An Exp-Golomb number. */
        fun ue(): Int {
            var zeros = 0
            while (bit() == 0) check(++zeros < 32)
            return (1 shl zeros) - 1 + bits(zeros)
        }

        fun se(): Int = ue().let { if (it and 1 == 1) (it + 1) / 2 else -it / 2 }
    }

    private fun h264Size(sps: ByteArray): Pair<Int, Int> {
        val b = Bits(sps, 1)
        val profile = b.bits(8)
        b.skip(16) // constraint flags, level
        b.ue()
        var chroma = 1
        if (profile in setOf(100, 110, 122, 244, 44, 83, 86, 118, 128, 138, 139, 134, 135)) {
            chroma = b.ue()
            if (chroma == 3) b.skip(1)
            b.ue()
            b.ue()
            b.skip(1)
            if (b.bit() == 1) {
                repeat(if (chroma != 3) 8 else 12) { list ->
                    if (b.bit() == 1) {
                        var last = 8
                        var next = 8
                        repeat(if (list < 6) 16 else 64) {
                            if (next != 0) next = (last + b.se() + 256) % 256
                            if (next != 0) last = next
                        }
                    }
                }
            }
        }
        b.ue()
        when (b.ue()) {
            0 -> b.ue()
            1 -> {
                b.skip(1)
                b.se()
                b.se()
                repeat(b.ue()) { b.se() }
            }
        }
        b.ue()
        b.skip(1)
        val widthMbs = b.ue() + 1
        val heightUnits = b.ue() + 1
        val framesOnly = b.bit()
        if (framesOnly == 0) b.skip(1)
        b.skip(1)
        var width = widthMbs * 16
        var height = (2 - framesOnly) * heightUnits * 16
        if (b.bit() == 1) {
            val cropX = if (chroma == 1 || chroma == 2) 2 else 1
            val cropY = (if (chroma == 1) 2 else 1) * (2 - framesOnly)
            width -= (b.ue() + b.ue()) * cropX
            height -= (b.ue() + b.ue()) * cropY
        }
        return width to height
    }

    private fun h265Size(sps: ByteArray): Pair<Int, Int> {
        val b = Bits(sps, 2)
        b.skip(4)
        val layers = b.bits(3)
        b.skip(1)
        b.skip(96) // general profile and level
        if (layers > 0) {
            val present = List(layers) { b.bit() to b.bit() }
            b.skip((8 - layers) * 2)
            for ((profile, level) in present) b.skip(profile * 88 + level * 8)
        }
        b.ue()
        val chroma = b.ue()
        if (chroma == 3) b.skip(1)
        var width = b.ue()
        var height = b.ue()
        if (b.bit() == 1) {
            width -= (b.ue() + b.ue()) * (if (chroma == 1 || chroma == 2) 2 else 1)
            height -= (b.ue() + b.ue()) * (if (chroma == 1) 2 else 1)
        }
        return width to height
    }
}
