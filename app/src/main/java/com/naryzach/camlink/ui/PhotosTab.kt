package com.naryzach.camlink.ui

import android.content.Intent
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.CloudDone
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Photo
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Videocam
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.naryzach.camlink.data.CameraPrefs
import com.naryzach.camlink.data.PhotoStore
import com.naryzach.camlink.data.SavedPhoto
import com.naryzach.camlink.eos.CameraMediaItem
import com.naryzach.camlink.eos.MediaKind
import com.naryzach.camlink.eos.PhotosController
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

private enum class PhotoSource(val label: String) {
    Camera("On camera"),
    Phone("On phone"),
    Backed("Backed up"),
}

private val DATE_FMT = DateTimeFormatter.ofPattern("MMM d, yyyy · HH:mm", Locale.US)

@Composable
fun PhotosTab() {
    var source by rememberSaveable { mutableStateOf(PhotoSource.Camera) }
    val savedPhotos by PhotoStore.items.collectAsStateWithLifecycle()
    val onPhonePhotos = remember(savedPhotos) { savedPhotos.filter { it.isOnPhone } }
    val backedUpPhotos = remember(savedPhotos) { savedPhotos.filter { it.isBackedUp } }

    Column(
        Modifier
            .fillMaxSize()
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text("Photos", style = MaterialTheme.typography.headlineMedium, modifier = Modifier.padding(start = 4.dp, top = 4.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(selected = source == PhotoSource.Camera, onClick = { source = PhotoSource.Camera }, label = { Text("On camera") })
            FilterChip(
                selected = source == PhotoSource.Phone,
                onClick = { source = PhotoSource.Phone },
                label = { Text(if (onPhonePhotos.isEmpty()) "On phone" else "On phone (${onPhonePhotos.size})") },
            )
            FilterChip(
                selected = source == PhotoSource.Backed,
                onClick = { source = PhotoSource.Backed },
                label = { Text(if (backedUpPhotos.isEmpty()) "Backed up" else "Backed up (${backedUpPhotos.size})") },
            )
        }

        when (source) {
            PhotoSource.Camera -> CameraPhotosSection(savedPhotos)
            PhotoSource.Phone -> SavedPhotosGrid(
                photos = onPhonePhotos,
                emptyTitle = "No photos downloaded yet",
                emptyHint = "Connect on the \"On camera\" tab to browse your memory cards and download JPEGs, original RAW (.CR3) files, or both.",
            )
            PhotoSource.Backed -> SavedPhotosGrid(
                photos = backedUpPhotos,
                emptyTitle = "Nothing backed up yet",
                emptyHint = "Configure your SFTP server on the Sync tab to automatically back up full-quality shots as you shoot, or back up your entire card.",
            )
        }
    }
}

@Composable
private fun ColumnScope.CameraPhotosSection(savedPhotos: List<SavedPhoto>) {
    val context = LocalContext.current
    val ui by PhotosController.ui.collectAsStateWithLifecycle()
    val settings by CameraPrefs.settings.collectAsStateWithLifecycle()
    var selectedHandles by remember { mutableStateOf(emptySet<Int>()) }
    var inspecting by remember { mutableStateOf<CameraMediaItem?>(null) }

    val downloadedNames = remember(savedPhotos) { savedPhotos.filter { it.isOnPhone }.map { it.sourceFilename }.toSet() }
    val backedUpNames = remember(savedPhotos) { savedPhotos.filter { it.isBackedUp }.map { it.sourceFilename }.toSet() }

    // Always-visible RAW download format selector (before AND during camera connection)
    Row(
        Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text("RAW download:", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        listOf("jpeg" to "JPEG", "raw" to "RAW (CR3)", "both" to "JPEG + RAW").forEach { (key, label) ->
            FilterChip(
                selected = settings.downloadMode == key,
                onClick = { CameraPrefs.update { it.copy(downloadMode = key) } },
                label = { Text(label) },
            )
        }
    }

    when (ui.phase) {
        PhotosController.Phase.Idle -> {
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("Browse your camera's cards", style = MaterialTheme.typography.titleMedium)
                    Text(
                        "Connects automatically over 5 GHz Wi-Fi (or direct Wi-Fi from Settings), lists your SD cards, and downloads JPEGs, original RAW (.CR3) files, or both.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Button(onClick = { PhotosController.connect(context) }, modifier = Modifier.fillMaxWidth()) {
                        Text("Connect to camera Wi-Fi")
                    }
                }
            }
        }
        PhotosController.Phase.Connecting -> {
            Card(Modifier.fillMaxWidth()) {
                Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.dp)
                    Column(Modifier.weight(1f)) {
                        Text(ui.message.ifEmpty { "Connecting…" }, style = MaterialTheme.typography.bodyMedium)
                    }
                    TextButton(onClick = { PhotosController.disconnect() }) { Text("Cancel") }
                }
            }
        }
        PhotosController.Phase.Failed -> {
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("Could not connect", style = MaterialTheme.typography.titleMedium)
                    Text(ui.message, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Button(onClick = { PhotosController.retry(context) }, modifier = Modifier.fillMaxWidth()) {
                        Text("Try again")
                    }
                }
            }
        }
        PhotosController.Phase.Ready -> {
            // Card selector + disconnect/refresh controls
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                ui.storages.forEach { card ->
                    FilterChip(
                        selected = card.id == ui.selectedStorageId,
                        onClick = {
                            selectedHandles = emptySet()
                            PhotosController.selectStorage(card.id)
                        },
                        label = { Text(card.label) },
                    )
                }
                Box(Modifier.weight(1f))
                IconButton(onClick = { PhotosController.refresh() }, enabled = ui.download == null) {
                    Icon(Icons.Filled.Refresh, contentDescription = "Refresh")
                }
                OutlinedButton(onClick = { selectedHandles = emptySet(); PhotosController.disconnect() }, enabled = ui.download == null) {
                    Text("Done")
                }
            }

            // Download progress or status notice
            ui.download?.let { dl ->
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        val pct = if (dl.bytesTotal > 0) ((dl.bytesDone * 100) / dl.bytesTotal).toInt().coerceIn(0, 100) else 0
                        Text("Downloading ${dl.index}/${dl.total}: ${dl.currentName} ($pct%)", style = MaterialTheme.typography.bodyMedium)
                        LinearProgressIndicator(
                            progress = { if (dl.bytesTotal > 0) (dl.bytesDone.toFloat() / dl.bytesTotal).coerceIn(0f, 1f) else 0f },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            }
            if (ui.notice.isNotEmpty()) {
                Text(ui.notice, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
            }

            // Selection action bar
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    if (selectedHandles.isEmpty()) "${ui.items.size} photos" else "${selectedHandles.size} selected",
                    style = MaterialTheme.typography.labelLarge,
                    modifier = Modifier.weight(1f),
                )
                if (selectedHandles.isNotEmpty()) {
                    TextButton(onClick = { selectedHandles = emptySet() }) { Text("Clear") }
                    Button(
                        enabled = ui.download == null,
                        onClick = {
                            val chosen = ui.items.filter { it.handle in selectedHandles }
                            PhotosController.download(context, chosen, settings.downloadMode)
                            selectedHandles = emptySet()
                        },
                    ) {
                        Icon(Icons.Filled.Download, contentDescription = null, modifier = Modifier.size(18.dp))
                        Text(" Download")
                    }
                } else if (ui.items.isNotEmpty()) {
                    FilledTonalButton(
                        enabled = ui.download == null,
                        onClick = { selectedHandles = ui.items.take(10).map { it.handle }.toSet() },
                    ) { Text("Select 10") }
                }
            }

            // 3-column photo grid
            LazyVerticalGrid(
                columns = GridCells.Fixed(3),
                modifier = Modifier.weight(1f).fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
                contentPadding = PaddingValues(bottom = 16.dp),
            ) {
                items(ui.items, key = { it.handle }) { item ->
                    LaunchedEffect(item.handle) {
                        PhotosController.requestThumbnail(context, item)
                    }
                    val selected = item.handle in selectedHandles
                    val downloaded = item.filename in downloadedNames
                    val backedUp = item.filename in backedUpNames
                    CameraPhotoTile(
                        item = item,
                        thumbPath = ui.thumbPaths[item.handle],
                        selected = selected,
                        downloaded = downloaded,
                        backedUp = backedUp,
                        onClick = {
                            if (selectedHandles.isNotEmpty()) {
                                selectedHandles = if (selected) selectedHandles - item.handle else selectedHandles + item.handle
                            } else {
                                inspecting = item
                            }
                        },
                        onSelectToggle = {
                            selectedHandles = if (selected) selectedHandles - item.handle else selectedHandles + item.handle
                        },
                    )
                }
            }
        }
    }

    inspecting?.let { item ->
        CameraPhotoDialog(
            item = item,
            thumbPath = ui.thumbPaths[item.handle],
            downloadMode = settings.downloadMode,
            busy = ui.download != null,
            onDownload = { mode ->
                PhotosController.download(context, listOf(item), mode)
                inspecting = null
            },
            onSelect = {
                selectedHandles = selectedHandles + item.handle
                inspecting = null
            },
            onDismiss = { inspecting = null },
        )
    }
}

