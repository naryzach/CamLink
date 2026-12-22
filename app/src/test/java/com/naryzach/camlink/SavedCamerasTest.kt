package com.naryzach.camlink

import com.naryzach.camlink.camera.CameraBrand
import com.naryzach.camlink.data.SavedCamera
import com.naryzach.camlink.data.SavedCameras
import com.naryzach.camlink.data.Settings
import com.naryzach.camlink.eos.CameraMediaItem
import com.naryzach.camlink.eos.MediaKind
import com.naryzach.camlink.link.Phase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SavedCamerasTest {
    private val canon = SavedCamera("AA:01", "R6 II", 1, "00112233445566778899aabbccddeeff", paired = true)
    private val goPro = SavedCamera("BB:02", "GoPro \"4321\"", 2, "ffeeddccbbaa99887766554433221100", paired = false, brand = CameraBrand.GoPro)

    @Test
    fun `the list survives being saved, and an unreadable entry does not take the others with it`() {
        assertEquals(listOf(canon, goPro), SavedCameras.decode(SavedCameras.encode(listOf(canon, goPro))))
        assertEquals(emptyList<SavedCamera>(), SavedCameras.decode(""))
        assertEquals(emptyList<SavedCamera>(), SavedCameras.decode("not json"))
        val mixed = SavedCameras.encode(listOf(goPro)).replaceFirst("[", "[{\"address\":\"CC\"},")
        assertEquals(listOf(goPro), SavedCameras.decode(mixed))
    }

    @Test
    fun `a camera saved by an older version is a Canon`() {
        assertEquals(CameraBrand.Canon, CameraBrand.of(null))
        assertEquals(CameraBrand.Canon, CameraBrand.of("something new"))
        assertEquals(CameraBrand.GoPro, CameraBrand.of(CameraBrand.GoPro.key))
    }

    @Test
    fun `switching keeps both cameras and pairing one again does not double it`() {
        val both = Settings(camera = canon).withCamera(goPro)
        assertEquals(listOf(goPro, canon), both.allCameras)
        assertEquals(listOf(canon, goPro), both.withCamera(canon).allCameras)
        val renamed = goPro.copy(name = "Helmet", paired = true)
        assertEquals(listOf(renamed, canon), both.withCamera(renamed).allCameras)
    }

    @Test
    fun `forgetting the camera in use brings the next one forward`() {
        val both = Settings(camera = goPro, otherCameras = listOf(canon))
        assertEquals(canon, both.withoutCamera(goPro.address).camera)
        assertEquals(listOf(goPro), both.withoutCamera(canon.address).allCameras)
        assertNull(both.withoutCamera(goPro.address).withoutCamera(canon.address).camera)
    }

    @Test
    fun `location matters only when some camera takes it`() {
        assertTrue(Settings().wantsLocation)
        assertTrue(Settings(camera = goPro, otherCameras = listOf(canon)).wantsLocation)
        assertFalse(Settings(camera = goPro).wantsLocation)
        assertFalse(Settings(camera = goPro).hasCanon)
    }

    @Test
    fun `asleep and switched off are shown apart but both leave the camera alone`() {
        assertTrue(Phase.Asleep.resting && Phase.SwitchedOff.resting)
        assertEquals("Camera switched off", Phase.SwitchedOff.title)
        assertEquals(2, Phase.entries.count { it.resting })
    }

    @Test
    fun `GoPro's own file types are media`() {
        fun item(name: String) = CameraMediaItem(1, 1, 0, 1, 0, name, 0)
        assertEquals(MediaKind.RawGpr, item("GOPR0001.GPR").kind)
        assertEquals(MediaKind.Video360, item("GS010001.360").kind)
        assertTrue(item("GOPR0001.GPR").isMedia && item("GS010001.360").isVideo)
        assertFalse(item("GL010001.LRV").isMedia)
        assertEquals("video/mp4", item("GX010001.MP4").mimeType)
        assertEquals("application/octet-stream", item("GS010001.360").mimeType)
    }
}
