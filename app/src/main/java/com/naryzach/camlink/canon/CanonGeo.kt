package com.naryzach.camlink.canon

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs

/** A position to give the camera. Latitude/longitude in degrees (negative = south/west), altitude in meters above sea level. */
data class GeoFix(
    val latitude: Double,
    val longitude: Double,
    val altitudeM: Double,
    /** Seconds since 1970 (UTC) when the position was measured. The camera also uses it to set its clock. */
    val epochSeconds: Long,
) {
    init {
        require(latitude in -90.0..90.0) { "latitude out of range: $latitude" }
        require(longitude in -180.0..180.0) { "longitude out of range: $longitude" }
        require(altitudeM.isFinite()) { "altitude is not a number" }
        require(epochSeconds in 0..0xFFFF_FFFFL) { "time does not fit in 32 bits: $epochSeconds" }
    }
}

/**
 * The 20-byte location packet, little endian:
 *
 * | byte | size | what |
 * |------|------|------|
 * | 0 | 1 | 0x04 (step number) |
 * | 1 | 1 | 'N' or 'S' |
 * | 2 | 4 | latitude, float32, degrees, always positive |
 * | 6 | 1 | 'E' or 'W' |
 * | 7 | 4 | longitude, float32, degrees, always positive |
 * | 11 | 1 | '+' or '-' |
 * | 12 | 4 | altitude, float32, meters, always positive |
 * | 16 | 4 | uint32, seconds since 1970 UTC |
 */
object CanonGeo {
    const val SIZE = 20
    private const val STEP: Byte = 0x04

    fun encode(fix: GeoFix): ByteArray {
        val buffer = ByteBuffer.allocate(SIZE).order(ByteOrder.LITTLE_ENDIAN)
        buffer.put(STEP)
        buffer.put(letter(fix.latitude < 0, 'S', 'N'))
        buffer.putFloat(abs(fix.latitude).toFloat())
        buffer.put(letter(fix.longitude < 0, 'W', 'E'))
        buffer.putFloat(abs(fix.longitude).toFloat())
        buffer.put(letter(fix.altitudeM < 0, '-', '+'))
        buffer.putFloat(abs(fix.altitudeM).toFloat())
        buffer.putInt(fix.epochSeconds.toInt()) // the low 32 bits, read back as unsigned
        return buffer.array()
    }

    /** The inverse of [encode], for tests and the log. Null when the bytes are not a location packet. */
    fun decode(bytes: ByteArray): GeoFix? {
        if (bytes.size != SIZE || bytes[0] != STEP) return null
        val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        buffer.get()
        val latSouth = when (buffer.get().toInt().toChar()) { 'N' -> false; 'S' -> true; else -> return null }
        val lat = buffer.getFloat().toDouble()
        val lonWest = when (buffer.get().toInt().toChar()) { 'E' -> false; 'W' -> true; else -> return null }
        val lon = buffer.getFloat().toDouble()
        val altNegative = when (buffer.get().toInt().toChar()) { '+' -> false; '-' -> true; else -> return null }
        val alt = buffer.getFloat().toDouble()
        val time = buffer.getInt().toLong() and 0xFFFF_FFFFL
        if (lat !in 0.0..90.0 || lon !in 0.0..180.0 || !alt.isFinite()) return null
        return GeoFix(
            latitude = if (latSouth) -lat else lat,
            longitude = if (lonWest) -lon else lon,
            altitudeM = if (altNegative) -alt else alt,
            epochSeconds = time,
        )
    }

    private fun letter(condition: Boolean, ifTrue: Char, ifFalse: Char): Byte = (if (condition) ifTrue else ifFalse).code.toByte()
}
