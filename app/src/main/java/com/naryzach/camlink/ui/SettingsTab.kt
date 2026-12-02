package com.naryzach.camlink.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.naryzach.camlink.BuildConfig
import com.naryzach.camlink.data.CameraPrefs
import com.naryzach.camlink.data.Settings
import com.naryzach.camlink.link.CameraPairing
import com.naryzach.camlink.link.LinkBus
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter

/** One scrolling page with everything showing (no collapsed sections), grouped by what it is about. */
@Composable
fun SettingsTab(p: PermissionActions) {
    val settings by CameraPrefs.settings.collectAsStateWithLifecycle()
    val status by LinkBus.status.collectAsStateWithLifecycle()
    val context = LocalContext.current
    var confirmForget by remember { mutableStateOf(false) }

    Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("Settings", style = MaterialTheme.typography.headlineMedium, modifier = Modifier.padding(start = 4.dp, top = 4.dp))

        Section("Camera") {
            val camera = settings.camera
            if (camera == null) {
                Text("No camera paired.", style = MaterialTheme.typography.bodyMedium)
                TextButton(onClick = p.pairCamera) { Text("Pair a camera") }
            } else {
                Text(camera.name, style = MaterialTheme.typography.bodyLarge)
                Text(camera.address, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Row {
                    TextButton(onClick = p.pairCamera) { Text("Pair a different camera") }
                    TextButton(onClick = { confirmForget = true }) { Text("Forget") }
                }
            }
        }

        Section("Camera Wi-Fi") {
            Text(
                "With Bluetooth paired, CamLink wakes and joins your camera's 5 GHz Wi-Fi automatically (exclude CamLink from any VPN such as Tailscale split tunneling). " +
                    "To connect from scratch without Bluetooth, open \"Connect to smartphone\" on the camera and enter its Wi-Fi name and password below.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            OutlinedTextField(
                value = settings.wifiSsid,
                onValueChange = { v -> CameraPrefs.update { it.copy(wifiSsid = v.trim()) } },
                label = { Text("Direct Wi-Fi network name / SSID (optional)") },
                placeholder = { Text("EOSR6m2-...") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            OutlinedTextField(
                value = settings.wifiPass,
                onValueChange = { v -> CameraPrefs.update { it.copy(wifiPass = v) } },
                label = { Text("Direct Wi-Fi password (optional)") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            OutlinedTextField(
                value = settings.cameraIp,
                onValueChange = { v -> CameraPrefs.update { it.copy(cameraIp = v.trim()) } },
                label = { Text("Camera IP address (optional)") },
                placeholder = { Text("192.168.1.2") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                modifier = Modifier.fillMaxWidth(),
            )
            Text("Default RAW (.CR3) download format", style = MaterialTheme.typography.labelLarge)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf("jpeg" to "JPEG", "raw" to "RAW (CR3)", "both" to "JPEG + RAW").forEach { (key, label) ->
                    FilterChip(
                        selected = settings.downloadMode == key,
                        onClick = { CameraPrefs.update { it.copy(downloadMode = key) } },
                        label = { Text(label) },
                    )
                }
            }
        }

        Section("GPS") {
            Text("Send position every", style = MaterialTheme.typography.labelLarge)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Settings.INTERVALS.forEach { seconds ->
                    FilterChip(
                        selected = settings.intervalSec == seconds,
                        onClick = { CameraPrefs.update { it.copy(intervalSec = seconds) } },
                        label = { Text("$seconds s") },
                    )
                }
            }
            Text("Accuracy", style = MaterialTheme.typography.labelLarge)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(selected = settings.precise, onClick = { CameraPrefs.update { it.copy(precise = true) } }, label = { Text("Precise") })
                FilterChip(selected = !settings.precise, onClick = { CameraPrefs.update { it.copy(precise = false) } }, label = { Text("Balanced (less battery)") })
            }
            SwitchRow(
                "Buzz when GPS connects",
                "A short double buzz when GPS reaches the camera again after it was asleep or off.",
                settings.buzz,
            ) { on -> CameraPrefs.update { it.copy(buzz = on) } }
        }

        Section("Camera clock") {
            val zone = ZoneId.systemDefault()
            Text(
                "Phone time: " + ZonedDateTime.now(zone).format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm 'in' VV")),
                style = MaterialTheme.typography.bodyMedium,
            )
            SwitchRow(
                "Keep the camera's clock in sync",
                "Sets the camera's clock automatically whenever Live View connects, and includes exact UTC time in every GPS fix.",
                settings.autoTime,
            ) { on -> CameraPrefs.update { it.copy(autoTime = on) } }
            Text(
                "Some Canon cameras also have their own \"Auto time setting\" for a connected phone; turn it on in the camera's menu if you find it.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        Section("Setup and battery") {
            SetupRows(p)
        }

        LogCard(status.log)

        Text(
            "CamLink ${BuildConfig.VERSION_NAME}",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(start = 4.dp, top = 8.dp, bottom = 8.dp),
        )
    }

    if (confirmForget) {
        AlertDialog(
            onDismissRequest = { confirmForget = false },
            title = { Text("Forget this camera?") },
            text = { Text("GPS stops. To pair again, put the camera in pairing mode first. It is also worth removing this phone from the camera's own list.") },
            confirmButton = { TextButton(onClick = { confirmForget = false; CameraPairing.forget(context) }) { Text("Forget") } },
            dismissButton = { TextButton(onClick = { confirmForget = false }) { Text("Cancel") } },
        )
    }
}