@Composable
private fun CameraPhotoTile(
    item: CameraMediaItem,
    thumbPath: String?,
    selected: Boolean,
    downloaded: Boolean,
    backedUp: Boolean,
    onClick: () -> Unit,
    onSelectToggle: () -> Unit,
) {
    val bmp by loadBitmapState(thumbPath)
    Box(
        Modifier
            .aspectRatio(1f)
            .clip(RoundedCornerShape(6.dp))
            .background(MaterialTheme.colorScheme.surfaceContainerHigh)
            .then(if (selected) Modifier.border(3.dp, MaterialTheme.colorScheme.primary, RoundedCornerShape(6.dp)) else Modifier)
            .clickable(onClick = onClick),
    ) {
        if (bmp != null) {
            Image(bitmap = bmp!!, contentDescription = item.filename, modifier = Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
        } else {
            Icon(
                if (item.kind == MediaKind.Video) Icons.Filled.Videocam else Icons.Filled.Photo,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f),
                modifier = Modifier.align(Alignment.Center).size(28.dp),
            )
        }

        // Format badge bottom-left
        Text(
            item.kind.badge,
            color = Color.White,
            fontSize = 10.sp,
            fontWeight = FontWeight.Bold,
            modifier = Modifier
                .align(Alignment.BottomStart)
                .padding(4.dp)
                .background(Color.Black.copy(alpha = 0.6f), RoundedCornerShape(4.dp))
                .padding(horizontal = 4.dp, vertical = 1.dp),
        )

        // Selection circle top-left
        Box(
            Modifier
                .align(Alignment.TopStart)
                .padding(4.dp)
                .size(22.dp)
                .clip(CircleShape)
                .background(if (selected) MaterialTheme.colorScheme.primary else Color.Black.copy(alpha = 0.35f))
                .clickable(onClick = onSelectToggle),
            contentAlignment = Alignment.Center,
        ) {
            if (selected) {
                Icon(Icons.Filled.CheckCircle, contentDescription = "Selected", tint = Color.White, modifier = Modifier.size(18.dp))
            }
        }

        // Downloaded / Backed-up badges top-right
        if (backedUp || downloaded) {
            Icon(
                if (backedUp) Icons.Filled.CloudDone else Icons.Filled.CheckCircle,
                contentDescription = if (backedUp) "Backed up" else "On phone",
                tint = if (backedUp) Color(0xFF4DA3FF) else Color(0xFF34C759),
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(4.dp)
                    .size(18.dp)
                    .background(Color.Black.copy(alpha = 0.55f), CircleShape)
                    .padding(2.dp),
            )
        }
    }
}

