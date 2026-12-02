package com.naryzach.camlink

import com.naryzach.camlink.link.GeoPolicy
import com.naryzach.camlink.link.GeoText
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class GeoPolicyTest {
    private val nowMs = 1_751_690_373_000L

    @Test
    fun `a fresh fix is converted to seconds`() {
        val fix = GeoPolicy.fixFrom(39.5296, -119.8138, 1373.0, nowMs, ageMs = 2_000)
        assertNotNull(fix)
        assertEquals(1_751_690_373L, fix!!.epochSeconds)
        assertEquals(1373.0, fix.altitudeM, 0.0)
    }

    @Test
    fun `a stale fix is not sent`() {
        assertNull(GeoPolicy.fixFrom(39.5, -119.8, 1000.0, nowMs, ageMs = GeoPolicy.MAX_FIX_AGE_MS + 1))
    }

    @Test
    fun `a fix from the future is not sent`() {
        assertNull(GeoPolicy.fixFrom(39.5, -119.8, 1000.0, nowMs, ageMs = -60_000))
    }

    @Test
    fun `the no position yet value 0,0 is not sent`() {
        assertNull(GeoPolicy.fixFrom(0.0, 0.0, 0.0, nowMs, ageMs = 0))
    }

    @Test
    fun `not-a-number and out of range are not sent`() {
        assertNull(GeoPolicy.fixFrom(Double.NaN, 1.0, 0.0, nowMs, 0))
        assertNull(GeoPolicy.fixFrom(1.0, Double.POSITIVE_INFINITY, 0.0, nowMs, 0))
        assertNull(GeoPolicy.fixFrom(95.0, 1.0, 0.0, nowMs, 0))
    }

    @Test
    fun `missing or broken altitude becomes 0 instead of blocking the fix`() {
        assertEquals(0.0, GeoPolicy.fixFrom(1.0, 1.0, null, nowMs, 0)!!.altitudeM, 0.0)
        assertEquals(0.0, GeoPolicy.fixFrom(1.0, 1.0, Double.NaN, nowMs, 0)!!.altitudeM, 0.0)
    }

    @Test
    fun `a negative time is not sent`() {
        assertNull(GeoPolicy.fixFrom(1.0, 1.0, 0.0, -5_000, 0))
    }

    @Test
    fun `position text uses hemisphere letters`() {
        assertEquals("39.52960° N, 119.81380° W", GeoText.position(39.5296, -119.8138))
        assertEquals("33.86880° S, 151.20930° E", GeoText.position(-33.8688, 151.2093))
    }

    @Test
    fun `ago text`() {
        assertEquals("just now", GeoText.ago(300))
        assertEquals("12 s ago", GeoText.ago(12_400))
        assertEquals("3 min ago", GeoText.ago(190_000))
        assertEquals("2 h ago", GeoText.ago(7_300_000))
    }
}
