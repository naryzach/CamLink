package com.naryzach.camlink.ui

import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.AndroidExternalSurface
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculateCentroidSize
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.drag
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.exclude
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemGestures
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.systemGestureExclusion
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Redo
import androidx.compose.material.icons.automirrored.filled.Undo
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Compare
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.PointerInputScope
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import com.naryzach.camlink.data.SavedPhoto
import com.naryzach.camlink.edit.Crop
import com.naryzach.camlink.edit.CropView
import com.naryzach.camlink.edit.EditSession
import com.naryzach.camlink.edit.EditSettings
import com.naryzach.camlink.edit.EditorController
import com.naryzach.camlink.edit.Grip
import com.naryzach.camlink.edit.Look
import com.naryzach.camlink.edit.SaveOptions
import com.naryzach.camlink.edit.dragged
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlin.math.abs

/** The photo editor: the photo, and the tools below it, or beside it when the phone lies on its side. */
@Composable
fun EditorScreen(session: EditSession, onClose: () -> Unit) {
    var tool by rememberSaveable { mutableStateOf(EditTool.Light) }
    var open by rememberSaveable { mutableStateOf(true) } // the controls of the tool; without them there is more room for the photo
    var picking by remember { mutableStateOf(false) }
    var asking by remember { mutableStateOf(false) }

    BackHandler {
        // a picture on its way to the gallery is not left behind
        if (picking) picking = false else if (session.saving == null) onClose()
    }
    LightBarIcons()
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) { session.pause() }
    LaunchedEffect(tool, open) {
        session.cropping = tool == EditTool.Crop && open
        if (tool != EditTool.Color) picking = false
    }

    MaterialTheme(colorScheme = darkColorScheme(primary = StudioAccent, onPrimary = Color.Black, surface = StudioSurface, onSurface = StudioText)) {
        // a Surface, so touches stop here instead of reaching what is underneath
        Surface(Modifier.fillMaxSize(), color = StudioBg, contentColor = StudioText) {
            BoxWithConstraints(Modifier.fillMaxSize().windowInsetsPadding(edges())) {
                val photo: @Composable (Modifier) -> Unit = { modifier ->
                    PhotoArea(session, picking, onPicked = { picking = false }, modifier)
                }
                val bar: @Composable () -> Unit = { TopBar(session, onClose = onClose, onSave = { asking = true }) }
                val tools: @Composable () -> Unit = {
                    ToolRow(tool, open, session) { chosen ->
                        if (chosen == tool) open = !open else { tool = chosen; open = true }
                    }
                }
                val panel: @Composable (Modifier) -> Unit = { modifier -> ToolPanel(tool, session, picking, { picking = it }, modifier) }
                val ready = session.scene != null && session.problem == null
                val panelHeight = minOf(236.dp, maxHeight * 0.36f)
                if (maxWidth > maxHeight) {
                    Row(Modifier.fillMaxSize()) {
                        Column(Modifier.weight(1f).fillMaxHeight()) {
                            bar()
                            photo(Modifier.weight(1f).fillMaxWidth())
                        }
                        if (ready) Column(Modifier.width(340.dp).fillMaxHeight().background(StudioSurface)) {
                            panel(Modifier.weight(1f).fillMaxWidth())
                            tools()
                        }
                    }
                } else {
                    Column(Modifier.fillMaxSize()) {
                        bar()
                        photo(Modifier.weight(1f).fillMaxWidth())
                        if (ready) Column(Modifier.fillMaxWidth().background(StudioSurface)) {
                            if (open) panel(Modifier.fillMaxWidth().height(panelHeight))
                            tools()
                        }
                    }
                }
            }
            if (asking) SaveDialog(session, onDismiss = { asking = false })
        }
    }
}

/**
 * What the phone needs for itself at the edges of the screen. Where swipes from the sides go back, swipes along the bottom change to another app, and
 * the row of tools is swiped too, so it stays above them. Phones that hide the bar at the bottom don't say that this strip is taken.
 */
@Composable
private fun edges(): WindowInsets {
    val sides = WindowInsets.systemGestures.exclude(WindowInsets.navigationBars)
    val density = LocalDensity.current
    val direction = LocalLayoutDirection.current
    val swipes = sides.getLeft(density, direction) > 0 || sides.getRight(density, direction) > 0
    return if (swipes) WindowInsets.safeDrawing.union(WindowInsets(bottom = 32.dp)) else WindowInsets.safeDrawing
}

