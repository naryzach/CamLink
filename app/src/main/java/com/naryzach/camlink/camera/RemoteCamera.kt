package com.naryzach.camlink.camera

import com.naryzach.camlink.eos.CameraMediaItem
import com.naryzach.camlink.eos.CameraStorage
import java.io.Closeable
import java.io.OutputStream

/**
 * A camera we can reach over Wi-Fi, whatever its make: what Photos, Live View and Auto-Backup need from it. Everything here blocks (it talks
 * to the camera), so [com.naryzach.camlink.eos.CameraWifiHub] calls it from its one background coroutine.
 */
interface RemoteCamera : Closeable {
    val brand: CameraBrand
    val model: String
    val liveViewOn: Boolean

    fun startLiveView(): Boolean
    fun stopLiveView()

    /** Presses the shutter. On a GoPro in a video mode this starts a recording, and the next call stops it. */
    fun shoot(): Boolean

    fun setClock(epochSeconds: Long): Boolean

    /** Reads what changed on the camera since the last call and returns the pictures and videos that are new on its card. */
    fun poll(): List<CameraMediaItem>

    fun listStorages(): List<CameraStorage>

    /** Every photo and video on the card, newest first. */
    fun listMedia(storageId: Int): List<CameraMediaItem>

    /** A small JPEG of [item], or null when the camera has none. */
    fun thumbnail(item: CameraMediaItem): ByteArray?

    /** Copies [item] into [output]. True only when all of it arrived. [onProgress] gets (bytes so far, total). */
    fun download(item: CameraMediaItem, output: OutputStream, onProgress: (Long, Long) -> Unit = { _, _ -> }): Boolean

    fun delete(item: CameraMediaItem): Boolean
}
