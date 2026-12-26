package com.naryzach.camlink.edit

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.graphics.Matrix
import com.naryzach.camlink.raw.RawFile
import java.io.ByteArrayOutputStream
import java.io.File

/** Pictures of photos for looking at, outside of the editor. */
object PhotoPicture {
    /** The longest side of a picture for a list. */
    private const val TILE = 760

    /** The longest side of a picture for the phone's whole screen. The camera's own previews are as large. */
    private const val SCREEN = 1620

    /** A small JPEG of the photo for a list, the right way up. Null when it is no photo, or one that the phone can't read. */
    fun tile(context: Context, photo: PhotoFile): ByteArray? = of(context, photo, TILE)?.let { picture ->
        ByteArrayOutputStream().also { picture.compress(Bitmap.CompressFormat.JPEG, 82, it) }.toByteArray().also { picture.recycle() }
    }

    /** Makes a JPEG for the phone's whole screen from [photo], the right way up. False when the phone can't read it. Throws an IOException when there is no room for it. */
    fun shrink(photo: File, target: File): Boolean {
        val picture = runCatching {
            ImageDecoder.decodeBitmap(ImageDecoder.createSource(photo)) { decoder, info, _ -> decoder.fit(info, SCREEN) }
        }.getOrNull() ?: return false
        return target.outputStream().use { picture.compress(Bitmap.CompressFormat.JPEG, 88, it) }.also { picture.recycle() }
    }

    /** Reads a picture file: the right way up, and as large as needed to fill a square with sides of [side] pixels, or smaller if the file has no more. */
    fun forSquare(file: File, side: Int): Bitmap? = read(file) { decoder, info ->
        val short = minOf(info.size.width, info.size.height)
        if (short > side) decoder.setTargetSize(info.size.width * side / short, info.size.height * side / short)
    }

    /** Reads a picture file: the right way up, with sides of about [longest] pixels at most. */
    fun forScreen(file: File, longest: Int): Bitmap? = read(file) { decoder, info -> decoder.fit(info, longest) }

    private fun ImageDecoder.fit(info: ImageDecoder.ImageInfo, longest: Int) {
        val side = maxOf(info.size.width, info.size.height)
        if (side > longest) setTargetSize(maxOf(1, info.size.width * longest / side), maxOf(1, info.size.height * longest / side))
    }

    private fun read(file: File, prepare: (ImageDecoder, ImageDecoder.ImageInfo) -> Unit): Bitmap? = runCatching {
        ImageDecoder.decodeBitmap(ImageDecoder.createSource(file)) { decoder, info, _ ->
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            prepare(decoder, info)
        }
    }.getOrNull()?.let(::withoutBars)

    /**
     * A camera's thumbnail is 160 by 120 pixels whatever the shape of the photo, and the rest is black: above and below, or on both sides when the photo is
     * upright. Only the bars of a photo in the usual shape of 3 to 2 are cut off.
     */
    private fun withoutBars(picture: Bitmap): Bitmap {
        val w = picture.width
        val h = picture.height
        if (maxOf(w, h) != 160 || minOf(w, h) != 120) return picture
        val wide = w > h
        val pixels = IntArray(w * h).also { picture.getPixels(it, 0, w, 0, 0, w, h) }
        val isBlack = { line: Int ->
            (0 until 160).all { i -> (if (wide) pixels[line * w + i] else pixels[i * w + line]).let { maxOf(it shr 16 and 0xFF, it shr 8 and 0xFF, it and 0xFF) < 24 } }
        }
        if (!(0 until BAR).all { isBlack(it) && isBlack(119 - it) }) return picture
        return if (wide) Bitmap.createBitmap(picture, 0, BAR + 1, w, h - 2 * BAR - 2) else Bitmap.createBitmap(picture, BAR + 1, 0, w - 2 * BAR - 2, h)
    }

    /** How many lines of a thumbnail are black on each side, not counting one that is only half black. */
    private const val BAR = 6

    /** The photo at about [longest] pixels, the right way up; for a RAW photo the JPEG the camera put in the file. Null when there is none. */
    fun of(context: Context, photo: PhotoFile, longest: Int): Bitmap? = runCatching {
        if (photo.isRaw) return@runCatching ofRaw(context, photo, longest)
        ImageDecoder.decodeBitmap(photo.decoderSource(context)) { decoder, info, _ ->
            decoder.setTargetSampleSize(maxOf(1, maxOf(info.size.width, info.size.height) / longest))
        }
    }.getOrNull()

    private fun ofRaw(context: Context, photo: PhotoFile, longest: Int): Bitmap? {
        val (channel, owner) = photo.openChannel(context)
        return RawFile.open(channel, owner).use { raw ->
            val jpeg = raw.previews.lastOrNull { maxOf(it.width, it.height) >= longest } ?: raw.previews.firstOrNull() ?: return null
            val bytes = raw.read(jpeg)
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            val options = BitmapFactory.Options().apply { inSampleSize = maxOf(1, maxOf(bounds.outWidth, bounds.outHeight) / longest) }
            val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options) ?: return null
            // it is stored the way the sensor lies in the camera
            val turn = Matrix().apply {
                when (raw.orientation) {
                    2 -> setScale(-1f, 1f)
                    3 -> setRotate(180f)
                    4 -> setScale(1f, -1f)
                    5 -> { setRotate(90f); postScale(-1f, 1f) }
                    6 -> setRotate(90f)
                    7 -> { setRotate(270f); postScale(-1f, 1f) }
                    8 -> setRotate(270f)
                }
            }
            if (turn.isIdentity) bitmap else Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, turn, true)
        }
    }
}