@Composable
private fun TopBar(session: EditSession, onClose: () -> Unit, onSave: () -> Unit) {
    var menu by remember { mutableStateOf(false) }
    val scene = session.scene.takeIf { session.problem == null }
    val busy = session.saving != null
    Row(Modifier.fillMaxWidth().height(52.dp).padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        IconButton(onClick = onClose, enabled = !busy) { Icon(Icons.Filled.Close, contentDescription = "Close the editor") }
        if (scene == null) return@Row
        IconButton(onClick = session::undo, enabled = session.canUndo) { Icon(Icons.AutoMirrored.Filled.Undo, contentDescription = "Undo") }
        IconButton(onClick = session::redo, enabled = session.canRedo) { Icon(Icons.AutoMirrored.Filled.Redo, contentDescription = "Redo") }
        Spacer(Modifier.weight(1f))
        Box(
            Modifier
                .size(48.dp)
                .semantics {
                    role = Role.Button
                    contentDescription = "Hold to see the photo without edits"
                    onClick { // a screen reader can't hold it down, so there it switches
                        session.original = !session.original
                        true
                    }
                }
                .pointerInput(session) {
                    detectTapGestures(onPress = {
                        session.original = true
                        tryAwaitRelease()
                        session.original = false
                    })
                },
            contentAlignment = Alignment.Center,
        ) { Icon(Icons.Filled.Compare, contentDescription = null, tint = if (session.original) StudioAccent else StudioText) }
        Box {
            IconButton(onClick = { menu = true }) { Icon(Icons.Filled.MoreVert, contentDescription = "More") }
            DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                @Composable
                fun entry(text: String, enabled: Boolean = true, on: Boolean = false, action: () -> Unit) = DropdownMenuItem(
                    text = { Text(text) }, enabled = enabled, onClick = { menu = false; action() },
                    trailingIcon = if (on) ({ Icon(Icons.Filled.Check, contentDescription = "On") }) else null,
                )
                entry("Copy edits", session.isEdited) { EditorController.copied = Look(session.settings, scene.isRaw) }
                entry("Paste edits", EditorController.copied != null) { EditorController.copied?.let { session.change(it.on(session.settings, scene.isRaw)) } }
                entry("Histogram", on = session.showHistogram) { session.showHistogram = !session.showHistogram }
                entry("Mark pure white and black", on = session.warn) { session.warn = !session.warn }
                entry("Undo all edits", session.isEdited) { session.reset() }
            }
        }
        Button(onClick = onSave, enabled = !busy, modifier = Modifier.padding(start = 4.dp, end = 8.dp), contentPadding = ButtonDefaults.TextButtonContentPadding) {
            Text("Save", modifier = Modifier.padding(horizontal = 6.dp), maxLines = 1)
        }
    }
}

@Composable
private fun ToolRow(selected: EditTool, open: Boolean, session: EditSession, onSelect: (EditTool) -> Unit) {
    BoxWithConstraints(Modifier.fillMaxWidth().height(62.dp).background(StudioBg).systemGestureExclusion()) {
        // half a tool at the edge shows that there are more
        val each = if (maxWidth < 64.dp * EditTool.entries.size) maxWidth / 5.5f else maxWidth / EditTool.entries.size
        LazyRow(Modifier.fillMaxSize()) {
            items(EditTool.entries, key = { it.name }) { tool ->
                val on = tool == selected && open
                val color = if (on) StudioAccent else StudioText
                Column(
                    Modifier
                        .width(each)
                        .fillMaxHeight()
                        .semantics(mergeDescendants = true) { role = Role.Tab; this.selected = on }
                        .clickable { onSelect(tool) },
                    horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(3.dp, Alignment.CenterVertically),
                ) {
                    Icon(tool.icon, contentDescription = null, tint = color, modifier = Modifier.size(22.dp))
                    Text(tool.label, color = color, fontSize = 11.sp, maxLines = 1)
                    Box(Modifier.size(width = 14.dp, height = 2.dp).background(if (isUsed(tool, session)) StudioAccent else Color.Transparent, RoundedCornerShape(1.dp)))
                }
            }
        }
    }
}

