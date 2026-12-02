package com.naryzach.camlink.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.naryzach.camlink.data.PhotoStore
import com.naryzach.camlink.sync.AutoBackupController
import com.naryzach.camlink.sync.SftpAuthMode
import com.naryzach.camlink.sync.SftpConfig
import com.naryzach.camlink.sync.SyncController
import com.naryzach.camlink.sync.SyncPrefs
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

private val SYNC_TIME_FMT = DateTimeFormatter.ofPattern("MMM d, HH:mm", Locale.US)

/** Generic SFTP backup to any server (Proxmox, Linux, NAS, Windows OpenSSH, over Tailscale or LAN). */
@Composable
fun SyncTab() {
    val context = LocalContext.current
    val savedConfig by SyncPrefs.config.collectAsStateWithLifecycle()
    val meta by SyncPrefs.meta.collectAsStateWithLifecycle()
    val ui by SyncController.ui.collectAsStateWithLifecycle()
    val autoUi by AutoBackupController.ui.collectAsStateWithLifecycle()
    val photos by PhotoStore.items.collectAsStateWithLifecycle()

    val backedUpCount = remember(photos) { photos.count { it.isBackedUp } }
    val pendingCount = remember(photos) { photos.count { !it.isBackedUp && it.hasLocalSource } }

    var host by remember { mutableStateOf(savedConfig.host) }
    var portText by remember { mutableStateOf(savedConfig.port.toString()) }
    var username by remember { mutableStateOf(savedConfig.username) }
    var authMode by remember { mutableStateOf(savedConfig.authMode) }
    var password by remember { mutableStateOf(savedConfig.password) }
    var privateKey by remember { mutableStateOf(savedConfig.privateKeyPem) }
    var keyPassphrase by remember { mutableStateOf(savedConfig.keyPassphrase) }
    var remoteDir by remember { mutableStateOf(savedConfig.remoteDir) }
    var savedBanner by remember { mutableStateOf("") }

    LaunchedEffect(savedConfig.hostFingerprint) {
        if (host.isEmpty() && savedConfig.host.isNotEmpty()) host = savedConfig.host
    }

    fun draftConfig(): SftpConfig = savedConfig.copy(
        host = host.trim(),
        port = portText.toIntOrNull()?.coerceIn(1, 65535) ?: 22,
        username = username.trim(),
        authMode = authMode,
        password = password,
        privateKeyPem = privateKey,
        keyPassphrase = keyPassphrase,
        remoteDir = remoteDir.trim().ifEmpty { "/photos/camlink" },
    )

    Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("Sync", style = MaterialTheme.typography.headlineMedium, modifier = Modifier.padding(start = 4.dp, top = 4.dp))

        // Full-quality camera auto-backup card
        Section("Full-quality camera backup") {
            SwitchRow(
                "Auto-backup every shot while shooting",
                "Pulls every untouched original (RAW/JPEG/video) from the camera as you shoot and backs it up to your SFTP server automatically. Temporary staging files are deleted once verified on your server.",
                savedConfig.autoBackupWhileShooting,
            ) { on ->
                SyncPrefs.save(context, draftConfig().copy(autoBackupWhileShooting = on))
                AutoBackupController.setLiveAutoBackup(context, on)
            }
            if (autoUi.pulling) {
                Text(autoUi.statusMessage, style = MaterialTheme.typography.bodyMedium)
                val pullProg = if (autoUi.bytesTotal > 0) (autoUi.bytesDone.toFloat() / autoUi.bytesTotal).coerceIn(0f, 1f) else 0f
                LinearProgressIndicator(progress = { pullProg }, modifier = Modifier.fillMaxWidth())
                OutlinedButton(onClick = { AutoBackupController.cancelCardBackup() }, modifier = Modifier.fillMaxWidth()) {
                    Text("Stop card backup")
                }
            } else {
                if (autoUi.statusMessage.isNotEmpty()) {
                    Text(autoUi.statusMessage, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
                }
                FilledTonalButton(
                    onClick = {
                        SyncPrefs.save(context, draftConfig())
                        AutoBackupController.backupEntireCard(context)
                    },
                    enabled = draftConfig().isConfigured && !ui.testing,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text("Back up entire card now (full quality)")
                }
            }
        }

        // Backup status card
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    when {
                        backedUpCount == 0 && pendingCount == 0 -> "No files backed up or queued yet"
                        pendingCount == 0 -> "$backedUpCount ${if (backedUpCount == 1) "file" else "files"} safely backed up"
                        else -> "$backedUpCount backed up · $pendingCount queued for upload"
                    },
                    style = MaterialTheme.typography.titleMedium,
                )
                if (meta.lastSyncEpochSec > 0) {
                    val whenText = Instant.ofEpochSecond(meta.lastSyncEpochSec).atZone(ZoneId.systemDefault()).format(SYNC_TIME_FMT)
                    Text("Last sync $whenText · ${meta.lastSyncMessage}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                if (ui.running) {
                    Text(ui.statusMessage, style = MaterialTheme.typography.bodyMedium)
                    val prog = if (ui.bytesTotal > 0) (ui.bytesDone.toFloat() / ui.bytesTotal).coerceIn(0f, 1f) else 0f
                    LinearProgressIndicator(progress = { prog }, modifier = Modifier.fillMaxWidth())
                } else if (ui.statusMessage.isNotEmpty()) {
                    Text(
                        ui.statusMessage,
                        style = MaterialTheme.typography.bodySmall,
                        color = if (ui.isError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
                    )
                }
                Button(
                    onClick = {
                        SyncPrefs.save(context, draftConfig())
                        SyncController.syncNow(context)
                    },
                    enabled = !ui.running && !ui.testing && draftConfig().isConfigured && pendingCount > 0,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(if (pendingCount > 0) "Upload $pendingCount queued file(s) now" else "Everything backed up")
                }
            }
        }

        // Server settings card
        Section("SFTP server") {
            Text(
                "Back up downloaded photos to any SSH/SFTP server (Proxmox, Linux, NAS, or Windows OpenSSH) over Tailscale, home Wi-Fi, or cellular. Credentials are encrypted with Android Keystore.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = host,
                    onValueChange = { host = it; savedBanner = "" },
                    label = { Text("Host / IP") },
                    placeholder = { Text("100.x.y.z or nas.local") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                    modifier = Modifier.weight(1f),
                )
                OutlinedTextField(
                    value = portText,
                    onValueChange = { portText = it.filter(Char::isDigit).take(5); savedBanner = "" },
                    label = { Text("Port") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.fillMaxWidth(0.28f),
                )
            }
            OutlinedTextField(
                value = username,
                onValueChange = { username = it; savedBanner = "" },
                label = { Text("Username") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                FilterChip(selected = authMode == SftpAuthMode.Password, onClick = { authMode = SftpAuthMode.Password }, label = { Text("Password") })
                FilterChip(selected = authMode == SftpAuthMode.PrivateKey, onClick = { authMode = SftpAuthMode.PrivateKey }, label = { Text("SSH key") })
            }
            if (authMode == SftpAuthMode.Password) {
                OutlinedTextField(
                    value = password,
                    onValueChange = { password = it; savedBanner = "" },
                    label = { Text("Password") },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    modifier = Modifier.fillMaxWidth(),
                )
            } else {
                OutlinedTextField(
                    value = privateKey,
                    onValueChange = { privateKey = it; savedBanner = "" },
                    label = { Text("Private key (PEM / OpenSSH)") },
                    placeholder = { Text("-----BEGIN OPENSSH PRIVATE KEY-----") },
                    maxLines = 4,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = keyPassphrase,
                    onValueChange = { keyPassphrase = it; savedBanner = "" },
                    label = { Text("Key passphrase (optional)") },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            OutlinedTextField(
                value = remoteDir,
                onValueChange = { remoteDir = it; savedBanner = "" },
                label = { Text("Remote folder") },
                placeholder = { Text("/mnt/photos/camlink") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilledTonalButton(
                    onClick = {
                        val cfg = draftConfig()
                        SyncPrefs.save(context, cfg)
                        SyncController.testConnection(context, cfg)
                    },
                    enabled = !ui.testing && !ui.running && draftConfig().isConfigured,
                    modifier = Modifier.weight(1f),
                ) {
                    Text(if (ui.testing) "Testing…" else "Test connection")
                }
                OutlinedButton(
                    onClick = {
                        SyncPrefs.save(context, draftConfig())
                        savedBanner = "Saved."
                    },
                    modifier = Modifier.weight(1f),
                ) {
                    Text("Save")
                }
            }
            if (savedBanner.isNotEmpty()) {
                Text(savedBanner, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
            }
        }

        // Options & SSH host key pinning
        Section("Options") {
            SwitchRow(
                "Auto-sync downloaded photos",
                "Upload new photos in the background after you finish downloading from the camera.",
                savedConfig.autoSync,
            ) { on -> SyncPrefs.update(context) { it.copy(autoSync = on) } }
            SwitchRow(
                "Wi-Fi only",
                "Wait for an unmetered network before auto-syncing (Sync now always works).",
                savedConfig.wifiOnly,
            ) { on -> SyncPrefs.update(context) { it.copy(wifiOnly = on) } }
            if (savedConfig.hostFingerprint.isNotEmpty()) {
                Text("Pinned server key:", style = MaterialTheme.typography.labelMedium)
                Text(savedConfig.hostFingerprint, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
                TextButton(onClick = { SyncPrefs.update(context) { it.copy(hostFingerprint = "") } }) {
                    Text("Reset pinned host key")
                }
            }
        }
    }
}
