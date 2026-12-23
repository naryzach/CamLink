package com.naryzach.camlink.link

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import com.naryzach.camlink.data.CameraPrefs
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import java.net.Inet4Address
import java.net.InetAddress

/**
 * An app whose connections go through a VPN can use nothing else: Android blocks its way into the camera's own network. If CamLink is left out of the
 * VPN instead, it cannot reach a server that is only there inside of it. So when the VPN is Tailscale, and the user has agreed to it, CamLink switches
 * Tailscale off for as long as the phone is in the camera's network, and on again afterwards.
 */
object VpnPause {
    private const val TAILSCALE = "com.tailscale.ipn"
    private const val PAUSED = "tailscale_paused"
    private const val GONE_MS = 8_000L
    private const val BACK_MS = 15_000L

    /** What to tell the user when it happened. The screens recognize it and say what helps. */
    const val BLOCKED = "Your VPN does not let CamLink into the camera's own network."

    private fun prefs(context: Context): SharedPreferences = context.applicationContext.getSharedPreferences("camlink_vpn", Context.MODE_PRIVATE)

    fun tailscaleInstalled(context: Context): Boolean = runCatching { context.packageManager.getPackageInfo(TAILSCALE, 0) }.isSuccess

    /** Whether this app's connections go through a VPN, and with that not into the camera's network. */
    fun covered(context: Context): Boolean = vpn(context) != null

    private fun manager(context: Context) = context.applicationContext.getSystemService(ConnectivityManager::class.java)

    /** The addresses the phone has in the VPN that this app goes through, or null when it does not go through one. */
    private fun vpn(context: Context): List<InetAddress>? {
        val manager = manager(context) ?: return null
        val network = manager.activeNetwork ?: return null
        if (manager.getNetworkCapabilities(network)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) != true) return null
        return manager.getLinkProperties(network)?.linkAddresses.orEmpty().map { it.address }
    }

    /** Whether that VPN is Tailscale. */
    fun throughTailscale(context: Context): Boolean = vpn(context).orEmpty().any(::isTailnet)

    /** The camera's network cannot be used, and the user has not agreed to what would change that. */
    fun needsConsent(context: Context): Boolean = !CameraPrefs.current.pauseTailscale && throughTailscale(context)

    /** Tailscale gives its devices addresses from 100.64.0.0/10. */
    fun isTailnet(address: InetAddress): Boolean =
        address is Inet4Address && address.address.let { it[0].toInt() == 100 && (it[1].toInt() and 0xC0) == 64 }

    /** Whether [host], as the user typed it, is only there inside of Tailscale. */
    fun isTailnet(host: String): Boolean {
        val name = host.trim().trimEnd('.').lowercase()
        if (name.endsWith(".ts.net")) return true
        val parts = name.split('.').map { it.toIntOrNull() ?: return false }
        return parts.size == 4 && parts[0] == 100 && parts[1] in 64..127
    }

    /** Asks Tailscale to switch off if it is in the way and the user agreed. It takes a moment: see [awaitGone]. */
    fun begin(context: Context) {
        if (!CameraPrefs.current.pauseTailscale || !throughTailscale(context)) return
        // written down first: if the app is killed now, the next start switches Tailscale on again
        prefs(context).edit().putBoolean(PAUSED, true).commit()
        tell(context, "DISCONNECT_VPN")
        LinkBus.log("vpn: pausing Tailscale while the phone is in the camera's network")
    }

    /** Waits until Tailscale is out of the way. Returns at once when it was not asked to. */
    suspend fun awaitGone(context: Context) {
        if (!prefs(context).getBoolean(PAUSED, false)) return
        withTimeoutOrNull(GONE_MS) { while (covered(context)) delay(200) } ?: LinkBus.log("vpn: Tailscale is still on")
    }

    /** Switches Tailscale on again, if it was [begin] that switched it off. */
    fun end(context: Context) {
        val prefs = prefs(context)
        if (!prefs.getBoolean(PAUSED, false)) return
        prefs.edit().putBoolean(PAUSED, false).commit()
        tell(context, "CONNECT_VPN")
        comingBack = true
        LinkBus.log("vpn: Tailscale on again")
    }

    @Volatile
    private var comingBack = false

    /** Waits until Tailscale is back, for when the camera's network is no longer needed. Returns at once when it was not off. */
    suspend fun awaitBack(context: Context) {
        fun paused() = prefs(context).getBoolean(PAUSED, false)
        if (!comingBack && !paused()) return
        withTimeoutOrNull(BACK_MS) { while (paused() || !covered(context)) delay(300) }
        comingBack = false
    }

    private fun tell(context: Context, action: String) {
        context.applicationContext.sendBroadcast(
            Intent("$TAILSCALE.$action").setComponent(ComponentName(TAILSCALE, "$TAILSCALE.IPNReceiver")).addFlags(Intent.FLAG_RECEIVER_FOREGROUND),
        )
    }
}