/** Whether a tool has changed something, which its button shows. */
private fun isUsed(tool: EditTool, session: EditSession): Boolean {
    val now = session.settings
    val untouched = session.scene?.defaults ?: return false
    fun differs(vararg part: (EditSettings) -> Any?) = part.any { it(now) != it(untouched) }
    return when (tool) {
        EditTool.Presets -> false
        EditTool.Light -> differs({ it.exposure }, { it.contrast }, { it.highlights }, { it.shadows }, { it.whites }, { it.blacks })
        EditTool.Curve -> differs({ it.curves })
        EditTool.Color -> differs({ it.temperature }, { it.tint }, { it.vibrance }, { it.saturation }, { it.monochrome })
        EditTool.Mixer -> if (now.monochrome) differs({ it.greys }) else differs({ it.mixer })
        EditTool.Grading -> differs({ it.gradeShadows }, { it.gradeMidtones }, { it.gradeHighlights })
        EditTool.Effects -> differs({ it.texture }, { it.clarity }, { it.dehaze }, { it.vignette }, { it.grain })
        EditTool.Detail -> differs({ it.sharpening }, { it.sharpenRadius }, { it.sharpenMasking }, { it.noise }, { it.colorNoise })
        EditTool.Crop -> differs({ it.crop }, { it.angle }, { it.turns }, { it.flipped })
        EditTool.Lens -> differs({ it.distortion }, { it.corners })
    }
}

@Composable
private fun PhotoArea(session: EditSession, picking: Boolean, onPicked: () -> Unit, modifier: Modifier) {
    val problem = session.problem
    val context = LocalContext.current
    Box(modifier.clipToBounds().background(StudioBg), contentAlignment = Alignment.Center) {
        if (problem != null) {
            Column(Modifier.padding(32.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(session.photo.name, color = StudioText, fontWeight = FontWeight.SemiBold)
                Text(problem, color = StudioMuted, textAlign = TextAlign.Center)
            }
            return@Box
        }
        val pick by rememberUpdatedState { at: Offset -> if (picking && session.pickGrey(at)) onPicked() }
        // a layer of its own on the screen, drawn by the graphics chip
        AndroidExternalSurface(Modifier.fillMaxSize()) {
            onSurface { surface, width, height ->
                surface.onChanged { w, h -> session.surfaceChanged(w, h) }
                surface.onDestroyed { session.surfaceDestroyed() }
                session.surfaceCreated(surface, width, height)
            }
        }
        if (!session.drawn) Waiting(session)
        if (session.scene == null) return@Box

        if (session.cropping) {
            CropFrame(session)
        } else {
            Box(
                Modifier
                    .fillMaxSize()
                    .semantics { contentDescription = "Photo" }
                    .pointerInput(session) {
                        detectTapGestures(
                            onPress = {
                                tryAwaitRelease()
                                session.original = false
                            },
                            onLongPress = { session.original = true },
                            onDoubleTap = { session.toggleZoom(it) },
                            onTap = { pick(it) },
                        )
                    }
                    .pointerInput(session) { moveAndZoom(session) },
            )
        }

        val histogram = session.histogram
        if (session.showHistogram && histogram != null && !session.cropping && !picking) {
            HistogramView(
                histogram,
                Modifier
                    .align(Alignment.TopStart)
                    .padding(10.dp)
                    .clip(RoundedCornerShape(6.dp))
                    .background(Color.Black.copy(alpha = 0.5f))
                    .size(width = 96.dp, height = 52.dp)
                    .semantics { contentDescription = "Histogram" },
            )
        }
        when {
            picking -> Hint("Touch something in the photo that should be gray.")
            session.original -> Hint("Without edits")
        }
        Notice(session, context)
        session.saving?.let { part ->
            // nothing else can be touched until the picture is safe
            Column(
                Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.55f)).pointerInput(Unit) { detectTapGestures { } }.padding(48.dp),
                horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically),
            ) {
                Text("Saving a copy…", color = StudioText)
                LinearProgressIndicator(progress = { part }, modifier = Modifier.fillMaxWidth(0.7f), color = StudioAccent, trackColor = StudioTile)
            }
        }
    }
}

/** One finger moves the photo and two make it larger or smaller. */
private suspend fun PointerInputScope.moveAndZoom(session: EditSession) = awaitEachGesture {
    awaitFirstDown(requireUnconsumed = false)
    var far = 0f
    var pinched = 1f
    try {
        do {
            val event = awaitPointerEvent()
            if (event.changes.any { it.isConsumed }) break
            val zoom = event.calculateZoom()
            val pan = event.calculatePan()
            if (!session.moving) {
                pinched *= zoom
                far += pan.getDistance()
                val stretch = abs(1 - pinched) * event.calculateCentroidSize(useCurrent = false)
                if (far > viewConfiguration.touchSlop || stretch > viewConfiguration.touchSlop) {
                    session.original = false
                    session.moving = true
                }
            }
            if (session.moving) {
                val at = event.calculateCentroid(useCurrent = true)
                if (at != Offset.Unspecified && (zoom != 1f || pan != Offset.Zero)) session.move(pan.x, pan.y, zoom, at)
                event.changes.forEach { if (it.positionChanged()) it.consume() }
            }
        } while (event.changes.any { it.pressed })
    } finally {
        session.moving = false
    }
}

