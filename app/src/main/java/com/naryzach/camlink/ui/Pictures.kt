package com.naryzach.camlink.ui

import android.util.LruCache
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import com.naryzach.camlink.edit.PhotoPicture
import com.naryzach.camlink.eos.CameraMediaItem
import com.naryzach.camlink.eos.CameraPicture
import com.naryzach.camlink.eos.PhotosController
import com.naryzach.camlink.eos.Sight
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/** Pictures for the lists, no larger than a tile. The ones that were used last stay in memory, so that scrolling back shows them at once. */
private object TilePictures {
    private const val MOST_BYTES = 64 shl 20

    private val kept = object : LruCache<String, ImageBitmap>(MOST_BYTES) {
        override fun sizeOf(key: String, value: ImageBitmap) = value.width * value.height * 4
    }

    /** Only a few at a time: the list has to scroll meanwhile. */
    private val readers = Dispatchers.IO.limitedParallelism(3)

    private fun keyOf(file: File, side: Int) = "${file.path}|${file.lastModified()}|$side"

    fun kept(file: File, side: Int): ImageBitmap? = kept.get(keyOf(file, side))

    /** Null when the file can't be shown. */
    suspend fun read(file: File, side: Int): ImageBitmap? {
        val key = keyOf(file, side)
        return kept.get(key) ?: withContext(readers) { PhotoPicture.forSquare(file, side)?.asImageBitmap()?.also { kept.put(key, it) } }
    }
}

/** How many pixels a tile has on each side: three of them share the width of the screen. */
@Composable
private fun tileSide(): Int = with(LocalDensity.current) { (LocalConfiguration.current.screenWidthDp.dp / 3).roundToPx() }

/**
 * The picture in [file] for a tile that shows [photo]. When there is another file, a sharper one for example, the old picture stays until the new one is there.
 * Another [version] means that the file has changed. [onUnreadable] hears about a file that can't be shown.
 */
@Composable
internal fun rememberTilePicture(photo: Any, file: File?, version: Any? = null, onUnreadable: suspend (File) -> Unit = {}): State<ImageBitmap?> {
    val side = tileSide()
    val shown = remember(photo, side) { mutableStateOf(file?.let { TilePictures.kept(it, side) }) }
    LaunchedEffect(photo, file, version, side) {
        if (file == null) return@LaunchedEffect
        val picture = TilePictures.read(file, side)
        if (picture != null) shown.value = picture else onUnreadable(file)
    }
    return shown
}

/** Like [rememberTilePicture], for the whole screen. It begins with what the list has shown. */
@Composable
internal fun rememberScreenPicture(photo: Any, file: File?, onUnreadable: (File) -> Unit = {}): State<ImageBitmap?> {
    val side = tileSide()
    val shown = remember(photo) { mutableStateOf(file?.let { TilePictures.kept(it, side) }) }
    LaunchedEffect(photo, file) {
        if (file == null) return@LaunchedEffect
        val picture = withContext(Dispatchers.IO) { PhotoPicture.forScreen(file, LONGEST_SIDE)?.asImageBitmap() }
        if (picture != null) shown.value = picture else onUnreadable(file)
    }
    return shown
}

/** What there is to show of a photo that is on the camera. Has it fetched, too, for as long as somebody asks. See [com.naryzach.camlink.eos.CameraPictures]. */
@Composable
internal fun rememberCameraPicture(item: CameraMediaItem, sight: Sight, order: Int): State<CameraPicture> {
    val pictures = PhotosController.pictures
    val shown = remember(item) { mutableStateOf(pictures.known(item)) }
    LaunchedEffect(item, sight, order) { pictures.watch(item, sight, order) { shown.value = it } }
    return shown
}

private const val LONGEST_SIDE = 2400
