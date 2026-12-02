package com.naryzach.camlink.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Card
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

private enum class PhotoSource(val label: String, val empty: String) {
    Camera("On camera", "Photos still on the camera's card will show here, with thumbnails, a Download button and a choice of JPEG, RAW or both."),
    Phone("On phone", "Photos already downloaded to this phone will show here, converted from RAW if you chose that."),
    Backed("Backed up", "Photos already copied to your server will show here, so you can tell what is safe to delete from the card."),
}

/** The structure the photo features will live in. Real content needs the camera's Wi-Fi link, which is not built yet. */
@Composable
fun PhotosTab() {
    var source by rememberSaveable { mutableStateOf(PhotoSource.Camera) }
    Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("Photos", style = MaterialTheme.typography.headlineMedium, modifier = Modifier.padding(start = 4.dp, top = 4.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            PhotoSource.entries.forEach { s -> FilterChip(selected = source == s, onClick = { source = s }, label = { Text(s.label) }) }
        }
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Not available yet", style = MaterialTheme.typography.titleMedium)
                Text(source.empty, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(
                    "Bluetooth cannot carry photos, so this needs the camera's Wi-Fi link. That part is the next big piece of work.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
fun SyncTab() {
    Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("Sync", style = MaterialTheme.typography.headlineMedium, modifier = Modifier.padding(start = 4.dp, top = 4.dp))
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Back up to your own server", style = MaterialTheme.typography.titleMedium)
                Text(
                    "Photos will upload by SFTP to any server you point the app at (a Linux box, a Proxmox guest, a NAS, a Windows PC with OpenSSH), over Tailscale or any network. Nothing is tied to one account.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text("Not set up yet.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}
