package com.naryzach.camlink.link

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiManager
import android.net.wifi.WifiNetworkSpecifier
import android.os.SystemClock
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import java.io.Closeable
import java.net.Inet4Address

/** The phone's connection to the camera's own Wi-Fi network. Closing it lets the phone go back to its normal network. */
class CameraNetwork(val network: Network, val host: String, private val manager: ConnectivityManager, private val callback: ConnectivityManager.NetworkCallback) : Closeable {
    /** Sends everything this app does over the camera's network (the fallback when a socket cannot be bound to it one by one). */
    fun bindProcess(): Boolean = manager.bindProcessToNetwork(network)

    override fun close() {
        runCatching { manager.bindProcessToNetwork(null) }
        runCatching { manager.unregisterNetworkCallback(callback) }
    }
}

object CameraWifi {
    /** What Canon cameras use as their own address when they host the network. */
    const val DEFAULT_CAMERA_ADDRESS = "192.168.1.1"

    /** Android allows four looks in two minutes, and one takes a few seconds. */
    private const val LOOK_EVERY_MS = 7_000L

    /** Asks Android to look which networks there are, for [seen]. It does so for the app on screen, four times in two minutes. */
    @Suppress("DEPRECATION") // there is no other way
    fun look(context: Context) {
        runCatching { context.applicationContext.getSystemService(WifiManager::class.java).startScan() }
    }

    /** Whether the phone has seen the network with this hardware address since [since] (in the phone's time since it was switched on). */
    fun seen(context: Context, bssid: String, since: Long): Boolean = try {
        context.applicationContext.getSystemService(WifiManager::class.java).scanResults.any {
            it.BSSID.equals(bssid, ignoreCase = true) && it.timestamp / 1000 >= since
        }
    } catch (e: SecurityException) {
        false // the location permission is missing
    }

    /**
     * Waits until the phone sees the network [ssid], and gives its hardware address; null when it does not show up in [timeoutMs]. Android joins a
     * network that it has just seen, and that the user has agreed to once, without asking again.
     */
    @Suppress("DEPRECATION") // the network's name as text is all that is needed
    suspend fun find(context: Context, ssid: String, bssid: String?, timeoutMs: Long): String? {
        val wifi = context.applicationContext.getSystemService(WifiManager::class.java)
        val began = SystemClock.elapsedRealtime()
        var looked = 0L
        while (true) {
            val now = SystemClock.elapsedRealtime()
            val there = try {
                wifi.scanResults.firstOrNull { it.SSID == ssid && it.timestamp / 1000 >= began - 1_000 && (bssid.isNullOrBlank() || it.BSSID.equals(bssid, ignoreCase = true)) }
            } catch (e: SecurityException) {
                return null // the location permission is missing
            }
            if (there != null) return there.BSSID
            if (now - began > timeoutMs) return null
            if (looked == 0L || now - looked > LOOK_EVERY_MS) {
                look(context)
                looked = now
            }
            delay(400)
        }
    }

    /**
     * Joins [ssid]. Android shows its own "connect to this network?" box the first time. Tries WPA3 first (the camera advertises WPA3-Personal)
     * and then WPA2. Null when the phone could not join in [timeoutMs] (wrong password, out of range, or the user said no).
     */
    suspend fun join(
        context: Context,
        ssid: String,
        passphrase: String,
        timeoutMs: Int = 60_000,
        log: (String) -> Unit = {},
        /** The camera's hardware address (as its Bluetooth answer gives it). Camera Connect pins it, which also makes Android remember the approval. */
        bssid: String? = null,
        /** Camera Connect sends WPA3 when the camera lists type 9 and the phone supports it; WPA2 is the fallback. */
        wpa3First: Boolean = true,
        /** After a WPA3 attempt that found nothing, also try WPA2 (the old behavior). Camera Connect does not: it waits for the one request. */
        fallbackToWpa2: Boolean = true,
    ): CameraNetwork? {
        val manager = context.getSystemService(ConnectivityManager::class.java)
        val modes = if (wpa3First) (if (fallbackToWpa2) listOf(true, false) else listOf(true)) else listOf(false)
        for (wpa3 in modes) {
            val specifier = WifiNetworkSpecifier.Builder().setSsid(ssid).apply {
                if (wpa3) setWpa3Passphrase(passphrase) else setWpa2Passphrase(passphrase)
                if (!bssid.isNullOrBlank()) runCatching { setBssid(android.net.MacAddress.fromString(bssid)) }
            }.build()
            // the camera's network has no internet; without this Android would drop it as "useless"
            val request = NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .setNetworkSpecifier(specifier)
                .build()
            val result = CompletableDeferred<Network?>()
            val callback = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    result.complete(network)
                }

                override fun onUnavailable() {
                    result.complete(null)
                }
            }
            log("joining $ssid (${if (wpa3) "WPA3" else "WPA2"})")
            manager.requestNetwork(request, callback, timeoutMs)
            val network = result.await()
            if (network != null) {
                val host = gatewayOf(manager, network) ?: DEFAULT_CAMERA_ADDRESS
                log("joined; the camera is at $host")
                return CameraNetwork(network, host, manager, callback)
            }
            runCatching { manager.unregisterNetworkCallback(callback) }
        }
        return null
    }

    private fun gatewayOf(manager: ConnectivityManager, network: Network): String? {
        val routes = manager.getLinkProperties(network)?.routes ?: return null
        return routes.firstOrNull { it.isDefaultRoute && it.gateway is Inet4Address }?.gateway?.hostAddress
    }
}
