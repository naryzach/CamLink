package com.naryzach.camlink.ui

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.PowerManager
import androidx.core.content.ContextCompat

/** What the user has allowed so far. */
data class PermState(
    /** "Nearby devices": needed to talk to the camera. */
    val nearby: Boolean,
    /** Precise location while the app is open. */
    val location: Boolean,
    /** "Allow all the time": the part that keeps GPS going with the screen off and the phone in a pocket. */
    val background: Boolean,
    val notifications: Boolean,
    /** Exempt from battery optimization ("Unrestricted"). */
    val battery: Boolean,
) {
    /** Enough to connect and send GPS while the app is open. */
    val canRun: Boolean get() = nearby && location

    /** What has to be allowed, one entry each. The location ones only count for cameras that want the phone's position. */
    private fun needed(withLocation: Boolean): List<Boolean> =
        if (withLocation) listOf(nearby, location, background, notifications, battery) else listOf(nearby, notifications, battery)

    fun total(withLocation: Boolean): Int = needed(withLocation).size
    fun done(withLocation: Boolean): Int = needed(withLocation).count { it }
    fun complete(withLocation: Boolean): Boolean = needed(withLocation).all { it }

    companion object {
        fun read(context: Context): PermState {
            fun granted(permission: String) = ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED
            val power = context.getSystemService(PowerManager::class.java)
            return PermState(
                nearby = granted(Manifest.permission.BLUETOOTH_CONNECT) && granted(Manifest.permission.BLUETOOTH_SCAN),
                location = granted(Manifest.permission.ACCESS_FINE_LOCATION),
                background = granted(Manifest.permission.ACCESS_BACKGROUND_LOCATION),
                notifications = granted(Manifest.permission.POST_NOTIFICATIONS),
                battery = power?.isIgnoringBatteryOptimizations(context.packageName) == true,
            )
        }
    }
}