@Composable
private fun CameraPhotoDialog(
    item: CameraMediaItem,
    thumbPath: String?,
    downloadMode: String,
    busy: Boolean,
    onDownload: (String) -> Unit,
    onSelect: () -> Unit,
    onDismiss: () -> Unit,
) {
    val bmp by loadBitmapState(thumbPath)
    val whenText = remember(item.epochSeconds) {
        if (item.epochSeconds > 0) Instant.ofEpochSecond(item.epochSeconds).atZone(ZoneId.systemDefault()).format(DATE_FMT) else "Unknown date"
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(item.filename, maxLines = 1, overflow = TextOverflow.Ellipsis) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                if (bmp != null) {
                    Image(
                        bitmap = bmp!!,
                        contentDescription = item.filename,
                        modifier = Modifier.fillMaxWidth().aspectRatio(3f / 2f).clip(RoundedCornerShape(8.dp)),
                        contentScale = ContentScale.Crop,
                    )
                }
                Text("${item.kind.badge} · ${formatSize(item.sizeBytes)} · $whenText", style = MaterialTheme.typography.bodyMedium)
                if (item.kind == MediaKind.Raw) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilledTonalButton(onClick = { onDownload("jpeg") }, enabled = !busy, modifier = Modifier.weight(1f)) {
                            Text("JPEG")
                        }
                        FilledTonalButton(onClick = { onDownload("raw") }, enabled = !busy, modifier = Modifier.weight(1f)) {
                            Text("RAW (.CR3)")
                        }
                    }
                }
            }
        },
        confirmButton = {
            if (item.kind == MediaKind.Raw) {
                Button(onClick = { onDownload("both") }, enabled = !busy) { Text("JPEG + RAW") }
            } else {
                Button(onClick = { onDownload(downloadMode) }, enabled = !busy) { Text("Download (${item.kind.badge})") }
            }
        },
        dismissButton = {
            Row {
                TextButton(onClick = onSelect) { Text("Select") }
                TextButton(onClick = onDismiss) { Text("Close") }
            }
        },
    )
}

