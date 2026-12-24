package com.naryzach.camlink.link

import android.Manifest
import android.app.AppOpsManager
import android.content.Context
import android.content.pm.PackageManager
import android.location.LocationManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiManager
import android.net.wifi.WifiNetworkSpecifier
import android.os.Build
import android.os.Process
import android.os.SystemClock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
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

/** How a try to join the camera's network ended. */
sealed interface Join<out T> {
    class Joined<T>(val network: T) : Join<T>

    /**
     * [final]: trying again would only bother the user, who has said no. [missed]: the user has said yes, but Android has lost the answer (see
     * [CameraWifi.find]). [unanswered]: nothing came back at all, as when nobody answers Android's question. [why] is for the log.
     */
    class Failed(val final: Boolean, val why: String, val missed: Boolean = false, val unanswered: Boolean = false) : Join<Nothing>
}

/**
 * Joins the camera's network, again and again while there is a chance. Android often does not get in at the first go, above all when the user took a
 * while to agree, and it remembers that they have, so going on costs them nothing. [again] says whether another try makes sense right now. Null when it
 * did not work within [patienceMs].
 */
suspend fun <T> joinPatiently(
    patienceMs: Long,
    clock: () -> Long,
    wanted: () -> Boolean,
    again: suspend (Join.Failed) -> Boolean,
    join: suspend (leftMs: Long) -> Join<T>,
): T? {
    val until = clock() + patienceMs
    var tries = 0
    while (true) {
        when (val result = join(until - clock())) {
            is Join.Joined -> return result.network
            is Join.Failed -> {
                tries++
                if (result.final || tries >= MAX_JOINS || !wanted() || !again(result) || !wanted() || clock() + SHORTEST_JOIN_MS > until) return null
            }
        }
    }
}

/**
 * What came of looking for a network: its hardware address and how strong it is (in dBm), if the phone sees it. Not [sure]: Android did not let CamLink
 * look, so it may be there.
 */
class Sight(val bssid: String?, val sure: Boolean, val level: Int? = null) {
    val isNotThere: Boolean get() = bssid == null && sure

    /** At -86 dBm one try of a OnePlus 12 in five got it into an R6 Mark II's network. At -66 it always got in, within three seconds. */
    val isWeak: Boolean get() = level != null && level < -80

    override fun toString() = when {
        bssid != null -> "is in sight ($level dBm)"
        sure -> "is not in sight"
        else -> "may be there, but Android did not let CamLink look"
    }
}

/** Waits until the phone [isIn] the network for so long that Android would have said so. */
suspend fun awaitMissed(isIn: () -> Boolean) {
    var times = 0
    while (times < 7) {
        delay(500)
        times = if (isIn()) times + 1 else 0
    }
}

private const val MAX_JOINS = 5

/** Joining takes 3 to 9 seconds. */
private const val SHORTEST_JOIN_MS = 10_000L

object CameraWifi {
    /** What Canon cameras use as their own address when they host the network. */
    const val DEFAULT_CAMERA_ADDRESS = "192.168.1.1"

    /** Android allows four looks in two minutes, and one takes a few seconds. */
    private const val LOOK_EVERY_MS = 7_000L

    /** Asks Android to look which networks there are, for [seen]. It does so for the app on screen, four times in two minutes. False when it did not. */
    @Suppress("DEPRECATION") // there is no other way
    fun look(context: Context): Boolean =
        runCatching { context.applicationContext.getSystemService(WifiManager::class.java).startScan() }.getOrDefault(false)

    /**
     * Android tells an app which networks there are only while it may know the phone's location: with the permission for it, and with the phone's location
     * switched on. Allowed "only while using the app", that ends when the phone is restarted, and begins again when the user opens CamLink.
     */
    private fun mayLook(context: Context): Boolean =
        context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED &&
            context.getSystemService(LocationManager::class.java)?.isLocationEnabled != false &&
            context.getSystemService(AppOpsManager::class.java)
                ?.unsafeCheckOpNoThrow(AppOpsManager.OPSTR_FINE_LOCATION, Process.myUid(), context.packageName) == AppOpsManager.MODE_ALLOWED

