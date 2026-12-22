package com.naryzach.camlink.ui

import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Key
import androidx.compose.material.icons.filled.OpenInNew
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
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
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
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

/** Cleanly organized SFTP backup: status & upload queue, live full-quality camera backup, and collapsible SFTP server config. */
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
    var galleryUrl by remember { mutableStateOf(savedConfig.galleryUrl) }
    var savedBanner by remember { mutableStateOf("") }

    val keyFilePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            val loaded = runCatching {
                context.contentResolver.openInputStream(uri)?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
            }.getOrNull()?.trim()
            if (!loaded.isNullOrEmpty() && loaded.contains("PRIVATE KEY")) {
                privateKey = loaded
                authMode = SftpAuthMode.PrivateKey
                savedBanner = "SSH private key loaded — tap Test or Save."
            } else {
                savedBanner = "Selected file doesn't look like a PEM/OpenSSH private key."
            }
        }
    }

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
        remoteDir = remoteDir.trim().ifEmpty { "/photos" },
        galleryUrl = galleryUrl.trim(),
    )

    Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(
            "Sync",
            style = MaterialTheme.typography.headlineMedium,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier.padding(start = 4.dp, top = 4.dp),
        )

        // 1. Backup status & upload queue
        Card(
            Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(16.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh),
        ) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    when {
                        backedUpCount == 0 && pendingCount == 0 -> "No files backed up yet"
                        pendingCount == 0 -> "$backedUpCount ${if (backedUpCount == 1) "file" else "files"} backed up"
                        else -> "$backedUpCount backed up · $pendingCount queued"
                    },
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                if (meta.lastSyncEpochSec > 0) {
                    val whenText = Instant.ofEpochSecond(meta.lastSyncEpochSec).atZone(ZoneId.systemDefault()).format(SYNC_TIME_FMT)
                    Text("Last sync $whenText · ${meta.lastSyncMessage}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                if (ui.running) {
                    Text(ui.statusMessage, style = MaterialTheme.typography.bodySmall)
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
                    modifier = Modifier.fillMaxWidth().height(46.dp),
                ) {
                    Text(if (pendingCount > 0) "Upload $pendingCount queued file(s)" else "All caught up", maxLines = 1)
                }
                if (savedConfig.galleryUrl.isNotBlank()) {
                    OutlinedButton(
                        onClick = {
                            runCatching {
                                context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(savedConfig.galleryUrl.trim())))
                            }
                        },
                        modifier = Modifier.fillMaxWidth().height(44.dp),
                    ) {
                        Icon(Icons.Filled.OpenInNew, contentDescription = null, modifier = Modifier.size(16.dp))
                        Text(" Open web gallery (Immich)", maxLines = 1)
                    }
                }
            }
        }

        // 2. Full-quality live camera backup
        Section("Full-quality camera backup") {
            SwitchRow(
                "Auto-backup while shooting",
                "Pulls every untouched RAW/JPEG/video from the camera as you shoot and uploads to SFTP (temporary staging copies auto-delete after backup). Keeps a GoPro awake with its Wi-Fi on, which drains its battery faster.",
                savedConfig.autoBackupWhileShooting,
            ) { on ->
                SyncPrefs.save(context, draftConfig().copy(autoBackupWhileShooting = on))
                AutoBackupController.setLiveAutoBackup(context, on)
            }
            if (autoUi.pulling) {
                Text(autoUi.statusMessage, style = MaterialTheme.typography.bodySmall)
                val pullProg = if (autoUi.bytesTotal > 0) (autoUi.bytesDone.toFloat() / autoUi.bytesTotal).coerceIn(0f, 1f) else 0f
                LinearProgressIndicator(progress = { pullProg }, modifier = Modifier.fillMaxWidth())
                OutlinedButton(
                    onClick = { AutoBackupController.cancelCardBackup() },
                    modifier = Modifier.fillMaxWidth().height(44.dp),
                ) { Text("Stop card backup", maxLines = 1) }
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
                    modifier = Modifier.fillMaxWidth().height(46.dp),
                ) {
                    Text("Back up entire card (full quality)", maxLines = 1)
                }
            }
        }

        // 3. Collapsible SFTP Server configuration (auto-open when unconfigured, tidy summary once set up)
        val serverSummary = if (savedConfig.isConfigured) "${savedConfig.username}@${savedConfig.host}:${savedConfig.port} · ${savedConfig.remoteDir}" else "Not configured yet"
        Collapsible(
            title = "SFTP server",
            summary = serverSummary,
            initiallyExpanded = !savedConfig.isConfigured,
        ) {
            Text(
                "Works with any SSH/SFTP server (NAS, Proxmox, Linux, Windows OpenSSH) over Tailscale, Wi-Fi, or cellular. Credentials are encrypted in Android Keystore.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = host,
                    onValueChange = { host = it; savedBanner = "" },
                    label = { Text("Host / IP") },
                    placeholder = { Text("100.x.y.z") },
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
            SegmentedBar(
                options = listOf("Password", "SSH key"),
                selectedIndex = if (authMode == SftpAuthMode.Password) 0 else 1,
                onSelect = { idx -> authMode = if (idx == 0) SftpAuthMode.Password else SftpAuthMode.PrivateKey },
            )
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
                OutlinedButton(
                    onClick = { keyFilePicker.launch(arrayOf("*/*")) },
                    modifier = Modifier.fillMaxWidth().height(44.dp),
                ) {
                    Icon(Icons.Filled.Key, contentDescription = null, modifier = Modifier.size(16.dp))
                    Text(
                        if (privateKey.isBlank()) " Import SSH key file" else " Replace SSH key file",
                        maxLines = 1,
                    )
                }
                OutlinedTextField(
                    value = privateKey,
                    onValueChange = { privateKey = it; savedBanner = "" },
                    label = { Text("Private key (PEM / OpenSSH)") },
                    placeholder = { Text("-----BEGIN EC PRIVATE KEY-----") },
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
                placeholder = { Text("/photos") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            OutlinedTextField(
                value = galleryUrl,
                onValueChange = { galleryUrl = it; savedBanner = "" },
                label = { Text("Web gallery URL (optional, e.g. Immich)") },
                placeholder = { Text("http://nas.local:2283") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                modifier = Modifier.fillMaxWidth(),
            )
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilledTonalButton(
                    onClick = {
                        val cfg = draftConfig()
                        SyncPrefs.save(context, cfg)
                        SyncController.testConnection(context, cfg)
                    },
                    enabled = !ui.testing && !ui.running && draftConfig().isConfigured,
                    modifier = Modifier.weight(1f).height(46.dp),
                ) {
                    Text(if (ui.testing) "Testing…" else "Test", maxLines = 1)
                }
                OutlinedButton(
                    onClick = {
                        SyncPrefs.save(context, draftConfig())
                        savedBanner = "Saved."
                    },
                    modifier = Modifier.weight(1f).height(46.dp),
                ) {
                    Text("Save", maxLines = 1)
                }
            }
            if (savedBanner.isNotEmpty()) {
                Text(savedBanner, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
            }
        }

        // 4. Sync behavior options & pinned host key
        Section("Options") {
            SwitchRow(
                "Auto-sync downloaded photos",
                "Upload photos automatically after manual downloads.",
                savedConfig.autoSync,
            ) { on -> SyncPrefs.update(context) { it.copy(autoSync = on) } }
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
            SwitchRow(
                "Wi-Fi only",
                "Wait for unmetered Wi-Fi before background uploads (turn off to upload live over cellular/Tailscale while shooting).",
                savedConfig.wifiOnly,
            ) { on -> SyncPrefs.update(context) { it.copy(wifiOnly = on) } }
            if (savedConfig.hostFingerprint.isNotEmpty()) {
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
                Text("Pinned SSH host key", style = MaterialTheme.typography.labelMedium)
                Text(savedConfig.hostFingerprint, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
                TextButton(onClick = { SyncPrefs.update(context) { it.copy(hostFingerprint = "") } }) {
                    Text("Reset pinned host key", maxLines = 1)
                }
            }
        }

        Spacer(Modifier.height(8.dp))
    }
}
