package com.naryzach.camlink.raw

import java.io.Closeable
import java.io.File
import java.nio.channels.FileChannel

/** A rectangle of photosites. */
data class Area(val left: Int, val top: Int, val width: Int, val height: Int) {
    val right: Int get() = left + width
    val bottom: Int get() = top + height
}

/** A RAW picture out of its compression: one number per photosite, each of which sits behind a red, green or blue filter. */
class RawPicture(
    val width: Int,
    val height: Int,
    /** Row by row, unsigned. */
    val samples: ShortArray,
    /** Where red is in each block of 2x2: 0 top left, 1 top right, 2 bottom left, 3 bottom right. */
    val redAt: Int,
    /** The part that is the photo. Around it may be the covered edge of the sensor and some spare photosites. */
    val crop: Area,
    /** What a photosite reads without any light, by its place in the block of 2x2. */
    val black: FloatArray,
    /** What a photosite reads when it is full. */
    val white: Float,
    /** What to multiply red, green and blue by to make grey come out grey in the light the camera saw. Green is 1. */
    val asShot: FloatArray?,
    /** From XYZ (in daylight, D65) to the red, green and blue of this camera: 3x3, row by row. */
    val fromXyz: DoubleArray?,
    /** How many stops brighter than usual the maker wants the picture to start. */
    val baseExposure: Float = 0f,
)

/** A JPEG that the camera made of the same shot and put in the RAW file. */
class EmbeddedJpeg(val offset: Long, val size: Int, val width: Int, val height: Int)

/** A RAW file, opened. The look inside is quick; [decode] is the heavy work. */
interface RawFile : Closeable {
    val camera: String?

    /** Which way up the photo is, as in EXIF: 1 to 8. */
    val orientation: Int

    /** The JPEGs in the file, the biggest one first. */
    val previews: List<EmbeddedJpeg>

    fun read(jpeg: EmbeddedJpeg): ByteArray

    suspend fun decode(): RawPicture

    companion object {
        /** The RAW files the editor can develop. */
        private val EXTENSIONS = setOf("cr3", "dng", "gpr")

        fun canOpen(filename: String): Boolean = filename.substringAfterLast('.', "").lowercase() in EXTENSIONS

        fun open(file: File): RawFile = open(ChannelSource(file))

        fun open(channel: FileChannel, owner: Closeable): RawFile = open(ChannelSource(channel, owner))

        /** Looks at the content, not the name. */
        fun open(source: ByteSource): RawFile = try {
            val head = source.read(0, 16)
            when {
                head.ascii(4, 8) == "ftypcrx " -> Cr3File(source)
                head.ascii(0, 4) == "II*\u0000" || head.ascii(0, 4) == "MM\u0000*" -> DngFile(source)
                else -> throw RawException("This isn't a kind of RAW file CamLink can edit.")
            }
        } catch (e: Exception) {
            source.close()
            throw e
        }
    }
}

/**
 * The value at which photosites are full. Most cameras fill the whole range up to [most], but some stop short of it, and then a blown-out sky
 * would turn pink: it shows as a pile of photosites at one value with nothing above it.
 */
internal fun fullLevel(samples: ShortArray, width: Int, crop: Area, most: Int): Int {
    val counts = IntArray(most / STEP + 1)
    var y = crop.top
    while (y < crop.bottom) {
        val row = y * width
        for (x in crop.left until crop.right) counts[minOf(samples[row + x].toInt() and 0xFFFF, most) / STEP]++
        y += 3 // a third of the rows, and both kinds of row
    }
    var top = counts.lastIndex
    while (top > counts.size / 2 && counts[top] == 0) top--
    val pile = counts[top] + counts[top - 1]
    val below = (2..9).sumOf { counts[top - it] } / 4
    return if (pile > 200 && pile > 8 * below) minOf(most, (top + 1) * STEP - 1) else most
}

private const val STEP = 32
