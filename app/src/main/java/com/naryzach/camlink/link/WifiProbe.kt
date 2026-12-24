package com.naryzach.camlink.link

import android.content.Context
import com.naryzach.camlink.data.CameraPrefs
import com.naryzach.camlink.data.Hex
import com.naryzach.camlink.ptp.PtpIp
import com.naryzach.camlink.ptp.PtpIpClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.net.SocketFactory

/**
 * Research tool: joins the camera's own Wi-Fi network, says hello over PTP/IP, opens a session and reads the camera's device info,
 * and writes what happened to the log. Everything it learns is what the real photo, live view and settings features will build on.
 */
object WifiProbe {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var job: Job? = null

    val running: Boolean get() = job?.isActive == true

    fun start(context: Context) {
        if (running) {
            LinkBus.log("wifi test: already running")
            return
        }
        val app = context.applicationContext
        job = scope.launch { run(app) }
    }

    private suspend fun run(context: Context) {
        val settings = CameraPrefs.current
        val log: (String) -> Unit = { LinkBus.log("wifi: $it") }
        if (settings.wifiSsid.isBlank() || settings.wifiPass.isBlank()) {
            log("enter the camera's Wi-Fi name and password in Settings first")
            return
        }
        // a stable id makes the camera recognize this phone next time; reuse the Bluetooth identity if there is one
        val guid = settings.camera?.idHex?.let { Hex.decode(it) } ?: ByteArray(16) { (it + 1).toByte() }
        val joined = (CameraWifi.join(context, settings.wifiSsid, settings.wifiPass, log = log) as? Join.Joined)?.network
        if (joined == null) {
            log("could not join the camera's network (wrong password? camera not showing its Wi-Fi screen? you declined?)")
            return
        }
        try {
            // Android needs a moment after the network appears before it lets the app use it
            delay(1_500)
            val factory: SocketFactory = try {
                joined.network.socketFactory.also { it.createSocket().close() }
            } catch (e: Exception) {
                log("could not bind a socket to the camera's network (${e.message}); binding the whole app to it instead: ${joined.bindProcess()}")
                SocketFactory.getDefault()
            }
            withContext(Dispatchers.IO) {
                PtpIpClient(factory, joined.host, log = log).use { client ->
                    log("saying hello on port ${PtpIp.PORT}; if the camera asks to connect, press OK on it")
                    when (val hello = client.connect(guid, "CamLink")) {
                        is PtpIpClient.Connected.Refused -> log("the camera refused: reason ${hello.reason}")
                        is PtpIpClient.Connected.Yes -> {
                            log("connected to '${hello.cameraName}' (connection ${hello.connectionNumber})")
                            val open = client.operation(PtpIp.OP_OPEN_SESSION, 1)
                            log("OpenSession -> 0x%04x".format(open.code))
                            val info = client.operation(PtpIp.OP_GET_DEVICE_INFO)
                            log("GetDeviceInfo -> 0x%04x, ${info.data.size} bytes".format(info.code))
                            val device = PtpIp.parseDeviceInfo(info.data)
                            if (device == null) {
                                log("could not read the device info")
                            } else {
                                log("${device.manufacturer} ${device.model} (${device.deviceVersion}), vendor 0x%x '${device.vendorDescription}'".format(device.vendorExtensionId))
                                log("${device.operations.size} operations, ${device.events.size} events, ${device.properties.size} properties")
                                log("operations: " + device.operations.joinToString(" ") { "%04x".format(it) })
                            }
                            runCatching { client.operation(PtpIp.OP_CLOSE_SESSION) }
                        }
                    }
                }
            }
        } catch (e: Exception) {
            log("failed: ${e.javaClass.simpleName}: ${e.message}")
        } finally {
            joined.close()
            log("left the camera's network")
        }
    }
}
