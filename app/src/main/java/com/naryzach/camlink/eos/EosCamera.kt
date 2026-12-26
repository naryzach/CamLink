package com.naryzach.camlink.eos

import com.naryzach.camlink.camera.CameraBrand
import com.naryzach.camlink.camera.RemoteCamera
import com.naryzach.camlink.ptp.PtpIp
import com.naryzach.camlink.ptp.PtpIpClient
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * A Canon EOS camera that has accepted our PTP/IP hello. All calls block (they talk to the camera), so call them from one background
 * coroutine at a time. The command sequence at startup is the one EOS Utility uses.
 */
class EosCamera(private val client: PtpIpClient, private val log: (String) -> Unit = {}) : RemoteCamera {
    override val brand = CameraBrand.Canon
    private val _props = MutableStateFlow<Map<Int, Int>>(emptyMap())

    /** The camera's settings by property code (see [Eos]), kept current by [pollEvents]. */
    val props: StateFlow<Map<Int, Int>> = _props.asStateFlow()

    private val _available = MutableStateFlow<Map<Int, List<Int>>>(emptyMap())

    /** For each setting, the codes the camera accepts right now (it changes with the mode dial and the lens). */
    val available: StateFlow<Map<Int, List<Int>>> = _available.asStateFlow()

    override var model: String = ""
        private set
    var deviceInfo: PtpIp.DeviceInfo? = null
        private set
    override var liveViewOn: Boolean = false
        private set
    override val batteryPercent: Int? get() = _props.value[Eos.PROP_BATTERY_LEVEL]?.let(EosValues::batteryPercent)

    /** Opens the session and remote mode. Throws if the camera refuses a step. */
    fun open() {
        val info = client.operation(PtpIp.OP_GET_DEVICE_INFO)
        PtpIp.parseDeviceInfo(info.data)?.let {
            deviceInfo = it
            model = it.model
            log("device ops (${it.operations.size}): " + it.operations.filter { op -> op >= 0x9000 || op in 0x1004..0x100C }.joinToString(" ") { op -> "%04x".format(op) })
        }
        require(client.operation(PtpIp.OP_OPEN_SESSION, SESSION_ID).ok) { "the camera refused to open a session" }
        require(client.operation(Eos.OP_SET_REMOTE_MODE, 5).ok) { "the camera refused remote mode" }
        require(client.operation(Eos.OP_SET_EVENT_MODE, 1).ok) { "the camera refused event mode" }
        pollEvents()
        log("camera session open: $model, ${_props.value.size} settings")
    }

    /** New files the camera has told about, and how often it was asked in vain what they are: while it writes a shot to the card, it refuses. */
    private val announced = LinkedHashMap<EosEvent.ObjectAdded, Int>()

    /** Asks what changed since last time and updates [props]/[available]. New photos come out of [poll]. */
    fun pollEvents() {
        val reply = client.operation(Eos.OP_GET_EVENT)
        if (!reply.ok) return
        for (event in EosEvents.parse(reply.data)) {
            when (event) {
                is EosEvent.PropChanged -> _props.value = _props.value + (event.prop to event.value)
                is EosEvent.AvailList -> _available.value = _available.value + (event.prop to event.values)
                is EosEvent.ObjectAdded -> announced.putIfAbsent(event, 0)
                is EosEvent.Other -> Unit
            }
        }
    }

    override fun poll(): List<CameraMediaItem> {
        pollEvents()
        val described = ArrayList<CameraMediaItem>()
        for ((event, tries) in announced.toList()) {
            val item = getObjectInfo(event.handle, event.sizeBytes)
            if (item != null && item.isMedia) described += item
            if (item != null || tries + 1 >= MOST_QUESTIONS) announced.remove(event) else announced[event] = tries + 1
        }
        return described
    }

    /** Fetches metadata for a single object handle via standard PTP GetObjectInfo (0x1008). */
    fun getObjectInfo(handle: Int, fallbackSizeBytes: Long = 0L): CameraMediaItem? {
        val reply = client.operation(EosFiles.OP_GET_OBJECT_INFO, handle)
        if (!reply.ok || reply.data.isEmpty()) return null
        return EosFiles.parseObjectInfo(handle, reply.data, fallbackSizeBytes)
    }

