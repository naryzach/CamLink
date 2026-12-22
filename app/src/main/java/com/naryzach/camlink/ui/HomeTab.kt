package com.naryzach.camlink.ui

import android.os.SystemClock
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CloudSync
import androidx.compose.material.icons.filled.PhotoCamera
import androidx.compose.material.icons.filled.PhotoLibrary
import androidx.compose.material.icons.filled.Wifi
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.naryzach.camlink.camera.CameraBrand
import com.naryzach.camlink.data.CameraPrefs
import com.naryzach.camlink.data.PhotoStore
import com.naryzach.camlink.data.Settings
import com.naryzach.camlink.eos.CameraWifiHub
import com.naryzach.camlink.link.GeoText
import com.naryzach.camlink.link.CameraPairing
import com.naryzach.camlink.link.LinkBus
import com.naryzach.camlink.link.LinkService
import com.naryzach.camlink.link.Phase
import com.naryzach.camlink.link.SentFix
import com.naryzach.camlink.sync.AutoBackupController
import com.naryzach.camlink.sync.SyncPrefs
import kotlinx.coroutines.delay

/** Clean dashboard: camera connection & GPS hero card, quick actions, and live shooting toggles. */
@Composable
fun HomeTab(
    p: PermissionActions,
    onOpenSettings: () -> Unit,
    onTakePhoto: () -> Unit,
    onOpenPhotos: () -> Unit,
    onOpenSync: () -> Unit,
) {
    val settings by CameraPrefs.settings.collectAsStateWithLifecycle()
    val status by LinkBus.status.collectAsStateWithLifecycle()
    val wifiHub by CameraWifiHub.state.collectAsStateWithLifecycle()
    val syncConfig by SyncPrefs.config.collectAsStateWithLifecycle()
    val autoUi by AutoBackupController.ui.collectAsStateWithLifecycle()
    val savedPhotos by PhotoStore.items.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val now = rememberNow()

    val goPro = settings.camera?.brand == CameraBrand.GoPro
    val links = if (goPro) "Bluetooth" else "Bluetooth & GPS"
    val wifiActive = wifiHub.phase == CameraWifiHub.PhaseState.Connected
    val shutterReady = status.connected && !settings.paused
    val backedUpCount = remember(savedPhotos) { savedPhotos.count { it.isBackedUp } }

    Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(
                "CamLink",
                style = MaterialTheme.typography.headlineMedium,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.weight(1f).padding(start = 4.dp, top = 4.dp),
            )
            if (wifiActive) {
                Row(
                    Modifier
                        .clip(RoundedCornerShape(20.dp))
                        .background(MaterialTheme.colorScheme.primaryContainer)
                        .padding(horizontal = 10.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Icon(Icons.Filled.Wifi, contentDescription = null, tint = MaterialTheme.colorScheme.onPrimaryContainer, modifier = Modifier.size(14.dp))
                    Text(if (goPro) "Camera Wi-Fi" else "5 GHz Wi-Fi", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onPrimaryContainer, maxLines = 1)
                }
            }
        }

        // Hero camera & GPS status card
        StatusCard(settings, status.phase, status.detail, status.lastSent, status.sentCount, now)

        // Two-column quick actions: Remote Shutter & Photos
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            ActionTile(
                icon = Icons.Filled.PhotoCamera,
                title = "Shutter",
                subtitle = when {
                    shutterReady -> if (goPro) "Tap to shoot or stop" else "Tap to take photo"
                    settings.paused -> "Paused"
                    settings.camera != null && !settings.keepOn -> "Off"
                    status.phase == Phase.Asleep -> "Asleep: tap to wake"
                    status.phase == Phase.SwitchedOff -> "Camera is off"
                    else -> "Waiting for camera"
                },
                highlighted = shutterReady,
                onClick = onTakePhoto,
                modifier = Modifier.weight(1f),
            )
            ActionTile(
                icon = Icons.Filled.PhotoLibrary,
                title = "Photos",
                subtitle = if (backedUpCount > 0) "$backedUpCount backed up" else "Browse & download",
                highlighted = false,
                onClick = onOpenPhotos,
                modifier = Modifier.weight(1f),
            )
        }

        // a camera that no longer knows this phone has to be paired again: reconnecting to it cannot work
        if (settings.camera == null || status.phase == Phase.NeedsRepair) {
            PairCard(settings.camera?.brand ?: CameraBrand.Canon, onPair = p.pairCamera)
        } else {
            Section("Shooting & background") {
                // a paired camera is simply connected whenever it is awake; the one control is stopping that and starting it again
                if (settings.paused || !settings.keepOn) {
                    Button(
                        onClick = { if (settings.keepOn) LinkService.send(context, LinkService.ACTION_RESUME) else p.turnOn() },
                        modifier = Modifier.fillMaxWidth().height(44.dp),
                    ) { Text("Resume $links", maxLines = 1) }
                } else {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (status.phase.resting) {
                            Button(
                                onClick = { LinkService.send(context, LinkService.ACTION_RESUME) },
                                modifier = Modifier.weight(1f).height(44.dp),
                            ) { Text(if (status.phase == Phase.SwitchedOff) "Connect anyway" else "Wake camera", maxLines = 1) }
                        }
                        OutlinedButton(
                            onClick = { LinkService.send(context, LinkService.ACTION_PAUSE) },
                            modifier = Modifier.weight(1f).height(44.dp),
                        ) { Text(if (status.phase.resting) "Pause" else "Pause $links", maxLines = 1) }
                    }
                }
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
                if (syncConfig.isConfigured) {
                    SwitchRow(
                        "Auto-backup while shooting",
                        if (syncConfig.autoBackupWhileShooting)
                            autoUi.statusMessage.ifEmpty { "Backing up full-quality originals to ${syncConfig.host}" }
                        else
                            "Pulls every full-quality shot to ${syncConfig.host} as you shoot." +
                                if (goPro) " Keeps the GoPro awake with its Wi-Fi on, which drains its battery faster." else "",
                        syncConfig.autoBackupWhileShooting,
                    ) { AutoBackupController.setLiveAutoBackup(context, it) }
                } else {
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .clickable(onClick = onOpenSync),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Icon(Icons.Filled.CloudSync, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                        Column(Modifier.weight(1f)) {
                            Text("Set up full-quality auto-backup", style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium)
                            Text("Back up RAW/JPEG shots to your SFTP server as you shoot.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        TextButton(onClick = onOpenSync) { Text("Set up", maxLines = 1) }
                    }
                }
            }
        }

        if (!p.state.complete(settings.wantsLocation)) {
            Card(
                Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(16.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.tertiaryContainer),
            ) {
                Row(Modifier.padding(start = 16.dp, end = 8.dp, top = 10.dp, bottom = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        "Finish setup (${p.state.done(settings.wantsLocation)}/${p.state.total(settings.wantsLocation)}) " +
                            if (settings.wantsLocation) "for background GPS." else "to stay connected in the background.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onTertiaryContainer,
                        modifier = Modifier.weight(1f),
                    )
                    TextButton(onClick = onOpenSettings) { Text("Open", maxLines = 1) }
                }
            }
        }
        Spacer(Modifier.height(8.dp))
    }
}

