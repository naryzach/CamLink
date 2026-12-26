package com.naryzach.camlink.gopro

import com.naryzach.camlink.camera.CameraBrand
import com.naryzach.camlink.camera.RemoteCamera
import com.naryzach.camlink.eos.CameraMediaItem
import com.naryzach.camlink.eos.CameraStorage
import org.json.JSONObject
import java.io.IOException
import java.io.OutputStream
import java.net.URLEncoder
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/** A GoPro reached over its own Wi-Fi. Calls block, and must come from one thread at a time. */
class GoProCamera(
    private val http: GoProHttp,
    private val preview: GoProPreview?,
    private val log: (String) -> Unit = {},
    private val zone: () -> ZoneId = { ZoneId.systemDefault() },
) : RemoteCamera {
    override val brand = CameraBrand.GoPro
    override var model: String = ""
        private set
    override val batteryPercent: Int? get() = status.batteryPercent
    override var liveViewOn = false
        private set

    var status = GoProStatus()
        private set

    private val handles = GoProMedia.Handles()

    /** The files seen so far, or null before the card has been read once. What is not in it is new. */
    private var known: Set<Int>? = null
    private var countsAtLastList: Pair<Long, Long>? = null

    /** Whether this camera hands out its RAW files. GoPro's documents do not say, so the first one is asked for. */
    private var servesRaw: Boolean? = null
    private var failuresInARow = 0

    /** Checks that the camera answers and reads what it is. Throws IOException when it does not. */
    fun open() {
        val info = http.get("/gopro/camera/info")
        if (info.ok) {
            // older firmware wraps this in an "info" object
            runCatching { JSONObject(info.text) }.getOrNull()?.let { model = (it.optJSONObject("info") ?: it).optString("model_name") }
        }
        if (!readStatus()) throw IOException("the camera did not report its state")
        log("connected to ${model.ifEmpty { "a GoPro" }}")
    }

    private fun readStatus(): Boolean {
        val reply = http.get("/gopro/camera/state")
        if (!reply.ok) return false
        val values = runCatching { JSONObject(reply.text).optJSONObject("status") }.getOrNull() ?: return false
        val read = HashMap<Int, Long>()
        for (key in values.keys()) {
            val id = key.toIntOrNull() ?: continue
            (values.opt(key) as? Number)?.let { read[id] = it.toLong() }
        }
        status = GoProStatus(read)
        return true
    }

    override fun startLiveView(): Boolean {
        if (preview == null || !preview.start()) return false
        // closes any menu open on the camera; one that cannot do this still sends its preview
        http.get("/gopro/camera/control/set_ui_controller?p=2")
        liveViewOn = http.command("/gopro/camera/stream/start")
        if (liveViewOn) preview.expectData() else preview.stop()
        log("preview start: $liveViewOn")
        return liveViewOn
    }

    override fun stopLiveView() {
        if (!liveViewOn) return
        liveViewOn = false
        runCatching { http.get("/gopro/camera/stream/stop") }
        preview?.stop()
    }

    override fun shoot(): Boolean {
        readStatus()
        if (status.encoding) return http.command("/gopro/camera/shutter/stop")
        return http.command("/gopro/camera/shutter/start")
    }

    fun setMode(mode: GoProMode): Boolean = http.command("/gopro/camera/presets/set_group?id=${mode.presetGroup}")

    fun setZoom(percent: Int): Boolean = http.command("/gopro/camera/digital_zoom?percent=${percent.coerceIn(0, 100)}")

    override fun setClock(epochSeconds: Long): Boolean {
        val now = Instant.ofEpochSecond(epochSeconds).atZone(zone())
        val local = "date=${DATE.format(now)}&time=${TIME.format(now)}"
        val summer = if (now.zone.rules.isDaylightSavings(now.toInstant())) 1 else 0
        // a HERO9 or HERO10 does not know about time zones and may refuse them
        return http.command("/gopro/camera/set_date_time?$local&tzone=${now.offset.totalSeconds / 60}&dst=$summer") ||
            http.command("/gopro/camera/set_date_time?$local")
    }

    override fun poll(): List<CameraMediaItem> {
        try {
            readStatus()
            failuresInARow = 0
        } catch (e: IOException) {
            // one lost answer is nothing; when the network is gone they all are, and the hub has to reconnect
            if (++failuresInARow >= MAX_FAILURES) throw e
            return emptyList()
        }
        if (liveViewOn && (preview?.silentMs ?: 0) > PREVIEW_SILENCE_MS) {
            log("preview: nothing arriving, asking for it again")
            preview?.expectData()
            http.get("/gopro/camera/stream/stop")
            http.command("/gopro/camera/stream/start")
        }
        // the card cannot be listed while the camera is writing to it
        if (status.encoding || status.busy) return emptyList()
        val counts = status.photoCount to status.videoCount
        if (known != null && counts == countsAtLastList) return emptyList()
        val before = known
        val now = readCard() ?: return emptyList()
        return if (before == null) emptyList() else now.filterNot { it.handle in before }
    }

    override fun listStorages(): List<CameraStorage> {
        readStatus()
        return listOfNotNull(GoProMedia.storage(status))
    }

    override fun readMedia(storageId: Int): List<CameraMediaItem>? = readCard()

    /** Everything on the card, newest first, or null when the camera would not say. */
    private fun readCard(): List<CameraMediaItem>? {
        val reply = http.get("/gopro/media/list", LIST_TIMEOUT_MS)
        if (!reply.ok) {
            log("the camera did not list its card: ${reply.code}")
            return null
        }
        val files = try {
            GoProMedia.parse(reply.text, zone())
        } catch (e: org.json.JSONException) {
            log("could not read the camera's list: ${e.message}")
            return null
        }
        val items = (files + rawFilesOf(files))
            .map { GoProMedia.toItem(it, handles) }
            .filter { it.isMedia }
            .sortedWith(compareByDescending<CameraMediaItem> { it.epochSeconds }.thenByDescending { it.path })
        known = items.mapTo(HashSet()) { it.handle }
        countsAtLastList = status.photoCount to status.videoCount
        return items
    }

    private fun rawFilesOf(files: List<GoProFile>): List<GoProFile> {
        val photos = files.filter { it.hasRaw }
        if (photos.isEmpty()) return emptyList()
        val served = servesRaw ?: (http.sizeOf(pathOf(GoProMedia.rawOf(photos.first()).path)) != null).also {
            servesRaw = it
            log("RAW photos can be downloaded: $it")
        }
        return if (served) photos.map(GoProMedia::rawOf) else emptyList()
    }

    private fun pathOf(file: String) = "/videos/DCIM/$file"

    override fun thumbnail(item: CameraMediaItem): ByteArray? = picture("thumbnail", item)

    override val hasPreviews get() = true

    /** GoPro calls it a screennail. There is none of a video. */
    override fun preview(item: CameraMediaItem): ByteArray? = picture("screennail", item)

    private fun picture(kind: String, item: CameraMediaItem): ByteArray? {
        // a RAW file has none of its own; its photo does
        val path = if (item.path.endsWith(".GPR", ignoreCase = true)) item.path.dropLast(4) + ".JPG" else item.path
        val reply = http.get("/gopro/media/$kind?path=${URLEncoder.encode(path, "UTF-8").replace("%2F", "/")}")
        return reply.body.takeIf { reply.ok && it.isNotEmpty() }
    }

    override fun download(item: CameraMediaItem, output: OutputStream, keepGoing: () -> Boolean, onProgress: (Long, Long) -> Unit): Boolean {
        val ok = http.download(pathOf(item.path), output, item.sizeBytes, keepGoing, onProgress)
        if (!ok) log("download ${item.path} did not complete")
        return ok
    }

    override fun read(item: CameraMediaItem, offset: Long, count: Int): ByteArray? = http.part(pathOf(item.path), offset, count)

    override fun delete(item: CameraMediaItem): Boolean = http.command("/gopro/media/delete/file?path=${item.path}")

    override fun close() {
        val wasLive = liveViewOn
        runCatching { stopLiveView() }
        if (wasLive) runCatching { http.get("/gopro/camera/control/set_ui_controller?p=0") }
        preview?.stop()
    }

    private companion object {
        val DATE: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy_MM_dd")
        val TIME: DateTimeFormatter = DateTimeFormatter.ofPattern("HH_mm_ss")
        const val MAX_FAILURES = 3
        const val PREVIEW_SILENCE_MS = 5_000L

        /** A full card's list is long and the camera takes its time over it. */
        const val LIST_TIMEOUT_MS = 30_000
    }
}
