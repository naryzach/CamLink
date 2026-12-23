package com.naryzach.camlink.edit

import com.naryzach.camlink.raw.Matrix3

/** From the colors a camera sees to the colors of a picture. */
internal object CameraLook {
    /**
     * Canon does not show colors as they are measured: reds and oranges are a little redder and stronger, yellows less green. This is the step from
     * the one to the other, measured on pictures of an EOS R6 Mark II next to its own JPEGs. Each row adds up to 1, so grey stays grey.
     */
    private val CANON = doubleArrayOf(0.965, -0.030, 0.065, -0.165, 1.020, 0.145, -0.100, 0.110, 0.990)

    /** The matrix from the camera's colors, balanced so that grey has equal parts, to linear sRGB. [fromXyz] is the camera's color matrix. */
    fun toSrgb(fromXyz: DoubleArray, camera: String?): FloatArray {
        val seen = Matrix3.times(fromXyz, Matrix3.SRGB_TO_XYZ)
        for (row in 0..2) {
            val sum = seen[3 * row] + seen[3 * row + 1] + seen[3 * row + 2]
            for (i in 0..2) seen[3 * row + i] /= sum
        }
        val plain = Matrix3.inverse(seen)
        val full = if (camera.orEmpty().startsWith("Canon", ignoreCase = true)) Matrix3.times(CANON, plain) else plain
        return FloatArray(9) { full[it].toFloat() }
    }
}
