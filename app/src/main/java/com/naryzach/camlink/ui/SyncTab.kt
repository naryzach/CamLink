package com.naryzach.camlink.ui

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.OpenInNew
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.naryzach.camlink.data.CameraPrefs
import com.naryzach.camlink.link.LinkService
import com.naryzach.camlink.link.VpnPause
import com.naryzach.camlink.sync.BackupController
import com.naryzach.camlink.sync.BackupSender
import com.naryzach.camlink.sync.SftpConfig
import com.naryzach.camlink.sync.SyncPrefs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

private val SENT_FMT = DateTimeFormatter.ofPattern("MMM d, HH:mm", Locale.US)

/** The backup: how it stands, what it does by itself, and the server it goes to. */
@Composable
fun SyncTab(p: PermissionActions) {
    val config by SyncPrefs.config.collectAsStateWithLifecycle()
    LaunchedEffect(Unit) { withContext(Dispatchers.IO) { BackupSender.count() } }

    Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(
            "Sync",
            style = MaterialTheme.typography.headlineMedium,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier.padding(start = 4.dp, top = 4.dp),
        )
        BackupCard(config, p)
        // the server comes first as long as there is none, and does not move away when it has just been saved
        val serverFirst = rememberSaveable { !config.isConfigured }
        if (serverFirst) ServerForm(config)
        AutomaticSection(config)
        if (!serverFirst) ServerForm(config)
        Spacer(Modifier.height(8.dp))
    }
}

/** How many of the camera's files are known to be on the server. */
@Composable
fun rememberOnServer(): Int {
    val changes by BackupController.ledger.changes.collectAsStateWithLifecycle()
    val count by produceState(0, changes) { value = withContext(Dispatchers.IO) { BackupController.ledger.uploaded } }
    return count
}

/** How the automatic backup stands, looked at again every few seconds. */
@Composable
fun rememberStanding(): String {
    val options by SyncPrefs.options.collectAsStateWithLifecycle()
    val settings by CameraPrefs.settings.collectAsStateWithLifecycle()
    val standing by produceState("", options, settings.paused, settings.keepOn, settings.pauseTailscale) {
        while (true) {
            value = withContext(Dispatchers.IO) { BackupController.standing() }
            delay(2_000)
        }
    }
    return standing
}

@Composable
private fun BackupCard(config: SftpConfig, p: PermissionActions) {
    val context = LocalContext.current
    val options by SyncPrefs.options.collectAsStateWithLifecycle()
    val memory by SyncPrefs.memory.collectAsStateWithLifecycle()
    val settings by CameraPrefs.settings.collectAsStateWithLifecycle()
    val fetch by BackupController.ui.collectAsStateWithLifecycle()
    val send by BackupSender.ui.collectAsStateWithLifecycle()
    val waiting by BackupSender.waiting.collectAsStateWithLifecycle()
    val onServer = rememberOnServer()
    val standing = rememberStanding()
    val resting = settings.camera != null && (settings.paused || !settings.keepOn)

    Card(
        Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(
                when {
                    onServer == 0 && waiting == 0 -> "Nothing backed up yet"
                    waiting == 0 -> "${photos(onServer)} on your server"
                    onServer == 0 -> "${photos(waiting)} waiting on the phone"
                    else -> "$onServer on your server · $waiting waiting on the phone"
                },
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
            )
            if (memory.lastSentSec > 0) {
                Muted("Last sent " + Instant.ofEpochSecond(memory.lastSentSec).atZone(ZoneId.systemDefault()).format(SENT_FMT))
            }

            if (fetch.fetching) Progress(fetch.message, fetch.number, fetch.total, fetch.bytes, fetch.totalBytes)
            else Outcome(fetch.message, fetch.isProblem)
            if (send.sending) Progress(send.message, send.number, send.total, send.bytes, send.totalBytes)
            else Outcome(send.message, send.isProblem)
            if (!fetch.fetching && options.automatic && standing.isNotEmpty() && standing != fetch.message) Muted(standing)

            if (resting && options.automatic) {
                Button(
                    onClick = { if (settings.keepOn) LinkService.send(context, LinkService.ACTION_RESUME) else p.turnOn() },
                    modifier = Modifier.fillMaxWidth().height(46.dp),
                ) { Text("Resume CamLink", maxLines = 1) }
            } else if (fetch.fetching) {
                OutlinedButton(onClick = { BackupController.stop() }, modifier = Modifier.fillMaxWidth().height(46.dp)) { Text("Stop", maxLines = 1) }
            } else {
                Button(
                    onClick = { BackupController.getNow() },
                    enabled = config.isConfigured && settings.camera != null && !resting,
                    modifier = Modifier.fillMaxWidth().height(46.dp),
                ) { Text("Get new photos now", maxLines = 1) }
            }
            if (waiting > 0 && !send.sending && !fetch.fetching) {
                OutlinedButton(
                    onClick = { BackupSender.sendNow() },
                    enabled = config.isConfigured,
                    modifier = Modifier.fillMaxWidth().height(44.dp),
                ) { Text("Send now", maxLines = 1) }
            }
            if (config.galleryUrl.isNotBlank()) {
                OutlinedButton(
                    onClick = { runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(config.galleryUrl.trim()))) } },
                    modifier = Modifier.fillMaxWidth().height(44.dp),
                ) {
                    Icon(Icons.Filled.OpenInNew, contentDescription = null, modifier = Modifier.size(16.dp))
                    Text(" Open web gallery (Immich)", maxLines = 1)
                }
            }
        }
    }
}

