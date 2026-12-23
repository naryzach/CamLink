package com.naryzach.camlink.ui

import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CloudSync
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.PhotoLibrary
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Videocam
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.naryzach.camlink.data.CameraPrefs
import com.naryzach.camlink.edit.EditorController
import com.naryzach.camlink.eos.PhotosController
import com.naryzach.camlink.link.CameraCommand
import com.naryzach.camlink.link.LinkBus
import com.naryzach.camlink.link.LinkService
import com.naryzach.camlink.link.Phase

private enum class Tab(val label: String, val icon: ImageVector) {
    Home("Home", Icons.Filled.Home),
    Photos("Photos", Icons.Filled.PhotoLibrary),
    Sync("Sync", Icons.Filled.CloudSync),
    Settings("Settings", Icons.Filled.Settings),
}

/**
 * The whole app: four tabs and, in the middle of the bar, the Live View button accessible from every tab. [openSync] asks for the Sync tab once;
 * [onSyncOpened] says that it is there.
 */
@Composable
fun CamLinkRoot(openSync: Boolean = false, onSyncOpened: () -> Unit = {}) {
    val p = rememberPermissionActions()
    var tab by rememberSaveable { mutableStateOf(Tab.Home) }
    val status by LinkBus.status.collectAsStateWithLifecycle()
    val settings by CameraPrefs.settings.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val haptics = LocalHapticFeedback.current
    var liveOpen by rememberSaveable { mutableStateOf(false) }

    val triggerShutter: () -> Unit = {
        when {
            settings.camera == null -> Toast.makeText(context, "Pair a camera first", Toast.LENGTH_SHORT).show()
            settings.paused -> Toast.makeText(context, "CamLink is paused. Resume on the Home tab.", Toast.LENGTH_SHORT).show()
            status.phase.resting -> {
                // the service wakes the camera and takes the shot once it answers
                Toast.makeText(context, "Waking the camera, then pressing the shutter…", Toast.LENGTH_SHORT).show()
                LinkService.send(context, LinkService.ACTION_SHOOT)
            }
            !status.connected -> Toast.makeText(context, "Camera not connected", Toast.LENGTH_SHORT).show()
            else -> {
                haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                LinkBus.send(CameraCommand.TakePhoto)
            }
        }
    }

    LaunchedEffect(openSync) {
        if (openSync) {
            tab = Tab.Sync
            liveOpen = false
            onSyncOpened()
        }
    }

    // Leaving the Photos tab lets go of the camera's Wi-Fi. Decided by the selected tab, so that opening Live View from there (the tab stays
    // selected) or turning the phone does not count as leaving.
    LaunchedEffect(tab) { if (tab == Tab.Photos) PhotosController.stay() else PhotosController.leave() }

    if (liveOpen) {
        LiveScreen(onClose = { liveOpen = false })
        return
    }

    val liveReady = settings.camera != null || settings.wifiSsid.isNotBlank() || settings.cameraIp.isNotBlank()

    // OverlayRoot lets a tab put something over the whole app, bottom bar included (the picture viewer)
    OverlayRoot {
        Scaffold(
            bottomBar = {
                BottomBar(
                    selected = tab,
                    onSelect = { tab = it },
                    liveReady = liveReady,
                    onOpenLive = {
                        if (!liveReady) {
                            Toast.makeText(context, "Pair a camera or configure Wi-Fi in Settings first", Toast.LENGTH_SHORT).show()
                        } else {
                            haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            liveOpen = true
                        }
                    },
                )
            },
        ) { inner ->
            // [inner] already leaves room for the status bar; adding statusBarsPadding() as well left an empty band above every tab
            Box(
                Modifier
                    .fillMaxSize()
                    .padding(inner),
            ) {
                when (tab) {
                    Tab.Home -> Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
                        HomeTab(
                            p = p,
                            onOpenSettings = { tab = Tab.Settings },
                            onTakePhoto = triggerShutter,
                            onOpenPhotos = { tab = Tab.Photos },
                            onOpenSync = { tab = Tab.Sync },
                        )
                    }
                    Tab.Photos -> PhotosTab()
                    Tab.Sync -> Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
                        SyncTab(p)
                    }
                    Tab.Settings -> Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
                        SettingsTab(p)
                    }
                }
            }
        }
        // above the viewer it was opened from, which is there again when it closes
        val editing by EditorController.session.collectAsStateWithLifecycle()
        editing?.let { session -> FullScreenOverlay(layer = 1) { EditorScreen(session, onClose = EditorController::close) } }
    }
}

private val BAR_HEIGHT = 64.dp
private val MAIN_BUTTON_SIZE = 68.dp
private val OVERHANG = 26.dp

@Composable
private fun BottomBar(selected: Tab, onSelect: (Tab) -> Unit, liveReady: Boolean, onOpenLive: () -> Unit) {
    // The box is as tall as the bar plus the part of the Live View circle that rises above it, so the whole circle can be tapped
    Box(Modifier.fillMaxWidth().height(BAR_HEIGHT + OVERHANG).navigationBarsPadding()) {
        Surface(Modifier.align(Alignment.BottomCenter).fillMaxWidth().height(BAR_HEIGHT), tonalElevation = 3.dp, shadowElevation = 4.dp) {
            Row(Modifier.fillMaxSize(), verticalAlignment = Alignment.CenterVertically) {
                BarItem(Tab.Home, selected, onSelect, Modifier.weight(1f))
                BarItem(Tab.Photos, selected, onSelect, Modifier.weight(1f))
                Box(Modifier.weight(1f)) // room for the center Live View button
                BarItem(Tab.Sync, selected, onSelect, Modifier.weight(1f))
                BarItem(Tab.Settings, selected, onSelect, Modifier.weight(1f))
            }
        }
        Box(
            Modifier
                .align(Alignment.TopCenter)
                .size(MAIN_BUTTON_SIZE)
                .shadow(8.dp, CircleShape)
                .clip(CircleShape)
                .background(if (liveReady) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceContainerHighest)
                .clickable(onClick = onOpenLive),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                Icons.Filled.Videocam,
                contentDescription = "Live View",
                modifier = Modifier.size(34.dp),
                tint = if (liveReady) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun BarItem(tab: Tab, selected: Tab, onSelect: (Tab) -> Unit, modifier: Modifier) {
    val active = tab == selected
    val color = if (active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
    Column(
        modifier
            .fillMaxSize()
            .clickable { onSelect(tab) },
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Icon(tab.icon, contentDescription = tab.label, tint = color)
        Text(tab.label, style = MaterialTheme.typography.labelSmall, color = color)
    }
}