    /** Whether the phone has seen the network with this hardware address since [since] (in the phone's time since it was switched on). */
    fun seen(context: Context, bssid: String, since: Long): Boolean = try {
        context.applicationContext.getSystemService(WifiManager::class.java).scanResults.any {
            it.BSSID.equals(bssid, ignoreCase = true) && it.timestamp / 1000 >= since
        }
    } catch (e: SecurityException) {
        false // the location permission is missing
    }

    /**
     * Waits until the phone sees the network [ssid], for [timeoutMs] at most. Having seen it up to [maxAgeMs] ago will do.
     *
     * This has to come before [join]. Android looks for the network itself then, but its search is broken off when another one is under way (the ones for
     * the phone's position are, a third of the time), and it tries again only 10 to 17 seconds later. A user who agrees in the meantime (some phones list
     * the network nevertheless) is not heard: the phone gets into the network, but CamLink is not told, and Android will ask again the next time. A network
     * that was seen in the last 30 seconds needs no search. Once the user has agreed, none of this matters: Android goes on looking for the network and
     * joins it without a question.
     */
    @Suppress("DEPRECATION") // the network's name as text is all that is needed
    suspend fun find(context: Context, ssid: String, bssid: String?, timeoutMs: Long, maxAgeMs: Long = 1_000): Sight {
        if (!mayLook(context)) return Sight(null, sure = false)
        val wifi = context.applicationContext.getSystemService(WifiManager::class.java)
        val began = SystemClock.elapsedRealtime()
        var looked = 0L
        var sure = false
        while (true) {
            val now = SystemClock.elapsedRealtime()
            val there = try {
                wifi.scanResults.firstOrNull { it.SSID == ssid && it.timestamp / 1000 >= began - maxAgeMs && (bssid.isNullOrBlank() || it.BSSID.equals(bssid, ignoreCase = true)) }
            } catch (e: SecurityException) {
                return Sight(null, sure = false) // the location permission has just been taken away
            }
            if (there != null) return Sight(there.BSSID, sure = true, there.level)
            if (now - began > timeoutMs) return Sight(null, sure)
            if (looked == 0L || now - looked > LOOK_EVERY_MS) {
                if (look(context)) sure = true
                looked = now
            }
            delay(400)
        }
    }

    /**
     * Joins [ssid]. Android shows its own "connect to this network?" box the first time. Tries WPA3 first (the camera advertises WPA3-Personal)
     * and then WPA2. Fails when the phone could not join in [timeoutMs] (wrong password, out of range, or the user said no).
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
    ): Join<CameraNetwork> {
        val manager = context.getSystemService(ConnectivityManager::class.java)
        val wifi = context.applicationContext.getSystemService(WifiManager::class.java)
        val reasons = Reasons(context)
        val modes = if (wpa3First) (if (fallbackToWpa2) listOf(true, false) else listOf(true)) else listOf(false)
        var failed = Join.Failed(final = false, why = "")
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
            val began = SystemClock.elapsedRealtime()
            val wasIn = isIn(wifi, ssid, bssid)
            var missed = false
            reasons.listen()
            try {
                manager.requestNetwork(request, callback, timeoutMs)
                val network = coroutineScope {
                    val watch = launch {
                        if (wasIn) return@launch
                        awaitMissed { isIn(wifi, ssid, bssid) }
                        missed = result.complete(null)
                    }
                    result.await().also { watch.cancel() }
                }
                if (network != null) {
                    val host = gatewayOf(manager, network) ?: DEFAULT_CAMERA_ADDRESS
                    log("joined; the camera is at $host")
                    return Join.Joined(CameraNetwork(network, host, manager, callback))
                }
                failed = if (missed) Join.Failed(final = false, missed = true, why = "Android got in, but did not notice that CamLink is waiting for it")
                else reasons.explain(SystemClock.elapsedRealtime() - began)
            } catch (e: CancellationException) {
                runCatching { manager.unregisterNetworkCallback(callback) } // or the phone would go there for nobody
                throw e
            } finally {
                reasons.stop()
            }
            runCatching { manager.unregisterNetworkCallback(callback) }
            log("not joined after ${(SystemClock.elapsedRealtime() - began) / 1000} s: ${failed.why}")
            if (failed.final) break
        }
        return failed
    }

    /** Whether the phone's Wi-Fi is in this network, whoever has asked for that. */
    @Suppress("DEPRECATION") // its replacement comes with the network, which is what is missing here
    private fun isIn(wifi: WifiManager, ssid: String, bssid: String?): Boolean = runCatching {
        val now = wifi.connectionInfo
        now.ipAddress != 0 && now.ssid == "\"$ssid\"" && (bssid.isNullOrBlank() || now.bssid.equals(bssid, ignoreCase = true))
    }.getOrDefault(false)

