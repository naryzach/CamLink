package com.naryzach.camlink.ui

import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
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
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.CloudDone
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Fullscreen
import androidx.compose.material.icons.filled.Map
import androidx.compose.material.icons.filled.OpenInNew
import androidx.compose.material.icons.filled.Photo
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material.icons.filled.Videocam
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
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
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
import com.naryzach.camlink.camera.CameraBrand
import com.naryzach.camlink.data.CameraPrefs
import com.naryzach.camlink.data.PhotoStore
import com.naryzach.camlink.data.SavedPhoto
import com.naryzach.camlink.edit.EditStore
import com.naryzach.camlink.edit.EditorController
import com.naryzach.camlink.edit.PhotoFile
import com.naryzach.camlink.edit.PhotoPicture
import com.naryzach.camlink.eos.CameraMediaItem
import com.naryzach.camlink.eos.CameraWifiHub
import com.naryzach.camlink.eos.MediaKind
import com.naryzach.camlink.eos.PhotosController
import com.naryzach.camlink.eos.Sight
import com.naryzach.camlink.map.PhotoPlaces
import com.naryzach.camlink.raw.ChannelSource
import com.naryzach.camlink.sync.BackupController
import com.naryzach.camlink.sync.BackupPlan.Companion.shot
import com.naryzach.camlink.sync.NasBrowserController
import com.naryzach.camlink.sync.RemoteFile
import com.naryzach.camlink.sync.SyncPrefs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

private val DATE_FMT = DateTimeFormatter.ofPattern("MMM d, yyyy · HH:mm", Locale.US)
private val RAW_MODES = listOf("jpeg" to "JPEG", "raw" to "RAW (CR3)", "both" to "Both")
/** Short labels for the toolbar button and the longer ones in its menu, in the order of [RAW_MODES]. */
private val RAW_PILLS = listOf("JPEG", "RAW", "JPG+RAW")
private val RAW_MENU = listOf("Save RAW files as JPEG", "Save the original RAW (CR3)", "Save both")

@Composable
fun PhotosTab() {
    var tabIndex by rememberSaveable { mutableStateOf(0) }
    val savedPhotos by PhotoStore.items.collectAsStateWithLifecycle()
    val nasUi by NasBrowserController.ui.collectAsStateWithLifecycle()
    val onPhonePhotos = remember(savedPhotos) { savedPhotos.filter { it.isOnPhone } }
    val onServer = rememberOnServer()
    val backedUpCount = if (nasUi.loadedOnce && !nasUi.more) nasUi.files.size else maxOf(onServer, nasUi.files.size)
    val cameraUi = PhotosController.ui.collectAsStateWithLifecycle()
    val isCameraFull by remember { derivedStateOf { cameraUi.value.items.isNotEmpty() } }
    val map = rememberPhotoMapState()

    // no big title: the bottom bar already says "Photos", and the pictures need the room
    Column(
        Modifier
            .fillMaxSize()
            .padding(start = 8.dp, end = 8.dp, top = 6.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            // Equal-width segmented selector: never overflows or wraps!
            SegmentedBar(
                options = listOf(
                    "Camera",
                    if (onPhonePhotos.isEmpty()) "Phone" else "Phone (${onPhonePhotos.size})",
                    if (backedUpCount == 0) "NAS" else "NAS ($backedUpCount)",
                ),
                selectedIndex = tabIndex,
                onSelect = { tabIndex = it },
                modifier = Modifier.weight(1f),
            )
            val hasPhotos = when (tabIndex) {
                0 -> isCameraFull
                1 -> onPhonePhotos.isNotEmpty()
                else -> nasUi.files.isNotEmpty()
            }
            IconButton(onClick = { map.open(null) }, enabled = hasPhotos, modifier = Modifier.size(40.dp)) {
                Icon(Icons.Filled.Map, contentDescription = "Show the photos on a map")
            }
        }

        when (tabIndex) {
            0 -> CameraPhotosSection(savedPhotos, map)
            1 -> SavedPhotosGrid(
                photos = onPhonePhotos,
                map = map,
                emptyTitle = "No photos on phone yet",
                emptyHint = "Connect on the Camera tab to browse your SD cards and download photos, original RAW files, and videos.",
            )
            else -> NasPhotosSection(map)
        }
    }
}

