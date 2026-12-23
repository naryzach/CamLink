package com.naryzach.camlink.edit

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.graphics.Matrix
import com.naryzach.camlink.raw.RawFile

/** Pictures of photos for looking at, outside of the editor. */
object PhotoPicture {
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
