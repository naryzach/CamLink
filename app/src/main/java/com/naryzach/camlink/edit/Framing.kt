package com.naryzach.camlink.edit

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/** A step from one set of pixel coordinates to another: x' = a*x + b*y + c, y' = d*x + e*y + f. */
class Affine(val a: Float, val b: Float, val c: Float, val d: Float, val e: Float, val f: Float) {
    fun x(x: Float, y: Float) = a * x + b * y + c
    fun y(x: Float, y: Float) = d * x + e * y + f

    /** This step, and then [next]. */
    fun then(next: Affine) = Affine(
        next.a * a + next.b * d, next.a * b + next.b * e, next.a * c + next.b * f + next.c,
        next.d * a + next.e * d, next.d * b + next.e * e, next.d * c + next.e * f + next.f,
    )

    /** How many steps one pixel becomes. */
    val scale: Float get() = kotlin.math.sqrt(abs(a * e - b * d))

    /** As OpenGL wants it: column by column. */
    fun toMatrix() = floatArrayOf(a, d, 0f, b, e, 0f, c, f, 1f)

    companion object {
        fun move(x: Float, y: Float) = Affine(1f, 0f, x, 0f, 1f, y)
        fun scale(s: Float) = Affine(s, 0f, 0f, 0f, s, 0f)
    }
}

/** The usual shapes of pictures, as width over height. */
val CROP_SHAPES = listOf("1:1" to 1f, "5:4" to 5 / 4f, "4:3" to 4 / 3f, "3:2" to 3 / 2f, "16:9" to 16 / 9f, "2:1" to 2f)

/** How the finished picture lies in the photo: turned, straightened and cropped. */
class Framing(private val storedWidth: Int, private val storedHeight: Int, orientation: Int, settings: EditSettings) {
    /** The size of the photo when it is the right way up, before it is cropped. */
    val uprightWidth: Int
    val uprightHeight: Int

    /** The unit of [Crop]. */
    val unit: Float
    val crop: Crop

    /** The size of the finished picture. */
    val width: Int
    val height: Int

    /** The shapes to choose from for the crop, as width over height: that of the whole photo, and those of [CROP_SHAPES] both ways round. */
    val shapes: List<Float> get() = listOf(uprightWidth.toFloat() / uprightHeight) + CROP_SHAPES.flatMap { (_, shape) -> listOf(shape, 1 / shape) }

    /** The one of the [shapes] the crop has. Null when it has another. */
    val shape: Float? get() = shapes.firstOrNull { abs(crop.width / crop.height / it - 1) < 0.001f }

    /** From the finished picture to the photo as it is stored, in pixels. */
    val toStored: Affine

    /** For the shaders: how much the lens bends lines, and what to shrink the picture by to leave no gaps at the edges. */
    val lens: FloatArray

