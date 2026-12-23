package com.naryzach.camlink.raw

import kotlin.math.abs
import kotlin.math.sqrt

/** 3x3 matrices, row by row. */
object Matrix3 {
    fun times(a: DoubleArray, b: DoubleArray) = DoubleArray(9) { i ->
        val row = i / 3 * 3
        val column = i % 3
        a[row] * b[column] + a[row + 1] * b[column + 3] + a[row + 2] * b[column + 6]
    }

    fun times(m: DoubleArray, x: Double, y: Double, z: Double) =
        DoubleArray(3) { m[3 * it] * x + m[3 * it + 1] * y + m[3 * it + 2] * z }

    fun inverse(m: DoubleArray): DoubleArray {
        val a = m[4] * m[8] - m[5] * m[7]
        val b = m[5] * m[6] - m[3] * m[8]
        val c = m[3] * m[7] - m[4] * m[6]
        val det = m[0] * a + m[1] * b + m[2] * c
        if (abs(det) < 1e-12) throw RawException("The colors in this file make no sense.")
        return doubleArrayOf(
            a / det, (m[2] * m[7] - m[1] * m[8]) / det, (m[1] * m[5] - m[2] * m[4]) / det,
            b / det, (m[0] * m[8] - m[2] * m[6]) / det, (m[2] * m[3] - m[0] * m[5]) / det,
            c / det, (m[1] * m[6] - m[0] * m[7]) / det, (m[0] * m[4] - m[1] * m[3]) / det,
        )
    }

    /** Linear sRGB to XYZ in daylight (D65). */
    val SRGB_TO_XYZ = doubleArrayOf(0.4124564, 0.3575761, 0.1804375, 0.2126729, 0.7151522, 0.0721750, 0.0193339, 0.1191920, 0.9503041)
}

/** The color of a light: how warm it is in kelvin, and how far it is from that glow towards green (above zero) or magenta. */
data class Light(val temperature: Double, val tint: Double) {
    companion object {
        const val COLDEST = 15000.0
        const val WARMEST = 2000.0
        const val MOST_TINT = 150.0
    }
}

/**
 * Turns the color of a light into what a camera makes of it, and back. The scale is the one of Adobe's programs: the temperature is that of the
 * nearest glowing body, and one step of tint is 1/3000 in the CIE 1960 diagram, so ordinary daylight has a tint of about 10.
 */
object WhiteBalance {
    /** What to multiply the camera's red, green and blue by to make [light] neutral. Green is 1. [fromXyz] is the camera's color matrix. */
    fun multipliers(light: Light, fromXyz: DoubleArray): FloatArray {
        val (u, v) = uv(light)
        val x = 3 * u / (2 * u - 8 * v + 4)
        val y = 2 * v / (2 * u - 8 * v + 4)
        val seen = Matrix3.times(fromXyz, x / y, 1.0, (1 - x - y) / y)
        val least = 0.02 * seen.max()
        return FloatArray(3) { (maxOf(seen[1], least) / maxOf(seen[it], least)).toFloat() }
    }

    /** The light that [multipliers] make neutral. */
    fun light(multipliers: FloatArray, fromXyz: DoubleArray): Light = light(DoubleArray(3) { 1.0 / multipliers[it] }, fromXyz)

    /** How warm the light is that the camera sees as [neutral]. */
    fun temperatureOf(neutral: DoubleArray, fromXyz: DoubleArray): Double = light(neutral, fromXyz).temperature

    private fun light(neutral: DoubleArray, fromXyz: DoubleArray): Light {
        val (x, y, z) = Matrix3.times(Matrix3.inverse(fromXyz), neutral[0], neutral[1], neutral[2])
        val sum = x + 15 * y + 3 * z
        if (x <= 0 || y <= 0 || z <= 0) return Light(6500.0, 10.0)
        return light(4 * x / sum, 6 * y / sum)
    }

    /** The nearest glow is where the way to it leaves the curve at a right angle. */
    private fun light(u: Double, v: Double): Light {
        // the curve is even in steps of 1/temperature, so search on that scale
        var low = 1e6 / 25000
        var high = 1e6 / 1500
        repeat(40) {
            val middle = (low + high) / 2
            val glow = glow(1e6 / middle)
            val ahead = glow(1e6 / (middle + 0.5))
            if ((u - glow.first) * (ahead.first - glow.first) + (v - glow.second) * (ahead.second - glow.second) > 0) low = middle else high = middle
        }
        val temperature = 1e6 / low
        val glow = glow(temperature)
        val (nu, nv) = across(temperature)
        return Light(temperature, ((u - glow.first) * nu + (v - glow.second) * nv) * TINT)
    }

    private fun uv(light: Light): Pair<Double, Double> {
        val glow = glow(light.temperature)
        val (nu, nv) = across(light.temperature)
        return glow.first + nu * light.tint / TINT to glow.second + nv * light.tint / TINT
    }

    /** The direction towards green, straight away from the curve. */
    private fun across(temperature: Double): Pair<Double, Double> {
        val mired = 1e6 / temperature
        val a = glow(1e6 / (mired - 0.5))
        val b = glow(1e6 / (mired + 0.5))
        val du = b.first - a.first
        val dv = b.second - a.second
        val length = sqrt(du * du + dv * dv)
        return -dv / length to du / length
    }

    /** The color of a glowing body, in the CIE 1960 diagram (M. Krystek, 1985). */
    private fun glow(t: Double): Pair<Double, Double> =
        (0.860117757 + 1.54118254e-4 * t + 1.28641212e-7 * t * t) / (1 + 8.42420235e-4 * t + 7.08145163e-7 * t * t) to
            (0.317398726 + 4.22806245e-5 * t + 4.20481691e-8 * t * t) / (1 - 2.89741816e-5 * t + 1.61456053e-7 * t * t)

    private const val TINT = 3000.0
}
