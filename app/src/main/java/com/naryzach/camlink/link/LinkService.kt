package com.naryzach.camlink.link

import android.Manifest
import android.app.Service
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.location.Location
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.VibratorManager
import android.widget.Toast
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.naryzach.camlink.ble.AndroidGatt
import com.naryzach.camlink.ble.BondHelper
import com.naryzach.camlink.ble.bluetoothEnabled
import com.naryzach.camlink.camera.CameraBrand
import kotlinx.coroutines.flow.mapNotNull
import com.naryzach.camlink.data.Hex
import com.naryzach.camlink.canon.CameraPower
import com.naryzach.camlink.canon.CameraAdvert
import com.naryzach.camlink.ble.cameraAdvertisements
import com.naryzach.camlink.canon.CanonSession
import com.naryzach.camlink.canon.WifiHandoff
import com.naryzach.camlink.data.CameraPrefs
import com.naryzach.camlink.data.KnownWifi
import com.naryzach.camlink.data.SavedCamera
import com.naryzach.camlink.gopro.GoProAdvert
import com.naryzach.camlink.gopro.GoProSession
import com.naryzach.camlink.sync.BackupController
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.sample
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.time.ZonedDateTime
import kotlin.math.min

/**
 * The always-on part: keeps a Bluetooth link to the paired camera and, while the camera wants location (Canon only), sends the phone's position.
 * GPS is on only while the camera is connected and has asked for it, so a camera that is switched off costs almost nothing.
 */