    init {
        val turned = orientation in 5..8
        val w = if (turned) storedHeight else storedWidth
        val h = if (turned) storedWidth else storedHeight
        val sideways = settings.turns % 2 == 1
        uprightWidth = if (sideways) h else w
        uprightHeight = if (sideways) w else h
        unit = max(w, h).toFloat()
        crop = settings.crop ?: largest(uprightWidth / unit, uprightHeight / unit, uprightWidth / unit, uprightHeight / unit, settings.angle)
        // whole pixels only: half a pixel of nothing along the edge would show as a dark line
        width = max(1, (crop.width * unit + 0.01f).toInt())
        height = max(1, (crop.height * unit + 0.01f).toInt())

        val angle = Math.toRadians(settings.angle.toDouble())
        val c = cos(angle).toFloat()
        val s = sin(angle).toFloat()
        val uw = uprightWidth.toFloat()
        val uh = uprightHeight.toFloat()
        val level = Affine.move(crop.left * unit, crop.top * unit).then(Affine(c, s, uw / 2, -s, c, uh / 2))
        val mirror = if (settings.flipped) Affine(-1f, 0f, uw, 0f, 1f, 0f) else Affine.move(0f, 0f)
        // w and h are the size before the quarter turns
        val turn = when (settings.turns) {
            1 -> Affine(0f, 1f, 0f, -1f, 0f, h.toFloat())
            2 -> Affine(-1f, 0f, w.toFloat(), 0f, -1f, h.toFloat())
            3 -> Affine(0f, -1f, w.toFloat(), 1f, 0f, 0f)
            else -> Affine.move(0f, 0f)
        }
        val sw = storedWidth.toFloat()
        val sh = storedHeight.toFloat()
        val held = when (orientation) { // the eight ways of EXIF
            2 -> Affine(-1f, 0f, sw, 0f, 1f, 0f)
            3 -> Affine(-1f, 0f, sw, 0f, -1f, sh)
            4 -> Affine(1f, 0f, 0f, 0f, -1f, sh)
            5 -> Affine(0f, 1f, 0f, 1f, 0f, 0f)
            6 -> Affine(0f, 1f, 0f, -1f, 0f, sh)
            7 -> Affine(0f, -1f, sw, -1f, 0f, sh)
            8 -> Affine(0f, -1f, sw, 1f, 0f, 0f)
            else -> Affine.move(0f, 0f)
        }
        toStored = level.then(mirror).then(turn).then(held)
        val k = settings.distortion / 100 * MOST_DISTORTION
        val nearest = min(sw, sh) / kotlin.math.sqrt(sw * sw + sh * sh)
        lens = floatArrayOf(-k, if (k > 0) 1 / (1 - k * nearest * nearest) else 1 / (1 - k))
    }

    companion object {
        private const val MOST_DISTORTION = 0.25f

        /** The largest crop with the shape of [width] to [height] that fits a photo of [photoWidth] by [photoHeight] turned by [angle] degrees. */
        fun largest(width: Float, height: Float, photoWidth: Float, photoHeight: Float, angle: Float): Crop {
            val (c, s) = spans(angle)
            val t = min(photoWidth / (width * c + height * s), photoHeight / (width * s + height * c)) / 2
            return Crop(-width * t, -height * t, width * t, height * t)
        }

        /** The nearest crop to [crop] that has no empty corners: moved first, and made smaller if that is not enough. */
        fun inside(crop: Crop, photoWidth: Float, photoHeight: Float, angle: Float): Crop {
            val (c, s) = spans(angle)
            var a = crop.width / 2
            var b = crop.height / 2
            val shrink = min(1f, min(photoWidth / 2 / (a * c + b * s), photoHeight / 2 / (a * s + b * c)))
            a *= shrink
            b *= shrink
            val spareX = max(0f, photoWidth / 2 - (a * c + b * s))
            val spareY = max(0f, photoHeight / 2 - (a * s + b * c))
            // the middle, seen along the sides of the photo
            val r = Math.toRadians(angle.toDouble())
            val cos = cos(r).toFloat()
            val sin = sin(r).toFloat()
            val mx = (crop.left + crop.right) / 2
            val my = (crop.top + crop.bottom) / 2
            val x = (cos * mx + sin * my).coerceIn(-spareX, spareX)
            val y = (-sin * mx + cos * my).coerceIn(-spareY, spareY)
            val nx = cos * x - sin * y
            val ny = sin * x + cos * y
            return Crop(nx - a, ny - b, nx + a, ny + b)
        }

        /** Whether [crop] has no empty corners. */
        fun fits(crop: Crop, photoWidth: Float, photoHeight: Float, angle: Float): Boolean {
            val r = Math.toRadians(angle.toDouble())
            val cos = cos(r).toFloat()
            val sin = sin(r).toFloat()
            for (x in floatArrayOf(crop.left, crop.right)) for (y in floatArrayOf(crop.top, crop.bottom)) {
                if (abs(cos * x + sin * y) > photoWidth / 2 + 1e-4f || abs(-sin * x + cos * y) > photoHeight / 2 + 1e-4f) return false
            }
            return true
        }

        /** As far from [from], which fits, towards [to] as there is room. */
        fun towards(from: Crop, to: Crop, photoWidth: Float, photoHeight: Float, angle: Float): Crop {
            fun between(t: Float) = Crop(
                from.left + (to.left - from.left) * t, from.top + (to.top - from.top) * t, from.right + (to.right - from.right) * t, from.bottom + (to.bottom - from.bottom) * t,
            )
            if (fits(to, photoWidth, photoHeight, angle)) return to
            var low = 0f
            var high = 1f
            repeat(16) {
                val middle = (low + high) / 2
                if (fits(between(middle), photoWidth, photoHeight, angle)) low = middle else high = middle
            }
            return between(low)
        }

        private fun spans(angle: Float): Pair<Float, Float> {
            val r = Math.toRadians(angle.toDouble())
            return abs(cos(r)).toFloat() to abs(sin(r)).toFloat()
        }
    }
}

