package com.naryzach.camlink.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Key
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
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.naryzach.camlink.sync.BackupSender
import com.naryzach.camlink.sync.SftpAuthMode
import com.naryzach.camlink.sync.SftpConfig
import com.naryzach.camlink.sync.SyncPrefs

/** The user's SFTP server: open while it is not set up, a line that sums it up afterwards. */
@Composable
fun ServerForm(saved: SftpConfig) {
    val context = LocalContext.current
    val trial by BackupSender.trial.collectAsStateWithLifecycle()
    var host by remember { mutableStateOf(saved.host) }
    var portText by remember { mutableStateOf(saved.port.toString()) }
    var username by remember { mutableStateOf(saved.username) }
    var authMode by remember { mutableStateOf(saved.authMode) }
    var password by remember { mutableStateOf(saved.password) }
    var privateKey by remember { mutableStateOf(saved.privateKeyPem) }
    var keyPassphrase by remember { mutableStateOf(saved.keyPassphrase) }
    var remoteDir by remember { mutableStateOf(saved.remoteDir) }
    var galleryUrl by remember { mutableStateOf(saved.galleryUrl) }
    var banner by remember { mutableStateOf("") }

    fun changed() {
        banner = ""
        BackupSender.forgetTrial()
    }

    fun draft(): SftpConfig {
        val port = portText.toIntOrNull()?.coerceIn(1, 65535) ?: 22
        val sameServer = host.trim() == saved.host && port == saved.port
        return saved.copy(
            host = host.trim(),
            port = port,
            username = username.trim(),
            authMode = authMode,
            password = password,
            privateKeyPem = privateKey,
            keyPassphrase = keyPassphrase,
            remoteDir = remoteDir.trim().ifEmpty { "/photos" },
            hostFingerprint = if (sameServer) saved.hostFingerprint else "", // another server has another key
            galleryUrl = galleryUrl.trim(),
        )
    }

    val keyFilePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            val loaded = runCatching {
                context.contentResolver.openInputStream(uri)?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
            }.getOrNull()?.trim()
            changed()
            if (!loaded.isNullOrEmpty() && loaded.contains("PRIVATE KEY")) {
                privateKey = loaded
                authMode = SftpAuthMode.PrivateKey
                banner = "SSH key loaded. Tap Save and test."
            } else {
                banner = "That file does not look like an SSH private key."
            }
        }
    }

    Collapsible(
        title = "SFTP server",
        summary = if (saved.isConfigured) "${saved.username}@${saved.host}:${saved.port} · ${saved.remoteDir}" else "Not set up yet",
        initiallyExpanded = !saved.isConfigured,
    ) {
        Text(
            "Any server you can log in to with SSH or SFTP works: a NAS, SFTPGo, Proxmox, Linux, Windows. The password or key is stored encrypted on this phone.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(
                value = host,
                onValueChange = { host = it; changed() },
                label = { Text("Host / IP") },
                placeholder = { Text("100.x.y.z") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                modifier = Modifier.weight(1f),
            )
            OutlinedTextField(
                value = portText,
                onValueChange = { portText = it.filter(Char::isDigit).take(5); changed() },
                label = { Text("Port") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                modifier = Modifier.fillMaxWidth(0.28f),
            )
        }
        OutlinedTextField(
            value = username,
            onValueChange = { username = it; changed() },
            label = { Text("Username") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        SegmentedBar(
            options = listOf("Password", "SSH key"),
            selectedIndex = if (authMode == SftpAuthMode.Password) 0 else 1,
            onSelect = { idx -> authMode = if (idx == 0) SftpAuthMode.Password else SftpAuthMode.PrivateKey; changed() },
        )
        if (authMode == SftpAuthMode.Password) {
            OutlinedTextField(
                value = password,
                onValueChange = { password = it; changed() },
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
                Text(if (privateKey.isBlank()) " Import SSH key file" else " Replace SSH key file", maxLines = 1)
            }
            OutlinedTextField(
                value = privateKey,
                onValueChange = { privateKey = it; changed() },
                label = { Text("Private key (PEM / OpenSSH)") },
                placeholder = { Text("-----BEGIN EC PRIVATE KEY-----") },
                visualTransformation = PasswordVisualTransformation(),
                maxLines = 4,
                modifier = Modifier.fillMaxWidth(),
            )
            OutlinedTextField(
                value = keyPassphrase,
                onValueChange = { keyPassphrase = it; changed() },
                label = { Text("Key passphrase (optional)") },
                singleLine = true,
                visualTransformation = PasswordVisualTransformation(),
                modifier = Modifier.fillMaxWidth(),
            )
        }
        OutlinedTextField(
            value = remoteDir,
            onValueChange = { remoteDir = it; changed() },
            label = { Text("Folder on the server") },
            placeholder = { Text("/photos") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
            value = galleryUrl,
            onValueChange = { galleryUrl = it; changed() },
            label = { Text("Web gallery address (optional, e.g. Immich)") },
            placeholder = { Text("http://server:2283") },
            singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
            modifier = Modifier.fillMaxWidth(),
        )
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilledTonalButton(
                onClick = {
                    banner = ""
                    SyncPrefs.save(context, draft())
                    BackupSender.test()
                },
                enabled = !trial.running && draft().isConfigured,
                modifier = Modifier.weight(1.6f).height(46.dp),
            ) { Text(if (trial.running) "Testing…" else "Save and test", maxLines = 1) }
            OutlinedButton(
                onClick = {
                    changed()
                    SyncPrefs.save(context, draft())
                    banner = "Saved."
                    BackupSender.kick()
                },
                enabled = !trial.running,
                modifier = Modifier.weight(1f).height(46.dp),
            ) { Text("Save", maxLines = 1) }
        }
        val message = banner.ifEmpty { trial.message }
        if (message.isNotEmpty()) {
            Text(
                message,
                style = MaterialTheme.typography.bodySmall,
                color = if (banner.isEmpty() && trial.isProblem) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
            )
        }
        if (saved.hostFingerprint.isNotEmpty()) {
            Text("The server's key", style = MaterialTheme.typography.labelMedium)
            Text(saved.hostFingerprint, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
            TextButton(onClick = { SyncPrefs.update(context) { it.copy(hostFingerprint = "") } }) { Text("Reset (after reinstalling the server)", maxLines = 1) }
        }
    }
}
