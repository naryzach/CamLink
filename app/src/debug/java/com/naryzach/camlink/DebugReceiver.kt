package com.naryzach.camlink

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.naryzach.camlink.data.CameraPrefs
import com.naryzach.camlink.data.Hex
import com.naryzach.camlink.link.CameraCommand
import com.naryzach.camlink.link.LinkBus
import com.naryzach.camlink.link.LinkService
import java.util.UUID

/**
 * Debug builds only. Examples (from a computer with adb):
 *   adb shell am broadcast -n com.naryzach.camlink.debug/com.naryzach.camlink.DebugReceiver --es op explore
 *   adb shell am broadcast -n com.naryzach.camlink.debug/com.naryzach.camlink.DebugReceiver --es op write --es chr 00020002 --es hex 0a
 *   adb shell am broadcast -n com.naryzach.camlink.debug/com.naryzach.camlink.DebugReceiver --es op on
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
            // research: set the camera's Wi-Fi name/password without typing on the phone, then run the Wi-Fi test
            "wifi" -> CameraPrefs.update { it.copy(wifiSsid = intent.getStringExtra("ssid") ?: it.wifiSsid, wifiPass = intent.getStringExtra("pass") ?: it.wifiPass) }
            "probe" -> com.naryzach.camlink.link.WifiProbe.start(context)
            "on" -> {
                CameraPrefs.update { it.copy(keepOn = true, paused = false) }
                LinkService.start(context)
            }
        }
    }
}
