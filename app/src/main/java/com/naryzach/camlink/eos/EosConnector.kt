package com.naryzach.camlink.eos

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import com.naryzach.camlink.link.VpnPause
import com.naryzach.camlink.ptp.PtpIpClient
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI
import java.net.URL
import javax.net.SocketFactory

/**
 * Finds a Canon camera on the phone's current network and introduces CamLink to it, the way Canon's EOS Utility does (seen in a packet capture):
 * UPnP discovery, then the camera's description page fetched by "wsCDeviceDetector", then the PTP/IP hello. Without the description fetch the
 * camera keeps asking for "EOS Utility on the computer" and ignores the hello.
 */
object EosConnector {
    private const val SERVICE = "urn:schemas-canon-com:service:ICPO-WFTEOSSystemService:1"
    private const val SMARTPHONE_SERVICE = "urn:schemas-canon-com:service:ICPO-SmartPhoneEOSSystemService:1"
    private const val DESCRIPTION_PORT = 49152
    private const val UNPAIRED_TARGET_SUFFIX = "ffffffffffff"

    /**
     * Parses Canon's <X_targetId>uuid:...</X_targetId> from /upnp/CameraDevDesc.xml into PTP/IP wire GUID bytes.
     * Canon formats the 16-byte GUID as little-endian {u32, u16, u16, u8[8]}, so the first three fields are reversed back.
     * Returns null when absent or when the camera reports the unpaired sentinel (ending in FFFFFFFFFFFF).
     */
    fun parseTargetGuid(xml: String): ByteArray? {
        val hex = Regex("<[^>]*X_targetId[^>]*>uuid:([0-9a-fA-F-]+)</[^>]*X_targetId>")
            .find(xml)?.groupValues?.get(1)
            ?.replace("-", "")
            ?.lowercase()
            ?.takeIf { it.length == 32 } ?: return null
        if (hex.endsWith(UNPAIRED_TARGET_SUFFIX)) return null
        return com.naryzach.camlink.data.Hex.decode(hex).apply {
            reverse(0, 4)
            reverse(4, 6)
            reverse(6, 8)
        }
    }

    /**
     * Makes the phone use its Wi-Fi network for this app, even though that network has no internet (the camera's own network never does,
     * and Android would otherwise send everything over mobile data). Returns the network's gateway: on the camera's own network that IS the camera.
     */
    @Suppress("DEPRECATION")
    fun bindToWifi(context: Context, log: (String) -> Unit = {}): String? {
        val manager = context.applicationContext.getSystemService(ConnectivityManager::class.java) ?: return null
        val wifi = manager.allNetworks.firstOrNull { manager.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true }
        if (wifi == null) {
            log("the phone is not connected to a Wi-Fi network")
            return null
        }
        val bound = manager.bindProcessToNetwork(wifi)
        val gateway = manager.getLinkProperties(wifi)?.routes?.firstOrNull { it.isDefaultRoute && it.gateway is Inet4Address }?.gateway?.hostAddress
        log("using the Wi-Fi network (bound: $bound), gateway $gateway")
        return gateway
    }

    /** Gives the phone's other networks back to the app. */
    fun release(context: Context) {
        context.applicationContext.getSystemService(ConnectivityManager::class.java)?.bindProcessToNetwork(null)
    }

    /** Fetches /upnp/CameraDevDesc.xml over a raw socket (Android's HttpURLConnection rejects some Canon HTTP replies). */
    fun fetchDescription(host: String, factory: SocketFactory = SocketFactory.getDefault(), log: (String) -> Unit = {}): String? = runCatching {
        factory.createSocket().use { socket ->
            socket.connect(InetSocketAddress(host, DESCRIPTION_PORT), 3_000)
            socket.soTimeout = 3_000
            socket.getOutputStream().write(
                "GET /upnp/CameraDevDesc.xml HTTP/1.1\r\nUser-Agent: wsCDeviceDetector\r\nHost: $host:$DESCRIPTION_PORT\r\nCache-Control: no-cache\r\nConnection: close\r\n\r\n".toByteArray(),
            )
            String(socket.getInputStream().readBytes(), Charsets.UTF_8)
        }
    }.onFailure { log("description fetch failed: ${it.javaClass.simpleName} ${it.message ?: ""}".trim()) }.getOrNull()

    /** True when [host] answers the Canon description page. */
    fun isCanon(host: String): Boolean = fetchDescription(host)?.contains("Canon", ignoreCase = true) == true

