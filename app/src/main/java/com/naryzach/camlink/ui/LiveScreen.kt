package com.naryzach.camlink.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.PhotoCamera
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.naryzach.camlink.eos.Eos
import com.naryzach.camlink.eos.EosValues
import com.naryzach.camlink.eos.LiveController

private class Setting(val title: String, val prop: Int)

private val SIMPLE = listOf(
    Setting("ISO", Eos.PROP_ISO),
    Setting("Aperture", Eos.PROP_AV),
    Setting("Shutter speed", Eos.PROP_TV),
    Setting("Exposure compensation", Eos.PROP_EXP_COMP),
    Setting("White balance", Eos.PROP_WB),
)

private val ADVANCED_SETTINGS = listOf(
    Setting("Drive mode", Eos.PROP_DRIVE_MODE),
    Setting("Metering mode", Eos.PROP_METERING),
    Setting("AF area", Eos.PROP_AF_METHOD),
)

/** Live view over Wi-Fi, with the shutter and the camera's settings. "Simple" shows the handful most people touch; "Advanced" adds the rest. */
@Composable
fun LiveScreen(onClose: () -> Unit) {
    val ui by LiveController.ui.collectAsStateWithLifecycle()
    val context = LocalContext.current
    var advanced by rememberSaveable { mutableStateOf(false) }
    var picking by remember { mutableStateOf<Setting?>(null) }

    DisposableEffect(Unit) {
        LiveController.connect(context)
        onDispose { LiveController.disconnect() }
    }
    BackHandler(onBack = onClose)

    Column(
        Modifier
            .statusBarsPadding()
            .navigationBarsPadding()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onClose) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back") }
            Column(Modifier.weight(1f)) {
                Text("Live view", style = MaterialTheme.typography.titleLarge)
                if (ui.model.isNotEmpty()) Text(ui.model, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }

        when (ui.phase) {
            LiveController.Phase.Idle, LiveController.Phase.Connecting -> StatusBlock(ui.message.ifEmpty { "Connecting…" }, busy = true)
            LiveController.Phase.Failed -> {
                StatusBlock(ui.message, busy = false)
                Button(onClick = { LiveController.retry(context) }, modifier = Modifier.fillMaxWidth()) { Text("Try again") }
                Text(
                    "When Bluetooth is connected, CamLink wakes and joins the camera's 5 GHz Wi-Fi automatically. " +
                        "Without Bluetooth, you can enter your camera's Wi-Fi name & password under Settings → Camera Wi-Fi (from the camera's \"Connect to smartphone\" screen). " +
                        "Make sure CamLink is excluded from any VPN (such as Tailscale split tunneling).",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            LiveController.Phase.Connected -> Connected(ui, advanced, onAdvanced = { advanced = it }, onPick = { picking = it })
        }
    }

    picking?.let { setting ->
        PickerDialog(setting, ui, onDismiss = { picking = null })
    }
}

@Composable
private fun StatusBlock(text: String, busy: Boolean) {
    Card(Modifier.fillMaxWidth()) {
        Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            if (busy) CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.dp)
            Text(text, style = MaterialTheme.typography.bodyMedium)
        }
    }
}

