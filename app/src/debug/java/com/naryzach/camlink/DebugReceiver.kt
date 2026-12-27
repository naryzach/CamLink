package com.naryzach.camlink

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import com.naryzach.camlink.camera.CameraBrand
import com.naryzach.camlink.canon.CameraPower
import com.naryzach.camlink.data.CameraPrefs
import com.naryzach.camlink.data.Hex
import com.naryzach.camlink.data.SavedCamera
import com.naryzach.camlink.link.CameraCommand
import com.naryzach.camlink.link.LinkBus
import com.naryzach.camlink.link.LinkService
import com.naryzach.camlink.link.VpnPause
import com.naryzach.camlink.sync.BackupController
import com.naryzach.camlink.sync.BackupSender
import com.naryzach.camlink.sync.SftpConfig
import com.naryzach.camlink.sync.SyncPrefs
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import java.time.LocalDate
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/**
 * Debug builds only. Examples (from a computer with adb):
 *   adb shell am broadcast -n com.naryzach.camlink.debug/com.naryzach.camlink.DebugReceiver --es op explore
 *   adb shell am broadcast -n com.naryzach.camlink.debug/com.naryzach.camlink.DebugReceiver --es op write --es chr 00020002 --es hex 0a
 *   adb shell am broadcast -n com.naryzach.camlink.debug/com.naryzach.camlink.DebugReceiver --es op on
 * In place of taps: on, off, pause, resume, wake (connect to a sleeping camera), photosopen, photosleave, getphotos, autobackup (--ez on true),
 * startdate (--es day 2026-12-23).
 */
class DebugReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.getStringExtra("op")) {
            "explore" -> LinkBus.send(CameraCommand.DebugExplore)
            "write" -> {
                val chr = intent.getStringExtra("chr") ?: return
                val hex = intent.getStringExtra("hex") ?: return
                LinkBus.send(CameraCommand.DebugWrite(UUID.fromString("$chr-0000-1000-0000-d8492fffa821"), Hex.decode(hex)))
            }
            // reconnect the way Camera Connect does: --es value on|off (takes effect at the next connection)
            "initpath" -> CameraPrefs.update { it.copy(initPath = intent.getStringExtra("value") != "off") }
            // drive the camera's Wi-Fi hand-off by hand: --es action ap|start|startwpa3|stop
            "wifiop" -> LinkBus.send(CameraCommand.DebugWifi(intent.getStringExtra("action") ?: return))
            "hubprobe" -> {
                val app = context.applicationContext
                com.naryzach.camlink.eos.CameraWifiHub.acquire(app, com.naryzach.camlink.eos.CameraWifiHub.Consumer.LiveView, autoStartLiveView = true)
                com.naryzach.camlink.eos.CameraWifiHub.enqueueEos { cam ->
                    val sb = StringBuilder()
                    sb.appendLine("MODEL=${cam.model}")
                    if (!cam.liveViewOn) cam.startLiveView()
                    Thread.sleep(400)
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
                                val ints = (off + 8 until minOf(off + sz, off + 64) step 4)
                                    .filter { it + 4 <= off + sz }
                                    .map { b.getInt(it) }
                                sb.appendLine("LV_TLV tag=0x%02x sz=%d ints=%s".format(tag, sz, ints.joinToString(",") { "0x%x".format(it) }))
                            }
                            off += sz
                        }
                    }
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
                    // Probe TouchAfPosition (0x915B), ZoomPosition (0x9159), DoAf (0x9154), AfCancel (0x9160), DriveLens (0x9155)
                    val rTouch3 = cam.rawOp(0x915B, 3, 3000, 2000)
                    val rTouch1 = cam.rawOp(0x915B, 1, 3000, 2000)
                    val rZoomPos = cam.rawOp(0x9159, 2500, 1500)
                    val rDoAf = cam.rawOp(0x9154)
                    Thread.sleep(350)
                    val rAfCancel = cam.rawOp(0x9160)
                    val rHalfOn = cam.rawOp(0x9128, 1, 0)
                    Thread.sleep(250)
                    val rHalfOff = cam.rawOp(0x9129, 1)
                    val rDrive = cam.rawOp(0x9155, 0x0001)
                    sb.appendLine(
                        "AF_PROBE touch3=0x%04x touch1=0x%04x zoomPos=0x%04x doAf=0x%04x afCancel=0x%04x halfOn=0x%04x halfOff=0x%04x drive=0x%04x"
                            .format(rTouch3, rTouch1, rZoomPos, rDoAf, rAfCancel, rHalfOn, rHalfOff, rDrive),
                    )
                    java.io.File(app.filesDir, "props_probe.txt").writeText(sb.toString())
                    LinkBus.log("hubprobe: wrote ${sb.length} chars")
                    com.naryzach.camlink.eos.CameraWifiHub.release(com.naryzach.camlink.eos.CameraWifiHub.Consumer.LiveView)
                }
            }
            // research: set the camera's Wi-Fi name/password without typing on the phone, then run the Wi-Fi test
            "wifi" -> CameraPrefs.update { it.copy(wifiSsid = intent.getStringExtra("ssid") ?: it.wifiSsid, wifiPass = intent.getStringExtra("pass") ?: it.wifiPass) }
            "probe" -> com.naryzach.camlink.link.WifiProbe.start(context)
            // these stand in for taps, so a computer can test the app without touching the phone
            "off" -> { CameraPrefs.update { it.copy(keepOn = false, paused = false) }; LinkService.stop(context) }
            "pause" -> LinkService.send(context, LinkService.ACTION_PAUSE)
            "resume" -> LinkService.send(context, LinkService.ACTION_RESUME)
            "wake" -> LinkBus.wake()
            // a pretend GoPro on a computer instead of a real one: --es host 192.168.1.20:8080, or no host to go back to real cameras.
            // With --ez save true it is also added as a paired camera and put in use, which the screens need (meant for an emulator).
            "gopro" -> {
                com.naryzach.camlink.gopro.GoProConnector.pretendHost = intent.getStringExtra("host")
                if (intent.getBooleanExtra("save", false)) {
                    CameraPrefs.update {
                        it.withCamera(SavedCamera("02:00:00:00:00:01", "Pretend GoPro", -1, "00".repeat(16), paired = true, brand = CameraBrand.GoPro))
                    }
                }
            }
            // a pretend Canon on a computer instead of a real one: --es host 192.168.1.20, or no host to go back to real cameras
            "canon" -> CameraPrefs.update { it.copy(cameraIp = intent.getStringExtra("host").orEmpty()) }
            // tiles for the map from a pretend server on a computer: --es server http://192.168.1.20:8092, or none to go back to the real one
            "map" -> com.naryzach.camlink.map.MapTiles.server = intent.getStringExtra("server") ?: com.naryzach.camlink.map.MapTiles.OPEN_STREET_MAP
            // what a camera says about itself: --es power on|asleep|off, for the next --ei seconds 120, and for the last --ei since 70 seconds already,
            // with a signal of --ei signal -60 dBm
            "heard" -> {
                val power = when (intent.getStringExtra("power")) {
                    "on" -> CameraPower.On
                    "asleep" -> CameraPower.AutoPowerOff
                    else -> CameraPower.SwitchedOff
                }
                val now = SystemClock.elapsedRealtime()
                val until = now + intent.getIntExtra("seconds", 120) * 1000L
                val signal = intent.getIntExtra("signal", -60)
                val turn = heardTurn.incrementAndGet()
                LinkBus.stoppedListening()
                LinkBus.heard(power, now - intent.getIntExtra("since", 0) * 1000L, signal)
                thread {
                    while (SystemClock.elapsedRealtime() < until && heardTurn.get() == turn) {
                        LinkBus.heard(power, SystemClock.elapsedRealtime(), signal)
                        Thread.sleep(2_000)
                    }
                    if (heardTurn.get() == turn) LinkBus.stoppedListening()
                }
            }
            // pauses Tailscale as for a visit to the camera, --ei seconds 4, and says how long it took to go and to come back
            "vpnpause" -> thread {
                fun since(start: Long) = "${SystemClock.elapsedRealtime() - start} ms, covered=${VpnPause.covered(context)}"
                runBlocking {
                    var start = SystemClock.elapsedRealtime()
                    LinkBus.log("vpn: covered=${VpnPause.covered(context)} tailscale=${VpnPause.throughTailscale(context)} needsConsent=${VpnPause.needsConsent(context)}")
                    VpnPause.begin(context)
                    VpnPause.awaitGone(context)
                    LinkBus.log("vpn: gone after ${since(start)}")
                    delay(intent.getIntExtra("seconds", 4) * 1000L)
                    start = SystemClock.elapsedRealtime()
                    VpnPause.end(context)
                    VpnPause.awaitBack(context)
                    LinkBus.log("vpn: back after ${since(start)}")
                }
            }
            // --ez on true: the user agrees to pausing Tailscale
            "pausetailscale" -> CameraPrefs.update { it.copy(pauseTailscale = intent.getBooleanExtra("on", true)) }
            "getphotos" -> BackupController.getNow()
            "autobackup" -> BackupController.setAutomatic(intent.getBooleanExtra("on", true))
            "startdate" -> BackupController.startFrom(LocalDate.parse(intent.getStringExtra("day") ?: return))
            // a server for tests: --es host 10.0.2.2 --ei port 2222 --es user test --es password ... --es dir /photos
            "server" -> {
                SyncPrefs.save(
                    context,
                    SftpConfig(
                        host = intent.getStringExtra("host").orEmpty(), port = intent.getIntExtra("port", 22), username = intent.getStringExtra("user").orEmpty(),
                        password = intent.getStringExtra("password").orEmpty(), remoteDir = intent.getStringExtra("dir") ?: "/photos",
                    ),
                )
                BackupSender.test()
            }
            "photosopen" -> com.naryzach.camlink.eos.PhotosController.connect(context.applicationContext)
            "photosleave" -> com.naryzach.camlink.eos.PhotosController.leave()
            "on" -> {
                CameraPrefs.update { it.copy(keepOn = true, paused = false) }
                LinkService.start(context)
            }
        }
    }

    private companion object {
        /** The latest "heard" ends the ones before it. */
        val heardTurn = AtomicInteger()
    }
}
