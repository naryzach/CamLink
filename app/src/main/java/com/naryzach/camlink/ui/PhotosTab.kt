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
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.CloudDone
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.OpenInNew
import androidx.compose.material.icons.filled.Photo
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Videocam
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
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
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.naryzach.camlink.data.CameraPrefs
import com.naryzach.camlink.data.PhotoStore
import com.naryzach.camlink.data.SavedPhoto
import com.naryzach.camlink.eos.CameraMediaItem
import com.naryzach.camlink.eos.CameraWifiHub
import com.naryzach.camlink.eos.MediaKind
import com.naryzach.camlink.eos.PhotosController
import com.naryzach.camlink.sync.NasBrowserController
import com.naryzach.camlink.sync.RemoteFile
import com.naryzach.camlink.sync.SyncPrefs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

private val DATE_FMT = DateTimeFormatter.ofPattern("MMM d, yyyy · HH:mm", Locale.US)
private val RAW_MODES = listOf("jpeg" to "JPEG", "raw" to "RAW (CR3)", "both" to "Both")

@Composable
fun PhotosTab() {
    var tabIndex by rememberSaveable { mutableStateOf(0) }
    val savedPhotos by PhotoStore.items.collectAsStateWithLifecycle()
    val nasUi by NasBrowserController.ui.collectAsStateWithLifecycle()
    val onPhonePhotos = remember(savedPhotos) { savedPhotos.filter { it.isOnPhone } }
    val backedUpCount = if (nasUi.loadedOnce) nasUi.files.size else savedPhotos.count { it.isBackedUp }

    Column(
        Modifier
            .fillMaxSize()
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text(
            "Photos",
            style = MaterialTheme.typography.headlineMedium,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier.padding(start = 4.dp, top = 4.dp),
        )

        // Equal-width segmented selector: never overflows or wraps!
        SegmentedBar(
            options = listOf(
                "Camera",
                if (onPhonePhotos.isEmpty()) "Phone" else "Phone (${onPhonePhotos.size})",
                if (backedUpCount == 0) "NAS" else "NAS ($backedUpCount)",
            ),
            selectedIndex = tabIndex,
            onSelect = { tabIndex = it },
        )

        when (tabIndex) {
            0 -> CameraPhotosSection(savedPhotos)
            1 -> SavedPhotosGrid(
                photos = onPhonePhotos,
                emptyTitle = "No photos on phone yet",
                emptyHint = "Connect on the Camera tab to browse your SD cards and download JPEGs, original RAW (.CR3) files, or both.",
            )
            else -> NasPhotosSection()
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
    var showSlowPrompt by remember { mutableStateOf(false) }
    var showEosDialog by remember { mutableStateOf(false) }
    var snoozeCount by remember { mutableStateOf(0) }

    LaunchedEffect(ui.phase, ui.connectMode, ui.connectingSinceMs, snoozeCount) {
        showSlowPrompt = false
        if (ui.phase == PhotosController.Phase.Connecting && ui.connectMode == CameraWifiHub.ConnectMode.Auto) {
            val waitMs = if (snoozeCount == 0) 9_000L else 20_000L
            delay(waitMs)
            showSlowPrompt = true
        }
    }

    val downloadedNames = remember(savedPhotos) { savedPhotos.filter { it.isOnPhone }.map { it.sourceFilename }.toSet() }
    val backedUpNames = remember(savedPhotos) { savedPhotos.filter { it.isBackedUp }.map { it.sourceFilename }.toSet() }

    // Clean, always-visible RAW format bar
    Row(
        Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text("RAW as", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
        val modeIdx = RAW_MODES.indexOfFirst { it.first == settings.downloadMode }.coerceAtLeast(0)
        SegmentedBar(
            options = RAW_MODES.map { it.second },
            selectedIndex = modeIdx,
            onSelect = { idx -> CameraPrefs.update { it.copy(downloadMode = RAW_MODES[idx].first) } },
            modifier = Modifier.weight(1f),
        )
    }

    when (ui.phase) {
        PhotosController.Phase.Idle -> {
            Card(
                Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(16.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
            ) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text("Browse your camera's cards", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                    Text(
                        "Connects automatically over 5 GHz Wi-Fi (or direct Wi-Fi from Settings) to browse SD1/SD2 and download JPEGs, original RAW (.CR3) files, or both.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Button(
                        onClick = { PhotosController.connect(context) },
                        modifier = Modifier.fillMaxWidth().height(48.dp),
                    ) {
                        Text("Connect to camera Wi-Fi", maxLines = 1)
                    }
                }
            }
        }
        PhotosController.Phase.Connecting -> {
            Card(
                Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(16.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
            ) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.5.dp)
                        Text(ui.message.ifEmpty { "Waking camera Wi-Fi…" }, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                        TextButton(onClick = { PhotosController.disconnect() }) { Text("Cancel", maxLines = 1) }
                    }
                    if (showSlowPrompt) {
                        Text(
                            "Taking longer than usual? Keep waiting for automatic camera Wi-Fi, or switch to a manual EOS Utility connection.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(
                                onClick = { snoozeCount++ },
                                modifier = Modifier.weight(1f).height(42.dp),
                            ) { Text("Keep waiting", maxLines = 1) }
                            FilledTonalButton(
                                onClick = { showEosDialog = true },
                                modifier = Modifier.weight(1f).height(42.dp),
                            ) { Text("EOS Utility…", maxLines = 1) }
                        }
                    }
                }
            }
        }
        PhotosController.Phase.Failed -> {
            Card(
                Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(16.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
            ) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("Could not connect", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                    Text(ui.message, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Button(
                        onClick = {
                            snoozeCount = 0
                            PhotosController.retry(context)
                        },
                        modifier = Modifier.fillMaxWidth().height(46.dp),
                    ) {
                        Text("Try again", maxLines = 1)
                    }
                    OutlinedButton(
                        onClick = { showEosDialog = true },
                        modifier = Modifier.fillMaxWidth().height(44.dp),
                    ) {
                        Text("Connect via EOS Utility Wi-Fi…", maxLines = 1)
                    }
                }
            }
        }
        PhotosController.Phase.Ready -> {
            // Card selector + compact icon controls (never clips!)
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (ui.storages.size > 1) {
                    val cardIdx = ui.storages.indexOfFirst { it.id == ui.selectedStorageId }.coerceAtLeast(0)
                    SegmentedBar(
                        options = ui.storages.map { it.label },
                        selectedIndex = cardIdx,
                        onSelect = { idx ->
                            selectedHandles = emptySet()
                            PhotosController.selectStorage(ui.storages[idx].id)
                        },
                        modifier = Modifier.weight(1f),
                    )
                } else {
                    Text(
                        ui.storages.firstOrNull()?.label ?: "Card",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.weight(1f),
                    )
                }
                IconButton(onClick = { PhotosController.refresh() }, enabled = ui.download == null, modifier = Modifier.size(36.dp)) {
                    Icon(Icons.Filled.Refresh, contentDescription = "Refresh")
                }
                IconButton(
                    onClick = { selectedHandles = emptySet(); PhotosController.disconnect() },
                    enabled = ui.download == null,
                    modifier = Modifier.size(36.dp),
                ) {
                    Icon(Icons.Filled.Close, contentDescription = "Disconnect")
                }
            }

            // Download progress or status notice
            ui.download?.let { dl ->
                Card(
                    Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh),
                ) {
                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        val pct = if (dl.bytesTotal > 0) ((dl.bytesDone * 100) / dl.bytesTotal).toInt().coerceIn(0, 100) else 0
                        Text(
                            "Downloading ${dl.index}/${dl.total}: ${dl.currentName} ($pct%)",
                            style = MaterialTheme.typography.bodySmall,
                            fontWeight = FontWeight.Medium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        LinearProgressIndicator(
                            progress = { if (dl.bytesTotal > 0) (dl.bytesDone.toFloat() / dl.bytesTotal).coerceIn(0f, 1f) else 0f },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            }
            if (ui.notice.isNotEmpty()) {
                Text(ui.notice, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary, maxLines = 2)
            }

            // Selection action bar
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    if (selectedHandles.isEmpty()) "${ui.items.size} items" else "${selectedHandles.size} selected",
                    style = MaterialTheme.typography.labelLarge,
                    modifier = Modifier.weight(1f),
                    maxLines = 1,
                )
                if (selectedHandles.isNotEmpty()) {
                    TextButton(onClick = { selectedHandles = emptySet() }) { Text("Clear", maxLines = 1) }
                    Button(
                        enabled = ui.download == null,
                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
                        onClick = {
                            val chosen = ui.items.filter { it.handle in selectedHandles }
                            PhotosController.download(context, chosen, settings.downloadMode)
                            selectedHandles = emptySet()
                        },
                    ) {
                        Icon(Icons.Filled.Download, contentDescription = null, modifier = Modifier.size(16.dp))
                        Text(" Download", maxLines = 1)
                    }
                } else if (ui.items.isNotEmpty()) {
                    FilledTonalButton(
                        enabled = ui.download == null,
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                        onClick = { selectedHandles = ui.items.take(10).map { it.handle }.toSet() },
                    ) { Text("Select 10", maxLines = 1) }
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

    if (showEosDialog) {
        EosUtilityDialog(
            onJoinWifi = { ssid, pass -> PhotosController.connectViaEosUtility(context, ssid, pass) },
            onUseCurrentWifi = { PhotosController.connectOnCurrentWifi(context) },
            onDismiss = { showEosDialog = false },
        )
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
            .clip(RoundedCornerShape(8.dp))
            .background(MaterialTheme.colorScheme.surfaceContainerHigh)
            .then(if (selected) Modifier.border(3.dp, MaterialTheme.colorScheme.primary, RoundedCornerShape(8.dp)) else Modifier)
            .clickable(onClick = onClick),
    ) {
        if (bmp != null) {
            Image(bitmap = bmp!!, contentDescription = item.filename, modifier = Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
        } else {
            Icon(
                if (item.kind == MediaKind.Video) Icons.Filled.Videocam else Icons.Filled.Photo,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f),
                modifier = Modifier.align(Alignment.Center).size(26.dp),
            )
        }

        Text(
            item.kind.badge,
            color = Color.White,
            fontSize = 10.sp,
            fontWeight = FontWeight.Bold,
            modifier = Modifier
                .align(Alignment.BottomStart)
                .padding(4.dp)
                .background(Color.Black.copy(alpha = 0.65f), RoundedCornerShape(4.dp))
                .padding(horizontal = 4.dp, vertical = 1.dp),
        )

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

        if (backedUp || downloaded) {
            Icon(
                if (backedUp) Icons.Filled.CloudDone else Icons.Filled.CheckCircle,
                contentDescription = if (backedUp) "Backed up" else "On phone",
                tint = if (backedUp) Color(0xFF4DA3FF) else Color(0xFF34C759),
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(4.dp)
                    .size(18.dp)
                    .background(Color.Black.copy(alpha = 0.6f), CircleShape)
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
                        modifier = Modifier.fillMaxWidth().aspectRatio(3f / 2f).clip(RoundedCornerShape(10.dp)),
                        contentScale = ContentScale.Crop,
                    )
                }
                Text("${item.kind.badge} · ${formatSize(item.sizeBytes)} · $whenText", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (item.kind == MediaKind.Raw) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilledTonalButton(onClick = { onDownload("jpeg") }, enabled = !busy, modifier = Modifier.weight(1f), contentPadding = PaddingValues(horizontal = 8.dp)) {
                            Text("JPEG", maxLines = 1)
                        }
                        FilledTonalButton(onClick = { onDownload("raw") }, enabled = !busy, modifier = Modifier.weight(1f), contentPadding = PaddingValues(horizontal = 8.dp)) {
                            Text("RAW", maxLines = 1)
                        }
                    }
                    Button(onClick = { onDownload("both") }, enabled = !busy, modifier = Modifier.fillMaxWidth()) {
                        Text("Download JPEG + RAW", maxLines = 1)
                    }
                }
            }
        },
        confirmButton = {
            if (item.kind != MediaKind.Raw) {
                Button(onClick = { onDownload(downloadMode) }, enabled = !busy) { Text("Download", maxLines = 1) }
            }
        },
        dismissButton = {
            Row {
                TextButton(onClick = onSelect) { Text("Select", maxLines = 1) }
                TextButton(onClick = onDismiss) { Text("Close", maxLines = 1) }
            }
        },
    )
}

@Composable
private fun SavedPhotosGrid(photos: List<SavedPhoto>, emptyTitle: String, emptyHint: String) {
    val context = LocalContext.current
    if (photos.isEmpty()) {
        Card(
            Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(16.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
        ) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(emptyTitle, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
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
                    .clip(RoundedCornerShape(8.dp))
                    .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                    .clickable(enabled = photo.contentUri.isNotEmpty()) {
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
                        .background(Color.Black.copy(alpha = 0.65f), RoundedCornerShape(4.dp))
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
                            .background(Color.Black.copy(alpha = 0.6f), CircleShape)
                            .padding(2.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun ColumnScope.NasPhotosSection() {
    val context = LocalContext.current
    val cfg by SyncPrefs.config.collectAsStateWithLifecycle()
    val ui by NasBrowserController.ui.collectAsStateWithLifecycle()
    var viewing by remember { mutableStateOf<RemoteFile?>(null) }

    LaunchedEffect(cfg.host, cfg.remoteDir, cfg.isConfigured) {
        if (cfg.isConfigured && !ui.loadedOnce && !ui.loading) {
            NasBrowserController.refresh(context)
        }
    }

    if (!cfg.isConfigured) {
        Card(
            Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(16.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
        ) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Connect your NAS", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                Text(
                    "Set up your Proxmox / SFTP server on the Sync tab to back up full-quality RAW & JPEG shots and browse them right here.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        return
    }

    // Header row: host summary + optional Immich gallery button + refresh
    Row(
        Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                "${cfg.host} · ${cfg.remoteDir}",
                style = MaterialTheme.typography.labelLarge,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                if (ui.loading) "Loading NAS folder…" else "${ui.files.size} backed up file(s)",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
            )
        }
        if (cfg.galleryUrl.isNotBlank()) {
            FilledTonalButton(
                onClick = {
                    runCatching {
                        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(cfg.galleryUrl.trim())))
                    }
                },
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
            ) {
                Icon(Icons.Filled.OpenInNew, contentDescription = null, modifier = Modifier.size(15.dp))
                Text(" Immich", maxLines = 1)
            }
        }
        IconButton(
            onClick = { NasBrowserController.refresh(context) },
            enabled = !ui.loading,
            modifier = Modifier.size(36.dp),
        ) {
            Icon(Icons.Filled.Refresh, contentDescription = "Refresh NAS")
        }
    }

    if (ui.notice.isNotEmpty()) {
        Text(ui.notice, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary, maxLines = 2)
    }

    if (ui.saving) {
        LinearProgressIndicator(
            progress = { ui.downloadProgress },
            modifier = Modifier.fillMaxWidth(),
        )
    }

    when {
        ui.loading && ui.files.isEmpty() -> {
            Card(
                Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(16.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
            ) {
                Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.5.dp)
                    Text("Connecting to ${cfg.host}…", style = MaterialTheme.typography.bodyMedium)
                }
            }
        }
        ui.error.isNotEmpty() && ui.files.isEmpty() -> {
            Card(
                Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(16.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
            ) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("Could not reach NAS", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                    Text(ui.error, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Button(
                        onClick = { NasBrowserController.refresh(context) },
                        modifier = Modifier.fillMaxWidth().height(46.dp),
                    ) { Text("Try again", maxLines = 1) }
                }
            }
        }
        ui.files.isEmpty() -> {
            Card(
                Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(16.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
            ) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("NAS folder is empty", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                    Text(
                        "Turn on Auto-backup while shooting or tap \"Back up entire card\" on the Sync tab — photos will appear here and in Immich automatically.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
        else -> {
            LazyVerticalGrid(
                columns = GridCells.Fixed(3),
                modifier = Modifier.weight(1f).fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
                contentPadding = PaddingValues(bottom = 16.dp),
            ) {
                items(ui.files, key = { it.remotePath }) { file ->
                    val previewPath = ui.previewPaths[file.filename]
                    val bmp by loadBitmapState(previewPath)
                    Box(
                        Modifier
                            .aspectRatio(1f)
                            .clip(RoundedCornerShape(8.dp))
                            .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                            .clickable { viewing = file },
                    ) {
                        if (bmp != null) {
                            Image(bitmap = bmp!!, contentDescription = file.filename, modifier = Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
                        } else {
                            Column(
                                Modifier.align(Alignment.Center).padding(6.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                Icon(
                                    if (file.isVideo) Icons.Filled.Videocam else Icons.Filled.Photo,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f),
                                    modifier = Modifier.size(24.dp),
                                )
                                Text(
                                    file.filename,
                                    fontSize = 10.sp,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                        Text(
                            file.formatBadge,
                            color = Color.White,
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier
                                .align(Alignment.BottomStart)
                                .padding(4.dp)
                                .background(Color.Black.copy(alpha = 0.65f), RoundedCornerShape(4.dp))
                                .padding(horizontal = 4.dp, vertical = 1.dp),
                        )
                        Icon(
                            Icons.Filled.CloudDone,
                            contentDescription = "On NAS",
                            tint = Color(0xFF4DA3FF),
                            modifier = Modifier
                                .align(Alignment.TopEnd)
                                .padding(4.dp)
                                .size(18.dp)
                                .background(Color.Black.copy(alpha = 0.6f), CircleShape)
                                .padding(2.dp),
                        )
                    }
                }
            }
        }
    }

    viewing?.let { file ->
        NasPhotoViewerDialog(
            file = file,
            initialPreviewPath = ui.previewPaths[file.filename],
            galleryUrl = cfg.galleryUrl,
            saving = ui.saving,
            progress = ui.downloadProgress,
            onSave = { asJpeg ->
                NasBrowserController.saveToPhone(context, file, convertRawToJpeg = asJpeg)
            },
            onDismiss = { viewing = null },
        )
    }
}

@Composable
private fun NasPhotoViewerDialog(
    file: RemoteFile,
    initialPreviewPath: String?,
    galleryUrl: String,
    saving: Boolean,
    progress: Float,
    onSave: (Boolean) -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    var previewPath by remember(file.remotePath) { mutableStateOf(initialPreviewPath) }
    var loadError by remember(file.remotePath) { mutableStateOf("") }
    var loadingPreview by remember(file.remotePath) { mutableStateOf(false) }

    LaunchedEffect(file.remotePath) {
        if (previewPath == null || !File(previewPath!!).isFile) {
            loadingPreview = true
            val res = NasBrowserController.loadPreview(context, file)
            res.onSuccess { previewPath = it }
            res.onFailure { loadError = it.message ?: "Could not load preview." }
            loadingPreview = false
        }
    }

    val bmp by loadBitmapState(previewPath)
    val whenText = remember(file.mtimeEpochSec) {
        if (file.mtimeEpochSec > 0) Instant.ofEpochSecond(file.mtimeEpochSec).atZone(ZoneId.systemDefault()).format(DATE_FMT) else ""
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Column(
            Modifier
                .fillMaxSize()
                .background(Color(0xFF0B0D12))
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // Top bar
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(
                        file.filename,
                        style = MaterialTheme.typography.titleMedium,
                        color = Color.White,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        listOf(file.formatBadge, formatSize(file.sizeBytes), whenText).filter { it.isNotEmpty() }.joinToString(" · "),
                        style = MaterialTheme.typography.bodySmall,
                        color = Color(0xFFB0B8C5),
                        maxLines = 1,
                    )
                }
                if (galleryUrl.isNotBlank()) {
                    TextButton(
                        onClick = {
                            runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(galleryUrl.trim()))) }
                        },
                    ) {
                        Text("Immich", color = Color(0xFF6BB5FF), maxLines = 1)
                    }
                }
                IconButton(onClick = onDismiss) {
                    Icon(Icons.Filled.Close, contentDescription = "Close", tint = Color.White)
                }
            }

            // Image viewport
            Box(
                Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(Color.Black),
                contentAlignment = Alignment.Center,
            ) {
                when {
                    bmp != null -> {
                        Image(
                            bitmap = bmp!!,
                            contentDescription = file.filename,
                            modifier = Modifier.fillMaxSize(),
                            contentScale = ContentScale.Fit,
                        )
                    }
                    loadingPreview -> {
                        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            CircularProgressIndicator(color = Color.White)
                            Text(
                                if (file.isRaw) "Fetching RAW & extracting 24 MP preview…" else "Loading from NAS…",
                                style = MaterialTheme.typography.bodySmall,
                                color = Color(0xFFB0B8C5),
                            )
                            if (progress > 0f) {
                                LinearProgressIndicator(
                                    progress = { progress },
                                    modifier = Modifier.fillMaxWidth(0.6f),
                                )
                            }
                        }
                    }
                    loadError.isNotEmpty() -> {
                        Text(
                            loadError,
                            style = MaterialTheme.typography.bodyMedium,
                            color = Color(0xFFB0B8C5),
                            modifier = Modifier.padding(24.dp),
                        )
                    }
                }
            }

            // Bottom action buttons
            if (file.extLower == "cr3") {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        onClick = { onSave(true) },
                        enabled = !saving,
                        modifier = Modifier.weight(1f).height(46.dp),
                    ) {
                        Text("Save JPEG", maxLines = 1)
                    }
                    OutlinedButton(
                        onClick = { onSave(false) },
                        enabled = !saving,
                        modifier = Modifier.weight(1f).height(46.dp),
                    ) {
                        Text("Save RAW", color = Color.White, maxLines = 1)
                    }
                }
            } else {
                Button(
                    onClick = { onSave(false) },
                    enabled = !saving,
                    modifier = Modifier.fillMaxWidth().height(46.dp),
                ) {
                    Icon(Icons.Filled.Download, contentDescription = null, modifier = Modifier.size(18.dp))
                    Text(" Save to phone", maxLines = 1)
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
