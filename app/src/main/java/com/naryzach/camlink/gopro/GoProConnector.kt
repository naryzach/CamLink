package com.naryzach.camlink.gopro

import android.net.Network
import java.io.IOException

/** Opens the Wi-Fi side of a GoPro once the phone has joined the camera's network. */
object GoProConnector {
    /** For the debug build: talk to a pretend camera at this host and port over the phone's own network. Never set otherwise. */
    @Volatile
    var pretendHost: String? = null

    sealed interface Result {
        class Connected(val camera: GoProCamera) : Result
        class Failed(val reason: String) : Result
    }

    fun connect(network: Network?, onPreviewSize: (Int, Int) -> Unit, log: (String) -> Unit): Result {
        val http = GoProHttp(pretendHost ?: GoProHttp.DEFAULT_HOST) { url -> network?.openConnection(url) ?: url.openConnection() }
        val preview = GoProPreview(bind = { network?.bindSocket(it) }, onSize = onPreviewSize, log = log)
        val camera = GoProCamera(http, preview, log)
        var last: IOException? = null
        // the network is up a moment before the camera's web server is
        repeat(TRIES) {
            try {
                camera.open()
                return Result.Connected(camera)
            } catch (e: IOException) {
                last = e
                log("the camera is not answering yet: ${e.javaClass.simpleName} ${e.message ?: ""}".trim())
                Thread.sleep(700)
            }
        }
        val message = last?.message.orEmpty()
        if (message.contains("EPERM") || message.contains("Operation not permitted")) {
            return Result.Failed("Blocked by an active VPN (Tailscale). Open Tailscale → Settings → Split Tunneling and exclude CamLink, then tap Try again.")
        }
        return Result.Failed("Joined the GoPro's Wi-Fi, but the camera does not answer.")
    }

    private const val TRIES = 6
}
