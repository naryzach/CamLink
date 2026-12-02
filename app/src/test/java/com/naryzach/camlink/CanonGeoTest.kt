package com.naryzach.camlink

import com.naryzach.camlink.canon.CanonGeo
import com.naryzach.camlink.canon.GeoFix
import com.naryzach.camlink.data.Hex
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class CanonGeoTest {
    // The captured packet from https://furble-blog.pages.dev/posts/canon-gps; the camera showed N35°34'0.0" E139°40'55.9" 50 m, 2025/07/05 04:39:33 UTC
    private val captured = "044e45440e4245a5ae0b432bae47494285ac6868"

    @Test
    fun `encodes exactly the bytes a real phone sent`() {
        val fix = GeoFix(latitude = 35.56666946411133, longitude = 139.6822052001953, altitudeM = 50.31999969482422, epochSeconds = 1751690373)
        assertEquals(captured, Hex.encode(CanonGeo.encode(fix)))
    }

    @Test
    fun `decodes the captured packet back to what the camera displayed`() {
        val fix = assertNotNull(CanonGeo.decode(Hex.decode(captured)))
        assertEquals(35.5666, fix.latitude, 0.0001)
        assertEquals(139.6822, fix.longitude, 0.0001)
        assertEquals(50.32, fix.altitudeM, 0.01)
        assertEquals(1751690373L, fix.epochSeconds)
    }

    @Test
    fun `southern and western hemispheres use the letters and positive numbers`() {
        val bytes = CanonGeo.encode(GeoFix(-33.8688, -118.2437, -12.5, 1_700_000_000))
        assertEquals('S'.code.toByte(), bytes[1])
        assertEquals('W'.code.toByte(), bytes[6])
        assertEquals('-'.code.toByte(), bytes[11])
        val back = assertNotNull(CanonGeo.decode(bytes))
        assertEquals(-33.8688, back.latitude, 0.0001)
        assertEquals(-118.2437, back.longitude, 0.0001)
        assertEquals(-12.5, back.altitudeM, 0.001)
    }

    @Test
    fun `packet is always 20 bytes and starts with step 4`() {
        val bytes = CanonGeo.encode(GeoFix(0.0, 0.0, 0.0, 0))
        assertEquals(20, bytes.size)
        assertEquals(4, bytes[0].toInt())
    }

    @Test
    fun `times past 2038 survive the unsigned 32 bit field`() {
        val late = 3_000_000_000L // does not fit in a signed int
        val back = assertNotNull(CanonGeo.decode(CanonGeo.encode(GeoFix(1.0, 1.0, 1.0, late))))
        assertEquals(late, back.epochSeconds)
    }

    @Test
    fun `rejects positions that cannot be real`() {
        assertThrows(IllegalArgumentException::class.java) { GeoFix(91.0, 0.0, 0.0, 0) }
        assertThrows(IllegalArgumentException::class.java) { GeoFix(0.0, -181.0, 0.0, 0) }
        assertThrows(IllegalArgumentException::class.java) { GeoFix(0.0, 0.0, Double.NaN, 0) }
        assertThrows(IllegalArgumentException::class.java) { GeoFix(0.0, 0.0, 0.0, -1) }
    }

    @Test
    fun `decode refuses things that are not a location packet`() {
        assertNull(CanonGeo.decode(ByteArray(19)))
        val wrongStep = Hex.decode(captured).also { it[0] = 3 }
        assertNull(CanonGeo.decode(wrongStep))
        val wrongLetter = Hex.decode(captured).also { it[1] = 'X'.code.toByte() }
        assertNull(CanonGeo.decode(wrongLetter))
    }

    @Test
    fun `hex round trip`() {
        val bytes = byteArrayOf(0, 1, 127, -128, -1)
        assertArrayEquals(bytes, Hex.decode(Hex.encode(bytes)))
    }

    private fun <T> assertNotNull(value: T?): T {
        org.junit.Assert.assertNotNull(value)
        return value!!
    }
}