    fun setProp(prop: Int, value: Int): Boolean {
        if (prop != Eos.PROP_CLOCK && prop != Eos.PROP_EVF_OUTPUT) {
            enterRemoteShooting()
        }
        val reply = client.operationOut(Eos.OP_SET_PROP, Eos.setPropPayload(prop, value))
        log("set 0x%04x = 0x%x -> 0x%04x (%s)".format(prop, value, reply.code, if (reply.ok) "ok" else "refused"))
        return reply.ok
    }

    /** Sets the camera's clock. The camera shows local time using the time zone it already has, so only UTC seconds are sent. */
    override fun setClock(epochSeconds: Long): Boolean = setProp(Eos.PROP_CLOCK, epochSeconds.toInt())

    /**
     * Takes a photo the way EOS Utility does: press (2), hold while the camera exposes, release (1). The photo stays on the camera's card
     * unless the capture destination was switched to the PC.
     */
    override fun shoot(): Boolean = shoot(holdMs = 800)

    fun shoot(holdMs: Long): Boolean {
        enterRemoteShooting()
        // libgphoto2's way (press 3, release 3) is the one the R6 Mark II accepted in live view; EOS Utility's (2, 1) answered "device busy" there
        for ((press, release) in listOf(3 to 3, 2 to 1)) {
            val on = client.operation(Eos.OP_REMOTE_RELEASE_ON, press, 0)
            log("shutter press($press) -> 0x%04x".format(on.code))
            if (!on.ok) continue
            Thread.sleep(holdMs)
            val off = client.operation(Eos.OP_REMOTE_RELEASE_OFF, release)
            log("shutter release($release) -> 0x%04x".format(off.code))
            return off.ok
        }
        return false
    }

    private var remoteShooting = false

    /**
     * Switches the camera from transfer mode (remote mode 5) into full remote shooting mode (remote mode 1)
     * so shooting properties (Av, Tv, ISO, EV, WB, Drive, AF, etc.), zoom, and shutter release are accepted.
     */
    fun enterRemoteShooting() {
        if (remoteShooting) return
        val r1 = client.operation(Eos.OP_SET_REMOTE_MODE, 1)
        log("remote shooting mode(1) -> 0x%04x".format(r1.code))
        for (p in 1..2) log("0x9189($p) -> 0x%04x".format(client.operation(0x9189, p).code))
        remoteShooting = true
        // Refresh properties & available lists now that remote shooting mode is active
        pollEvents()
    }

    override fun startLiveView(): Boolean {
        enterRemoteShooting()
        liveViewOn = setProp(Eos.PROP_EVF_OUTPUT, Eos.EVF_PC_AND_CAMERA)
        return liveViewOn
    }

    override fun stopLiveView() {
        if (liveViewOn) setProp(Eos.PROP_EVF_OUTPUT, Eos.EVF_OFF)
        liveViewOn = false
    }

    /** One live view picture as JPEG bytes, or null when the camera has none ready yet. */
    fun liveViewFrame(): ByteArray? {
        val reply = client.operation(Eos.OP_GET_VIEWFINDER, 0x200000, 0, 0)
        return if (reply.ok) LiveView.jpegOf(reply.data) else null
    }

    /** One parsed Live View frame with JPEG, coordinate grid (e.g. 6000x4000), and luma histogram. */
    fun liveViewFrameData(): LiveViewFrame? {
        val reply = client.operation(Eos.OP_GET_VIEWFINDER, 0x200000, 0, 0)
        return if (reply.ok && reply.data.isNotEmpty()) LiveView.parseFrame(reply.data) else null
    }

    /** Raw 0x9153 viewfinder reply bytes (includes TLV metadata + JPEG). */
    fun liveViewRaw(): ByteArray? {
        val reply = client.operation(Eos.OP_GET_VIEWFINDER, 0x200000, 0, 0)
        return if (reply.ok && reply.data.isNotEmpty()) reply.data else null
    }

    /** Executes an arbitrary read-only/AF PTP operation and returns its response code (for probing). */
    fun rawOp(code: Int, vararg params: Int): Int = client.operation(code, *params).code

    /** 1, 5 or 10 (times magnification). */
    fun zoom(level: Int): Boolean {
        enterRemoteShooting()
        val reply = client.operation(Eos.OP_ZOOM, level)
        log("zoom($level) -> 0x%04x".format(reply.code))
        return reply.ok
    }

