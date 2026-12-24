package com.naryzach.camlink.map

/** Where a photo was taken, in degrees. North and east are positive. */
data class Place(val latitude: Double, val longitude: Double) {
    companion object {
        /** Null for what is no place. Cameras write 0, 0 when they did not know where they were. */
        fun of(latitude: Double, longitude: Double): Place? =
            if (latitude in -90.0..90.0 && longitude in -180.0..180.0 && (latitude != 0.0 || longitude != 0.0)) Place(latitude, longitude) else null
    }
}