/** What is there until the photo is drawn: a small picture of it if there is one, and that something is going on. */
@Composable
private fun BoxScope.Waiting(session: EditSession) {
    val small by produceState<ImageBitmap?>(null, session) {
        value = session.photo.picture.takeIf { it.isNotEmpty() }?.let { path -> withContext(Dispatchers.IO) { BitmapFactory.decodeFile(path)?.asImageBitmap() } }
    }
    Box(Modifier.fillMaxSize().background(StudioBg))
    small?.let { Image(it, contentDescription = null, Modifier.fillMaxSize(), contentScale = ContentScale.Fit, alpha = 0.45f) }
    Column(Modifier.align(Alignment.Center), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(14.dp)) {
        CircularProgressIndicator(color = StudioAccent)
        Text(if (session.photo.isRaw) "Opening the RAW photo…" else "Opening the photo…", color = StudioText, fontSize = 13.sp)
    }
}

@Composable
private fun BoxScope.Hint(text: String) {
    Text(
        text, color = Color.White, fontSize = 13.sp, textAlign = TextAlign.Center,
        modifier = Modifier.align(Alignment.TopCenter).padding(12.dp).background(Color.Black.copy(alpha = 0.65f), RoundedCornerShape(8.dp)).padding(horizontal = 12.dp, vertical = 6.dp),
    )
}

/** What became of a saved copy, with a way to share it. */
@Composable
private fun BoxScope.Notice(session: EditSession, context: Context) {
    val saved = session.saved ?: return
    LaunchedEffect(saved) {
        if (saved.share && saved.photo != null) {
            session.saved = EditSession.Saved(saved.photo, share = false) // only once, even when the phone is turned meanwhile
            share(context, saved.photo)
        }
        delay(6000)
        session.saved = null
    }
    Row(
        Modifier.align(Alignment.BottomCenter).padding(12.dp).background(StudioTile, RoundedCornerShape(10.dp)).padding(start = 14.dp, end = 6.dp, top = 2.dp, bottom = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val photo = saved.photo
        Text(
            if (photo != null) "Saved ${photo.filename} to the gallery" else "The copy couldn't be saved. Is the phone's storage full?",
            color = StudioText, fontSize = 13.sp, maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false).padding(vertical = 10.dp),
        )
        if (photo != null) TextButton(onClick = { share(context, photo) }) { Text("Share", maxLines = 1) } else Spacer(Modifier.width(8.dp))
    }
}

private fun share(context: Context, photo: SavedPhoto) {
    val send = Intent(Intent.ACTION_SEND).apply {
        type = photo.mimeType
        putExtra(Intent.EXTRA_STREAM, Uri.parse(photo.contentUri))
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    runCatching { context.startActivity(Intent.createChooser(send, null)) }
}

@Composable
private fun SaveDialog(session: EditSession, onDismiss: () -> Unit) {
    val framing = session.framing() ?: return
    val longer = maxOf(framing.width, framing.height)
    var size by rememberSaveable { mutableStateOf(0) }
    var withPlace by rememberSaveable { mutableStateOf(true) }
    val sizes = listOf<Int?>(null) + listOf(3000, 2048, 1080).filter { it < longer }
    fun save(share: Boolean) {
        onDismiss()
        session.save(SaveOptions(sizes[size.coerceIn(sizes.indices)], withPlace), share)
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Save a copy") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("A new JPEG for the gallery. ${session.photo.name} stays as it is, and so do your edits to it.", fontSize = 14.sp, color = StudioMuted)
                for ((i, most) in sizes.withIndex()) {
                    val part = if (most == null) 1f else most.toFloat() / longer
                    val pixels = "${(framing.width * part).toInt()} × ${(framing.height * part).toInt()}"
                    EditChip(if (most == null) "Full size ($pixels)" else pixels, size == i, { size = i }, Modifier.fillMaxWidth())
                }
                SwitchRow("Keep the location", "Where the photo was taken, if the camera noted it.", withPlace) { withPlace = it }
            }
        },
        confirmButton = { TextButton(onClick = { save(false) }) { Text("Save") } },
        dismissButton = { TextButton(onClick = { save(true) }) { Text("Save and share") } },
    )
}