    /** Pans the magnified Live View box to ([x], [y]) in the camera's coordinate space. */
    fun setZoomPosition(x: Int, y: Int): Boolean {
        val reply = client.operation(Eos.OP_ZOOM_POSITION, x, y)
        log("zoomPos($x,$y) -> 0x%04x".format(reply.code))
        return reply.ok
    }

    /** Sets Touch AF position to ([x], [y]) in the camera's Live View coordinate space and triggers AF. */
    fun touchAf(x: Int, y: Int): Boolean {
        val posReply = client.operation(Eos.OP_TOUCH_AF_POSITION, 3, x, y)
        val afReply = client.operation(Eos.OP_DO_AF)
        log("touchAf($x,$y) pos=0x%04x doAf=0x%04x".format(posReply.code, afReply.code))
        return posReply.ok || afReply.ok
    }

    /** Triggers autofocus (equivalent to AF-ON / half-press). */
    fun doAf(): Boolean {
        val reply = client.operation(Eos.OP_DO_AF)
        log("doAf -> 0x%04x".format(reply.code))
        return reply.ok
    }

    /** Cancels an active autofocus operation. */
    fun cancelAf(): Boolean {
        val reply = client.operation(Eos.OP_AF_CANCEL)
        log("cancelAf -> 0x%04x".format(reply.code))
        return reply.ok
    }

    /** Manually drives lens focus near/far (see [Eos.LENS_NEAR_1]..[Eos.LENS_FAR_3]). */
    fun driveLens(step: Int): Boolean {
        enterRemoteShooting()
        val reply = client.operation(Eos.OP_DRIVE_LENS, step)
        log("driveLens(0x%04x) -> 0x%04x".format(step, reply.code))
        return reply.ok
    }

    /** Lists the memory cards currently inserted in the camera (for example SD1 and SD2). */
    override fun listStorages(): List<CameraStorage> {
        val idsReply = client.operation(EosFiles.OP_GET_STORAGE_IDS)
        if (!idsReply.ok) return emptyList()
        return EosFiles.parseStorageIds(idsReply.data).mapNotNull { id ->
            val info = client.operation(EosFiles.OP_EOS_GET_STORAGE_INFO, id)
            if (info.ok) EosFiles.parseStorageInfo(id, info.data) else null
        }
    }

    /** Lists all photos and videos on [storageId] in a single bulk PTP call, newest first. */
    override fun readMedia(storageId: Int): List<CameraMediaItem>? {
        val reply = client.operation(EosFiles.OP_EOS_GET_OBJECT_INFO_EX_64_LFN, storageId, 0, 0x200000)
        if (!reply.ok) return null
        return EosFiles.parseObjectListEx64(reply.data)
            .filter { it.isMedia }
            .sortedWith(compareByDescending<CameraMediaItem> { it.epochSeconds }.thenByDescending { it.handle })
    }

    /** Fetches the camera's JPEG thumbnail for [handle]. Null when unavailable. */
    fun getThumbnail(handle: Int): ByteArray? {
        val ex = client.operation(EosFiles.OP_EOS_GET_THUMB_EX, handle, 0x32000)
        val bytes = if (ex.ok && ex.data.isNotEmpty()) ex.data else {
            val std = client.operation(EosFiles.OP_GET_THUMB, handle)
            if (std.ok && std.data.isNotEmpty()) std.data else return null.also { refused("the thumbnail of 0x%x".format(handle), ex.code) }
        }
        return LiveView.jpegOf(bytes) ?: bytes
    }

    private val refusals = HashSet<String>()

    /** Notes that the camera refused something, but the same thing only once: it is asked for again and again. */
    private fun refused(what: String, code: Int) {
        val line = "the camera refused $what: 0x%04x".format(code)
        if (refusals.add(line)) log(line)
    }

    override fun thumbnail(item: CameraMediaItem): ByteArray? = getThumbnail(item.handle)

    override fun download(item: CameraMediaItem, output: java.io.OutputStream, keepGoing: () -> Boolean, onProgress: (Long, Long) -> Unit): Boolean =
        downloadObject(item.handle, item.sizeBytes, output, keepGoing, onProgress)

