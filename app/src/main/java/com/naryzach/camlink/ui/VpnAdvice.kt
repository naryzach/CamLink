package com.naryzach.camlink.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import com.naryzach.camlink.data.CameraPrefs
import com.naryzach.camlink.link.VpnPause

/** What helps when a VPN has kept CamLink out of the camera's network. [accept] goes with a tap on [button]. */
class VpnAdvice(val text: String, val button: String, val accept: () -> Unit)

/** Null when [message], the reason why connecting failed, has nothing to do with a VPN. */
@Composable
fun rememberVpnAdvice(message: String): VpnAdvice? {
    val context = LocalContext.current
    return remember(message) {
        when {
            message != VpnPause.BLOCKED -> null
            !VpnPause.throughTailscale(context) -> VpnAdvice("Switch the VPN off for now, or leave CamLink out of it in its settings.", "Try again") {}
            CameraPrefs.current.pauseTailscale -> VpnAdvice("Tailscale did not switch off by itself. Switch it off in the Tailscale app.", "Try again") {}
            else -> VpnAdvice(
                "CamLink can switch Tailscale off while it uses the camera's Wi-Fi, and on again afterwards. Your other apps are without it for that time too.",
                "Allow it and try again",
            ) { CameraPrefs.update { it.copy(pauseTailscale = true) } }
        }
    }
}
