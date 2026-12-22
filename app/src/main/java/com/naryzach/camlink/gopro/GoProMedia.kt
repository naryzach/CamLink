package com.naryzach.camlink.gopro

import com.naryzach.camlink.eos.CameraMediaItem
import com.naryzach.camlink.eos.CameraStorage
import org.json.JSONObject
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset

/** One file on the card. [path] is its folder and name, for example "100GOPRO/GX010001.MP4". */
data class GoProFile(
    val path: String,
    /** 0 when the list does not say (the members of a burst). */
    val sizeBytes: Long,
    /** Seconds since 1970, true UTC. */
    val createdSec: Long,
    /** A photo the camera also kept a RAW version of. */
    val hasRaw: Boolean = false,
) {
    val name: String get() = path.substringAfterLast('/')
}

object GoProMedia {
    /** GoPro cameras have one card. The number only has to differ from Canon's card ids, because thumbnails are cached by it. */
    const val STORAGE_ID = 0x60500000

    /**
     * Reads the answer of /gopro/media/list: {"media":[{"d":"100GOPRO","fs":[{"n":"GX010001.MP4","cre":"1696600109","s":"2806303",...}]}]}.
     * Numbers come as numbers or as texts. A burst or time lapse photo series is one entry with its first and last number, and is spread out
     * into its files here.
     */
    fun parse(json: String, zone: ZoneId = ZoneId.systemDefault()): List<GoProFile> {
        val out = ArrayList<GoProFile>()
        val folders = JSONObject(json).optJSONArray("media") ?: return emptyList()
        for (i in 0 until folders.length()) {
            val folder = folders.optJSONObject(i) ?: continue
            val dir = folder.optString("d")
            val files = folder.optJSONArray("fs") ?: continue
            for (k in 0 until files.length()) {
                val f = files.optJSONObject(k) ?: continue
                val name = f.optString("n")
                if (dir.isEmpty() || name.isEmpty()) continue
                val created = trueTime(f.optLong("cre"), zone)
                val members = if (f.has("b") && f.has("l")) membersOf(name, f) else emptyList()
                if (members.isEmpty()) {
                    out += GoProFile("$dir/$name", f.optLong("s"), created, hasRaw = f.optInt("raw") == 1)
                } else {
                    // the size given is that of the whole series, not of one file
                    members.forEach { out += GoProFile("$dir/$it", 0L, created) }
                }
            }
        }
        return out
    }

    /** The files of a series named GXXXYYYY.ZZZ: the four digits run from "b" to "l", except the ones listed as missing in "m". */
    private fun membersOf(name: String, entry: JSONObject): List<String> {
        val stem = name.substringBeforeLast('.')
        if (stem.length != 8 || !stem.takeLast(4).all(Char::isDigit)) return emptyList()
        val first = entry.optInt("b", -1)
        val last = entry.optInt("l", -1)
        if (first < 0 || last < first || last > 9999) return emptyList()
        val missing = HashSet<Int>()
        entry.optJSONArray("m")?.let { m -> for (i in 0 until m.length()) missing += m.optInt(i, -1) }
        val extension = name.substringAfterLast('.', "")
        return (first..last).filterNot { it in missing }.map { "%s%04d.%s".format(java.util.Locale.ROOT, stem.take(4), it, extension) }
    }

    /**
     * The list's times are the camera's local time written as if it were UTC (reported for a HERO12 in GoPro's own issue tracker, no. 585).
     * The camera's clock follows the phone's, so the phone's time zone undoes that.
     */
    fun trueTime(listed: Long, zone: ZoneId): Long =
        if (listed <= 0) 0L else LocalDateTime.ofEpochSecond(listed, 0, ZoneOffset.UTC).atZone(zone).toEpochSecond()

    /** The card, from the camera's status. Null when there is none in the camera. */
    fun storage(status: GoProStatus): CameraStorage? {
        if (status.cardMissing) return null
        return CameraStorage(
            id = STORAGE_ID,
            label = "SD card",
            maxCapacityBytes = (status.values[GoProStatus.CARD_SIZE_KB] ?: 0L) * 1024,
            freeBytes = (status.values[GoProStatus.CARD_FREE_KB] ?: 0L) * 1024,
        )
    }

    /**
     * Gives files the number the rest of the app knows pictures by. It is made from the file's path and time, so it is the same on the next
     * connection and cached thumbnails still fit. Two files that would get the same number are kept apart.
     */
    class Handles {
        private val byFile = HashMap<String, Int>()
        private val taken = HashSet<Int>()

        fun of(file: GoProFile): Int {
            val key = "${file.path}|${file.createdSec}"
            return byFile.getOrPut(key) {
                var h = key.hashCode()
                while (!taken.add(h)) h++
                h
            }
        }
    }

    fun toItem(file: GoProFile, handles: Handles): CameraMediaItem = CameraMediaItem(
        handle = handles.of(file),
        storageId = STORAGE_ID,
        format = 0,
        sizeBytes = file.sizeBytes,
        parentHandle = 0,
        filename = file.name,
        epochSeconds = file.createdSec,
        path = file.path,
    )

    /** The RAW version the camera keeps next to a photo. */
    fun rawOf(photo: GoProFile): GoProFile = GoProFile(photo.path.substringBeforeLast('.') + ".GPR", 0L, photo.createdSec)
}