    /** The camera's address: [hint] if given, else the Wi-Fi gateway if that is a Canon camera, else whoever answers the Canon discovery search. */
    fun discover(context: Context, hint: String, timeoutMs: Int = 6_000, log: (String) -> Unit = {}): String? {
        if (hint.isNotBlank()) return hint.trim()
        bindToWifi(context, log)?.let { gateway ->
            if (isCanon(gateway)) {
                log("the camera is the Wi-Fi gateway: $gateway")
                return gateway
            }
        }
        val wifi = context.applicationContext.getSystemService(WifiManager::class.java)
        // Android drops incoming multicast to save battery unless an app holds this lock
        val lock = runCatching { wifi?.createMulticastLock("camlink-ssdp")?.apply { setReferenceCounted(false); acquire() } }.getOrNull()
        // One socket per local address, so the search goes out on every network the phone has (home Wi-Fi, the camera's network, or its own hotspot)
        val sockets = localAddresses().mapNotNull { address ->
            runCatching { DatagramSocket(InetSocketAddress(address, 0)).also { it.soTimeout = 150 } }.getOrNull()
        }
        try {
            val requests = listOf(SMARTPHONE_SERVICE, SERVICE).map { svc ->
                ("M-SEARCH * HTTP/1.1\r\nHost:239.255.255.250:1900\r\nMan:\"ssdp:discover\"\r\nMX:2\r\nST:$svc\r\n\r\n").toByteArray()
            }
            val group = InetAddress.getByName("239.255.255.250")
            sockets.forEach { socket ->
                requests.forEach { req -> runCatching { socket.send(DatagramPacket(req, req.size, group, 1900)) } }
            }
            val end = System.currentTimeMillis() + timeoutMs
            val buffer = ByteArray(2048)
            while (System.currentTimeMillis() < end) {
                for (socket in sockets) {
                    val packet = DatagramPacket(buffer, buffer.size)
                    try {
                        socket.receive(packet)
                    } catch (e: java.net.SocketTimeoutException) {
                        continue
                    }
                    val text = String(packet.data, 0, packet.length, Charsets.ISO_8859_1)
                    val location = text.lineSequence().firstOrNull { it.startsWith("LOCATION:", ignoreCase = true) }?.substringAfter(':')?.trim() ?: continue
                    if (!text.contains("Canon", ignoreCase = true)) continue
                    val host = runCatching { URI(location).host }.getOrNull() ?: packet.address.hostAddress
                    log("found a Canon camera at $host")
                    return host
                }
            }
        } finally {
            sockets.forEach { runCatching { it.close() } }
            lock?.release()
        }
        return null
    }

    /** The phone's own private IPv4 addresses, one per network it is on. */
    private fun localAddresses(): List<InetAddress> = runCatching {
        java.net.NetworkInterface.getNetworkInterfaces().toList()
            .filter { it.isUp && !it.isLoopback }
            .flatMap { it.inetAddresses.toList() }
            .filter { it is Inet4Address && it.isSiteLocalAddress }
    }.getOrDefault(emptyList())

    /** Fetches the description page three times, as EOS Utility's detector does. The camera uses this to notice that a computer is looking for it. */
    fun describe(host: String, log: (String) -> Unit = {}) {
        repeat(3) {
            // a plain socket, because the camera's reply is not always accepted by Android's HTTP classes
            runCatching {
                Socket().use { socket ->
                    socket.connect(InetSocketAddress(host, DESCRIPTION_PORT), 3_000)
                    socket.soTimeout = 3_000
                    socket.getOutputStream().write(
                        "GET /upnp/CameraDevDesc.xml HTTP/1.1\r\nUser-Agent: wsCDeviceDetector\r\nHost: $host:$DESCRIPTION_PORT\r\nCache-Control: no-cache\r\n\r\n".toByteArray(),
                    )
                    socket.getInputStream().readBytes()
                }
            }.onFailure { log("description fetch failed: ${it.javaClass.simpleName}") }
        }
    }

    sealed interface Result {
        class Connected(val camera: EosCamera) : Result
        class Failed(val reason: String) : Result
    }

    /**
     * Connects to a camera on an already-joined [network] (from BLE Wi-Fi handoff or direct Wi-Fi join):
     * sends smartphone SSDP discovery bound to [network], reads /upnp/CameraDevDesc.xml (decoding X_targetId when paired),
     * then opens the PTP/IP + EOS session with minimal wait and one fast retry if the camera's PTP listener is still waking.
     */
    fun connectOverNetwork(
        context: Context,
        network: android.net.Network,
        host: String,
        fallbackGuid: ByteArray,
        friendlyName: String = android.os.Build.MODEL.ifBlank { "CamLink" },
        answerTimeoutMs: Int = 12_000,
        log: (String) -> Unit = {},
    ): Result {
        val factory = network.socketFactory
        val t0 = System.currentTimeMillis()
        // Send smartphone SSDP M-SEARCH bound directly to the camera's Wi-Fi network so it returns in ~20ms on reply
        runCatching {
            val wifi = context.applicationContext.getSystemService(WifiManager::class.java)
            val lock = runCatching { wifi?.createMulticastLock("camlink-ssdp")?.apply { setReferenceCounted(false); acquire() } }.getOrNull()
            try {
                val req = ("M-SEARCH * HTTP/1.1\r\nHost:239.255.255.250:1900\r\nMan:\"ssdp:discover\"\r\nMX:2\r\nST:$SMARTPHONE_SERVICE\r\n\r\n").toByteArray()
                val group = InetAddress.getByName("239.255.255.250")
                DatagramSocket().use { sock ->
                    runCatching { network.bindSocket(sock) }
                    sock.soTimeout = 350
                    repeat(2) { sock.send(DatagramPacket(req, req.size, group, 1900)) }
                    val buf = ByteArray(2048)
                    val pkt = DatagramPacket(buf, buf.size)
                    runCatching { sock.receive(pkt) }
                }
            } finally {
                lock?.release()
            }
        }
        val desc = fetchDescription(host, factory, log)
        val guid = desc?.let(::parseTargetGuid) ?: fallbackGuid
        // Brief pause for the camera's PTP/IP listener to arm after the description GET
        Thread.sleep(250)
        return openPtpWithRetry(factory, host, guid, friendlyName, answerTimeoutMs, log).also {
            log("PTP/IP setup took ${System.currentTimeMillis() - t0} ms")
        }
    }