/** The frame of the crop tool, over the whole photo. */
@Composable
private fun CropFrame(session: EditSession) {
    val framing = session.framing() ?: return
    val screen = session.screen
    if (screen.width < 1 || screen.height < 1) return
    val view = CropView(framing, screen.width, screen.height, session.density)
    val crop = framing.crop
    var held by remember { mutableStateOf(false) }
    Canvas(
        Modifier
            .fillMaxSize()
            .semantics { contentDescription = "Crop frame" }
            .pointerInput(session) {
                awaitEachGesture {
                    val down = awaitFirstDown()
                    val start = session.framing()?.crop ?: return@awaitEachGesture
                    val now = session.framing()?.let { CropView(it, session.screen.width, session.screen.height, session.density) } ?: return@awaitEachGesture
                    val grip = gripAt(now, start, down.position, 30.dp.toPx()) ?: return@awaitEachGesture
                    down.consume()
                    held = true
                    var sum = Offset.Zero
                    drag(down.id) { move ->
                        sum += move.position - move.previousPosition
                        move.consume()
                        val settings = session.settings
                        session.change(
                            settings.copy(crop = start.dragged(grip, sum.x / now.perUnit, sum.y / now.perUnit, session.ratio, now.photoWidth, now.photoHeight, settings.angle)), finished = false,
                        )
                    }
                    held = false
                    session.finish()
                }
            },
    ) {
        val left = view.screenX(crop.left)
        val top = view.screenY(crop.top)
        val right = view.screenX(crop.right)
        val bottom = view.screenY(crop.bottom)
        val shade = Color(0xFF0E1014).copy(alpha = if (held) 0.55f else 0.72f)
        drawRect(shade, Offset.Zero, Size(size.width, top.coerceAtLeast(0f)))
        drawRect(shade, Offset(0f, bottom), Size(size.width, (size.height - bottom).coerceAtLeast(0f)))
        drawRect(shade, Offset(0f, top), Size(left.coerceAtLeast(0f), bottom - top))
        drawRect(shade, Offset(right, top), Size((size.width - right).coerceAtLeast(0f), bottom - top))
        val thin = Color.White.copy(alpha = 0.35f)
        for (i in 1..2) {
            val x = left + (right - left) * i / 3
            val y = top + (bottom - top) * i / 3
            drawLine(thin, Offset(x, top), Offset(x, bottom), 1f)
            drawLine(thin, Offset(left, y), Offset(right, y), 1f)
        }
        drawRect(Color.White.copy(alpha = 0.8f), Offset(left, top), Size(right - left, bottom - top), style = Stroke(1.dp.toPx()))
        val thick = 3.dp.toPx()
        val long = minOf(20.dp.toPx(), (right - left) / 3, (bottom - top) / 3)
        for ((x, sx) in listOf(left to 1, right to -1)) for ((y, sy) in listOf(top to 1, bottom to -1)) {
            drawLine(Color.White, Offset(x - sx * thick / 2, y), Offset(x + sx * long, y), thick, StrokeCap.Square)
            drawLine(Color.White, Offset(x, y), Offset(x, y + sy * long), thick, StrokeCap.Square)
        }
        for ((x, y, across) in listOf(Triple((left + right) / 2, top, true), Triple((left + right) / 2, bottom, true), Triple(left, (top + bottom) / 2, false), Triple(right, (top + bottom) / 2, false))) {
            val h = long / 2
            drawLine(Color.White, if (across) Offset(x - h, y) else Offset(x, y - h), if (across) Offset(x + h, y) else Offset(x, y + h), thick)
        }
    }
}

/** What of the crop frame is within [reach] of a finger at [at], or the whole frame when it is inside. */
private fun gripAt(view: CropView, crop: Crop, at: Offset, reach: Float): Grip? {
    val left = view.screenX(crop.left)
    val top = view.screenY(crop.top)
    val right = view.screenX(crop.right)
    val bottom = view.screenY(crop.bottom)
    if (at.x < left - reach || at.x > right + reach || at.y < top - reach || at.y > bottom + reach) return null
    // in a small frame the edges must leave some room in the middle to move it by
    val reachX = minOf(reach, (right - left) / 3)
    val reachY = minOf(reach, (bottom - top) / 3)
    val x = if (at.x < left + reachX) -1 else if (at.x > right - reachX) 1 else 0
    val y = if (at.y < top + reachY) -1 else if (at.y > bottom - reachY) 1 else 0
    return Grip.entries.first { it.x == x && it.y == y }
}