@Composable
private fun Connected(ui: LiveController.UiState, advanced: Boolean, onAdvanced: (Boolean) -> Unit, onPick: (Setting) -> Unit) {
    // the picture
    Box(
        Modifier
            .fillMaxWidth()
            .aspectRatio(3f / 2f)
            .clip(RoundedCornerShape(12.dp))
            .background(Color.Black),
        contentAlignment = Alignment.Center,
    ) {
        val frame = ui.frame
        if (frame != null) {
            Image(bitmap = frame, contentDescription = "Live view", modifier = Modifier.fillMaxWidth(), contentScale = ContentScale.Fit)
        } else {
            Text(if (ui.liveView) "Waiting for the camera…" else "Live view is off", color = Color.White.copy(alpha = 0.7f))
        }
        Row(
            Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .background(Color.Black.copy(alpha = 0.45f))
                .padding(horizontal = 12.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            listOf(Eos.PROP_TV, Eos.PROP_AV, Eos.PROP_ISO, Eos.PROP_EXP_COMP).forEach { prop ->
                Text(
                    ui.props[prop]?.let { EosValues.label(prop, it) } ?: "—",
                    color = Color.White,
                    style = MaterialTheme.typography.titleSmall,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.Bold,
                )
            }
        }
    }

    // live view and zoom
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        if (ui.liveView) {
            OutlinedButton(onClick = { LiveController.setLiveView(false) }) { Text("Stop live view") }
            listOf(1, 5, 10).forEach { level -> FilledTonalButton(onClick = { LiveController.zoom(level) }) { Text("${level}x") } }
        } else {
            Button(onClick = { LiveController.setLiveView(true) }) { Text("Start live view") }
        }
    }

    // the shutter
    Button(onClick = { LiveController.shoot() }, modifier = Modifier.fillMaxWidth().height(64.dp)) {
        Icon(Icons.Filled.PhotoCamera, contentDescription = null)
        Text("  Take photo", style = MaterialTheme.typography.titleMedium)
    }
    if (ui.shots > 0) Text("${ui.shots} taken this session. They are on the camera's card.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    if (ui.message.isNotEmpty()) Text(ui.message, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)

    // the settings
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        FilterChip(selected = !advanced, onClick = { onAdvanced(false) }, label = { Text("Simple") })
        FilterChip(selected = advanced, onClick = { onAdvanced(true) }, label = { Text("Advanced") })
    }
    Card(Modifier.fillMaxWidth()) {
        Column {
            SIMPLE.forEach { setting ->
                val value = ui.props[setting.prop]
                SettingRow(setting.title, value?.let { EosValues.label(setting.prop, it) } ?: "—", enabled = ui.available[setting.prop].orEmpty().size > 1) { onPick(setting) }
            }
        }
    }

    if (advanced) {
        Card(Modifier.fillMaxWidth()) {
            Column {
                ADVANCED_SETTINGS.forEach { setting ->
                    val value = ui.props[setting.prop]
                    SettingRow(setting.title, value?.let { EosValues.label(setting.prop, it) } ?: "—", enabled = ui.available[setting.prop].orEmpty().size > 1) { onPick(setting) }
                }
            }
        }
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Electronic level", Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
                    Switch(checked = ui.props[Eos.PROP_LEVEL] == 1, onCheckedChange = { LiveController.setProp(Eos.PROP_LEVEL, if (it) 1 else 0) })
                }
                OutlinedButton(onClick = { LiveController.syncClock() }) { Text("Set the camera's clock from this phone") }
                Text("Every value the camera reports (raw, for the curious):", style = MaterialTheme.typography.labelMedium)
                ui.props.entries.sortedBy { it.key }.forEach { (prop, value) ->
                    Text("0x%04X = 0x%X".format(prop, value), style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
                }
            }
        }
    }
}

@Composable
private fun SettingRow(title: String, value: String, enabled: Boolean, onClick: () -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(title, Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
        Text(
            value,
            style = MaterialTheme.typography.titleMedium,
            color = if (enabled) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun PickerDialog(setting: Setting, ui: LiveController.UiState, onDismiss: () -> Unit) {
    val options = ui.available[setting.prop].orEmpty()
    val current = ui.props[setting.prop]
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(setting.title) },
        text = {
            if (options.isEmpty()) {
                Text("The camera does not allow changing this right now (check the mode dial).")
            } else {
                LazyColumn {
                    items(options) { code ->
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .clickable {
                                    LiveController.setProp(setting.prop, code)
                                    onDismiss()
                                }
                                .padding(vertical = 12.dp),
                        ) {
                            Text(
                                EosValues.label(setting.prop, code),
                                style = MaterialTheme.typography.bodyLarge,
                                color = if (code == current) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                                fontWeight = if (code == current) FontWeight.Bold else FontWeight.Normal,
                            )
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Close") } },
    )
}