    override fun read(item: CameraMediaItem, offset: Long, count: Int): ByteArray? {
        val reply = client.operation(EosFiles.OP_EOS_GET_PARTIAL_OBJECT_EX_64, item.handle, offset.toInt(), count, (offset ushr 32).toInt(), 0)
        if (!reply.ok) return null.also { refused("a part of ${item.filename}", reply.code) }
        return reply.data
    }

    override fun delete(item: CameraMediaItem): Boolean = deleteObject(item.handle)

    /**
     * Streams a full photo/RAW/video from the camera into [output] in 2 MB chunks via EOS_GetPartialObjectEx64 (0x9174).
     * Reports progress as `(bytesWritten, totalBytes)` and returns true if the full [sizeBytes] transferred cleanly.
     */
    fun downloadObject(
        handle: Int,
        sizeBytes: Long,
        output: java.io.OutputStream,
        keepGoing: () -> Boolean = { true },
        onProgress: (Long, Long) -> Unit = { _, _ -> },
    ): Boolean {
        val chunkSize = 0x200000 // 2 MB, matching EOS Utility
        var offset = 0L
        while (offset < sizeBytes) {
            if (!keepGoing()) return false
            val want = minOf(chunkSize.toLong(), sizeBytes - offset).toInt()
            val offLow = (offset and 0xFFFF_FFFFL).toInt()
            val offHigh = (offset ushr 32).toInt()
            var chunkReceived = 0L
            // EOS Utility capture on R6 II: 0x9174(handle, offsetLow, maxBytes, offsetHigh, 0)
            val reply = client.operationToStream(
                EosFiles.OP_EOS_GET_PARTIAL_OBJECT_EX_64,
                output,
                onBytes = { got ->
                    chunkReceived = got
                    onProgress(offset + got, sizeBytes)
                },
                handle,
                offLow,
                want,
                offHigh,
                0,
            )
            if (!reply.ok) {
                log("download 0x%x @ %d failed: 0x%04x".format(handle, offset, reply.code))
                return false
            }
            if (chunkReceived <= 0L) break
            offset += chunkReceived
        }
        return offset >= sizeBytes
    }

    /** Deletes an object from the camera card (used only when the user explicitly requests it). */
    fun deleteObject(handle: Int): Boolean = client.operation(EosFiles.OP_EOS_DELETE_OBJECT, handle).ok

    /** Read-only probe of storage IDs and object listing ops seen in EOS Utility captures (for building the Photos tab). */
    fun probeStorage(out: (String) -> Unit) {
        val idsReply = client.operation(0x1004) // GetStorageIDs
        out("GetStorageIDs(0x1004) -> 0x%04x, ${idsReply.data.size}B hex=${com.naryzach.camlink.data.Hex.encode(idsReply.data.take(32).toByteArray())}".format(idsReply.code))
        for (sid in listOf(0x10001, 0x20001)) {
            val sinfo = client.operation(0x9102, sid) // EOS_GetStorageInfo
            out("GetStorageInfo(0x%x) -> 0x%04x, ${sinfo.data.size}B".format(sid, sinfo.code))
            if (sinfo.ok) {
                val list73 = client.operation(0x9173, sid, 0, 0x200000)
                out("0x9173(0x%x,0,2M) -> 0x%04x, ${list73.data.size}B head=${com.naryzach.camlink.data.Hex.encode(list73.data.take(64).toByteArray())}".format(sid, list73.code))
                val handles = client.operation(0x1007, sid, 0, 0) // standard PTP GetObjectHandles
                out("GetObjectHandles(0x1007,0x%x) -> 0x%04x, ${handles.data.size}B".format(sid, handles.code))
            }
        }
    }

    override fun close() {
        runCatching { stopLiveView() }
        runCatching { client.operation(Eos.OP_SET_EVENT_MODE, 0) }
        runCatching { client.operation(Eos.OP_SET_REMOTE_MODE, 0) }
        runCatching { client.operation(PtpIp.OP_CLOSE_SESSION) }
        client.close()
    }

    private companion object {
        const val SESSION_ID = 0x41

        /** How often the camera is asked about a new file. In Live View, where that is most often, this takes 12 seconds. */
        const val MOST_QUESTIONS = 40
    }
}