@Composable
private fun ColumnScope.CameraPhotosSection(savedPhotos: List<SavedPhoto>, map: PhotoMapState) {
    val context = LocalContext.current
    val ui by PhotosController.ui.collectAsStateWithLifecycle()
    val settings by CameraPrefs.settings.collectAsStateWithLifecycle()
    // EOS Utility and choosing how to save a CR3 make no sense with a GoPro
    val canon = settings.camera?.brand != CameraBrand.GoPro
    // turning the phone changes neither what is selected nor which photo is open
    var selectedHandles by rememberSaveable(stateSaver = listSaver<Set<Int>, Int>({ it.toList() }, { it.toSet() })) { mutableStateOf(emptySet()) }
    var inspecting by rememberSaveable { mutableStateOf<Int?>(null) }
    val grid = rememberLazyGridState()
    StayOnTop(grid, ui.items.firstOrNull()?.handle)
    val scope = rememberCoroutineScope()
    var showSlowPrompt by remember { mutableStateOf(false) }
    var showEosDialog by remember { mutableStateOf(false) }
    var snoozeCount by remember { mutableStateOf(0) }

    LaunchedEffect(ui.phase, ui.connectMode, ui.connectingSinceMs, snoozeCount) {
        showSlowPrompt = false
        if (ui.phase == PhotosController.Phase.Connecting && ui.connectMode == CameraWifiHub.ConnectMode.Auto) {
            val waitMs = if (snoozeCount == 0) CameraWifiHub.SLOW_PROMPT_MS else CameraWifiHub.SLOW_PROMPT_AGAIN_MS
            delay(waitMs)
            showSlowPrompt = true
        }
    }

    val downloadedNames = remember(savedPhotos) { savedPhotos.filter { it.isOnPhone }.map { it.sourceFilename }.toSet() }
    val ledger = BackupController.ledger
    val ledgerChanges by ledger.changes.collectAsStateWithLifecycle()
    // looked up for all of them at once, and not while scrolling
    val backedUp by produceState(emptySet<Int>(), ui.items, ledgerChanges) {
        value = withContext(Dispatchers.Default) { ui.items.filter { ledger.find(it.shot())?.uploaded == true }.mapTo(HashSet()) { it.handle } }
    }

    LaunchedEffect(ui.phase, ui.items) {
        // the list is empty while a lost connection is being made again; that is no reason to forget what was selected
        if (ui.phase == PhotosController.Phase.Idle) selectedHandles = emptySet()
        else if (ui.items.isNotEmpty()) selectedHandles = ui.items.mapTo(HashSet()) { it.handle }.let { there -> selectedHandles.filterTo(HashSet()) { it in there } }
    }
    val toggle = { handle: Int -> selectedHandles = if (handle in selectedHandles) selectedHandles - handle else selectedHandles + handle }
    val downloadSelected = {
        PhotosController.download(context, ui.items.filter { it.handle in selectedHandles }, settings.downloadMode)
        selectedHandles = emptySet()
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
                        if (canon) {
                            "Connects automatically over 5 GHz Wi-Fi (or direct Wi-Fi from Settings) to browse SD1/SD2 and download JPEGs, original RAW (.CR3) files, or both."
                        } else {
                            "Connects automatically over the GoPro's own Wi-Fi to browse its card and download videos and photos."
                        },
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
                            if (canon) {
                                "Taking longer than usual? Keep waiting for automatic camera Wi-Fi, or switch to a manual EOS Utility connection."
                            } else {
                                "Taking longer than usual? Make sure the GoPro is on, close to the phone, and has no menu open."
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(
                                onClick = { snoozeCount++ },
                                modifier = Modifier.weight(1f).height(42.dp),
                            ) { Text("Keep waiting", maxLines = 1) }
                            if (canon) FilledTonalButton(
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
                    val vpn = rememberVpnAdvice(ui.message)
                    if (vpn != null) Text(vpn.text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Button(
                        onClick = {
                            snoozeCount = 0
                            vpn?.accept()
                            PhotosController.retry(context)
                        },
                        modifier = Modifier.fillMaxWidth().height(46.dp),
                    ) {
                        Text(vpn?.button ?: "Try again", maxLines = 1)
                    }
                    if (canon) OutlinedButton(
                        onClick = { showEosDialog = true },
                        modifier = Modifier.fillMaxWidth().height(44.dp),
                    ) {
                        Text("Connect via EOS Utility Wi-Fi…", maxLines = 1)
                    }
                }
            }
        }
        PhotosController.Phase.Ready -> {
            // One slim toolbar: card, what RAW files are saved as, count, and either the card controls or the actions for the selection
            Row(
                Modifier.fillMaxWidth().height(40.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (selectedHandles.isEmpty() && ui.storages.size > 1) {
                    val cardIdx = ui.storages.indexOfFirst { it.id == ui.selectedStorageId }.coerceAtLeast(0)
                    MenuPill(
                        label = ui.storages[cardIdx].label,
                        options = ui.storages.map { it.label },
                        selectedIndex = cardIdx,
                        onSelect = { idx -> PhotosController.selectStorage(ui.storages[idx].id) },
                    )
                }
                val modeIdx = RAW_MODES.indexOfFirst { it.first == settings.downloadMode }.coerceAtLeast(0)
                if (canon) MenuPill(
                    label = RAW_PILLS[modeIdx],
                    options = RAW_MENU,
                    selectedIndex = modeIdx,
                    onSelect = { idx -> CameraPrefs.update { it.copy(downloadMode = RAW_MODES[idx].first) } },
                )
                Text(
                    if (selectedHandles.isEmpty()) "${ui.items.size} items" else "${selectedHandles.size} selected",
                    style = MaterialTheme.typography.labelLarge,
                    modifier = Modifier.weight(1f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (selectedHandles.isNotEmpty()) {
                    TextButton(onClick = { selectedHandles = emptySet() }, contentPadding = PaddingValues(horizontal = 8.dp)) { Text("Clear", maxLines = 1) }
                    Button(
                        enabled = ui.download == null,
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                        onClick = downloadSelected,
                    ) {
                        Icon(Icons.Filled.Download, contentDescription = null, modifier = Modifier.size(16.dp))
                        Text(" Download", maxLines = 1)
                    }
                } else {
                    if (ui.items.isNotEmpty()) {
                        TextButton(
                            enabled = ui.download == null,
                            contentPadding = PaddingValues(horizontal = 8.dp),
                            onClick = { selectedHandles = ui.items.take(10).map { it.handle }.toSet() },
                        ) { Text("Select 10", maxLines = 1) }
                    }
                    IconButton(onClick = { PhotosController.refresh() }, enabled = ui.download == null, modifier = Modifier.size(36.dp)) {
                        Icon(Icons.Filled.Refresh, contentDescription = "Refresh")
                    }
                    IconButton(onClick = { PhotosController.disconnect() }, enabled = ui.download == null, modifier = Modifier.size(36.dp)) {
                        Icon(Icons.Filled.Close, contentDescription = "Disconnect")
                    }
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
                Text(ui.notice, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }

            // the pictures of the photos further along are fetched when there is nothing else to do
            LaunchedEffect(grid, ui.items) {
                snapshotFlow { grid.layoutInfo.visibleItemsInfo.run { if (isEmpty()) null else first().index..last().index } }.collectLatest { visible ->
                    if (visible == null) return@collectLatest
                    delay(150) // while it is scrolled fast this would be a waste
                    val before = ui.items.take(visible.first).takeLast(EXPECTED_BEFORE).asReversed()
                    PhotosController.pictures.expect(ui.items.drop(visible.last + 1).take(EXPECTED_AFTER) + before)
                }
            }

            // 3-column photo grid
            LazyVerticalGrid(
                state = grid,
                columns = GridCells.Fixed(3),
                modifier = Modifier.weight(1f).fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
                contentPadding = PaddingValues(bottom = 16.dp),
            ) {
                itemsIndexed(ui.items, key = { _, item -> item.handle }) { index, item ->
                    CameraPhotoTile(
                        item = item,
                        order = index,
                        selecting = selectedHandles.isNotEmpty(),
                        selected = item.handle in selectedHandles,
                        downloaded = item.filename in downloadedNames,
                        backedUp = item.handle in backedUp,
                        onOpen = { inspecting = item.handle },
                        onSelectToggle = { toggle(item.handle) },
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

    inspecting?.let { opened ->
        val items = ui.items
        key(map.turn) {
            CameraViewer(
                items = items,
                start = items.indexOfFirst { it.handle == opened }.coerceAtLeast(0),
                onPhone = downloadedNames,
                backedUp = backedUp,
                selected = selectedHandles,
                downloadMode = settings.downloadMode,
                download = ui.download,
                notice = ui.notice,
                onToggleSelect = toggle,
                onDownload = { item, mode -> PhotosController.download(context, listOf(item), mode) },
                onDownloadSelected = downloadSelected,
                onMap = map::open,
                onShown = { index -> items.getOrNull(index)?.let { inspecting = it.handle } },
                onDismiss = {
                    // the list goes on where the last photo was, however far one has swiped
                    val at = items.indexOfFirst { it.handle == inspecting }
                    if (at >= 0 && grid.layoutInfo.visibleItemsInfo.none { it.index == at }) scope.launch { grid.scrollToItem(at) }
                    inspecting = null
                    map.uncover()
                },
            )
        }
    }
    if (map.isOpen) CameraMap(map, ui.items, onOpen = { inspecting = it.handle })
}

/** For how many photos behind and in front of the ones in sight the small pictures are fetched ahead of time. */
private const val EXPECTED_AFTER = 36
private const val EXPECTED_BEFORE = 18

/** The camera's photos on the map. While it is open, CamLink goes through the whole card to find out where they were taken. */
@Composable
private fun CameraMap(map: PhotoMapState, items: List<CameraMediaItem>, onOpen: (CameraMediaItem) -> Unit) {
    var left by remember { mutableIntStateOf(0) }
    LaunchedEffect(items) {
        if (items.isEmpty()) map.close() // the camera is gone
        PhotosController.findPlaces(items) { left = it }
    }
    val photos by rememberMapPhotos(items) { item, known -> MapPhoto.of(item.handle, item.filename, item.sizeBytes, item.epochSeconds, known) }
    val byHandle = remember(items) { items.associateBy { it.handle } }
    PhotoMap(
        map, photos,
        note = leftText(left),
        picture = { photo -> byHandle[photo.id]?.let { item -> rememberCameraTile(item, order = 0).first } },
        onOpen = { photo -> byHandle[photo.id]?.let(onOpen) },
    )
}

private fun leftText(count: Int) = if (count > 0) "$count still to look into" else ""

/** The picture of a photo on the camera for a tile, and whether the camera does not hand over any. */
@Composable
private fun rememberCameraTile(item: CameraMediaItem, order: Int): Pair<ImageBitmap?, Boolean> {
    val picture by rememberCameraPicture(item, Sight.Tile, order)
    val shown by rememberTilePicture(item, picture.best, onUnreadable = { PhotosController.pictures.spoiled(item, it) })
    return shown to picture.missing
}

/** A tap opens the photo. While photos are being selected it selects this one, and the button in the corner opens it. */
@Composable
private fun CameraPhotoTile(
    item: CameraMediaItem,
    order: Int,
    selecting: Boolean,
    selected: Boolean,
    downloaded: Boolean,
    backedUp: Boolean,
    onOpen: () -> Unit,
    onSelectToggle: () -> Unit,
) {
    val (picture, isMissing) = rememberCameraTile(item, order)
    Box(
        Modifier
            .aspectRatio(1f)
            .clip(RoundedCornerShape(8.dp))
            .background(MaterialTheme.colorScheme.surfaceContainerHigh)
            .clickable(onClick = if (selecting) onSelectToggle else onOpen),
    ) {
        if (picture != null) {
            Image(bitmap = picture, contentDescription = item.filename, modifier = Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
        } else {
            Column(Modifier.align(Alignment.Center).padding(6.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                Icon(
                    if (item.isVideo) Icons.Filled.Videocam else Icons.Filled.Photo,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f),
                    modifier = Modifier.size(26.dp),
                )
                if (isMissing) Text(item.filename, fontSize = 10.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        // on top of the picture, which would cover it otherwise
        if (selected) Box(Modifier.fillMaxSize().border(3.dp, MaterialTheme.colorScheme.primary, RoundedCornerShape(8.dp)))

        TileNotes(item.kind.badge, item.filename, item.sizeBytes)

        // the circle is small, what reacts to a finger is not
        Box(Modifier.align(Alignment.TopStart).size(38.dp).clickable(onClickLabel = if (selected) "Deselect" else "Select", onClick = onSelectToggle).padding(4.dp)) {
            Box(
                Modifier.size(22.dp).clip(CircleShape).background(if (selected) MaterialTheme.colorScheme.primary else Color.Black.copy(alpha = 0.35f)),
                contentAlignment = Alignment.Center,
            ) {
                if (selected) Icon(Icons.Filled.CheckCircle, contentDescription = "Selected", tint = Color.White, modifier = Modifier.size(18.dp))
            }
        }

        if (selecting) {
            Box(Modifier.align(Alignment.BottomEnd).size(40.dp).clickable(onClick = onOpen).padding(4.dp), contentAlignment = Alignment.BottomEnd) {
                Icon(
                    Icons.Filled.Fullscreen,
                    contentDescription = "Show ${item.filename} full screen",
                    tint = Color.White,
                    modifier = Modifier.size(24.dp).background(Color.Black.copy(alpha = 0.65f), RoundedCornerShape(4.dp)).padding(1.dp),
                )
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

/** The camera's pictures full screen; swipe for the next one. Selecting and downloading keep you here so you can carry on looking. */
@Composable
private fun CameraViewer(
    items: List<CameraMediaItem>,
    start: Int,
    onPhone: Set<String>,
    backedUp: Set<Int>,
    selected: Set<Int>,
    downloadMode: String,
    download: PhotosController.DownloadProgress?,
    notice: String,
    onToggleSelect: (Int) -> Unit,
    onDownload: (CameraMediaItem, String) -> Unit,
    onDownloadSelected: () -> Unit,
    onMap: (Int) -> Unit,
    onShown: (Int) -> Unit,
    onDismiss: () -> Unit,
) {
    SwipeViewer(
        count = items.size,
        initialIndex = start,
        key = { items[it].handle },
        title = { items.getOrNull(it)?.filename.orEmpty() },
        subtitle = { index ->
            items.getOrNull(index)?.let { item ->
                val where = if (item.handle in backedUp) "Backed up" else if (item.filename in onPhone) "On phone" else ""
                listOf(item.kind.badge, if (item.sizeBytes > 0) formatSize(item.sizeBytes) else "", whenText(item.epochSeconds), where).filter { it.isNotEmpty() }.joinToString(" · ")
            }.orEmpty()
        },
        onDismiss = onDismiss,
        onShown = onShown,
        note = { index -> items.getOrNull(index)?.let { PlaceLine(it.filename, it.sizeBytes, onMap = { onMap(it.handle) }) } },
        bottomActions = { index ->
            items.getOrNull(index)?.let { item ->
                val busy = download != null
                if (download != null) {
                    Text("Downloading ${download.index}/${download.total}: ${download.currentName}", color = Color.White, style = MaterialTheme.typography.bodySmall, maxLines = 1)
                    LinearProgressIndicator(
                        progress = { if (download.bytesTotal > 0) (download.bytesDone.toFloat() / download.bytesTotal).coerceIn(0f, 1f) else 0f },
                        modifier = Modifier.fillMaxWidth(),
                    )
                } else if (notice.isNotEmpty()) {
                    Text(notice, color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                val tight = PaddingValues(horizontal = 4.dp)
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (item.handle in selected) {
                        FilledTonalButton(onClick = { onToggleSelect(item.handle) }, modifier = Modifier.weight(1f), contentPadding = tight) {
                            Icon(Icons.Filled.CheckCircle, contentDescription = null, modifier = Modifier.size(18.dp))
                            Text(" Selected", maxLines = 1)
                        }
                    } else {
                        OutlinedButton(onClick = { onToggleSelect(item.handle) }, modifier = Modifier.weight(1f), contentPadding = tight) { Text("Select", maxLines = 1) }
                    }
                    if (selected.isNotEmpty()) {
                        // while photos are being selected the button is about all of them, saved the way it says above the list
                        val hasRaw = remember(items, selected) { items.any { it.handle in selected && it.kind == MediaKind.Raw } }
                        val way = if (hasRaw) " · " + RAW_PILLS[RAW_MODES.indexOfFirst { it.first == downloadMode }.coerceAtLeast(0)] else ""
                        Button(onClick = onDownloadSelected, enabled = !busy, modifier = Modifier.weight(1f), contentPadding = tight) { Text("Download ${selected.size}$way", maxLines = 1) }
                    } else if (item.kind == MediaKind.Raw) {
                        FilledTonalButton(onClick = { onDownload(item, "jpeg") }, enabled = !busy, modifier = Modifier.weight(1f), contentPadding = tight) { Text("JPEG", maxLines = 1) }
                        FilledTonalButton(onClick = { onDownload(item, "raw") }, enabled = !busy, modifier = Modifier.weight(1f), contentPadding = tight) { Text("RAW", maxLines = 1) }
                        Button(onClick = { onDownload(item, "both") }, enabled = !busy, modifier = Modifier.weight(1f), contentPadding = tight) { Text("Both", maxLines = 1) }
                    } else {
                        Button(onClick = { onDownload(item, downloadMode) }, enabled = !busy, modifier = Modifier.weight(1f), contentPadding = tight) { Text("Download", maxLines = 1) }
                    }
                }
            }
        },
    ) { index, isCurrent ->
        val item = items.getOrNull(index) ?: return@SwipeViewer
        val picture by rememberCameraPicture(item, if (isCurrent) Sight.Open else Sight.Beside, order = index)
        val shown by rememberScreenPicture(item, picture.best) { PhotosController.pictures.spoiled(item, it) }
        val image = shown
        when {
            image != null -> {
                Image(bitmap = image, contentDescription = item.filename, modifier = Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
                // a sharper one is on its way
                if (picture.more) CircularProgressIndicator(Modifier.align(Alignment.TopEnd).padding(12.dp).size(20.dp), color = Color.White.copy(alpha = 0.8f), strokeWidth = 2.dp)
            }
            picture.missing -> Text(if (picture.more) "The camera does not hand over this picture. CamLink keeps asking." else "There is no picture of this file to show.", color = Color(0xFFB0B8C5), style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(24.dp))
            else -> CircularProgressIndicator(color = Color.White)
        }
        if (item.isVideo) Icon(Icons.Filled.Videocam, contentDescription = "Video", tint = Color.White, modifier = Modifier.size(56.dp))
    }
}

@Composable
private fun SavedPhotosGrid(photos: List<SavedPhoto>, map: PhotoMapState, emptyTitle: String, emptyHint: String) {
    val context = LocalContext.current
    var viewing by rememberSaveable { mutableStateOf<String?>(null) } // turning the phone, or the editor, leaves the photo open
    val edited by EditStore.edited.collectAsStateWithLifecycle()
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
    val grid = rememberLazyGridState()
    StayOnTop(grid, photos.first().id)
    LazyVerticalGrid(
        state = grid,
        columns = GridCells.Fixed(3),
        modifier = Modifier.fillMaxSize(),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
        contentPadding = PaddingValues(bottom = 16.dp),
    ) {
        items(photos, key = { it.id }) { photo ->
            val editedAt = edited[photo.editKey]
            val bmp by rememberPhoneTile(photo, editedAt)
            LaunchedEffect(photo.id) { findPlace(context, photo) }
            Box(
                Modifier
                    .aspectRatio(1f)
                    .clip(RoundedCornerShape(8.dp))
                    .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                    .clickable { viewing = photo.id },
            ) {
                if (bmp != null) {
                    Image(bitmap = bmp!!, contentDescription = photo.filename, modifier = Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
                } else {
                    Column(Modifier.align(Alignment.Center).padding(6.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                        Icon(Icons.Filled.Photo, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text(photo.filename, fontSize = 10.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
                TileNotes(photo.formatBadge, photo.filename, photo.sizeBytes)
                if (editedAt != null) EditedMark()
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
    viewing?.let { id ->
        key(map.turn) {
            PhoneViewer(
                photos = photos, start = photos.indexOfFirst { it.id == id }.coerceAtLeast(0), onMap = map::open,
                onDismiss = { viewing = null; map.uncover() },
            )
        }
    }
    if (map.isOpen) PhoneMap(map, photos, edited, onOpen = { viewing = it })
}

/** The phone's photos on the map. */
@Composable
private fun PhoneMap(map: PhotoMapState, all: List<SavedPhoto>, edited: Map<String, Long>, onOpen: (String) -> Unit) {
    val context = LocalContext.current
    var left by remember { mutableIntStateOf(0) }
    LaunchedEffect(all) {
        val missing = all.filter { PhotoPlaces.isMissing(it.filename, it.sizeBytes) }
        missing.forEachIndexed { index, photo ->
            left = missing.size - index
            findPlace(context, photo)
        }
        left = 0
    }
    val photos by rememberMapPhotos(all) { photo, known -> MapPhoto.of(photo.id, photo.filename, photo.sizeBytes, photo.takenEpochSec, known) }
    val byId = remember(all) { all.associateBy { it.id } }
    PhotoMap(
        map, photos,
        note = leftText(left),
        picture = { byId[it.id]?.let { photo -> rememberPhoneTile(photo, edited[photo.editKey]).value } },
        onOpen = { onOpen(it.id as String) },
    )
}

/** Looks into a photo on the phone, unless it is known already where it was taken. */
private suspend fun findPlace(context: Context, photo: SavedPhoto) = withContext(Dispatchers.IO) {
    PhotoPlaces.look(photo.filename, photo.sizeBytes) { photo.toPhotoFile().openChannel(context).let { (channel, owner) -> ChannelSource(channel, owner) } }
}

/** Pictures saved on this phone, full screen and swipeable. The arrow opens the file in another app (editing, RAW, video). */
@Composable
private fun PhoneViewer(photos: List<SavedPhoto>, start: Int, onMap: (String) -> Unit, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val edited by EditStore.edited.collectAsStateWithLifecycle()
    SwipeViewer(
        count = photos.size,
        initialIndex = start,
        key = { photos[it].id },
        title = { photos.getOrNull(it)?.filename.orEmpty() },
        subtitle = { index ->
            photos.getOrNull(index)?.let { photo ->
                listOf(photo.formatBadge, formatSize(photo.sizeBytes), whenText(photo.takenEpochSec), if (photo.editKey in edited) "Edited" else "", if (photo.isBackedUp) "Backed up" else "")
                    .filter { it.isNotEmpty() }.joinToString(" · ")
            }.orEmpty()
        },
        onDismiss = onDismiss,
        topActions = { index ->
            photos.getOrNull(index)?.let { photo ->
                IconButton(onClick = { openInAnotherApp(context, photo) }) {
                    Icon(Icons.Filled.OpenInNew, contentDescription = "Open in another app", tint = Color.White)
                }
            }
        },
        note = { index -> photos.getOrNull(index)?.let { PlaceLine(it.filename, it.sizeBytes, onMap = { onMap(it.id) }) } },
        bottomActions = { index ->
            photos.getOrNull(index)?.takeIf { PhotoFile.canEdit(it.filename) }?.let { photo ->
                Button(onClick = { EditorController.open(context, photo.toPhotoFile()) }, modifier = Modifier.fillMaxWidth()) {
                    Icon(Icons.Filled.Tune, contentDescription = null, modifier = Modifier.size(18.dp))
                    Text(if (photo.editKey in edited) "  Change the edits" else if (photo.toPhotoFile().isRaw) "  Edit the RAW photo" else "  Edit", maxLines = 1)
                }
            }
        },
    ) { index, _ ->
        val photo = photos.getOrNull(index) ?: return@SwipeViewer
        val editedAt = edited[photo.editKey]
        val full by produceState<ImageBitmap?>(initialValue = null, photo.contentUri, editedAt) {
            value = withContext(Dispatchers.IO) { (if (editedAt != null) decodeEdited(photo.editKey) else null) ?: decodePhonePhoto(context, photo) }
        }
        val thumb by rememberScreenPicture(photo.id, photo.thumbPath.ifEmpty { null }?.let(::File))
        val image = full ?: thumb
        if (image != null) {
            Image(bitmap = image, contentDescription = photo.filename, modifier = Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
        } else {
            Icon(Icons.Filled.Photo, contentDescription = null, tint = Color(0xFFB0B8C5), modifier = Modifier.size(48.dp))
        }
        if (!photo.mimeType.startsWith("image/") && !PhotoFile.canEdit(photo.filename)) {
            Text(
                "Use the arrow above to open this ${photo.formatBadge} file",
                color = Color.White,
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.align(Alignment.BottomCenter).padding(8.dp).background(Color.Black.copy(alpha = 0.65f), RoundedCornerShape(6.dp)).padding(8.dp),
            )
        }
    }
}

private val SavedPhoto.editKey: String get() = EditStore.keyOf(filename, sizeBytes)

private fun SavedPhoto.toPhotoFile() = PhotoFile(filename, sizeBytes, takenEpochSec, uri = Uri.parse(contentUri), picture = thumbPath)

/** What an edited photo looks like now. Null when it was not edited. */
private fun decodeEdited(key: String): ImageBitmap? = EditStore.previewFile(key).takeIf { it.exists() }?.let { BitmapFactory.decodeFile(it.path)?.asImageBitmap() }

/** In the corner of a tile whose photo was edited. */
@Composable
private fun BoxScope.EditedMark() {
    Icon(
        Icons.Filled.Tune,
        contentDescription = "Edited",
        tint = Color.White,
        modifier = Modifier
            .align(Alignment.BottomEnd)
            .padding(4.dp)
            .size(18.dp)
            .background(Color.Black.copy(alpha = 0.65f), RoundedCornerShape(4.dp))
            .padding(2.dp),
    )
}

/** New photos come in at the top of a list, before [first]. Whoever is there gets to see them; by itself the list would stay where it is, with the new ones above it. */
@Composable
private fun StayOnTop(grid: LazyGridState, first: Any?) {
    val shown = remember { arrayOf(first) }
    SideEffect {
        if (first == null || first == shown[0]) return@SideEffect
        if (grid.firstVisibleItemIndex == 0 && grid.firstVisibleItemScrollOffset == 0) grid.requestScrollToItem(0)
        shown[0] = first
    }
}

/** What a tile of the grid shows: the edited photo if it was edited, which can change later, or its small picture. */
@Composable
private fun tileFile(thumbPath: String?, editKey: String, editedAt: Long?): File? = remember(thumbPath, editKey, editedAt) {
    EditStore.previewFile(editKey).takeIf { editedAt != null && it.isFile } ?: thumbPath?.ifEmpty { null }?.let(::File)
}

/** The picture of a photo on the phone for a tile. One that an older version has left is too coarse and gets a better one. */
@Composable
private fun rememberPhoneTile(photo: SavedPhoto, editedAt: Long?): State<ImageBitmap?> {
    val context = LocalContext.current
    var renewed by remember(photo.id) { mutableIntStateOf(0) }
    LaunchedEffect(photo.id) { if (editedAt == null && PhotoStore.renewThumb(context, photo)) renewed++ }
    return rememberTilePicture(photo.id, tileFile(photo.thumbPath, photo.editKey, editedAt), version = editedAt to renewed)
}

private fun openInAnotherApp(context: Context, photo: SavedPhoto) {
    runCatching {
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(Uri.parse(photo.contentUri), photo.mimeType)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(intent)
    }
}

/** The saved picture itself at about screen size, turned the right way up; the camera's own JPEG for a RAW file. Null for videos (their thumbnail is shown instead). */
private fun decodePhonePhoto(context: Context, photo: SavedPhoto): ImageBitmap? {
    if (photo.contentUri.isEmpty() || !(photo.mimeType.startsWith("image/") || PhotoFile.canEdit(photo.filename))) return null
    return PhotoPicture.of(context, photo.toPhotoFile(), 2400)?.asImageBitmap()
}

@Composable
private fun ColumnScope.NasPhotosSection(map: PhotoMapState) {
    val context = LocalContext.current
    val cfg by SyncPrefs.config.collectAsStateWithLifecycle()
    val ui by NasBrowserController.ui.collectAsStateWithLifecycle()
    val edited by EditStore.edited.collectAsStateWithLifecycle()
    var viewing by rememberSaveable { mutableStateOf<String?>(null) } // the path on the NAS

    LaunchedEffect(cfg.host, cfg.remoteDir, cfg.isConfigured) {
        if (cfg.isConfigured) NasBrowserController.show(context)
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
                    "Set up your server on the Sync tab. Your backed up photos can then be browsed right here.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        return
    }

    // one line: how many files and where, optional Immich button, refresh
    Row(
        Modifier.fillMaxWidth().height(40.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text(
            (if (ui.loading) "Loading…" else if (ui.more) "The latest ${ui.files.size} files" else "${ui.files.size} files") + " · ${cfg.host}:${cfg.remoteDir}",
            style = MaterialTheme.typography.labelLarge,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f).padding(start = 4.dp),
        )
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
    if (ui.error.isNotEmpty() && ui.files.isNotEmpty()) {
        Text(ui.error, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error, maxLines = 3, overflow = TextOverflow.Ellipsis)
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
                        "Switch the automatic backup on in the Sync tab, or tap \"Get new photos now\" there. The photos then show up here.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
        else -> {
            val grid = rememberLazyGridState()
            StayOnTop(grid, ui.files.firstOrNull()?.remotePath)
            LazyVerticalGrid(
                state = grid,
                columns = GridCells.Fixed(3),
                modifier = Modifier.weight(1f).fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
                contentPadding = PaddingValues(bottom = 16.dp),
            ) {
                items(ui.files, key = { it.remotePath }) { file ->
                    val editKey = EditStore.keyOf(file.filename, file.sizeBytes)
                    val editedAt = edited[editKey]
                    val bmp by rememberTilePicture(file.remotePath, tileFile(ui.previewPaths[file.remotePath], editKey, editedAt), version = editedAt)
                    Box(
                        Modifier
                            .aspectRatio(1f)
                            .clip(RoundedCornerShape(8.dp))
                            .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                            .clickable { viewing = file.remotePath },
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
                        TileNotes(file.formatBadge, file.filename, file.sizeBytes)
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
                        if (editedAt != null) EditedMark()
                    }
                }
                if (ui.more) item(span = { GridItemSpan(maxLineSpan) }) {
                    OutlinedButton(onClick = { NasBrowserController.loadMore(context) }, enabled = !ui.loading, modifier = Modifier.fillMaxWidth()) {
                        Text(if (ui.loading) "Loading…" else "Show older ones", maxLines = 1)
                    }
                }
            }
        }
    }

    viewing?.let { opened ->
        val files = ui.files
        key(map.turn) {
            NasViewer(
                files = files,
                start = files.indexOfFirst { it.remotePath == opened }.coerceAtLeast(0),
                previewPaths = ui.previewPaths,
                openingFile = ui.openingFile,
                progress = ui.downloadProgress,
                saving = ui.saving,
                notice = ui.notice,
                galleryUrl = cfg.galleryUrl,
                onMap = map::open,
                onDismiss = { viewing = null; map.uncover() },
            )
        }
    }
    if (map.isOpen) NasMap(map, ui.files, ui.previewPaths, edited, onOpen = { viewing = it })
}

/** The server's photos on the map: those that this phone has sent there or looked at. The others would have to be fetched first. */
@Composable
private fun NasMap(map: PhotoMapState, files: List<RemoteFile>, previewPaths: Map<String, String>, edited: Map<String, Long>, onOpen: (String) -> Unit) {
    val photos by rememberMapPhotos(files) { file, known -> MapPhoto.of(file.remotePath, file.filename, file.sizeBytes, file.mtimeEpochSec, known) }
    val byPath = remember(files) { files.associateBy { it.remotePath } }
    val unknown = remember(files, photos) { files.count { PhotoPlaces.isMissing(it.filename, it.sizeBytes) } }
    PhotoMap(
        map, photos,
        note = if (unknown > 0) "$unknown not opened on this phone yet" else "",
        picture = {
            byPath[it.id]?.let { file ->
                val editKey = EditStore.keyOf(file.filename, file.sizeBytes)
                rememberTilePicture(file.remotePath, tileFile(previewPaths[file.remotePath], editKey, edited[editKey]), version = edited[editKey]).value
            }
        },
        onOpen = { onOpen(it.id as String) },
    )
}

/** The pictures on the NAS, full screen and swipeable. A preview is fetched only for the picture you stop on. */
@Composable
private fun NasViewer(
    files: List<RemoteFile>,
    start: Int,
    previewPaths: Map<String, String>,
    openingFile: String?,
    progress: Float,
    saving: Boolean,
    notice: String,
    galleryUrl: String,
    onMap: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val errors = remember { mutableStateMapOf<String, String>() }
    val edited by EditStore.edited.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    SwipeViewer(
        count = files.size,
        initialIndex = start,
        key = { files[it].remotePath },
        title = { files.getOrNull(it)?.filename.orEmpty() },
        subtitle = { index ->
            files.getOrNull(index)?.let { file ->
                listOf(file.formatBadge, formatSize(file.sizeBytes), whenText(file.mtimeEpochSec), if (EditStore.keyOf(file.filename, file.sizeBytes) in edited) "Edited" else "")
                    .filter { it.isNotEmpty() }.joinToString(" · ")
            }.orEmpty()
        },
        onDismiss = onDismiss,
        topActions = {
            if (galleryUrl.isNotBlank()) {
                TextButton(onClick = { runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(galleryUrl.trim()))) } }) {
                    Text("Immich", maxLines = 1)
                }
            }
        },
        note = { index -> files.getOrNull(index)?.let { PlaceLine(it.filename, it.sizeBytes, onMap = { onMap(it.remotePath) }) } },
        bottomActions = { index ->
            files.getOrNull(index)?.let { file ->
                if (saving) {
                    LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth())
                } else if (notice.isNotEmpty()) {
                    Text(notice, color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    val tight = PaddingValues(horizontal = 8.dp, vertical = 8.dp)
                    if (PhotoFile.canEdit(file.filename)) {
                        FilledTonalButton(
                            onClick = {
                                scope.launch {
                                    NasBrowserController.fetchOriginal(context, file).onSuccess { local ->
                                        EditorController.open(context, PhotoFile(file.filename, file.sizeBytes, file.mtimeEpochSec, file = local, picture = previewPaths[file.remotePath].orEmpty()))
                                    }.onFailure { NasBrowserController.tell("Could not fetch ${file.filename}: ${it.message}") }
                                }
                            },
                            enabled = !saving, modifier = Modifier.weight(1f), contentPadding = tight,
                        ) {
                            Icon(Icons.Filled.Tune, contentDescription = null, modifier = Modifier.size(18.dp))
                            Text(" Edit", maxLines = 1)
                        }
                    }
                    if (file.extLower == "cr3") {
                        Button(onClick = { NasBrowserController.saveToPhone(context, file, convertRawToJpeg = true) }, enabled = !saving, modifier = Modifier.weight(1f), contentPadding = tight) {
                            Text("Save JPEG", maxLines = 1)
                        }
                        OutlinedButton(onClick = { NasBrowserController.saveToPhone(context, file, convertRawToJpeg = false) }, enabled = !saving, modifier = Modifier.weight(1f), contentPadding = tight) {
                            Text("Save RAW", maxLines = 1)
                        }
                    } else {
                        Button(onClick = { NasBrowserController.saveToPhone(context, file, convertRawToJpeg = false) }, enabled = !saving, modifier = Modifier.weight(1.5f), contentPadding = tight) {
                            Icon(Icons.Filled.Download, contentDescription = null, modifier = Modifier.size(18.dp))
                            Text(" Save to phone", maxLines = 1)
                        }
                    }
                }
            }
        },
    ) { index, isCurrent ->
        val file = files.getOrNull(index) ?: return@SwipeViewer
        val path = previewPaths[file.remotePath]
        LaunchedEffect(file.remotePath, isCurrent) {
            // the backup leaves only a small picture of what it has sent
            if (isCurrent && !NasBrowserController.isLarge(path)) {
                errors.remove(file.remotePath)
                NasBrowserController.loadPreview(context, file).onFailure { errors[file.remotePath] = it.message ?: "Could not load preview." }
            }
        }
        val bmp by rememberScreenPicture(file.remotePath, path?.let(::File))
        val editKey = EditStore.keyOf(file.filename, file.sizeBytes)
        val editedAt = edited[editKey]
        val changed by produceState<ImageBitmap?>(null, editKey, editedAt) { value = if (editedAt == null) null else withContext(Dispatchers.IO) { decodeEdited(editKey) } }
        val image = changed ?: bmp
        val error = errors[file.remotePath]
        when {
            image != null -> {
                Image(bitmap = image, contentDescription = file.filename, modifier = Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
                if (openingFile == file.remotePath) LinearProgressIndicator(progress = { progress }, modifier = Modifier.align(Alignment.BottomCenter).fillMaxWidth())
            }
            error != null -> Text(error, style = MaterialTheme.typography.bodyMedium, color = Color(0xFFB0B8C5), modifier = Modifier.padding(24.dp))
            isCurrent -> Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
                CircularProgressIndicator(color = Color.White)
                Text(
                    if (file.isRaw) "Fetching RAW & extracting preview…" else "Loading from NAS…",
                    style = MaterialTheme.typography.bodySmall,
                    color = Color(0xFFB0B8C5),
                )
                if (openingFile == file.remotePath && progress > 0f) LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth(0.6f))
            }
            else -> Icon(Icons.Filled.Photo, contentDescription = null, tint = Color(0xFFB0B8C5), modifier = Modifier.size(48.dp))
        }
    }
}

private fun whenText(epochSeconds: Long): String =
    if (epochSeconds > 0) Instant.ofEpochSecond(epochSeconds).atZone(ZoneId.systemDefault()).format(DATE_FMT) else ""

private fun formatSize(bytes: Long): String = when {
    bytes >= 1_000_000 -> String.format(Locale.US, "%.1f MB", bytes / 1_000_000.0)
    bytes >= 1_000 -> "${bytes / 1_000} KB"
    else -> "$bytes B"
}
