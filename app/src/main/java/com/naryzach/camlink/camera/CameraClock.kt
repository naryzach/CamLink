package com.naryzach.camlink.camera

import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset

object CameraClock {
    /**
     * Cameras list their files with the time on their own clock, written as if that were UTC. Seen on an EOS R6 Mark II by comparing the list with
     * the photos' own data, and reported for a HERO12 in GoPro's issue tracker (no. 585). Read in the phone's time zone, which the camera's clock
     * follows, it becomes the true time, and showing that in the same zone gives the camera's clock again.
     */
    fun trueTime(listed: Long, zone: ZoneId): Long =
        if (listed <= 0) 0L else LocalDateTime.ofEpochSecond(listed, 0, ZoneOffset.UTC).atZone(zone).toEpochSecond()
}
