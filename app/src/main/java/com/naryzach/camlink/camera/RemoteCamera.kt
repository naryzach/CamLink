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

    /** What is left in the camera's battery, as roughly as the camera says it. Null when it does not say. */
    val batteryPercent: Int?

    fun startLiveView(): Boolean
    fun stopLiveView()

    /** Presses the shutter. On a GoPro in a video mode this starts a recording, and the next call stops it. */
    fun shoot(): Boolean

    fun setClock(epochSeconds: Long): Boolean

    /** Reads what changed on the camera since the last call and returns the pictures and videos that are new on its card. */
    fun poll(): List<CameraMediaItem>

    fun listStorages(): List<CameraStorage>

    /** Every photo and video on the card, newest first. Null when the camera would not say, which is not the same as an empty card. */
    fun readMedia(storageId: Int): List<CameraMediaItem>?

    fun listMedia(storageId: Int): List<CameraMediaItem> = readMedia(storageId).orEmpty()

    /** A small JPEG of [item], or null when the camera has none or is busy. */
    fun thumbnail(item: CameraMediaItem): ByteArray?

    /** Whether the camera itself makes larger pictures of its photos for looking at, see [preview]. From the others they have to be read out of the files. */
    val hasPreviews: Boolean get() = false

    /** A JPEG of a photo that is large enough for a phone's screen, or null when the camera has none or is busy. */
    fun preview(item: CameraMediaItem): ByteArray? = null

    /**
     * Copies [item] into [output]. True only when all of it arrived. [keepGoing] is asked every few megabytes; the copy ends there when it says no,
     * and the camera can go on being used. [onProgress] gets (bytes so far, total).
     */
    fun download(item: CameraMediaItem, output: OutputStream, keepGoing: () -> Boolean = { true }, onProgress: (Long, Long) -> Unit = { _, _ -> }): Boolean

    /** [count] bytes of [item] from [offset] on, for a look into it without copying all of it. Null when the camera does not hand them over. */
    fun read(item: CameraMediaItem, offset: Long, count: Int): ByteArray? = null

    fun delete(item: CameraMediaItem): Boolean
}
