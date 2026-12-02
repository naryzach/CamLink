package com.naryzach.camlink.link

import com.naryzach.camlink.canon.GeoFix
import java.util.Locale
import kotlin.math.abs

/** The rules for what is good enough to hand to the camera. A wrong position on a photo is worse than none. */
object GeoPolicy {
    /** An older fix than this is not sent: the camera would stamp photos with where the phone WAS, not where it is. */
    const val MAX_FIX_AGE_MS = 120_000L

    /** Null when the fix must not be sent (stale, nonsense, or the "no position yet" 0,0). */
    fun fixFrom(latitude: Double, longitude: Double, altitudeM: Double?, timeMs: Long, ageMs: Long): GeoFix? {
        if (ageMs > MAX_FIX_AGE_MS || ageMs < -5_000) return null
        if (!latitude.isFinite() || !longitude.isFinite()) return null
        if (latitude !in -90.0..90.0 || longitude !in -180.0..180.0) return null
        if (latitude == 0.0 && longitude == 0.0) return null
        val seconds = timeMs / 1000
        if (seconds !in 0..0xFFFF_FFFFL) return null
        return GeoFix(latitude, longitude, altitudeM?.takeIf { it.isFinite() } ?: 0.0, seconds)
    }
}

object GeoText {
    fun position(latitude: Double, longitude: Double): String = String.format(
        Locale.US, "%.5f° %s, %.5f° %s",
        abs(latitude), if (latitude < 0) "S" else "N",
        abs(longitude), if (longitude < 0) "W" else "E",
    )

    fun ago(ms: Long): String = when {
        ms < 1_500 -> "just now"
        ms < 60_000 -> "${ms / 1000} s ago"
        ms < 3_600_000 -> "${ms / 60_000} min ago"
        else -> "${ms / 3_600_000} h ago"
    }
}