class LinkService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var work: Job? = null
    private lateinit var notifier: LinkNotification
    private lateinit var feed: LocationFeed

    /** The phone's connection to the camera's own Wi-Fi network while the live view or a transfer needs it. */
    private var cameraNetwork: CameraNetwork? = null
    private val wifiMutex = Mutex()

    /** Switches the camera's own Wi-Fi off, over the Bluetooth link that is up, if one is. */
    @Volatile
    private var cameraWifiOff: (suspend () -> Any?)? = null

    override fun onBind(intent: Intent?): IBinder? = null

    /**
     * Camera Connect's whole Wi-Fi hand-off, with nothing typed: ask the camera (over Bluetooth) for its network name and password, tell it to start
     * the network, join as soon as the AP begins beaconing, and send camera traffic over that network.
     */
    private suspend fun acquireCameraWifi(
        session: CanonSession,
        forceWpa2: Boolean = false,
        /** Whether whoever asked still waits for it. */
        wanted: () -> Boolean = { true },
        onStatus: (String) -> Unit = {},
    ): WifiHandoffResult = intoCameraNetwork {
        onStatus("Waiting for Bluetooth camera link…")
        val ready = kotlinx.coroutines.withTimeoutOrNull(8_000) {
            session.stage.first { it == CanonSession.Stage.Paired || it == CanonSession.Stage.LocationOn }
        } ?: return WifiHandoffResult.Failed("Camera Bluetooth session did not finish connecting in time.")

        val ap = session.wifi.lastAccessPoint?.takeIf { it.hasCredentials } ?: session.wifi.requestAccessPoint()
        if (ap == null || !ap.hasCredentials) {
            return WifiHandoffResult.Failed("Camera gave no Wi-Fi credentials over Bluetooth.")
        }
        val wifiManager = applicationContext.getSystemService(android.net.wifi.WifiManager::class.java)
        val phoneWpa3 = runCatching { wifiManager?.isWpa3SaeSupported == true }.getOrDefault(false)
        val useWpa3 = !forceWpa2 && phoneWpa3 && (com.naryzach.camlink.canon.CanonProtocol.WIFI_SECURITY_WPA3 in ap.securityTypes)
        if (LinkBus.quiet.value && agreed(ap.ssid, ap.bssid, useWpa3) == null) return needsUser(ap.ssid)

        val tStart = System.currentTimeMillis()
        onStatus("Waking camera Wi-Fi…")
        // plain 01 starts the camera's default (WPA3 on R6 II); 04 09 00 00 00 explicitly asks for security type 9 (WPA2-PSK)
        val started = startCameraWifi(session, ap.bssid, wpa2 = !useWpa3, wanted, onStatus)
        LinkBus.log("wifi handoff: start (${if (useWpa3) "WPA3" else "WPA2"}) -> $started (${System.currentTimeMillis() - tStart}ms)")
        when (started) {
            // Start scanning slightly early; if Android's first scan finishes before the AP starts beaconing, retry once
            WifiHandoff.StartResult.Ready -> delay(minOf(ap.waitMs.toLong(), 2_200L).coerceAtLeast(1_500L))
            WifiHandoff.StartResult.StillOn -> Unit
            WifiHandoff.StartResult.NoAnswer -> return WifiHandoffResult.Failed("Camera did not answer the Wi-Fi start request.")
            is WifiHandoff.StartResult.Refused -> return if (started.subCode == WifiHandoff.BUSY) {
                WifiHandoffResult.Failed(
                    "The camera is still using its Wi-Fi itself, for example to send photos to image.canon, or a menu is open on it. Try again in a minute.",
                    tried = true,
                )
            } else {
                WifiHandoffResult.Failed("Camera refused to start Wi-Fi (code ${started.subCode}). Make sure the camera is on the shooting screen.")
            }
        }
        if (!wanted()) return noLongerNeeded(null, session.wifi::stop)
        VpnPause.awaitGone(this)
        val sight = lookFor(ap.ssid, ap.bssid, onStatus)
        if (LinkBus.quiet.value && (sight.isNotThere || sight.isWeak)) return outOfReach(ap.ssid, sight, session.wifi::stop)
        val result = joinNetwork(ap.ssid, ap.password, ap.bssid, useWpa3, sight, wanted, onStatus)
        if (result !is WifiHandoffResult.Joined) {
            session.wifi.stop()
            return result
        }
        val joined = result.network
        if (!wanted()) return noLongerNeeded(joined, session.wifi::stop)
        cameraNetwork = joined
        val bound = joined.bindProcess()
        LinkBus.log("wifi handoff: joined ${ap.ssid}, camera at ${joined.host}, bound=$bound (total ${System.currentTimeMillis() - tStart}ms)")
        return result
    }

    /** Has the camera switch its network on, or finds it still on from the last time. Waits while the camera uses its Wi-Fi itself. */
    private suspend fun startCameraWifi(
        session: CanonSession,
        bssid: String,
        wpa2: Boolean,
        wanted: () -> Boolean = { true },
        onStatus: (String) -> Unit = {},
    ): WifiHandoff.StartResult {
        var busySince = 0L
        return session.wifi.startWhenFree(wpa2, wanted = wanted, onTheAir = { CameraWifi.seen(this, bssid, busySince) }) { waited ->
            if (waited == 0L) {
                busySince = SystemClock.elapsedRealtime()
                LinkBus.log("wifi handoff: the camera's Wi-Fi is busy; looking for its network and asking again")
            }
            if (waited % 10_500 == 0L) CameraWifi.look(this)
            onStatus(
                if (waited < 7_000) "The camera's Wi-Fi is busy. Trying again…"
                else "The camera is using its Wi-Fi itself, for example to send photos to image.canon. Waiting until it is free…",
            )
        }
    }

    /** Android has to have seen the camera's network before it is asked to join it for the first time (see [CameraWifi.find]). */
    private suspend fun lookFor(ssid: String, bssid: String?, onStatus: (String) -> Unit): Sight {
        onStatus("Looking for the camera's Wi-Fi…")
        val began = SystemClock.elapsedRealtime()
        return CameraWifi.find(this, ssid, bssid, if (LinkBus.quiet.value) QUIET_LOOK_MS else LOOK_MS, maxAgeMs = SEEN_BEFORE_MS)
            .also { LinkBus.log("wifi handoff: '$ssid' $it after ${SystemClock.elapsedRealtime() - began} ms") }
    }

    /**
     * What is known about this network if Android lets the phone into it without asking. A question that comes up while nobody has asked for anything
     * would only be in the way, and stay without an answer.
     */
    private fun agreed(ssid: String, bssid: String?, wpa3: Boolean): KnownWifi? =
        CameraPrefs.current.run { agreedWifi[camera?.address] }?.takeIf { it.isThis(ssid, bssid, wpa3) }

    /** Forgets that the user has agreed: it was to a network that the camera had before, or Android has forgotten it. The backup then waits for them. */
    private fun needsUser(ssid: String): WifiHandoffResult.Failed {
        LinkBus.log("wifi handoff: Android would ask about '$ssid', and nobody is there to answer")
        CameraPrefs.update { it.copy(agreedWifi = it.agreedWifi - it.camera?.address.orEmpty()) }
        return WifiHandoffResult.Failed(couldNotJoin(ssid), tried = true)
    }

    /** Joins the network that the camera has switched on, and remembers that Android lets the phone in from now on. */
    private suspend fun joinNetwork(
        ssid: String,
        password: String,
        bssid: String?,
        wpa3: Boolean,
        seen: Sight,
        wanted: () -> Boolean,
        onStatus: (String) -> Unit,
    ): WifiHandoffResult {
        val quiet = LinkBus.quiet.value
        fun log(line: String) = LinkBus.log("wifi handoff: $line")
        onStatus(if (quiet) "Joining $ssid…" else "Joining $ssid. If Android asks, agree to it.")
        var sight = seen
        var last: Join.Failed? = null
        val joined = joinPatiently(
            patienceMs = JOIN_MS,
            clock = SystemClock::elapsedRealtime,
            wanted = wanted,
            again = { failed ->
                onStatus(if (failed.missed) "Android has missed your answer. Please agree once more." else "The phone did not get into the camera's Wi-Fi. Trying again…")
                delay(1_500)
                sight = CameraWifi.find(this, ssid, bssid, if (quiet) QUIET_LOOK_MS else LOOK_MS)
                if (sight.bssid == null) log("after that '$ssid' $sight")
                !sight.isNotThere
            },
        ) { left ->
            CameraWifi.join(applicationContext, ssid, password, timeoutMs = left.toInt(), log = ::log, bssid = bssid, wpa3First = wpa3, fallbackToWpa2 = false)
                .also { last = it as? Join.Failed }
        }
        if (joined != null) {
            if (!bssid.isNullOrBlank()) CameraPrefs.update { s -> s.copy(agreedWifi = s.agreedWifi + (s.camera?.address.orEmpty() to KnownWifi(ssid, bssid, wpa3))) }
            return WifiHandoffResult.Joined(joined)
        }
        val unanswered = last?.unanswered == true
        // Android would have said something about a network that is there, unless it was waiting for an answer
        if (quiet && unanswered && sight.bssid != null) return needsUser(ssid)
        // whoever has said no, or nothing for so long, does not want to be asked again right away
        return WifiHandoffResult.Failed(if (sight.isWeak) TOO_WEAK else couldNotJoin(ssid), tried = unanswered || last?.final == true)
    }

    /** What joining the camera's network takes whatever the make. [join] sets [cameraNetwork] when it has worked. */
    private suspend inline fun intoCameraNetwork(join: () -> WifiHandoffResult): WifiHandoffResult = wifiMutex.withLock {
        cameraNetwork?.let { existing ->
            existing.bindProcess()
            return WifiHandoffResult.Joined(existing)
        }
        VpnPause.begin(this)
        try {
            return join()
        } finally {
            if (cameraNetwork == null) VpnPause.end(this)
        }
    }

    /** A camera that is switched off goes back to its rest when it thinks that nobody needs it anymore. Then it has to be woken up again. */
    private fun hungUp() = WifiHandoffResult.Failed("The Bluetooth link to the camera dropped.", hungUp = true)

    private fun couldNotJoin(ssid: String): String = when {
        !LinkBus.quiet.value -> "Phone could not join $ssid. Try again, and agree when Android asks."
        CameraPrefs.current.run { camera?.address in agreedWifi } -> "The phone did not get into the camera's Wi-Fi."
        else -> "Android has to ask you about the camera's Wi-Fi. Tap \"Get new photos now\" on the Sync page once, and agree."
    }

    /** Trying anyway would keep the camera awake, and the phone out of its own Wi-Fi, for nothing. */
    private suspend fun outOfReach(ssid: String, sight: Sight, switchOff: suspend () -> Any?): WifiHandoffResult {
        LinkBus.log("wifi handoff: '$ssid' $sight, so CamLink leaves it at that, stop=${switchOff()}")
        return WifiHandoffResult.Failed(if (sight.isWeak) TOO_WEAK else "The phone did not find the camera's Wi-Fi.")
    }

    /** GoPro's hand-off: read the network's name and password, have the camera switch it on, and join. */
    private suspend fun acquireGoProWifi(session: GoProSession, wanted: () -> Boolean, onStatus: (String) -> Unit): WifiHandoffResult = intoCameraNetwork {
        onStatus("Waiting for Bluetooth camera link…")
        withTimeoutOrNull(GOPRO_READY_MS) { session.stage.first { it == GoProSession.Stage.Ready } }
            ?: return WifiHandoffResult.Failed("The GoPro did not finish connecting over Bluetooth in time.")
        onStatus("Waking camera Wi-Fi…")
        val ap = session.startWifi() ?: return WifiHandoffResult.Failed("The GoPro did not switch its Wi-Fi on. Close any open menu on the camera and try again.")
        if (!wanted()) return noLongerNeeded(null, session::stopWifi)
        VpnPause.awaitGone(this)
        // Android remembers that the user has agreed only for a hardware address, and the camera does not tell its own
        val sight = lookFor(ap.ssid, null, onStatus)
        val known = agreed(ap.ssid, sight.bssid, wpa3 = false)
        if (LinkBus.quiet.value) {
            if (sight.isNotThere || sight.isWeak) return outOfReach(ap.ssid, sight, session::stopWifi)
            if (known == null) {
                session.stopWifi()
                return needsUser(ap.ssid)
            }
        }
        val started = System.currentTimeMillis()
        val result = joinNetwork(ap.ssid, ap.password, sight.bssid ?: known?.bssid, wpa3 = false, sight, wanted, onStatus)
        if (result !is WifiHandoffResult.Joined) {
            session.stopWifi()
            return result
        }
        val joined = result.network
        if (!wanted()) return noLongerNeeded(joined, session::stopWifi)
        cameraNetwork = joined
        LinkBus.log("wifi handoff: joined ${ap.ssid}, bound=${joined.bindProcess()} (${System.currentTimeMillis() - started}ms)")
        return result
    }

    /**
     * The end of a hand-off whose screen was closed in the meantime. Nobody would leave the camera's network later, so that happens right away. The
     * R6 Mark II may leave its network on for a while nevertheless; [startCameraWifi] finds it if the screen is opened again.
     */
    private suspend fun noLongerNeeded(joined: CameraNetwork?, switchOff: suspend () -> Any?): WifiHandoffResult {
        joined?.close()
        LinkBus.log("wifi handoff: nobody needs it anymore, stop=${switchOff()}")
        return WifiHandoffResult.Failed("No longer needed.")
    }

    private suspend fun releaseCameraWifi(switchOff: (suspend () -> Any?)?) = wifiMutex.withLock {
        cameraNetwork?.close()
        cameraNetwork = null
        VpnPause.end(this)
        val stopped = switchOff?.invoke()
        LinkBus.log("wifi handoff: released network, stop=$stopped")
    }

    private suspend fun joinCameraNetwork(
        session: CanonSession,
        forceWpa2: Boolean = false,
        probeLive: Boolean = false,
        probePhotos: Boolean = false,
        probeProps: Boolean = false,
        probeControls: Boolean = false,
    ) {
        val result = acquireCameraWifi(session, forceWpa2 = forceWpa2)
        if (result !is WifiHandoffResult.Joined) {
            LinkBus.log("join: ${(result as WifiHandoffResult.Failed).reason}")
            return
        }
        val joined = result.network
        kotlinx.coroutines.withContext(Dispatchers.IO) {
            val guidHex = CameraPrefs.current.eosGuid
            val fallback = if (guidHex.length == 32) com.naryzach.camlink.data.Hex.decode(guidHex) else ByteArray(16) { (it + 1).toByte() }
            when (val res = com.naryzach.camlink.eos.EosConnector.connectOverNetwork(applicationContext, joined.network, joined.host, fallback, log = { LinkBus.log("join: $it") })) {
                is com.naryzach.camlink.eos.EosConnector.Result.Connected -> {
                    val cam = res.camera
                    LinkBus.log("join: EOS session OPEN! model=${cam.model}, props=${cam.props.value.size}")
                    if (probeLive) {
                        val clk = cam.setClock(System.currentTimeMillis() / 1000)
                        LinkBus.log("liveprobe: clock=$clk")
                        val lv = cam.startLiveView()
                        LinkBus.log("liveprobe: startLiveView=$lv")
                        var gotFrame = 0
                        for (i in 1..15) {
                            delay(150)
                            val jpg = cam.liveViewFrame()
                            if (jpg != null) {
                                gotFrame = jpg.size
                                LinkBus.log("liveprobe: frame #$i = ${jpg.size} bytes")
                                break
                            }
                        }
                        if (gotFrame == 0) LinkBus.log("liveprobe: no frame in 15 tries")
                        cam.stopLiveView()
                        // Inspect storage & object listing opcodes safely (read-only PTP queries)
                        cam.probeStorage { LinkBus.log("liveprobe: $it") }
                    }
                    if (probePhotos) {
                        val cards = cam.listStorages()
                        LinkBus.log("photoprobe: cards=" + cards.joinToString { "${it.label}(0x%x)".format(it.id) })
                        val firstCard = cards.firstOrNull()
                        if (firstCard != null) {
                            val t0 = System.currentTimeMillis()
                            val media = cam.listMedia(firstCard.id)
                            val ms = System.currentTimeMillis() - t0
                            LinkBus.log("photoprobe: ${firstCard.label} has ${media.size} media items (listed in ${ms}ms); top3=" +
                                media.take(3).joinToString { "${it.filename}(${it.kind.badge},${it.sizeBytes}B)" })
                            val sample = media.firstOrNull { it.kind == com.naryzach.camlink.eos.MediaKind.Raw } ?: media.firstOrNull()
                            if (sample != null) {
                                val thumb = cam.getThumbnail(sample.handle)
                                LinkBus.log("photoprobe: thumb ${sample.filename} = ${thumb?.size ?: 0}B")
                                val tmpDir = java.io.File(applicationContext.cacheDir, "probe_dl").apply { mkdirs() }
                                val tmpFile = java.io.File(tmpDir, sample.filename)
                                val dlT0 = System.currentTimeMillis()
                                val ok = java.io.FileOutputStream(tmpFile).use { fos ->
                                    cam.downloadObject(sample.handle, sample.sizeBytes, fos)
                                }
                                val dlMs = System.currentTimeMillis() - dlT0
                                val mbps = if (dlMs > 0) (tmpFile.length() * 8.0 / (dlMs * 1000.0)) else 0.0
                                LinkBus.log("photoprobe: download ${sample.filename} ok=$ok bytes=${tmpFile.length()}/${sample.sizeBytes} in ${dlMs}ms (%.1f Mbps)".format(mbps))
                                if (ok && sample.kind == com.naryzach.camlink.eos.MediaKind.Raw) {
                                    val jpgFile = java.io.File(tmpDir, sample.filename.substringBeforeLast('.') + ".JPG")
                                    val exT0 = System.currentTimeMillis()
                                    val exOk = java.io.FileOutputStream(jpgFile).use { com.naryzach.camlink.media.Cr3Extractor.extractJpeg(tmpFile, it) }
                                    val exMs = System.currentTimeMillis() - exT0
                                    val opts = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
                                    if (exOk) android.graphics.BitmapFactory.decodeFile(jpgFile.absolutePath, opts)
                                    LinkBus.log("photoprobe: CR3->JPEG ok=$exOk size=${jpgFile.length()}B dims=${opts.outWidth}x${opts.outHeight} in ${exMs}ms")
                                    val saved = if (exOk) {
                                        com.naryzach.camlink.data.PhotoStore.saveToGallery(
                                            applicationContext, jpgFile, sample.filename, jpgFile.name, "image/jpeg", "JPG", sample.epochSeconds, thumb,
                                        )
                                    } else null
                                    LinkBus.log("photoprobe: saved to gallery uri=${saved?.contentUri}")
                                    jpgFile.delete()
                                } else if (ok) {
                                    val saved = com.naryzach.camlink.data.PhotoStore.saveToGallery(
                                        applicationContext, tmpFile, sample.filename, sample.filename, "image/jpeg", sample.kind.badge, sample.epochSeconds, thumb,
                                    )
                                    LinkBus.log("photoprobe: saved to gallery uri=${saved?.contentUri}")
                                }
                                tmpFile.delete()
                            }
                        }
                    }
                    if (probeProps) {
                        val sb = StringBuilder()
                        sb.appendLine("MODEL=${cam.model}")
                        cam.startLiveView()
                        delay(400)
                        cam.pollEvents()
                        val rawLv = cam.liveViewRaw()
                        sb.appendLine("LV_RAW_LEN=${rawLv?.size ?: 0}")
                        if (rawLv != null && rawLv.size >= 8) {
                            val b = java.nio.ByteBuffer.wrap(rawLv).order(java.nio.ByteOrder.LITTLE_ENDIAN)
                            var off = 0
                            while (off + 8 <= rawLv.size) {
                                val sz = b.getInt(off)
                                val tag = b.getInt(off + 4)
                                if (sz < 8 || off + sz > rawLv.size) break
                                if (tag == 1) {
                                    sb.appendLine("LV_TLV tag=0x01 sz=$sz (JPEG)")
                                } else {
                                    val ints = (off + 8 until minOf(off + sz, off + 48) step 4)
                                        .filter { it + 4 <= off + sz }
                                        .map { b.getInt(it) }
                                    sb.appendLine("LV_TLV tag=0x%02x sz=%d ints=%s".format(tag, sz, ints.joinToString(",") { "0x%x".format(it) }))
                                }
                                off += sz
                            }
                        }
                        // Dump all available lists & properties
                        val pMap = cam.props.value
                        val aMap = cam.available.value
                        sb.appendLine("PROPS_COUNT=${pMap.size} AVAIL_COUNT=${aMap.size}")
                        for (k in (pMap.keys + aMap.keys).sorted()) {
                            val v = pMap[k]
                            val av = aMap[k].orEmpty()
                            sb.appendLine(
                                "PROP 0x%04X val=%s avail[%d]=%s".format(
                                    k,
                                    v?.let { "0x%x".format(it) } ?: "-",
                                    av.size,
                                    av.joinToString(",") { "0x%x".format(it) },
                                ),
                            )
                        }
                        // Test TouchAfPosition(type=3, x=3000, y=2000), DoAf(0x9154), AfCancel(0x9160)
                        val rTouch3 = cam.rawOp(0x915B, 3, 3000, 2000)
                        val rTouch1 = cam.rawOp(0x915B, 1, 3000, 2000)
                        val rZoomPos = cam.rawOp(0x9159, 2500, 1500)
                        val rDoAf = cam.rawOp(0x9154)
                        delay(400)
                        val rAfCancel = cam.rawOp(0x9160)
                        val rHalfOn = cam.rawOp(0x9128, 1, 0)
                        delay(300)
                        val rHalfOff = cam.rawOp(0x9129, 1)
                        sb.appendLine(
                            "AF_PROBE touch3=0x%04x touch1=0x%04x zoomPos=0x%04x doAf=0x%04x afCancel=0x%04x halfOn=0x%04x halfOff=0x%04x"
                                .format(rTouch3, rTouch1, rZoomPos, rDoAf, rAfCancel, rHalfOn, rHalfOff),
                        )
                        cam.stopLiveView()
                        java.io.File(applicationContext.filesDir, "props_probe.txt").writeText(sb.toString())
                        LinkBus.log("propsprobe: wrote ${sb.length} chars to files/props_probe.txt")
                    }
                    if (probeControls) {
                        val lvOk = cam.startLiveView()
                        delay(400)
                        cam.pollEvents()
                        val props = cam.props.value
                        val avail = cam.available.value
                        val aeMode = props[com.naryzach.camlink.eos.Eos.PROP_AE_MODE]
                        LinkBus.log("ctrlprobe: startLiveView=$lvOk aeMode=0x%x".format(aeMode ?: -1))
                        // Safely test changing & immediately restoring ISO, Av, EV, WB, Drive, AF Method
                        for (prop in listOf(
                            com.naryzach.camlink.eos.Eos.PROP_AV,
                            com.naryzach.camlink.eos.Eos.PROP_TV,
                            com.naryzach.camlink.eos.Eos.PROP_ISO,
                            com.naryzach.camlink.eos.Eos.PROP_EXP_COMP,
                            com.naryzach.camlink.eos.Eos.PROP_WB,
                            com.naryzach.camlink.eos.Eos.PROP_DRIVE_MODE,
                            com.naryzach.camlink.eos.Eos.PROP_METERING,
                            com.naryzach.camlink.eos.Eos.PROP_AF_METHOD,
                        )) {
                            val cur = props[prop]
                            val opts = avail[prop].orEmpty()
                            val alt = opts.firstOrNull { it != cur }
                            if (cur != null && alt != null) {
                                val setOk = cam.setProp(prop, alt)
                                delay(150)
                                cam.pollEvents()
                                val after = cam.props.value[prop]
                                val restoreOk = cam.setProp(prop, cur)
                                delay(100)
                                cam.pollEvents()
                                LinkBus.log("ctrlprobe: prop 0x%04x cur=0x%x -> alt=0x%x setOk=%s after=0x%x restoreOk=%s".format(prop, cur, alt, setOk, after ?: -1, restoreOk))
                            } else {
                                LinkBus.log("ctrlprobe: prop 0x%04x cur=%s avail=%d (skip)".format(prop, cur?.let { "0x%x".format(it) } ?: "null", opts.size))
                            }
                        }
                        val z5 = cam.zoom(5)
                        delay(200)
                        val z1 = cam.zoom(1)
                        val dlN = cam.driveLens(com.naryzach.camlink.eos.Eos.LENS_NEAR_1)
                        val dlF = cam.driveLens(com.naryzach.camlink.eos.Eos.LENS_FAR_1)
                        LinkBus.log("ctrlprobe: zoom5=$z5 zoom1=$z1 driveNear=$dlN driveFar=$dlF")
                        cam.stopLiveView()
                    }
                    cam.close()
                }
                is com.naryzach.camlink.eos.EosConnector.Result.Failed -> LinkBus.log("join: ${res.reason}")
            }
        }
        releaseCameraWifi(session.wifi::stop)
    }

    override fun onCreate() {
        super.onCreate()
        notifier = LinkNotification(this)
        feed = LocationFeed(this)
        // Letting go of the camera's Wi-Fi has to work without a Bluetooth link too: it may have dropped or been paused in the meantime.
        // Left to the link, the request was lost and the next live view or transfer reused the dead network.
        scope.launch {
            LinkBus.commands.collect { if (it == CameraCommand.ReleaseWifi) launch { releaseCameraWifi(cameraWifiOff) } }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // "Turn off" in the notification: the service is already in the foreground, so just stop
        if (intent?.action == ACTION_STOP) {
            CameraPrefs.update { it.copy(keepOn = false) }
            stopSelf()
            return START_NOT_STICKY
        }
        // Android kills the app if a service started with startForegroundService does not call startForeground quickly: do it first
        if (!goForeground()) {
            stopSelf()
            return START_NOT_STICKY
        }
        when (intent?.action) {
            ACTION_PAUSE -> CameraPrefs.update { it.copy(paused = true) }
            ACTION_RESUME -> {
                // also the notification's "Wake": if we are waiting for a sleeping camera, the user wants it connected anyway
                LinkBus.wake()
                CameraPrefs.update { it.copy(paused = false) }
            }
            ACTION_SHOOT -> shootFromOutside()
            ACTION_STOP_BACKUP -> BackupController.stop()
        }
        val settings = CameraPrefs.current
        if (!settings.keepOn || settings.camera == null) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (work?.isActive != true) {
            work = scope.launch {
                // Paused = no Bluetooth link and no GPS at all, so the camera can sleep and the phone rests. Canceling [linkLoop] closes both.
                // Another camera chosen: the same, then on to the new one.
                CameraPrefs.settings.map { it.paused to it.camera?.address }.distinctUntilChanged().collectLatest { (paused, _) ->
                    if (paused) {
                        LinkBus.setPhase(Phase.Paused)
                        notifier.update(LinkBus.status.value)
                        // paused means off the camera altogether, its Wi-Fi included
                        if (cameraNetwork != null) releaseCameraWifi(null)
                    } else {
                        linkLoop()
                    }
                }
            }
            scope.launch { keepNotificationCurrent() }
        }
        return START_STICKY
    }

    /**
     * Waits, without connecting, until the camera says it is awake or the user asks to wake it. Connecting to a sleeping camera wakes it, so
     * reconnecting as soon as it hung up kept it from ever sleeping. Listening for its advertisement sends it nothing.
     * [settleMs] is how long "awake" must stand before it is believed (see [whenAwake]). False = Bluetooth went off, so look again.
     */
    private suspend fun waitForCameraAwake(camera: SavedCamera, settleMs: Long): Boolean {
        LinkBus.setPhase(Phase.Searching)
        var said: CameraPower? = null
        var unreadable = false
        val goPro = camera.brand == CameraBrand.GoPro
        val companyIds = if (goPro) GoProAdvert.COMPANY_IDS else listOf(CameraAdvert.COMPANY_ID)
        val states = applicationContext.cameraAdvertisements(camera.address, companyIds) { LinkBus.log(it) }.mapNotNull { advertisement ->
            val data = advertisement.data
            val power = if (goPro) GoProAdvert.parse(data)?.power else CameraAdvert.parse(data)?.power
            if (power == null) {
                if (!unreadable) LinkBus.log("heard the camera but could not read its state [${Hex.encode(data)}]")
                unreadable = true
            } else {
                LinkBus.heard(power, SystemClock.elapsedRealtime(), advertisement.signal)
            }
            if (!advertisement.current) return@mapNotNull null
            if (power != null && power != said) {
                said = power
                LinkBus.log("camera says it is ${power.words} [${Hex.encode(data)}] (${advertisement.signal} dBm)")
                when (power) {
                    // a GoPro that was switched off with its button is only asleep, and says so
                    CameraPower.AutoPowerOff -> LinkBus.setPhase(Phase.Asleep, if (goPro) "The GoPro is off or asleep. It connects by itself when you turn it on." else "")
                    CameraPower.SwitchedOff -> LinkBus.setPhase(Phase.SwitchedOff)
                    CameraPower.On -> LinkBus.setPhase(Phase.Searching)
                }
                notifier.update(LinkBus.status.value)
            }
            power
        }
        try {
            val why = merge(
                states.whenAwake(settleMs).map { "the camera says it is awake" },
                LinkBus.wakeRequests.map { if (LinkBus.quiet.value) "the backup wants to look for new photos" else "you asked for it" },
                applicationContext.bluetoothEnabled().filter { !it }.map { null },
            ).first()
            if (why != null) LinkBus.log("connecting: $why")
            return why != null
        } finally {
            LinkBus.stoppedListening()
        }
    }

    /** The widget's button and anything else that wants a photo without opening the app. */
    private fun shootFromOutside() {
        val status = LinkBus.status.value
        when {
            CameraPrefs.current.paused -> noLinkForShot("CamLink is paused")
            status.connected -> LinkBus.send(CameraCommand.TakePhoto)
            status.phase.resting -> {
                // wake the camera first, then take the shot as soon as it is ready
                LinkBus.log("shutter: waking the camera first")
                LinkBus.wake()
                val patience = if (CameraPrefs.current.camera?.brand == CameraBrand.GoPro) GOPRO_READY_MS else WAKE_FOR_SHOT_MS
                scope.launch {
                    val up = withTimeoutOrNull(patience) { LinkBus.status.first { it.connected } }
                    if (up != null) LinkBus.send(CameraCommand.TakePhoto) else noLinkForShot("Camera not connected")
                }
            }
            else -> noLinkForShot("Camera not connected")
        }
    }

    private fun noLinkForShot(message: String) {
        LinkBus.log("shutter: no link to the camera")
        shutterProblem(message)
    }

    /** The button may have been the widget's, with no app screen open to say it on. */
    private fun shutterProblem(message: String) {
        buzz()
        Handler(Looper.getMainLooper()).post { Toast.makeText(applicationContext, message, Toast.LENGTH_SHORT).show() }
    }

    override fun onDestroy() {
        cameraNetwork?.close()
        cameraNetwork = null
        VpnPause.end(this)
        scope.cancel()
        // "Pair again" is a message the user still has to see after the service has gone
        if (LinkBus.status.value.phase != Phase.NeedsRepair) LinkBus.setPhase(Phase.Off)
        super.onDestroy()
    }

    private fun goForeground(): Boolean {
        val notification = notifier.build(LinkBus.status.value)
        var types = 0
        if (has(Manifest.permission.BLUETOOTH_CONNECT)) types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
        val locationAllowed = has(Manifest.permission.ACCESS_FINE_LOCATION) || has(Manifest.permission.ACCESS_COARSE_LOCATION)
        if (locationAllowed) types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
        if (types == 0) {
            LinkBus.setPhase(Phase.NeedsPermission, "Allow Nearby devices in Setup.")
            return false
        }
        return try {
            ServiceCompat.startForeground(this, LinkNotification.ID, notification, types)
            true
        } catch (e: Exception) {
            // most likely: started from the background without "Allow all the time" location, so the location type is refused
            LinkBus.log("foreground start with location refused (${e.javaClass.simpleName}); retrying without it")
            val withoutLocation = types and ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION.inv()
            try {
                if (withoutLocation == 0) throw e
                ServiceCompat.startForeground(this, LinkNotification.ID, notification, withoutLocation)
                true
            } catch (again: Exception) {
                LinkBus.log("could not go foreground: ${again.javaClass.simpleName}")
                false
            }
        }
    }

    @OptIn(FlowPreview::class)
    private suspend fun keepNotificationCurrent() {
        LinkBus.status.sample(4_000).collect { notifier.update(it) }
    }

    private sealed interface Outcome {
        data object Dropped : Outcome
        data object CouldNotConnect : Outcome

        /** Android's own Bluetooth pairing with the camera failed. The first attempt often does (the camera drops the link), so retry before giving up. */
        data object BondFailed : Outcome
        data class NeedsRepair(val why: String) : Outcome
    }

    private suspend fun linkLoop() {
        var failures = 0
        var bondFailures = 0
        var settleMs = 0L
        while (currentCoroutineContext().isActive) {
            val camera = CameraPrefs.current.camera
            if (camera == null) {
                LinkBus.setPhase(Phase.NoCamera)
                stopSelf()
                return
            }
            val adapter = getSystemService(BluetoothManager::class.java)?.adapter
            if (adapter == null || !adapter.isEnabled) {
                LinkBus.setPhase(Phase.BluetoothOff)
                bluetoothEnabled().first { it }
                continue
            }
            if (!has(Manifest.permission.BLUETOOTH_CONNECT)) {
                LinkBus.setPhase(Phase.NeedsPermission, "Allow Nearby devices in Setup.")
                delay(3_000)
                continue
            }
            // A camera being paired is waiting for us in pairing mode. A paired one is left alone until it says it is awake.
            if (camera.paired) {
                if (!has(Manifest.permission.BLUETOOTH_SCAN)) {
                    LinkBus.setPhase(Phase.NeedsPermission, "Open CamLink so it can listen for whether the camera is awake.")
                    delay(3_000)
                    continue
                }
                if (!waitForCameraAwake(camera, settleMs)) continue
            }
            settleMs = 0L
            when (val outcome = serve(camera, adapter)) {
                Outcome.Dropped -> {
                    failures = 0
                    bondFailures = 0
                    // usually the camera hanging up because it fell asleep
                    settleMs = SETTLE_AFTER_HANGUP_MS
                    if (!camera.paired) delay(1_500)
                }
                Outcome.BondFailed -> {
                    bondFailures++
                    LinkBus.log("Bluetooth pairing failed ($bondFailures of $MAX_BOND_FAILURES)")
                    if (bondFailures >= MAX_BOND_FAILURES) {
                        LinkBus.setPhase(Phase.NeedsRepair, "Bluetooth pairing with the camera did not finish. Put the camera back in pairing mode and pair again.")
                        CameraPrefs.update { it.copy(keepOn = false) }
                        stopSelf()
                        return
                    }
                    delay(2_000)
                }
                Outcome.CouldNotConnect -> {
                    failures++
                    delay(min(30_000L, 2_000L * failures))
                }
                is Outcome.NeedsRepair -> {
                    LinkBus.log("needs pairing again: ${outcome.why}")
                    LinkBus.setPhase(Phase.NeedsRepair, outcome.why)
                    CameraPrefs.update { it.copy(keepOn = false) }
                    stopSelf()
                    return
                }
            }
        }
    }

    /** One connection to the camera, from the first connect attempt until the link drops. */
    private suspend fun serve(camera: SavedCamera, adapter: BluetoothAdapter): Outcome {
        val device = adapter.getRemoteDevice(camera.address)
        val gatt = AndroidGatt(applicationContext, device) { LinkBus.log(it) }
        try {
            LinkBus.setPhase(Phase.Searching)
            var up = gatt.connect(autoConnect = false, timeoutMs = DIRECT_CONNECT_MS)
            // Only a camera being paired is waited for with a pending connection: for a paired one that would wake it the next time it is
            // heard, asleep or not. Back to listening instead.
            while (!up && !camera.paired) {
                LinkBus.setPhase(Phase.Waiting)
                up = gatt.connect(autoConnect = true, timeoutMs = WAIT_SLICE_MS, interruptOn = LinkBus.nearby)
                if (!up) up = gatt.connect(autoConnect = false, timeoutMs = DIRECT_CONNECT_MS)
            }
            if (!up) return Outcome.CouldNotConnect

            LinkBus.setPhase(Phase.Connecting)
            if (!BondHelper.ensureBonded(applicationContext, device, BOND_TIMEOUT_MS)) return Outcome.BondFailed
            if (!gatt.discoverServices()) return Outcome.CouldNotConnect
            if (camera.brand == CameraBrand.GoPro) return serveGoPro(camera, gatt)

            val session = CanonSession(
                gatt, camera.identity(), alreadyPaired = camera.paired, log = { LinkBus.log(it) },
                initPath = CameraPrefs.current.initPath,
            )
            cameraWifiOff = session.wifi::stop
            var failure: CanonSession.Failure? = null
            coroutineScope {
                launch {
                    failure = session.run()
                    gatt.close() // ends the wait below
                }
                launch { session.stage.collect { onStage(it, session, camera, gatt) } }
                launch { LinkBus.quiet.filter { !it }.collect { if (LinkBus.status.value.phase == Phase.Connected) LinkBus.setPhase(Phase.Connected) } }
                launch {
                    LinkBus.commands.collect { command ->
                        when (command) {
                            CameraCommand.TakePhoto -> {
                                val ok = session.takePhoto()
                                LinkBus.log(if (ok) "shutter: photo requested" else "shutter: the camera did not take it")
                            }
                            is CameraCommand.AcquireWifi -> launch {
                                val res = try {
                                    acquireCameraWifi(session, wanted = command.result::isActive, onStatus = command.onStatus)
                                } catch (e: kotlinx.coroutines.CancellationException) {
                                    command.result.complete(hungUp())
                                    throw e
                                } catch (e: Exception) {
                                    WifiHandoffResult.Failed("Wi-Fi handoff failed: ${e.javaClass.simpleName} ${e.message ?: ""}".trim())
                                }
                                if (!command.result.complete(res) && res is WifiHandoffResult.Joined) releaseCameraWifi(session.wifi::stop)
                            }
                            CameraCommand.ReleaseWifi -> Unit // handled for the whole service, with or without a link
                            CameraCommand.Rest -> Unit // it goes back to sleep by itself when its Wi-Fi is off
                            CameraCommand.DebugExplore -> gatt.explore()
                            is CameraCommand.DebugWifi -> launch {
                                when (command.action) {
                                    "ap" -> {
                                        val ap = session.wifi.requestAccessPoint()
                                        LinkBus.log("debug wifi ap: " + (ap?.let { "ip ${it.ip}, ssid '${it.ssid}', password ${it.password.length} chars" } ?: "no answer"))
                                    }
                                    "start", "startwpa2" -> {
                                        val result = startCameraWifi(session, session.wifi.lastAccessPoint?.bssid.orEmpty(), wpa2 = command.action == "startwpa2")
                                        LinkBus.log("debug wifi start: $result")
                                        if (result == WifiHandoff.StartResult.Ready) {
                                            // watch the network name and password for a few seconds while the camera's network is up, then switch it off
                                            var last = ""
                                            repeat(24) {
                                                val (ssid, password, security) = session.wifi.readNetwork()
                                                val now = "name '$ssid', password ${password.length} characters, security $security"
                                                if (now != last) LinkBus.log("debug wifi network: $now")
                                                last = now
                                                delay(500)
                                            }
                                            LinkBus.log("debug wifi stop: ${session.wifi.stop()}")
                                        }
                                    }
                                    "stop" -> LinkBus.log("debug wifi stop: ${session.wifi.stop()}")
                                    "join" -> joinCameraNetwork(session, forceWpa2 = false)
                                    "joinwpa2" -> joinCameraNetwork(session, forceWpa2 = true)
                                    "liveprobe" -> joinCameraNetwork(session, forceWpa2 = false, probeLive = true)
                                    "photoprobe" -> joinCameraNetwork(session, forceWpa2 = false, probePhotos = true)
                                    "propsprobe" -> joinCameraNetwork(session, forceWpa2 = false, probeProps = true)
                                    "ctrlprobe" -> joinCameraNetwork(session, forceWpa2 = false, probeControls = true)
                                    "leave" -> {
                                        releaseCameraWifi(session.wifi::stop)
                                    }
                                }
                            }
                            is CameraCommand.DebugWrite -> {
                                val id = command.characteristic.toString()
                                val service = java.util.UUID.fromString(id.substring(0, 4) + "0000" + id.substring(8))
                                gatt.enableIndications(service, command.characteristic) // no-op for characteristics that cannot notify
                                val hex = command.value.joinToString("") { "%02x".format(it.toInt() and 0xFF) }
                                LinkBus.log("debug write $hex to ${id.substring(0, 8)}: ${gatt.write(service, command.characteristic, command.value)}")
                            }
                        }
                    }
                }
                launch {
                    combine(session.locationOn, LinkBus.quiet, CameraPrefs.settings.map { it.intervalSec to it.precise }.distinctUntilChanged()) { on, quiet, config -> (on && !quiet) to config }
                        .distinctUntilChanged()
                        .collectLatest { (on, config) -> if (on) pumpLocation(session, config.first, config.second) }
                }
                gatt.awaitDisconnected()
                coroutineContext.job.cancelChildren()
            }
            return when (failure) {
                null, is CanonSession.Failure.WriteFailed -> Outcome.Dropped
                CanonSession.Failure.NotACanonCamera -> Outcome.NeedsRepair("That device is not a Canon camera in smartphone mode.")
                CanonSession.Failure.Rejected -> Outcome.NeedsRepair("The camera refused the pairing.")
                CanonSession.Failure.NoConfirmation -> Outcome.NeedsRepair("The camera was not confirmed in time. Try again.")
            }
        } finally {
            cameraWifiOff = null
            gatt.close()
            // in this order: a link that is up and not quiet means that the camera is being used
            if (LinkBus.status.value.connected) LinkBus.setPhase(Phase.Searching)
            LinkBus.endQuiet()
        }
    }

    /** The GoPro half of [serve]: the shutter and the Wi-Fi hand-off. There is no location to send. Ends when the link drops. */
    private suspend fun serveGoPro(camera: SavedCamera, gatt: AndroidGatt): Outcome {
        val session = GoProSession(
            gatt,
            alreadyPaired = camera.paired,
            phoneName = Build.MODEL,
            clock = { if (CameraPrefs.current.autoTime) ZonedDateTime.now() else null },
            log = { LinkBus.log(it) },
        )
        cameraWifiOff = session::stopWifi
        var failure: GoProSession.Failure? = null
        coroutineScope {
            launch {
                failure = session.run()
                gatt.close() // ends the wait below
            }
            launch {
                session.stage.first { it == GoProSession.Stage.Ready }
                if (!camera.paired) CameraPrefs.update { s -> if (s.camera?.address == camera.address) s.copy(camera = s.camera.copy(paired = true)) else s }
                gatt.saveBattery()
                session.status.map { it.batteryPercent to it.encoding }.distinctUntilChanged().collect { (battery, recording) ->
                    LinkBus.setPhase(Phase.Connected, listOfNotNull(if (recording) "Recording" else "Ready", battery?.let { "battery $it%" }).joinToString(" · "))
                }
            }
            launch {
                LinkBus.commands.collect { command ->
                    when (command) {
                        CameraCommand.TakePhoto -> launch {
                            val problem = session.pressShutter()
                            LinkBus.log(if (problem == null) "shutter: pressed" else "shutter: $problem")
                            if (problem != null) shutterProblem("GoPro: $problem")
                        }
                        is CameraCommand.AcquireWifi -> launch {
                            val res = try {
                                acquireGoProWifi(session, command.result::isActive, command.onStatus)
                            } catch (e: kotlinx.coroutines.CancellationException) {
                                command.result.complete(hungUp())
                                throw e
                            } catch (e: Exception) {
                                WifiHandoffResult.Failed("Wi-Fi handoff failed: ${e.javaClass.simpleName} ${e.message ?: ""}".trim())
                            }
                            if (!command.result.complete(res) && res is WifiHandoffResult.Joined) releaseCameraWifi(session::stopWifi)
                        }
                        CameraCommand.DebugExplore -> gatt.explore()
                        CameraCommand.ReleaseWifi -> Unit // handled for the whole service, with or without a link
                        CameraCommand.Rest -> launch { session.sleep() }
                        is CameraCommand.DebugWifi, is CameraCommand.DebugWrite -> LinkBus.log("that debug command is for Canon cameras")
                    }
                }
            }
            gatt.awaitDisconnected()
            coroutineContext.job.cancelChildren()
        }
        return when (val f = failure) {
            null -> Outcome.Dropped
            GoProSession.Failure.NotAGoPro -> Outcome.NeedsRepair("That device is not a GoPro CamLink can use (HERO9 Black or newer).")
            is GoProSession.Failure.NoAnswer -> {
                LinkBus.log("GoPro: ${f.why}")
                Outcome.CouldNotConnect
            }
        }
    }

    private fun onStage(stage: CanonSession.Stage, session: CanonSession, camera: SavedCamera, gatt: AndroidGatt) {
        when (stage) {
            CanonSession.Stage.Starting -> Unit
            CanonSession.Stage.Identifying -> LinkBus.setPhase(Phase.Connecting)
            CanonSession.Stage.ConfirmOnCamera -> LinkBus.setPhase(Phase.ConfirmOnCamera)
            CanonSession.Stage.Paired -> {
                if (!camera.paired) CameraPrefs.update { s -> s.copy(camera = s.camera?.copy(paired = true)) }
                gatt.saveBattery()
                if (LinkBus.quiet.value) LinkBus.setPhase(Phase.Connected, QUIET_WORDS) else if (!session.locationOn.value) LinkBus.setPhase(Phase.Connected)
            }
            // the location pump takes over, unless there is none
            CanonSession.Stage.LocationOn -> if (LinkBus.quiet.value) LinkBus.setPhase(Phase.Connected, QUIET_WORDS)
        }
    }

    private suspend fun pumpLocation(session: CanonSession, intervalSec: Int, precise: Boolean) {
        if (!has(Manifest.permission.ACCESS_FINE_LOCATION) && !has(Manifest.permission.ACCESS_COARSE_LOCATION)) {
            LinkBus.setPhase(Phase.NeedsPermission, "Allow Location (all the time) in Setup.")
            return
        }
        LinkBus.setPhase(Phase.WaitingForFix)
        LinkBus.log("GPS on: every ${intervalSec}s, ${if (precise) "precise" else "balanced"}")
        // tell the user, without them looking at the phone, that GPS is back after the camera was asleep or off
        val cameFromAGap = lastGpsOffAt == 0L || SystemClock.elapsedRealtime() - lastGpsOffAt > BUZZ_AFTER_GAP_MS
        if (cameFromAGap && CameraPrefs.current.buzz) buzz()
        try {
            feed.updates(intervalSec * 1000L, precise).conflate().collect { location ->
                val ageMs = (SystemClock.elapsedRealtimeNanos() - location.elapsedRealtimeNanos) / 1_000_000
                val fix = GeoPolicy.fixFrom(location.latitude, location.longitude, altitudeOf(location), location.time, ageMs)
                if (fix == null) {
                    LinkBus.log("skipped a fix that is stale or invalid")
                } else if (session.sendLocation(fix)) {
                    val sentBefore = LinkBus.status.value.sentCount
                    if (sentBefore == 0 || (sentBefore + 1) % 30 == 0) LinkBus.log("wrote position #${sentBefore + 1} to the camera")
                    LinkBus.sent(
                        SentFix(fix.latitude, fix.longitude, fix.altitudeM, if (location.hasAccuracy()) location.accuracy else null, SystemClock.elapsedRealtime()),
                    )
                } else {
                    LinkBus.log("could not write the position to the camera")
                }
            }
        } finally {
            lastGpsOffAt = SystemClock.elapsedRealtime()
            LinkBus.log("GPS off")
        }
    }

    private var lastGpsOffAt = 0L

    private fun buzz() {
        val vibrator = getSystemService(VibratorManager::class.java)?.defaultVibrator ?: return
        vibrator.vibrate(VibrationEffect.createWaveform(longArrayOf(0, 70, 90, 70), -1))
    }

    private fun altitudeOf(location: Location): Double? = when {
        // the camera wants height above sea level; GPS alone reports height above an ellipsoid, up to ~50 m different
        Build.VERSION.SDK_INT >= 34 && location.hasMslAltitude() -> location.mslAltitudeMeters
        location.hasAltitude() -> location.altitude
        else -> null
    }

    private fun has(permission: String) = ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED

    companion object {
        const val ACTION_STOP = "com.naryzach.camlink.STOP"
        const val ACTION_PAUSE = "com.naryzach.camlink.PAUSE"
        const val ACTION_RESUME = "com.naryzach.camlink.RESUME"
        const val ACTION_SHOOT = "com.naryzach.camlink.SHOOT"
        const val ACTION_STOP_BACKUP = "com.naryzach.camlink.STOP_BACKUP"
        private const val DIRECT_CONNECT_MS = 6_000L
        private const val WAIT_SLICE_MS = 45_000L

        /** How long to look for the camera's network before joining it. One search takes some 5 seconds, and may have to wait for another one. */
        private const val LOOK_MS = 12_000L
        private const val QUIET_LOOK_MS = 20_000L

        /** The camera has just said that its network is on, so having seen it a moment ago is good enough. Android itself goes by 30 seconds. */
        private const val SEEN_BEFORE_MS = 10_000L

        /**
         * How long to try to join the camera's network. An R6 Mark II leaves it on for some three minutes. The user may need a while to agree, and where
         * the network is weak the phone gets no address the first times, which Android notices only after 18 seconds each.
         */
        private const val JOIN_MS = 110_000L
        private const val TOO_WEAK = "The camera's Wi-Fi is too weak here. Bring the phone and the camera closer together."
        private const val QUIET_WORDS = "CamLink is looking for new photos to back up."

        /** A GoPro woken from sleep boots before it answers. */
        private const val GOPRO_READY_MS = 28_000L

        /** How long a shot from the widget waits for a sleeping camera to wake and connect before giving up. */
        private const val WAKE_FOR_SHOT_MS = 15_000L

        /** After the camera hangs up, how long it has to keep saying "awake" before we believe it and reconnect. */
        private const val SETTLE_AFTER_HANGUP_MS = 8_000L

        /** GPS that comes back after less than this is a blip (the camera hangs up and returns within seconds): no buzz. */
        private const val BUZZ_AFTER_GAP_MS = 20_000L

        @Volatile
        private var explored = false
        private const val BOND_TIMEOUT_MS = 60_000L
        private const val MAX_BOND_FAILURES = 3

        /**
         * Android ends an app that starts this kind of service and then does not show its notification, which needs one of these permissions. They
         * can be missing even with a camera set up: taken away in the phone's settings, or the app's data was moved to a new phone.
         */
        private fun allowed(context: Context): Boolean {
            val any = listOf(Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
                .any { ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED }
            if (!any) LinkBus.setPhase(Phase.NeedsPermission, "Allow Nearby devices in Setup.")
            return any
        }

        /** Starts (or refreshes) the service. Safe to call from anywhere; failures are logged, not thrown. */
        fun start(context: Context) {
            if (!allowed(context)) return
            try {
                ContextCompat.startForegroundService(context, Intent(context, LinkService::class.java))
            } catch (e: Exception) {
                LinkBus.log("could not start the service: ${e.javaClass.simpleName}")
            }
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, LinkService::class.java))
        }

        /** Sends one of the ACTION_ commands (pause, resume, shoot) to the service, starting it if it is not running. */
        fun send(context: Context, action: String) {
            if (!allowed(context)) return
            try {
                ContextCompat.startForegroundService(context, Intent(context, LinkService::class.java).setAction(action))
            } catch (e: Exception) {
                LinkBus.log("could not reach the service: ${e.javaClass.simpleName}")
            }
        }
    }
}
