package com.naryzach.camlink.link

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.naryzach.camlink.data.CameraPrefs

/** After a restart or an app update, bring the link back if the user left it on. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED && intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        val settings = CameraPrefs.current
        if (settings.keepOn && settings.camera != null) LinkService.start(context)
    }
}
