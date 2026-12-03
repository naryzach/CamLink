package com.naryzach.camlink.ui

import android.content.Intent
import android.provider.Settings
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Wifi
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.naryzach.camlink.data.CameraPrefs

/**
 * Guided manual fallback dialog for connecting via the camera's EOS Utility / Direct Wi-Fi mode.
 * Never triggered automatically — only shown when the user explicitly chooses it from a slow-connection
 * prompt or failed connection screen.
 */
@Composable
fun EosUtilityDialog(
    onJoinWifi: (ssid: String, password: String) -> Unit,
    onUseCurrentWifi: () -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val saved = CameraPrefs.current
    var ssid by remember { mutableStateOf(saved.wifiSsid) }
    var password by remember { mutableStateOf(saved.wifiPass) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Connect via EOS Utility Wi-Fi") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    "Use this only if automatic Bluetooth Wi-Fi isn't available:",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    "1. On your camera, open Menu → Wireless → Remote control (EOS Utility) → Add a device to connect to.\n" +
                        "2. Enter the new SSID and Password shown on the camera screen below.\n" +
                        "3. Tap Join camera Wi-Fi — Android will pop up a Wi-Fi connect prompt; then press OK on the camera.",
                    style = MaterialTheme.typography.bodySmall,
                )
                OutlinedTextField(
                    value = ssid,
                    onValueChange = { ssid = it },
                    label = { Text("Camera Wi-Fi name (SSID)") },
                    placeholder = { Text("EOSR6m2-...") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = password,
                    onValueChange = { password = it },
                    label = { Text("Password") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(
                        onClick = {
                            runCatching {
                                context.startActivity(Intent(Settings.ACTION_WIFI_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                            }
                        },
                        modifier = Modifier.weight(1f),
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp),
                    ) {
                        Icon(Icons.Filled.Wifi, contentDescription = null, modifier = Modifier.size(16.dp))
                        Text(" Wi-Fi settings", maxLines = 1)
                    }
                    FilledTonalButton(
                        onClick = {
                            onDismiss()
                            onUseCurrentWifi()
                        },
                        modifier = Modifier.weight(1f),
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp),
                    ) {
                        Text("Already joined", maxLines = 1)
                    }
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    onJoinWifi(ssid.trim(), password)
                    onDismiss()
                },
                enabled = ssid.isNotBlank(),
            ) {
                Text("Join camera Wi-Fi", fontWeight = FontWeight.SemiBold, maxLines = 1)
            }
        },
        dismissButton = {
            Row {
                if (ssid.isNotEmpty() || password.isNotEmpty()) {
                    TextButton(onClick = { ssid = ""; password = "" }) {
                        Text("Clear", maxLines = 1)
                    }
                }
                TextButton(onClick = onDismiss) {
                    Text("Keep waiting", maxLines = 1)
                }
            }
        },
    )
}
