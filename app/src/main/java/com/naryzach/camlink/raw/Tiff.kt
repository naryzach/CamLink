package com.naryzach.camlink.raw

/** A value of a TIFF tag: its type and count as TIFF numbers them, and its bytes, little-endian. */
class TiffValue(val type: Int, val count: Int, val bytes: ByteArray)

/**
 * Reads the tags of anything built like a TIFF: DNG and GPR files, and the blocks of EXIF and Canon notes inside a CR3. Values are read when
 * they are asked for; a tag that is missing or makes no sense reads as null.
 */
class Tiff(private val source: ByteSource) {
    constructor(block: ByteArray) : this(BlockSource(block))

    private val little: Boolean
    val first: Ifd

    /** The directory behind the first one. In a JPEG it is about the small picture that comes with the notes. */
    val second: Ifd? by lazy {
        runCatching {
            val at = u32(source.read(0, 8), 4)
            val count = u16(source.read(at, 2), 0)
            ifd(u32(source.read(at + 2 + count * 12L, 4), 0))
        }.getOrNull()
    }

    init {
        if (source.size < 16) throw RawException("The file is cut short.")
        val head = source.read(0, 8)
        little = when (head.ascii(0, 2)) {
            "II" -> true
            "MM" -> false
            else -> throw RawException("This isn't a TIFF-style file.")
        }
        if (u16(head, 2) != 42) throw RawException("This isn't a TIFF-style file.")
        first = ifd(u32(head, 4)) ?: throw RawException("The file's list of contents is damaged.")
    }

    private class BlockSource(private val block: ByteArray) : ByteSource {
        override val size: Long get() = block.size.toLong()

        override fun read(offset: Long, count: Int): ByteArray {
            if (offset < 0 || count < 0 || offset + count > block.size) throw RawException("The file is cut short.")
            return block.copyOfRange(offset.toInt(), offset.toInt() + count)
        }

        override fun close() = Unit
    }

    private fun u16(b: ByteArray, at: Int): Int = if (little) b.u8(at) or (b.u8(at + 1) shl 8) else b.u16be(at)
    private fun i32(b: ByteArray, at: Int): Int = if (little) u16(b, at) or (u16(b, at + 2) shl 16) else b.i32be(at)
    private fun u32(b: ByteArray, at: Int): Long = i32(b, at).toLong() and 0xFFFFFFFFL

    /** Anything else in the file that a tag points to. Null when it is not there. */
    fun read(offset: Long, count: Int): ByteArray? = runCatching { source.read(offset, count) }.getOrNull()

    /** The directory at [offset], or null when there is none there. */
    fun ifd(offset: Long): Ifd? {
        if (offset < 8 || offset + 2 > source.size) return null
        val count = u16(source.read(offset, 2), 0)
        if (count == 0 || offset + 2 + count * 12L > source.size) return null
        val table = source.read(offset + 2, count * 12)
        val entries = HashMap<Int, Entry>(count * 2)
        for (i in 0 until count) {
            val at = i * 12
            val type = u16(table, at + 2)
            val size = SIZES.getOrElse(type) { 0 }
            val values = u32(table, at + 4)
            if (size == 0 || values == 0L || values * size > MAX_VALUE) continue
            val inline = values * size <= 4
            entries[u16(table, at)] = Entry(type, values.toInt(), if (inline) offset + 2 + at + 8 else u32(table, at + 8))
        }
        return Ifd(entries)
    }

    internal class Entry(val type: Int, val count: Int, val offset: Long)

    inner class Ifd internal constructor(private val entries: Map<Int, Entry>) {
        operator fun contains(tag: Int): Boolean = tag in entries

        fun bytes(tag: Int): ByteArray? {
            val e = entries[tag] ?: return null
            return runCatching { source.read(e.offset, e.count * SIZES[e.type]) }.getOrNull()
        }

        /** The numbers of [tag]; fractions are divided out. */
        fun numbers(tag: Int): DoubleArray? {
            val e = entries[tag] ?: return null
            val b = bytes(tag) ?: return null
            return DoubleArray(e.count) { i ->
                when (e.type) {
                    1, 7 -> b.u8(i).toDouble()
                    6 -> b[i].toDouble()
                    3 -> u16(b, i * 2).toDouble()
                    8 -> u16(b, i * 2).toShort().toDouble()
                    4, 13 -> u32(b, i * 4).toDouble()
                    9 -> i32(b, i * 4).toDouble()
                    5 -> ratio(u32(b, i * 8).toDouble(), u32(b, i * 8 + 4).toDouble())
                    10 -> ratio(i32(b, i * 8).toDouble(), i32(b, i * 8 + 4).toDouble())
                    11 -> Float.fromBits(i32(b, i * 4)).toDouble()
                    12 -> {
                        val a = u32(b, i * 8)
                        val c = u32(b, i * 8 + 4)
                        Double.fromBits(if (little) (c shl 32) or a else (a shl 32) or c)
                    }
                    else -> 0.0
                }
            }
        }

        private fun ratio(top: Double, bottom: Double): Double = if (bottom == 0.0) 0.0 else top / bottom

        fun number(tag: Int): Double? = numbers(tag)?.firstOrNull()

        fun int(tag: Int): Int? = number(tag)?.toInt()

        fun ints(tag: Int): IntArray? = numbers(tag)?.let { n -> IntArray(n.size) { n[it].toInt() } }

        fun offsets(tag: Int): LongArray? = numbers(tag)?.let { n -> LongArray(n.size) { n[it].toLong() } }

        fun text(tag: Int): String? = bytes(tag)?.let { b ->
            val end = b.indexOf(0).let { if (it < 0) b.size else it }
            String(b, 0, end, Charsets.UTF_8).trim().ifEmpty { null }
        }

        /** The value of [tag] for use in another file, with its numbers in little-endian order whatever they are here. */
        fun copy(tag: Int): TiffValue? {
            val e = entries[tag] ?: return null
            val b = bytes(tag) ?: return null
            val unit = when (e.type) { 3, 8 -> 2; 4, 5, 9, 10, 11, 13 -> 4; 12 -> 8; else -> 1 }
            if (!little && unit > 1) for (i in b.indices step unit) b.reverse(i, i + unit)
            return TiffValue(e.type, e.count, b)
        }

        val tags: Set<Int> get() = entries.keys

        /** The directories [tag] points to. */
        fun children(tag: Int): List<Ifd> = offsets(tag)?.toList().orEmpty().mapNotNull { ifd(it) }
    }

    private companion object {
        const val MAX_VALUE = 64L * 1024 * 1024
        val SIZES = intArrayOf(0, 1, 1, 2, 4, 8, 1, 1, 2, 4, 8, 4, 8, 4)
    }
}
