package com.naryzach.camlink.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.naryzach.camlink.BuildConfig
import com.naryzach.camlink.camera.CameraBrand
import com.naryzach.camlink.data.CameraPrefs
import com.naryzach.camlink.data.SavedCamera
import com.naryzach.camlink.data.Settings
import com.naryzach.camlink.eos.CameraWifiHub
import com.naryzach.camlink.link.CameraPairing
import com.naryzach.camlink.link.LinkBus
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter

private val RAW_DOWNLOAD_MODES = listOf("jpeg" to "JPEG", "raw" to "RAW (CR3)", "both" to "Both")

/** Cleanly organized Settings: Camera, Downloads, GPS, Clock, Setup, Direct Wi-Fi, and Diagnostics. */
@Composable
fun SettingsTab(p: PermissionActions) {
    val settings by CameraPrefs.settings.collectAsStateWithLifecycle()
    val status by LinkBus.status.collectAsStateWithLifecycle()
    val wifiHub by CameraWifiHub.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    var confirmForget by remember { mutableStateOf<SavedCamera?>(null) }

    Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(
            "Settings",
            style = MaterialTheme.typography.headlineMedium,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier.padding(start = 4.dp, top = 4.dp),
        )

        Section("Camera") {
            if (settings.camera == null) Text("No camera paired over Bluetooth.", style = MaterialTheme.typography.bodyMedium)
            for (camera in settings.allCameras) {
                val inUse = camera.address == settings.camera?.address
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(camera.name, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                        Text(
                            listOf(camera.brand.label, camera.address, if (inUse) "in use" else "").filter { it.isNotEmpty() }.joinToString(" · "),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    if (!inUse) TextButton(onClick = { CameraPairing.use(context, camera) }) { Text("Use", maxLines = 1) }
                    TextButton(onClick = { confirmForget = camera }) { Text("Forget", maxLines = 1) }
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for (brand in CameraBrand.entries) TextButton(onClick = { p.pairCamera(brand) }) { Text("Pair a ${brand.label}", maxLines = 1) }
            }
            Text(
                "Put the camera in pairing mode first. CamLink connects to one camera at a time; the others stay paired.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (settings.hasCanon) {
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
                Text("Default Canon RAW (.CR3) download format", style = MaterialTheme.typography.labelLarge)
                val rawIdx = RAW_DOWNLOAD_MODES.indexOfFirst { it.first == settings.downloadMode }.coerceAtLeast(0)
                SegmentedBar(
                    options = RAW_DOWNLOAD_MODES.map { it.second },
                    selectedIndex = rawIdx,
                    onSelect = { idx -> CameraPrefs.update { it.copy(downloadMode = RAW_DOWNLOAD_MODES[idx].first) } },
                )
            }
        }

        // Collapsible EOS Utility / manual Wi-Fi (only used when explicitly triggered, never auto-fallback)
        val directSummary = when {
            settings.cameraIp.isNotBlank() -> "Manual IP: ${settings.cameraIp}"
            settings.wifiSsid.isNotBlank() -> "Saved SSID: ${settings.wifiSsid}"
            else -> "Optional — automatic via Bluetooth"
        }
        if (settings.hasCanon) Collapsible(
            title = "EOS Utility / manual Wi-Fi",
            summary = directSummary,
            initiallyExpanded = settings.camera == null,
        ) {
            Text(
                "With Bluetooth paired, CamLink wakes 5 GHz Wi-Fi automatically. " +
                    "Saved EOS Utility Wi-Fi details are never tried automatically — they only pre-fill the manual EOS Utility prompt if you choose it.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            OutlinedTextField(
                value = settings.wifiSsid,
                onValueChange = { v -> CameraPrefs.update { it.copy(wifiSsid = v.trim()) } },
                label = { Text("Camera Wi-Fi SSID") },
                placeholder = { Text("EOSR6m2-...") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            OutlinedTextField(
                value = settings.wifiPass,
                onValueChange = { v -> CameraPrefs.update { it.copy(wifiPass = v) } },
                label = { Text("Camera Wi-Fi password") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            OutlinedTextField(
                value = settings.cameraIp,
                onValueChange = { v -> CameraPrefs.update { it.copy(cameraIp = v.trim()) } },
                label = { Text("Manual camera IP (optional)") },
                placeholder = { Text("192.168.1.2") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                modifier = Modifier.fillMaxWidth(),
            )
        }

        if (settings.wantsLocation) Section("GPS") {
            Text("Send position every", style = MaterialTheme.typography.labelLarge)
            val intIdx = Settings.INTERVALS.indexOf(settings.intervalSec).coerceAtLeast(0)
            SegmentedBar(
                options = Settings.INTERVALS.map { "${it}s" },
                selectedIndex = intIdx,
                onSelect = { idx -> CameraPrefs.update { it.copy(intervalSec = Settings.INTERVALS[idx]) } },
            )
            Text("Accuracy", style = MaterialTheme.typography.labelLarge)
            SegmentedBar(
                options = listOf("Precise (GPS)", "Balanced"),
                selectedIndex = if (settings.precise) 0 else 1,
                onSelect = { idx -> CameraPrefs.update { it.copy(precise = idx == 0) } },
            )
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
            SwitchRow(
                "Buzz when GPS connects",
                "Short double buzz when GPS reconnects after the camera wakes up.",
                settings.buzz,
            ) { on -> CameraPrefs.update { it.copy(buzz = on) } }
            Text(
                "The camera's own auto power off decides when it sleeps. CamLink then leaves it alone, and sends GPS again when you wake it.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        Section("Map") {
            SwitchRow(
                "Load maps from OpenStreetMap",
                "To see where your photos were taken. The server of openstreetmap.org then knows which area you look at.",
                settings.mapAllowed,
            ) { on -> CameraPrefs.update { it.copy(mapAllowed = on) } }
        }

        Section("Camera clock") {
            val zone = ZoneId.systemDefault()
            Text(
                "Phone time: " + ZonedDateTime.now(zone).format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm 'in' VV")),
                style = MaterialTheme.typography.bodyMedium,
            )
            SwitchRow(
                "Auto-sync camera clock",
                "Sets the camera's clock automatically whenever Wi-Fi connects (on a GoPro, Bluetooth too)" +
                    if (settings.wantsLocation) ", and includes UTC time in every GPS fix." else ".",
                settings.autoTime,
            ) { on -> CameraPrefs.update { it.copy(autoTime = on) } }
        }

        Section("Setup & permissions") {
            SetupRows(p, settings.wantsLocation)
        }

        // Diagnostics (moved out of Live View!)
        Text(
            "Diagnostics",
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier.padding(start = 4.dp, top = 6.dp),
        )
        LogCard(status.log)
        if (settings.hasCanon) CameraDiagnosticsCard(wifiHub.props)

        Text(
            "CamLink ${BuildConfig.VERSION_NAME}",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(start = 4.dp, top = 4.dp, bottom = 8.dp),
        )
        Spacer(Modifier.height(4.dp))
    }

    confirmForget?.let { camera ->
        AlertDialog(
            onDismissRequest = { confirmForget = null },
            title = { Text("Forget ${camera.name}?") },
            text = {
                Text(
                    (if (camera.brand.takesLocation) "GPS stops for it. " else "") +
                        "To pair again, put the camera in pairing mode first. It is also worth removing this phone from the camera's own list.",
                )
            },
            confirmButton = { TextButton(onClick = { confirmForget = null; CameraPairing.forget(context, camera) }) { Text("Forget") } },
            dismissButton = { TextButton(onClick = { confirmForget = null }) { Text("Cancel") } },
        )
    }
}
