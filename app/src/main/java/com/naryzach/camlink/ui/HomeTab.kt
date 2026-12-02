package com.naryzach.camlink.ui

import android.content.Intent
import android.os.SystemClock
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.naryzach.camlink.data.CameraPrefs
import com.naryzach.camlink.data.Settings
import com.naryzach.camlink.eos.CameraWifiHub
import com.naryzach.camlink.link.GeoText
import com.naryzach.camlink.link.LinkBus
import com.naryzach.camlink.link.LinkService
import com.naryzach.camlink.link.Phase
import com.naryzach.camlink.link.SentFix
import com.naryzach.camlink.sync.AutoBackupController
import com.naryzach.camlink.sync.SyncPrefs
import kotlinx.coroutines.delay

/** The first tab: is the camera connected, is GPS flowing, pause/resume, and a nudge to finish setup. */
@Composable
fun HomeTab(p: PermissionActions, onOpenSettings: () -> Unit, onOpenLive: () -> Unit) {
    val settings by CameraPrefs.settings.collectAsStateWithLifecycle()
    val status by LinkBus.status.collectAsStateWithLifecycle()
    val wifiHub by CameraWifiHub.state.collectAsStateWithLifecycle()
    val syncConfig by SyncPrefs.config.collectAsStateWithLifecycle()
    val autoUi by AutoBackupController.ui.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val now = rememberNow()

    Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("CamLink", style = MaterialTheme.typography.headlineMedium, modifier = Modifier.padding(start = 4.dp, top = 4.dp))

        StatusCard(settings, status.phase, status.detail, status.lastSent, status.sentCount, now)

        if (settings.camera == null) {
            PairCard(onPair = p.pairCamera)
        } else {
            LinkCard(settings, onKeepOn = p.setKeepOn)
        }

        Card(Modifier.fillMaxWidth()) {
            Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Live view and settings", style = MaterialTheme.typography.titleMedium)
                    Text(
                        if (wifiHub.phase == CameraWifiHub.PhaseState.Connected)
                            "Camera Wi-Fi active (${wifiHub.model}) — opens instantly."
                        else
                            "Over 5 GHz Wi-Fi: see what the camera sees, change ISO, aperture, shutter, drive & AF, take photos and sync clock.",
                        style = MaterialTheme.typography.bodySmall,
                        color = if (wifiHub.phase == CameraWifiHub.PhaseState.Connected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                FilledTonalButton(onClick = onOpenLive, modifier = Modifier.padding(start = 12.dp)) { Text("Open") }
            }
        }

        if (syncConfig.isConfigured) {
            Card(Modifier.fillMaxWidth()) {
                Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Auto-backup while shooting", style = MaterialTheme.typography.titleMedium)
                        Text(
                            if (syncConfig.autoBackupWhileShooting)
                                autoUi.statusMessage.ifEmpty { "Pulling full-quality originals to ${syncConfig.host} (${autoUi.sessionCount} this session)" }
                            else
                                "Off · Turn on to back up every shot in full quality (RAW/JPEG) as you shoot.",
                            style = MaterialTheme.typography.bodySmall,
                            color = if (syncConfig.autoBackupWhileShooting) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Switch(
                        checked = syncConfig.autoBackupWhileShooting,
                        onCheckedChange = { AutoBackupController.setLiveAutoBackup(context, it) },
                        modifier = Modifier.padding(start = 12.dp),
                    )
                }
            }
        }

        if (!p.state.complete) {
            Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.tertiaryContainer)) {
                Row(Modifier.padding(start = 16.dp, end = 8.dp, top = 8.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        "Finish setup (${p.state.doneCount} of ${PermState.TOTAL}) so GPS keeps working with the screen off.",
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.weight(1f),
                    )
                    TextButton(onClick = onOpenSettings) { Text("Open") }
                }
            }
        }
    }
}

@Composable
private fun LinkCard(settings: Settings, onKeepOn: (Boolean) -> Unit) {
    val context = LocalContext.current
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Keep GPS on", style = MaterialTheme.typography.titleMedium)
                    Text(
                        "Connects when the camera turns on and shares this phone's position while connected.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(checked = settings.keepOn, onCheckedChange = onKeepOn, modifier = Modifier.padding(start = 12.dp))
            }
            if (settings.keepOn) {
                if (settings.paused) {
                    Button(onClick = { LinkService.send(context, LinkService.ACTION_RESUME) }, modifier = Modifier.fillMaxWidth()) { Text("Resume") }
                } else {
                    OutlinedButton(onClick = { LinkService.send(context, LinkService.ACTION_PAUSE) }, modifier = Modifier.fillMaxWidth()) {
                        Text("Pause (let the camera sleep)")
                    }
                }
            }
        }
    }
}

@Composable
private fun rememberNow(): Long {
    var now by remember { mutableLongStateOf(SystemClock.elapsedRealtime()) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(lifecycle) {
        // tick once a second, only while the screen is showing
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
    Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh)) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Box(Modifier.size(12.dp).clip(CircleShape).background(dotColor(shownPhase)))
                Text(shownPhase.title, style = MaterialTheme.typography.titleLarge)
            }
            if (shownDetail.isNotEmpty()) {
                Text(shownDetail, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            settings.camera?.let {
                Text(it.name, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (lastSent != null && settings.camera != null && shownPhase != Phase.Paused) {
                Text(GeoText.position(lastSent.latitude, lastSent.longitude), style = MaterialTheme.typography.bodyLarge)
                val accuracy = lastSent.accuracyM?.let { " · ±${it.toInt()} m" }.orEmpty()
                Text(
                    "${lastSent.altitudeM.toInt()} m$accuracy · sent ${GeoText.ago(now - lastSent.atElapsedMs)} · $sentCount sent",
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
    Phase.Off, Phase.NoCamera, Phase.Paused -> MaterialTheme.colorScheme.outline
}

@Composable
private fun PairCard(onPair: () -> Unit) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("Pair your camera", style = MaterialTheme.typography.titleMedium)
            Text(
                "1. On the camera, open the Bluetooth pairing screen (Menu, Wireless communication settings, Bluetooth settings, Pairing).\n" +
                    "2. Close Camera Connect on this phone if it is running.\n" +
                    "3. Tap the button, pick your camera, then press OK when the camera asks.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            FilledTonalButton(onClick = onPair, modifier = Modifier.fillMaxWidth()) { Text("Pair camera") }
        }
    }
}