    /**
     * Finds a SocketFactory for an active internet-capable network (cellular, home Wi-Fi, or VPN),
     * so that the photos on the server can be looked at while CamLink is also bound to the camera's no-internet SoftAP.
     */
    fun findInternetSocketFactory(context: Context, wifiOnly: Boolean = false): SocketFactory? = findInternetNetwork(context, wifiOnly)?.socketFactory

    @Suppress("DEPRECATION")
    fun findInternetNetwork(context: Context, wifiOnly: Boolean = false): Network? {
        val cm = context.applicationContext.getSystemService(ConnectivityManager::class.java) ?: return null
        val candidates = cm.allNetworks.mapNotNull { net ->
            val caps = cm.getNetworkCapabilities(net) ?: return@mapNotNull null
            if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) return@mapNotNull null
            if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) &&
                !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
            ) return@mapNotNull null
            if (wifiOnly && !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)) return@mapNotNull null
            net to caps
        }
        // Prefer VPN (e.g. Tailscale) > unmetered Wi-Fi > cellular
        val chosen = candidates.firstOrNull { it.second.hasTransport(NetworkCapabilities.TRANSPORT_VPN) }
            ?: candidates.firstOrNull { it.second.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) }
            ?: candidates.firstOrNull()
        return chosen?.first
    }

    private fun openPtpWithRetry(
        factory: SocketFactory,
        host: String,
        guid: ByteArray,
        friendlyName: String,
        answerTimeoutMs: Int,
        log: (String) -> Unit,
    ): Result {
        var lastErr: Exception? = null
        for (attempt in 1..2) {
            val client = PtpIpClient(factory, host, log = log)
            try {
                when (val hello = client.connect(guid, friendlyName, answerTimeoutMs = answerTimeoutMs)) {
                    is PtpIpClient.Connected.Refused -> {
                        client.close()
                        return Result.Failed("The camera refused the Wi-Fi connection (reason ${hello.reason}).")
                    }
                    is PtpIpClient.Connected.Yes -> {
                        val camera = EosCamera(client, log)
                        camera.open()
                        return Result.Connected(camera)
                    }
                }
            } catch (e: Exception) {
                client.close()
                lastErr = e
                val retryable = e is java.net.ConnectException || e is java.io.EOFException
                if (attempt == 1 && retryable) {
                    log("camera PTP/IP waking up (${e.javaClass.simpleName}); retrying in 600 ms")
                    Thread.sleep(600)
                } else {
                    break
                }
            }
        }
        val msg = lastErr?.message.orEmpty()
        if (msg.contains("EPERM", ignoreCase = true) || msg.contains("Operation not permitted", ignoreCase = true)) {
            return Result.Failed(VpnPause.BLOCKED)
        }
        return Result.Failed("Could not talk to the camera at $host: ${lastErr?.javaClass?.simpleName ?: ""} $msg".trim())
    }

    /** Direct Wi-Fi connection without BLE (supports both "Connect to smartphone" and "EOS Utility" modes). */
    fun connect(
        context: Context,
        hint: String,
        guid: ByteArray,
        name: String = android.os.Build.MODEL.ifBlank { "CamLink" },
        answerTimeoutMs: Int = 15_000,
        log: (String) -> Unit = {},
    ): Result {
        val host = discover(context, hint, timeoutMs = 2_500, log = log)
            ?: return Result.Failed(
                "No camera found. Either pair over Bluetooth for automatic Wi-Fi, or on the camera open " +
                    "\"Connect to smartphone\" / \"EOS Utility\" and enter the camera's Wi-Fi name and password in CamLink.",
            )
        val desc = fetchDescription(host, SocketFactory.getDefault(), log)
        val effectiveGuid = desc?.let(::parseTargetGuid) ?: guid
        Thread.sleep(300)
        return openPtpWithRetry(SocketFactory.getDefault(), host, effectiveGuid, name, answerTimeoutMs, log)
    }
}
