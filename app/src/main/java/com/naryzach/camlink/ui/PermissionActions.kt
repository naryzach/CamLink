package com.naryzach.camlink.ui

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings as AndroidSettings
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.core.content.ContextCompat
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.LifecycleResumeEffect
import com.naryzach.camlink.camera.CameraBrand
import com.naryzach.camlink.data.CameraPrefs
import com.naryzach.camlink.link.CameraPairing
import com.naryzach.camlink.link.LinkService

/** What the user has allowed, plus the actions that ask for the rest. Shared by the Home and Settings tabs. */
class PermissionActions(
    val state: PermState,
    val askNearby: () -> Unit,
    val askLocation: () -> Unit,
    val askBackground: () -> Unit,
    val askNotifications: () -> Unit,
    val askBattery: () -> Unit,
    val openAppSettings: () -> Unit,
    val pairCamera: (CameraBrand) -> Unit,
    /** Starts the link again after it was turned off (from the notification, or by a failed pairing). */
    val turnOn: () -> Unit,
)

@SuppressLint("BatteryLife")
@Composable
fun rememberPermissionActions(): PermissionActions {
    val context = LocalContext.current
    var perms by remember { mutableStateOf(PermState.read(context)) }
    LifecycleResumeEffect(Unit) {
        perms = PermState.read(context)
        onPauseOrDispose { }
    }
    fun refresh() {
        perms = PermState.read(context)
    }

    val nearby = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { refresh() }
    // Phones set up before CamLink listened to the camera have "Nearby devices" allowed, but not the listening part of it. Android adds
    // that part without asking the user again, once the app requests it.
    LaunchedEffect(Unit) {
        fun granted(permission: String) = ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED
        if (granted(Manifest.permission.BLUETOOTH_CONNECT) && !granted(Manifest.permission.BLUETOOTH_SCAN)) {
            nearby.launch(arrayOf(Manifest.permission.BLUETOOTH_SCAN))
        }
    }
    val location = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { refresh() }
    val background = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { refresh() }
    val notifications = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { refresh() }
    val battery = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { refresh() }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { }

    val askNearby = { nearby.launch(arrayOf(Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_SCAN)) }
    val askLocation = { location.launch(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)) }
    return PermissionActions(
        state = perms,
        askNearby = { askNearby() },
        askLocation = { askLocation() },
        askBackground = { if (!perms.location) askLocation() else background.launch(Manifest.permission.ACCESS_BACKGROUND_LOCATION) },
        askNotifications = { notifications.launch(Manifest.permission.POST_NOTIFICATIONS) },
        askBattery = {
            battery.launch(Intent(AndroidSettings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:${context.packageName}")))
        },
        openAppSettings = {
            context.startActivity(
                Intent(AndroidSettings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        },
        pairCamera = { brand ->
            if (!perms.nearby) {
                askNearby()
            } else {
                CameraPairing.start(
                    context,
                    brand,
                    onPending = { picker.launch(IntentSenderRequest.Builder(it).build()) },
                    onError = { Toast.makeText(context, it, Toast.LENGTH_LONG).show() },
                )
            }
        },
        turnOn = {
            when {
                !perms.nearby -> askNearby()
                !perms.location && CameraPrefs.current.camera?.brand?.takesLocation != false -> askLocation()
                else -> {
                    CameraPrefs.update { it.copy(keepOn = true, paused = false) }
                    LinkService.start(context)
                }
            }
        },
    )
}
