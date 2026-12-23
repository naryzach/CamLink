package com.naryzach.camlink.edit

import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * What part of a picture is on the screen: [zoom] 1 is as large as fits, and [x], [y] is the point in the middle of the screen, from 0 to 1 of the
 * picture. All sizes are in pixels.
 */
data class Viewport(val zoom: Float = 1f, val x: Float = 0.5f, val y: Float = 0.5f) {
    /** Pixels of the screen for each pixel of the photo. */
    fun scale(picture: Framing, screenWidth: Int, screenHeight: Int): Float = fit(picture.width, picture.height, screenWidth, screenHeight) * zoom

    /** The nearest one that shows no more of the emptiness around the picture than it has to. */
    fun within(picture: Framing, screenWidth: Int, screenHeight: Int): Viewport {
        val fit = fit(picture.width, picture.height, screenWidth, screenHeight)
        val z = zoom.coerceIn(1f, max(1f, MOST / fit))
        // how much of the picture is visible in each direction
        val partX = screenWidth / (picture.width * fit * z)
        val partY = screenHeight / (picture.height * fit * z)
        return Viewport(z, if (partX >= 1) 0.5f else x.coerceIn(partX / 2, 1 - partX / 2), if (partY >= 1) 0.5f else y.coerceIn(partY / 2, 1 - partY / 2))
    }

    /** Moves the picture by [dx], [dy] and makes it [factor] times as large around the point [atX], [atY] of the screen. */
    fun moved(picture: Framing, screenWidth: Int, screenHeight: Int, dx: Float, dy: Float, factor: Float, atX: Float, atY: Float): Viewport {
        val before = scale(picture, screenWidth, screenHeight)
        val fit = before / zoom
        val z = (zoom * factor).coerceIn(1f, max(1f, MOST / fit))
        val after = fit * z
        // the point of the picture under the fingers stays there
        val px = x * picture.width + (atX - dx - screenWidth / 2f) / before
        val py = y * picture.height + (atY - dy - screenHeight / 2f) / before
        return Viewport(z, (px - (atX - screenWidth / 2f) / after) / picture.width, (py - (atY - screenHeight / 2f) / after) / picture.height)
            .within(picture, screenWidth, screenHeight)
    }

    /** After a double tap at [atX], [atY]: pixel for pixel, or back to the whole picture. */
    fun toggled(picture: Framing, screenWidth: Int, screenHeight: Int, atX: Float, atY: Float): Viewport {
        if (zoom > 1.01f) return Viewport()
        val fit = scale(picture, screenWidth, screenHeight)
        return moved(picture, screenWidth, screenHeight, 0f, 0f, max(1f / fit, 2f), atX, atY)
    }

    /** What to draw for it. */
    fun view(picture: Framing, screenWidth: Int, screenHeight: Int, warn: Boolean = false, quick: Boolean = false, toScreen: Boolean = true, around: FloatArray = BLACK): View {
        val scale = scale(picture, screenWidth, screenHeight)
        return View(
            scale, (x * picture.width * scale - screenWidth / 2f).roundToInt(), (y * picture.height * scale - screenHeight / 2f).roundToInt(), screenWidth, screenHeight,
            warn = warn, quick = quick, toScreen = toScreen, around = around,
        )
    }

    /** Where the point [atX], [atY] of the screen is in the finished picture, in its pixels. */
    fun pictureAt(picture: Framing, screenWidth: Int, screenHeight: Int, atX: Float, atY: Float): Pair<Float, Float> {
        val scale = scale(picture, screenWidth, screenHeight)
        return x * picture.width + (atX - screenWidth / 2f) / scale to y * picture.height + (atY - screenHeight / 2f) / scale
    }

    companion object {
        /** The largest a pixel of the photo gets on the screen. */
        const val MOST = 6f
        private val BLACK = floatArrayOf(0f, 0f, 0f)

        fun fit(width: Int, height: Int, screenWidth: Int, screenHeight: Int): Float = min(screenWidth.toFloat() / width, screenHeight.toFloat() / height)
    }
}

/**
 * The screen of the crop tool: the whole photo, always the same size and in the same place, turned under a level frame. [margin] pixels stay free
 * around the photo for the handles.
 */
class CropView(framing: Framing, val screenWidth: Int, val screenHeight: Int, density: Float) {
    /** The size of the photo in the unit of [Crop]. */
    val photoWidth = framing.uprightWidth / framing.unit
    val photoHeight = framing.uprightHeight / framing.unit

    /** Pixels of the screen for one unit of [Crop]. Fingers need room around the frame, and more at the sides, where the phone's own swipes begin. */
    val perUnit = min(max(1f, screenWidth - 2 * 44 * density) / photoWidth, max(1f, screenHeight - 2 * 30 * density) / photoHeight)

    fun screenX(x: Float) = screenWidth / 2f + x * perUnit
    fun screenY(y: Float) = screenHeight / 2f + y * perUnit

    /** What to draw. The part outside of the photo is [around]. */
    fun view(framing: Framing, quick: Boolean, around: FloatArray): View {
        val all = Crop(-screenWidth / 2f / perUnit, -screenHeight / 2f / perUnit, screenWidth / 2f / perUnit, screenHeight / 2f / perUnit)
        return View(perUnit / framing.unit, 0, 0, screenWidth, screenHeight, instead = all, quick = quick, toScreen = true, around = around)
    }
}