@Composable
private fun ActionTile(
    icon: ImageVector,
    title: String,
    subtitle: String,
    highlighted: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val bg = if (highlighted) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainerLow
    val fg = if (highlighted) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurface
    val sub = if (highlighted) MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.78f) else MaterialTheme.colorScheme.onSurfaceVariant
    Card(
        modifier.clickable(onClick = onClick),
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = bg),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Icon(icon, contentDescription = null, tint = fg, modifier = Modifier.size(26.dp))
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, color = fg, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(subtitle, style = MaterialTheme.typography.bodySmall, color = sub, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

@Composable
private fun rememberNow(): Long {
    var now by remember { mutableLongStateOf(SystemClock.elapsedRealtime()) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                now = SystemClock.elapsedRealtime()
                delay(1_000)
            }
        }
    }
    return now
}

@Composable
private fun StatusCard(settings: Settings, phase: Phase, detail: String, lastSent: SentFix?, sentCount: Int, now: Long) {
    val shownPhase = if (settings.camera == null) Phase.NoCamera else phase
    val shownDetail = if (settings.camera == null) Phase.NoCamera.hint else detail
    Card(
        Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Box(Modifier.size(11.dp).clip(CircleShape).background(dotColor(shownPhase)))
                Text(shownPhase.title, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            settings.camera?.let {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        it.name,
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.primary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    if (settings.otherCameras.isNotEmpty()) {
                        val context = LocalContext.current
                        MenuPill(
                            label = "Switch",
                            options = settings.allCameras.map { c -> c.name },
                            selectedIndex = 0,
                            onSelect = { i -> CameraPairing.use(context, settings.allCameras[i]) },
                        )
                    }
                }
            }
            if (shownDetail.isNotEmpty()) {
                Text(shownDetail, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (lastSent != null && settings.camera?.brand?.takesLocation == true && shownPhase != Phase.Paused) {
                Spacer(Modifier.height(2.dp))
                Text(GeoText.position(lastSent.latitude, lastSent.longitude), style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                val accuracy = lastSent.accuracyM?.let { " · ±${it.toInt()} m" }.orEmpty()
                Text(
                    "${lastSent.altitudeM.toInt()} m$accuracy · ${GeoText.ago(now - lastSent.atElapsedMs)} · $sentCount sent",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun dotColor(phase: Phase): Color = when (phase) {
    Phase.Sending -> Color(0xFF2E9E5B)
    Phase.Connected, Phase.WaitingForFix -> Color(0xFF3F8EDB)
    Phase.ConfirmOnCamera, Phase.Searching, Phase.Waiting, Phase.Connecting -> Color(0xFFE0A100)
    Phase.BluetoothOff, Phase.NeedsPermission, Phase.NeedsRepair -> MaterialTheme.colorScheme.error
    Phase.Off, Phase.NoCamera, Phase.Paused, Phase.Asleep, Phase.SwitchedOff -> MaterialTheme.colorScheme.outline
}

@Composable
private fun PairCard(first: CameraBrand, onPair: (CameraBrand) -> Unit) {
    var brand by rememberSaveable(first) { mutableStateOf(first) }
    Section("Pair your camera") {
        SegmentedBar(
            options = CameraBrand.entries.map { it.label },
            selectedIndex = brand.ordinal,
            onSelect = { brand = CameraBrand.entries[it] },
        )
        Text(
            when (brand) {
                CameraBrand.Canon ->
                    "1. On the camera, open Menu → Wireless → Bluetooth settings → Pairing.\n" +
                        "2. Close Canon Camera Connect if it is open.\n" +
                        "3. Tap Pair camera below, pick your camera, and press OK on the camera."
                CameraBrand.GoPro ->
                    "1. On the GoPro (HERO9 Black or newer), swipe down, then open Preferences → Connections → Connect Device → " +
                        "GoPro Quik App. The names differ a little between models.\n" +
                        "2. Close GoPro Quik on this phone if it is open.\n" +
                        "3. Tap Pair camera below and pick your GoPro.\n\n" +
                        "A GoPro does not take the phone's location, so there is no geotagging with it."
            },
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        FilledTonalButton(onClick = { onPair(brand) }, modifier = Modifier.fillMaxWidth().height(48.dp)) {
            Text("Pair camera", maxLines = 1)
        }
    }
}