    /** Android's reasons for not getting into a network, which it gives from Android 14 on. */
    private class Reasons(context: Context) {
        private val wifi = context.applicationContext.getSystemService(WifiManager::class.java)
        private val told = MutableStateFlow<Int?>(null)
        private val listener: Any? = if (Build.VERSION.SDK_INT >= 34) WifiManager.LocalOnlyConnectionFailureListener { _, reason -> told.value = reason } else null

        fun listen() {
            told.value = null
            if (Build.VERSION.SDK_INT >= 34) runCatching { wifi.addLocalOnlyConnectionFailureListener(Runnable::run, listener as WifiManager.LocalOnlyConnectionFailureListener) }
        }

        fun stop() {
            if (Build.VERSION.SDK_INT >= 34) runCatching { wifi.removeLocalOnlyConnectionFailureListener(listener as WifiManager.LocalOnlyConnectionFailureListener) }
        }

        suspend fun explain(afterMs: Long): Join.Failed {
            // an older Android does not tell a "no" from a network that is not on the air yet; it notices the latter soon
            if (Build.VERSION.SDK_INT < 34) return Join.Failed(final = afterMs >= 15_000, why = "Android does not say why")
            return when (val reason = withTimeoutOrNull(500) { told.first { it != null } }) {
                WifiManager.STATUS_LOCAL_ONLY_CONNECTION_FAILURE_USER_REJECT -> Join.Failed(final = true, why = "the question on the screen was not answered with yes")
                WifiManager.STATUS_LOCAL_ONLY_CONNECTION_FAILURE_NOT_FOUND -> Join.Failed(final = false, why = "the network was not found")
                WifiManager.STATUS_LOCAL_ONLY_CONNECTION_FAILURE_ASSOCIATION -> Join.Failed(final = false, why = "the camera did not let the phone in")
                WifiManager.STATUS_LOCAL_ONLY_CONNECTION_FAILURE_AUTHENTICATION -> Join.Failed(final = false, why = "the camera did not accept the password")
                WifiManager.STATUS_LOCAL_ONLY_CONNECTION_FAILURE_IP_PROVISIONING -> Join.Failed(final = false, why = "the camera gave the phone no address")
                WifiManager.STATUS_LOCAL_ONLY_CONNECTION_FAILURE_NO_RESPONSE -> Join.Failed(final = false, why = "the camera did not answer")
                null -> Join.Failed(final = false, unanswered = true, why = "the time was up")
                else -> Join.Failed(final = false, why = "Android does not know why ($reason)")
            }
        }
    }

    private fun gatewayOf(manager: ConnectivityManager, network: Network): String? {
        val routes = manager.getLinkProperties(network)?.routes ?: return null
        return routes.firstOrNull { it.isDefaultRoute && it.gateway is Inet4Address }?.gateway?.hostAddress
    }
}