@Composable
private fun SavedPhotosGrid(photos: List<SavedPhoto>, emptyTitle: String, emptyHint: String) {
    val context = LocalContext.current
    if (photos.isEmpty()) {
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(emptyTitle, style = MaterialTheme.typography.titleMedium)
                Text(emptyHint, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        return
    }
    LazyVerticalGrid(
        columns = GridCells.Fixed(3),
        modifier = Modifier.fillMaxSize(),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
        contentPadding = PaddingValues(bottom = 16.dp),
    ) {
        items(photos, key = { it.id }) { photo ->
            val bmp by loadBitmapState(photo.thumbPath.ifEmpty { null })
            Box(
                Modifier
                    .aspectRatio(1f)
                    .clip(RoundedCornerShape(6.dp))
                    .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                    .clickable {
                        runCatching {
                            val intent = Intent(Intent.ACTION_VIEW).apply {
                                setDataAndType(Uri.parse(photo.contentUri), photo.mimeType)
                                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                            }
                            context.startActivity(intent)
                        }
                    },
            ) {
                if (bmp != null) {
                    Image(bitmap = bmp!!, contentDescription = photo.filename, modifier = Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
                } else {
                    Column(Modifier.align(Alignment.Center).padding(6.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                        Icon(Icons.Filled.Photo, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text(photo.filename, fontSize = 10.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
                Text(
                    photo.formatBadge,
                    color = Color.White,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier
                        .align(Alignment.BottomStart)
                        .padding(4.dp)
                        .background(Color.Black.copy(alpha = 0.6f), RoundedCornerShape(4.dp))
                        .padding(horizontal = 4.dp, vertical = 1.dp),
                )
                if (photo.isBackedUp) {
                    Icon(
                        Icons.Filled.CloudDone,
                        contentDescription = "Backed up",
                        tint = Color(0xFF4DA3FF),
                        modifier = Modifier
                            .align(Alignment.TopEnd)
                            .padding(4.dp)
                            .size(18.dp)
                            .background(Color.Black.copy(alpha = 0.55f), CircleShape)
                            .padding(2.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun loadBitmapState(path: String?) = produceState<ImageBitmap?>(initialValue = null, key1 = path) {
    value = if (path.isNullOrEmpty()) null else withContext(Dispatchers.IO) {
        runCatching {
            val f = File(path)
            if (f.isFile) BitmapFactory.decodeFile(f.absolutePath)?.asImageBitmap() else null
        }.getOrNull()
    }
}

private fun formatSize(bytes: Long): String = when {
    bytes >= 1_000_000 -> String.format(Locale.US, "%.1f MB", bytes / 1_000_000.0)
    bytes >= 1_000 -> "${bytes / 1_000} KB"
    else -> "$bytes B"
}