/** What a finger on the frame of the crop tool moves: an edge, a corner, or the whole frame. */
enum class Grip(val x: Int, val y: Int) {
    Whole(0, 0), Left(-1, 0), Right(1, 0), Top(0, -1), Bottom(0, 1), TopLeft(-1, -1), TopRight(1, -1), BottomLeft(-1, 1), BottomRight(1, 1)
}

/**
 * The crop after its [grip] was dragged by [dx], [dy]. It stays inside the photo, keeps its shape when there is a [ratio] of width to height, and
 * no side gets shorter than [least].
 */
fun Crop.dragged(grip: Grip, dx: Float, dy: Float, ratio: Float?, photoWidth: Float, photoHeight: Float, angle: Float, least: Float = 0.04f): Crop {
    if (grip == Grip.Whole) return Framing.inside(Crop(left + dx, top + dy, right + dx, bottom + dy), photoWidth, photoHeight, angle)
    fun sized(w: Float, h: Float): Crop {
        // the side or corner across from the finger stays where it is
        val l = when (grip.x) { -1 -> right - w; 1 -> left; else -> (left + right - w) / 2 }
        val t = when (grip.y) { -1 -> bottom - h; 1 -> top; else -> (top + bottom - h) / 2 }
        return Crop(l, t, l + w, t + h)
    }
    if (ratio == null) {
        // one direction after the other: a finger past one edge of the photo can still move the other side
        val wide = Framing.towards(this, sized(max(least, width + grip.x * dx), height), photoWidth, photoHeight, angle)
        val high = sized(width, max(least, height + grip.y * dy))
        return Framing.towards(wide, Crop(wide.left, high.top, wide.right, high.bottom), photoWidth, photoHeight, angle)
    }
    val fromX = width + grip.x * dx
    val fromY = (height + grip.y * dy) * ratio
    val w = max(least * max(1f, ratio), if (grip.x == 0) fromY else if (grip.y == 0) fromX else (fromX + fromY) / 2)
    return Framing.towards(this, sized(w, w / ratio), photoWidth, photoHeight, angle)
}

/** The largest crop with a [ratio] of width to height, as near to the middle of this one as it can be. */
fun Crop.shaped(ratio: Float, photoWidth: Float, photoHeight: Float, angle: Float): Crop {
    val most = Framing.largest(ratio, 1f, photoWidth, photoHeight, angle)
    val x = (left + right) / 2
    val y = (top + bottom) / 2
    return Framing.inside(Crop(most.left + x, most.top + y, most.right + x, most.bottom + y), photoWidth, photoHeight, angle)
}

/** The photo turned a quarter to the right as it is seen now, whatever was done to it before. */
fun EditSettings.turnedRight(): EditSettings = copy(
    turns = (turns + if (flipped) 3 else 1) % 4,
    crop = crop?.let { Crop(-it.bottom, it.left, -it.top, it.right) },
)

/** The mirror image of the photo as it is seen now. */
fun EditSettings.mirrored(): EditSettings = copy(
    flipped = !flipped, angle = -angle,
    crop = crop?.let { Crop(-it.right, it.top, -it.left, it.bottom) },
)
