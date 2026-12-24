package com.naryzach.camlink.raw

import java.io.Closeable
import java.io.EOFException
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import kotlin.math.min

/** A RAW file that says something this app does not understand, or that is damaged. The message is fit to show. */
class RawException(message: String) : Exception(message)

/** Reads any part of a file, from several threads at once: every read says where it starts. */
interface ByteSource : Closeable {
    val size: Long

    fun read(offset: Long, count: Int): ByteArray
}

class ChannelSource(private val channel: FileChannel, private val owner: Closeable = channel) : ByteSource {
    constructor(file: File) : this(RandomAccessFile(file, "r").channel)

    override val size: Long = channel.size()

    override fun read(offset: Long, count: Int): ByteArray {
        if (offset < 0 || count < 0 || offset + count > size) throw RawException("The file is cut short.")
        val out = ByteArray(count)
        val buffer = ByteBuffer.wrap(out)
        while (buffer.position() < count) {
            // in steps, because Android keeps a buffer as large as the largest read for every thread that reads
            buffer.limit(buffer.position() + min(STEP, count - buffer.position()))
            if (channel.read(buffer, offset + buffer.position()) < 0) throw EOFException()
        }
        return out
    }

    override fun close() = owner.close()

    private companion object {
        const val STEP = 1 shl 17
    }
}

/**
 * A file that is somewhere else and comes in pieces, only the ones that are read. [load] gives a part of it. When it throws or gives less than it was asked
 * for, the file cannot be read, and what a reader makes of it means nothing: see [failed].
 */
class PiecesSource(override val size: Long, private val load: (offset: Long, count: Int) -> ByteArray?) : ByteSource {
    private val pieces = HashMap<Long, ByteArray>()

    @Volatile
    var failed = false
        private set

    @Synchronized
    override fun read(offset: Long, count: Int): ByteArray {
        if (offset < 0 || count < 0 || offset + count > size) throw RawException("The file is cut short.")
        val out = ByteArray(count)
        var done = 0
        while (done < count) {
            val number = (offset + done) / PIECE
            val piece = pieces.getOrPut(number) { fetch(number * PIECE) }
            val from = (offset + done - number * PIECE).toInt()
            val much = min(count - done, piece.size - from)
            piece.copyInto(out, done, from, from + much)
            done += much
        }
        return out
    }

    private fun fetch(offset: Long): ByteArray {
        val wanted = min(PIECE, size - offset).toInt()
        val piece = if (failed) null else runCatching { load(offset, wanted) }.getOrNull()
        if (piece == null || piece.size < wanted) {
            failed = true
            throw EOFException()
        }
        return piece
    }

    override fun close() = Unit

    private companion object {
        const val PIECE = 1L shl 16
    }
}

/** A picture that is worked out one row at a time: each call fills the start of [out] with the next one. */
internal fun interface Rows {
    fun next(out: IntArray)
}

internal fun ByteArray.u8(at: Int): Int = this[at].toInt() and 0xFF
internal fun ByteArray.u16be(at: Int): Int = (u8(at) shl 8) or u8(at + 1)
internal fun ByteArray.i32be(at: Int): Int = (u16be(at) shl 16) or u16be(at + 2)
internal fun ByteArray.u32be(at: Int): Long = i32be(at).toLong() and 0xFFFFFFFFL
internal fun ByteArray.i64be(at: Int): Long = (u32be(at) shl 32) or u32be(at + 4)
internal fun ByteArray.ascii(at: Int, count: Int): String = String(this, at, count, Charsets.US_ASCII)