@Composable
private fun AutomaticSection(config: SftpConfig) {
    val context = LocalContext.current
    val options by SyncPrefs.options.collectAsStateWithLifecycle()
    val memory by SyncPrefs.memory.collectAsStateWithLifecycle()
    val settings by CameraPrefs.settings.collectAsStateWithLifecycle()
    val fetch by BackupController.ui.collectAsStateWithLifecycle()
    val tailscale = remember { VpnPause.tailscaleInstalled(context) }
    var askForAll by remember { mutableStateOf(false) }

    Section("Automatic backup") {
        SwitchRow(
            "Back up new photos by itself",
            "Once the camera is switched off, CamLink gets the new photos from its card in full quality and sends them to your server, sorted by day. " +
                "The phone leaves its Wi-Fi for that, so CamLink waits until you have put the phone away.",
            options.automatic,
        ) { BackupController.setAutomatic(it) }
        if (tailscale) {
            Line()
            SwitchRow(
                "Pause Tailscale for the camera",
                "Android keeps apps that go through a VPN out of the camera's Wi-Fi. CamLink can switch Tailscale off while it is there, and on again afterwards. " +
                    "Your other apps are without Tailscale for that time too.",
                settings.pauseTailscale,
            ) { on -> CameraPrefs.update { it.copy(pauseTailscale = on) } }
        }
        Line()
        SwitchRow("Videos too", "They are large, so getting them takes long and uses the camera's battery.", options.videos) { BackupController.setVideos(it) }
        Line()
        SwitchRow("Photos saved on the phone too", "What you download from the camera or edit in CamLink. It also stays on the phone.", options.phonePhotos) { on ->
            SyncPrefs.setOptions { it.copy(phonePhotos = on) }
            BackupSender.kick()
        }
        Line()
        SwitchRow("Send over Wi-Fi only", "Turn this off to send over mobile data as well.", options.wifiOnly) { on ->
            SyncPrefs.setOptions { it.copy(wifiOnly = on) }
            BackupSender.kick()
        }
        if (options.automatic) {
            Line()
            SwitchRow("Only while the phone is charging", "Applies to getting photos from the camera.", options.onlyWhileCharging) { on ->
                SyncPrefs.setOptions { it.copy(onlyWhileCharging = on) }
            }
        }
        if (options.sinceSec == 0L) {
            Line()
            Muted("Older photos on the camera's cards are backed up as well.")
            TextButton(onClick = { BackupController.onlyNew() }) { Text("Only new ones from now on", maxLines = 1) }
        } else if (memory.leftOut > 0) {
            Line()
            Muted("${memory.leftOut} older ${if (memory.leftOut == 1) "photo" else "photos"} on the camera's cards (${BackupSender.size(memory.leftOutBytes)}) are not backed up.")
            TextButton(onClick = { askForAll = true }, enabled = config.isConfigured && !fetch.fetching) { Text("Back them up too…", maxLines = 1) }
        }
    }

    if (askForAll) {
        AlertDialog(
            onDismissRequest = { askForAll = false },
            title = { Text("Back up ${memory.leftOut} older photos?") },
            text = {
                Text(
                    "That is ${BackupSender.size(memory.leftOutBytes)}. Getting it from the camera takes about ${hours(memory.leftOutBytes)} and drains its battery. " +
                        "You can stop at any time; CamLink then goes on in parts whenever the camera is switched off.\n\n" +
                        "It is quicker to put the card into a computer and copy the photos to ${config.folder} on the server yourself. CamLink looks there first " +
                        "and gets only what is missing.",
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    askForAll = false
                    BackupController.getEverything()
                }) { Text("Start") }
            },
            dismissButton = { TextButton(onClick = { askForAll = false }) { Text("Cancel") } },
        )
    }
}

/** At the 75 megabits a second that a Canon R6 Mark II sends. */
private fun hours(bytes: Long): String {
    val minutes = bytes / 9_300_000 / 60
    return if (minutes < 2) "a minute" else if (minutes < 90) "$minutes minutes" else "${(minutes + 30) / 60} hours"
}

private fun photos(n: Int): String = BackupController.photos(n)

@Composable
private fun Line() = HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))

@Composable
private fun Muted(text: String) = Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)

@Composable
private fun Outcome(message: String, isProblem: Boolean) {
    if (message.isEmpty()) return
    Text(message, style = MaterialTheme.typography.bodySmall, color = if (isProblem) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary)
}

/** What is being copied, and how far all of it is. */
@Composable
private fun Progress(message: String, number: Int, total: Int, bytes: Long, totalBytes: Long) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(message, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
            if (total > 1) Text("$number of $total", style = MaterialTheme.typography.bodySmall, maxLines = 1)
        }
        if (total > 0) {
            val file = if (totalBytes > 0) (bytes.toFloat() / totalBytes).coerceIn(0f, 1f) else 0f
            LinearProgressIndicator(progress = { (number - 1 + file) / total }, modifier = Modifier.fillMaxWidth())
        } else {
            LinearProgressIndicator(Modifier.fillMaxWidth())
        }
    }
}
