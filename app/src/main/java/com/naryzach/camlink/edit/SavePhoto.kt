package com.naryzach.camlink.edit

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import com.naryzach.camlink.data.PhotoStore
import com.naryzach.camlink.data.SavedPhoto
import com.naryzach.camlink.raw.ChannelSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min

/** How to save a finished picture. */
data class SaveOptions(
    /** Pixels along the longer side, or null for all there are. */
    val longest: Int? = null,
    /** Whether the place where the photo was taken goes with it. */
    val withPlace: Boolean = true,
)

/**
 * Draws the finished picture, or a copy of it with at most [longest] pixels along its longer side, piece by piece: the graphics chip needs room for
 * a piece only. [names] keeps its pieces apart from other drawings. [onProgress] is called on a thread in the background.
 */
internal suspend fun Renderer.picture(
    names: String, scene: Scene, planner: Planner, settings: EditSettings, longest: Int? = null, crisp: Boolean = false, onProgress: (Float) -> Unit = {},
): Bitmap = withContext(Dispatchers.Default) {
    val framing = Framing(scene.width, scene.height, scene.orientation, settings)
    val wanted = min(1f, (longest ?: Int.MAX_VALUE).toFloat() / max(framing.width, framing.height))
    // a small copy has finer detail when it is drawn larger and averaged
    val scale = if (crisp && wanted <= 0.5f) wanted * 2 else wanted
    val width = max(1, (framing.width * scale + 0.01f).toInt())
    val height = max(1, (framing.height * scale + 0.01f).toInt())
    val whole = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(whole)
    val count = ceil(width / PIECE.toFloat()) * ceil(height / PIECE.toFloat())
    var done = 0
    var pixels: ByteBuffer? = null
    var piece: Bitmap? = null
    for (y in 0 until height step PIECE) for (x in 0 until width step PIECE) {
        val w = min(PIECE, width - x)
        val h = min(PIECE, height - y)
        val read = read(names, pixels) { planner.plan(settings, View(scale, x, y, w, h)) }
        val part = piece?.takeIf { it.width == w && it.height == h } ?: Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        part.copyPixelsFromBuffer(read)
        canvas.drawBitmap(part, x.toFloat(), y.toFloat(), null)
        pixels = read
        piece = part
        onProgress(++done / count)
    }
    if (scale == wanted) whole
    else Bitmap.createScaledBitmap(whole, max(1, width / 2), max(1, height / 2), true).also { if (it !== whole) whole.recycle() }
}

private const val PIECE = 1024

/** Puts finished pictures in the phone's gallery. */
internal object PhotoSaver {
    suspend fun save(context: Context, photo: PhotoFile, picture: Bitmap, options: SaveOptions): SavedPhoto = withContext(Dispatchers.IO) {
        PhotoStore.init(context)
        val notes = runCatching {
            val (channel, owner) = photo.openChannel(context)
            ChannelSource(channel, owner).use { ShotNotes.read(it) }
        }.getOrNull()
        val name = freeName(photo.name, PhotoStore.items.value.map { it.filename })
        val folder = File(context.cacheDir, "edit_save").apply { mkdirs() }
        val file = File(folder, name)
        try {
            val jpeg = ByteArrayOutputStream(1 shl 22).also { picture.compress(Bitmap.CompressFormat.JPEG, QUALITY, it) }.toByteArray()
            FileOutputStream(file).use { ShotNotes.insert(jpeg, notes?.toJpegBlock(picture.width, picture.height, options.withPlace), it) }
            // a file of its own, not another form of the original: that one doesn't count as saved or backed up because this one is
            PhotoStore.saveToGallery(context, file, name, name, "image/jpeg", "JPG", photo.takenEpochSec, small(picture)) ?: throw IOException("The gallery didn't take the photo.")
        } finally {
            file.delete()
        }
    }

    fun small(picture: Bitmap): ByteArray {
        val scale = min(1f, 500f / max(picture.width, picture.height))
        val small = Bitmap.createScaledBitmap(picture, max(1, (picture.width * scale).toInt()), max(1, (picture.height * scale).toInt()), true)
        val out = ByteArrayOutputStream()
        small.compress(Bitmap.CompressFormat.JPEG, 85, out)
        if (small !== picture) small.recycle()
        return out.toByteArray()
    }

    /** IMG_1234.CR3 becomes IMG_1234-edit.jpg, or IMG_1234-edit-2.jpg when there is one. */
    fun freeName(original: String, taken: Collection<String>): String {
        val base = original.substringBeforeLast('.').replace("/", "_").replace("\\", "_")
        val used = taken.mapTo(HashSet()) { it.lowercase() }
        return generateSequence(1) { it + 1 }.map { if (it == 1) "$base-edit.jpg" else "$base-edit-$it.jpg" }.first { it.lowercase() !in used }
    }

    private const val QUALITY = 95
}
