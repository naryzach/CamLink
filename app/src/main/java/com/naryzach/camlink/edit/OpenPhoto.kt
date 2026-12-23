package com.naryzach.camlink.edit

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ColorSpace
import android.graphics.ImageDecoder
import android.net.Uri
import com.naryzach.camlink.raw.RawException
import com.naryzach.camlink.raw.RawFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import java.io.Closeable
import java.io.File
import java.io.FileInputStream
import java.io.FileNotFoundException
import java.io.IOException
import java.nio.channels.FileChannel
import kotlin.math.max

/** A photo file the editor can open: one on the phone, by its [uri] or as a [file] in the app's own storage. */
data class PhotoFile(
    val name: String, val sizeBytes: Long, val takenEpochSec: Long, val uri: Uri? = null, val file: File? = null,
    /** Where there is a small picture of it, to show while it opens. */
    val picture: String = "",
) {
    val isRaw: Boolean get() = RawFile.canOpen(name)
    val isHeif: Boolean get() = extension(name) in HEIF

    /** The same file has the same edits, whether it is on the phone or on the NAS. */
    val key: String get() = EditStore.keyOf(name, sizeBytes)

    /** Opens it for reading. What comes second has to be closed after use. */
    fun openChannel(context: Context): Pair<FileChannel, Closeable> {
        if (file != null) return FileInputStream(file).let { it.channel to it }
        val descriptor = context.contentResolver.openFileDescriptor(uri ?: throw FileNotFoundException(name), "r") ?: throw FileNotFoundException(name)
        val stream = FileInputStream(descriptor.fileDescriptor)
        return stream.channel to Closeable { stream.close(); descriptor.close() }
    }

    fun decoderSource(context: Context): ImageDecoder.Source =
        if (file != null) ImageDecoder.createSource(file) else ImageDecoder.createSource(context.contentResolver, uri ?: throw FileNotFoundException(name))

    companion object {
        private val HEIF = setOf("heic", "heif", "hif")
        private val PICTURES = HEIF + setOf("jpg", "jpeg", "png", "webp")

        private fun extension(name: String) = name.substringAfterLast('.', "").lowercase()

        /** Whether the editor can do something with a file of this name. */
        fun canEdit(name: String): Boolean = RawFile.canOpen(name) || extension(name) in PICTURES
    }
}

/** Reads photos and puts them on the graphics chip. */
object PhotoLoader {
    suspend fun load(context: Context, photo: PhotoFile, renderer: Renderer): Scene = withContext(Dispatchers.Default) {
        if (photo.isRaw) loadRaw(context, photo, renderer) else loadPicture(context, photo, renderer)
    }

    private suspend fun loadRaw(context: Context, photo: PhotoFile, renderer: Renderer): Scene = coroutineScope {
        val (channel, owner) = withContext(Dispatchers.IO) { photo.openChannel(context) }
        RawFile.open(channel, owner).use { file ->
            val preview = async(Dispatchers.IO) {
                runCatching { file.previews.firstOrNull()?.let { smallJpeg(file.read(it), it.width) } }.getOrNull()
            }
            val raw = file.decode()
            if (max(raw.crop.width, raw.crop.height) > renderer.largestSide()) throw GraphicsException("This photo is too large for this phone's graphics chip.")
            val scene = async { Scene.of(raw, file.camera, file.orientation, preview.await()) }
            renderer.load(raw)
            scene.await()
        }
    }

    /** The camera's own JPEG at a quarter of its size, for comparing. */
    private fun smallJpeg(jpeg: ByteArray, width: Int): Overview? {
        val options = BitmapFactory.Options().apply {
            inSampleSize = if (width > 3000) 4 else 1
            inPreferredColorSpace = ColorSpace.get(ColorSpace.Named.SRGB)
        }
        val bitmap = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, options) ?: return null
        return overview(bitmap).also { bitmap.recycle() }
    }

    private suspend fun loadPicture(context: Context, photo: PhotoFile, renderer: Renderer): Scene {
        val largest = renderer.largestSide()
        val plain = inSrgb(withContext(Dispatchers.IO) { decode(context, photo, largest) })
        try {
            // the noise, from the middle of the photo
            val w = plain.width.coerceAtMost(1024)
            val h = plain.height.coerceAtMost(1024)
            val middle = IntArray(w * h)
            plain.getPixels(middle, 0, w, (plain.width - w) / 2, (plain.height - h) / 2, w, h)
            val noise = Noise.of(w, h, middle)
            renderer.load(plain)
            return Scene.of(plain.width, plain.height, 1, small(plain), noise) // Android has already turned it the right way up
        } finally {
            plain.recycle()
        }
    }

    private fun decode(context: Context, photo: PhotoFile, largest: Int): Bitmap = try {
        ImageDecoder.decodeBitmap(photo.decoderSource(context)) { decoder, info, _ ->
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            val longer = max(info.size.width, info.size.height)
            if (longer > largest) {
                val scale = largest.toFloat() / longer
                decoder.setTargetSize((info.size.width * scale).toInt(), (info.size.height * scale).toInt())
            }
        }
    } catch (e: FileNotFoundException) {
        throw e
    } catch (e: IOException) { // a DecodeException, or an ordinary one when the phone's own decoder gives up
        throw RawException(
            if (photo.isHeif) "This phone can't read this HEIF photo. If it is from a Canon camera, the camera can make a JPEG of it: Playback menu, HEIF→JPEG conversion."
            else "This picture can't be read.",
        )
    }

    /**
     * The picture with 8 bits per color in sRGB. The decoder isn't asked for that, because for a HEIF photo it would only change the label and leave
     * the colors as they are: those of an iPhone came out pale, and HDR photos gray. What is brighter than white in an HDR photo is cut off.
     */
    private fun inSrgb(bitmap: Bitmap): Bitmap {
        if (bitmap.config == Bitmap.Config.ARGB_8888 && bitmap.colorSpace?.isSrgb == true) return bitmap
        val made = Bitmap.createBitmap(bitmap.width, bitmap.height, Bitmap.Config.ARGB_8888, bitmap.hasAlpha(), ColorSpace.get(ColorSpace.Named.SRGB))
        val pixels = IntArray(bitmap.width * STRIP)
        for (y in 0 until bitmap.height step STRIP) {
            val rows = minOf(STRIP, bitmap.height - y)
            bitmap.getPixels(pixels, 0, bitmap.width, 0, y, bitmap.width, rows) // always gives sRGB
            made.setPixels(pixels, 0, bitmap.width, 0, y, bitmap.width, rows)
        }
        bitmap.recycle()
        return made
    }

    private fun small(bitmap: Bitmap): Overview {
        // halving takes every pixel into account, which a big jump would not
        var now = bitmap
        while (max(now.width, now.height) > 2 * LONGEST) {
            val half = Bitmap.createScaledBitmap(now, max(1, now.width / 2), max(1, now.height / 2), true)
            if (now !== bitmap) now.recycle()
            now = half
        }
        return overview(now).within(LONGEST).also { if (now !== bitmap) now.recycle() }
    }

    private fun overview(bitmap: Bitmap): Overview {
        val pixels = IntArray(bitmap.width * bitmap.height)
        bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
        return Overview.of(bitmap.width, bitmap.height, pixels)
    }

    private const val LONGEST = 1500
    private const val STRIP = 64
}
