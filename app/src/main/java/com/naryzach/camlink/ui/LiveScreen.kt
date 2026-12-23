package com.naryzach.camlink.ui

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.BarChart
import androidx.compose.material.icons.filled.CenterFocusStrong
import androidx.compose.material.icons.filled.GridOn
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material.icons.filled.Videocam
import androidx.compose.material.icons.filled.VideocamOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.naryzach.camlink.camera.CameraBrand
import com.naryzach.camlink.eos.CameraWifiHub
import com.naryzach.camlink.eos.Eos
import com.naryzach.camlink.eos.EosValues
import com.naryzach.camlink.eos.LiveController
import kotlinx.coroutines.delay

internal val StudioBg = Color(0xFF0E1014)
internal val StudioSurface = Color(0xFF181B22)
internal val StudioTile = Color(0xFF222630)
internal val StudioBorder = Color(0xFF2F3542)
internal val StudioAccent = Color(0xFFF5A623)
internal val StudioFocusOk = Color(0xFF34D399)
internal val StudioText = Color(0xFFF3F5F8)
internal val StudioMuted = Color(0xFF9AA3B2)

private data class CameraControl(val title: String, val prop: Int, val shortTitle: String = title)

private enum class ProGroup(val label: String) {
    Exposure("Exposure"),
    Focus("Focus"),
    Color("Color"),
    Camera("Camera"),
}

private val SIMPLE_CONTROLS = listOf(
    CameraControl("White Balance", Eos.PROP_WB),
    CameraControl("Drive Mode", Eos.PROP_DRIVE_MODE),
    CameraControl("AF Operation", Eos.PROP_FOCUS_MODE),
    CameraControl("AF Area", Eos.PROP_AF_METHOD),
)

private val EXPOSURE_CONTROLS = listOf(
    CameraControl("Aperture", Eos.PROP_AV),
    CameraControl("Shutter Speed", Eos.PROP_TV),
    CameraControl("ISO", Eos.PROP_ISO),
    CameraControl("Exposure Comp", Eos.PROP_EXP_COMP),
    CameraControl("Metering", Eos.PROP_METERING),
    CameraControl("AE Bracketing", Eos.PROP_AEB),
    CameraControl("Flash Exp Comp", Eos.PROP_FLASH_EXP_COMP),
    CameraControl("Auto Light Opt.", Eos.PROP_ALO_MODE),
    CameraControl("High ISO NR", Eos.PROP_HIGH_ISO_NR),
)

private val FOCUS_CONTROLS = listOf(
    CameraControl("AF Operation", Eos.PROP_FOCUS_MODE),
    CameraControl("AF Area", Eos.PROP_AF_METHOD),
    CameraControl("Drive Mode", Eos.PROP_DRIVE_MODE),
)

private val COLOR_CONTROLS = listOf(
    CameraControl("White Balance", Eos.PROP_WB),
    CameraControl("Color Temp (K)", Eos.PROP_COLOR_TEMP),
    CameraControl("Picture Style", Eos.PROP_PICTURE_STYLE),
    CameraControl("WB Shift B↔A", Eos.PROP_WB_SHIFT_BA),
    CameraControl("WB Shift M↔G", Eos.PROP_WB_SHIFT_MG),
    CameraControl("WB Bracket B/A", Eos.PROP_WB_BRACKET_BA),
    CameraControl("WB Bracket M/G", Eos.PROP_WB_BRACKET_MG),
    CameraControl("Color Space", Eos.PROP_COLOR_SPACE),
)

private val CAMERA_CONTROLS = listOf(
    CameraControl("Aspect Ratio", Eos.PROP_ASPECT_RATIO),
    CameraControl("Save Target", Eos.PROP_CAPTURE_DEST),
    CameraControl("Auto Power Off", Eos.PROP_AUTO_POWER_OFF),
)

/** Full-screen dark studio camera monitor with tap-to-focus, exposure strip, and overhauled Pro shooting controls. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LiveScreen(onClose: () -> Unit) {
    val ui by LiveController.ui.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val canon = ui.brand == CameraBrand.Canon
    var proMode by rememberSaveable { mutableStateOf(false) }
    var proGroup by rememberSaveable { mutableStateOf(ProGroup.Exposure) }
    var showGrid by rememberSaveable { mutableStateOf(true) }
    var showHistogram by rememberSaveable { mutableStateOf(false) }
    var picking by remember { mutableStateOf<CameraControl?>(null) }
    var showSlowPrompt by remember { mutableStateOf(false) }
    var showEosDialog by remember { mutableStateOf(false) }
    var snoozeCount by remember { mutableStateOf(0) }

    LaunchedEffect(ui.phase, ui.connectMode, ui.connectingSinceMs, snoozeCount) {
        showSlowPrompt = false
        if (ui.phase == LiveController.Phase.Connecting && ui.connectMode == CameraWifiHub.ConnectMode.Auto) {
            val waitMs = if (snoozeCount == 0) CameraWifiHub.SLOW_PROMPT_MS else CameraWifiHub.SLOW_PROMPT_AGAIN_MS
            delay(waitMs)
            showSlowPrompt = true
        }
    }

    DisposableEffect(Unit) {
        LiveController.connect(context)
        onDispose { LiveController.disconnect() }
    }
    BackHandler(onBack = onClose)

    Column(
        Modifier
            .fillMaxSize()
            .background(StudioBg)
            .statusBarsPadding()
            .navigationBarsPadding(),
    ) {
        // Compact Studio Top Bar
        TopHudBar(
            ui = ui,
            proMode = proMode,
            onTogglePro = { proMode = it },
            onClose = onClose,
        )

        when (ui.phase) {
            LiveController.Phase.Idle, LiveController.Phase.Connecting -> {
                Box(Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(16.dp)) {
                        CircularProgressIndicator(color = StudioAccent, strokeWidth = 3.dp)
                        Text(
                            ui.message.ifEmpty { "Waking camera Wi-Fi…" },
                            color = StudioText,
                            style = MaterialTheme.typography.titleMedium,
                            textAlign = TextAlign.Center,
                        )
                        if (showSlowPrompt) {
                            Column(
                                Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(14.dp))
                                    .background(StudioSurface)
                                    .border(1.dp, StudioBorder, RoundedCornerShape(14.dp))
                                    .padding(16.dp),
                                verticalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                Text(
                                    "Taking longer than usual?",
                                    color = StudioText,
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.SemiBold,
                                )
                                Text(
                                    if (canon) {
                                        "Make sure your camera is awake on the shooting screen. You can keep waiting for automatic Wi-Fi, or switch to a manual EOS Utility connection."
                                    } else {
                                        "Make sure the GoPro is on, close to the phone, and has no menu open."
                                    },
                                    color = StudioMuted,
                                    style = MaterialTheme.typography.bodySmall,
                                )
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    OutlinedButton(
                                        onClick = { snoozeCount++ },
                                        modifier = Modifier.weight(1f).height(42.dp),
                                    ) { Text("Keep waiting", color = StudioText, maxLines = 1) }
                                    if (canon) Button(
                                        onClick = { showEosDialog = true },
                                        colors = ButtonDefaults.buttonColors(containerColor = StudioAccent, contentColor = Color.Black),
                                        modifier = Modifier.weight(1f).height(42.dp),
                                    ) { Text("EOS Utility…", fontWeight = FontWeight.SemiBold, maxLines = 1) }
                                }
                            }
                        }
                    }
                }
            }

            LiveController.Phase.Failed -> {
                Box(Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(16.dp))
                            .background(StudioSurface)
                            .padding(20.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Text("Couldn't connect to camera", color = StudioText, style = MaterialTheme.typography.titleLarge)
                        Text(ui.message, color = StudioMuted, style = MaterialTheme.typography.bodyMedium)
                        val vpn = rememberVpnAdvice(ui.message)
                        if (vpn != null) Text(vpn.text, color = StudioMuted, style = MaterialTheme.typography.bodyMedium)
                        Button(
                            onClick = {
                                snoozeCount = 0
                                vpn?.accept()
                                LiveController.retry(context)
                            },
                            colors = ButtonDefaults.buttonColors(containerColor = StudioAccent, contentColor = Color.Black),
                            modifier = Modifier.fillMaxWidth().height(48.dp),
                        ) { Text(vpn?.button ?: "Try again", fontWeight = FontWeight.SemiBold) }
                        if (canon) OutlinedButton(
                            onClick = { showEosDialog = true },
                            modifier = Modifier.fillMaxWidth().height(44.dp),
                        ) { Text("Connect via EOS Utility Wi-Fi…", color = StudioText, maxLines = 1) }
                    }
                }
            }

            LiveController.Phase.Connected -> if (!canon) {
                GoProLive(ui, showGrid = showGrid, onToggleGrid = { showGrid = !showGrid })
            } else {
                Column(
                    Modifier
                        .fillMaxSize()
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = 12.dp, vertical = 6.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    // Interactive 3:2 Viewfinder with Tap-to-Focus, Grid, and Histogram
                    ViewfinderCanvas(
                        ui = ui,
                        showGrid = showGrid,
                        showHistogram = showHistogram,
                    )

                    // 4-slot Interactive Exposure Strip (Tv | Av | ISO | EV)
                    ExposureStrip(ui = ui, onPick = { picking = it })

                    // Balanced Action Dock (AF · Grid · [SHUTTER] · Hist · Zoom)
                    ActionDock(
                        ui = ui,
                        showGrid = showGrid,
                        showHistogram = showHistogram,
                        onToggleGrid = { showGrid = !showGrid },
                        onToggleHist = { showHistogram = !showHistogram },
                    )

                    if (ui.message.isNotEmpty()) {
                        Text(
                            ui.message,
                            color = StudioAccent,
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.padding(horizontal = 4.dp),
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }

                    if (!proMode) {
                        // Simple Mode: clean 2x2 quick tiles
                        ControlGrid(SIMPLE_CONTROLS, ui, onPick = { picking = it })
                    } else {
                        // Pro Mode: 4-tab organized control deck
                        ProCategoryBar(selected = proGroup, onSelect = { proGroup = it })

                        when (proGroup) {
                            ProGroup.Exposure -> ControlGrid(EXPOSURE_CONTROLS, ui, onPick = { picking = it })
                            ProGroup.Focus -> {
                                ControlGrid(FOCUS_CONTROLS, ui, onPick = { picking = it })
                                ManualFocusPad()
                            }
                            ProGroup.Color -> ControlGrid(COLOR_CONTROLS, ui, onPick = { picking = it })
                            ProGroup.Camera -> {
                                ControlGrid(CAMERA_CONTROLS, ui, onPick = { picking = it })
                                CameraUtilityCard(ui = ui)
                            }
                        }
                    }

                    Spacer(Modifier.height(12.dp))
                }
            }
        }
    }

    if (showEosDialog) {
        EosUtilityDialog(
            onJoinWifi = { ssid, pass -> LiveController.connectViaEosUtility(context, ssid, pass) },
            onUseCurrentWifi = { LiveController.connectOnCurrentWifi(context) },
            onDismiss = { showEosDialog = false },
        )
    }

    picking?.let { control ->
        ModalBottomSheet(
            onDismissRequest = { picking = null },
            containerColor = StudioSurface,
            contentColor = StudioText,
        ) {
            SettingPickerSheet(
                control = control,
                ui = ui,
                onSelect = { code ->
                    LiveController.setProp(control.prop, code)
                    picking = null
                },
                onClose = { picking = null },
            )
        }
    }
}

@Composable
private fun TopHudBar(
    ui: LiveController.UiState,
    proMode: Boolean,
    onTogglePro: (Boolean) -> Unit,
    onClose: () -> Unit,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 8.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        IconButton(onClick = onClose, modifier = Modifier.size(40.dp)) {
            Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back", tint = StudioText)
        }
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    ui.model.ifEmpty { "Live View" },
                    color = StudioText,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                ui.props[Eos.PROP_AE_MODE]?.let { mode ->
                    Text(
                        EosValues.aeMode(mode),
                        color = Color.Black,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier
                            .clip(RoundedCornerShape(4.dp))
                            .background(StudioAccent)
                            .padding(horizontal = 5.dp, vertical = 1.dp),
                    )
                }
            }
            val subParts = buildList {
                ui.goPro?.let { addAll(goProSummary(it)) }
                ui.props[Eos.PROP_AVAILABLE_SHOTS]?.takeIf { it > 0 }?.let { add("$it shots left") }
                if (ui.shots > 0 && ui.goPro == null) add("${ui.shots} taken")
            }
            if (subParts.isNotEmpty()) {
                Text(subParts.joinToString(" · "), color = StudioMuted, fontSize = 11.sp, maxLines = 1)
            }
        }

        // Sleek Simple / Pro pill toggle
        if (ui.brand == CameraBrand.Canon) Row(
            Modifier
                .clip(RoundedCornerShape(20.dp))
                .background(StudioSurface)
                .border(1.dp, StudioBorder, RoundedCornerShape(20.dp))
                .padding(3.dp),
        ) {
            ModePill("Simple", !proMode) { onTogglePro(false) }
            ModePill("Pro", proMode) { onTogglePro(true) }
        }
    }
}

@Composable
private fun ModePill(label: String, selected: Boolean, onClick: () -> Unit) {
    Text(
        text = label,
        color = if (selected) Color.Black else StudioMuted,
        fontSize = 12.sp,
        fontWeight = FontWeight.SemiBold,
        maxLines = 1,
        modifier = Modifier
            .clip(RoundedCornerShape(16.dp))
            .background(if (selected) StudioAccent else Color.Transparent)
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 5.dp),
    )
}

@Composable
private fun ViewfinderCanvas(
    ui: LiveController.UiState,
    showGrid: Boolean,
    showHistogram: Boolean,
) {
    val haptics = LocalHapticFeedback.current
    var boxSize by remember { mutableStateOf(IntSize.Zero) }
    var tapNorm by remember { mutableStateOf<Offset?>(null) }
    var focusPulseId by remember { mutableStateOf(0) }
    var focusConfirmed by remember { mutableStateOf(false) }

    LaunchedEffect(focusPulseId) {
        if (focusPulseId == 0) return@LaunchedEffect
        focusConfirmed = false
        delay(380)
        focusConfirmed = true
        delay(1_800)
        tapNorm = null
    }

    val reticleAlpha by animateFloatAsState(if (tapNorm != null) 1f else 0f, label = "reticle")

    Box(
        Modifier
            .fillMaxWidth()
            .aspectRatio(3f / 2f)
            .clip(RoundedCornerShape(14.dp))
            .background(Color.Black)
            .border(1.dp, StudioBorder, RoundedCornerShape(14.dp))
            .onSizeChanged { boxSize = it }
            .pointerInput(ui.liveView) {
                detectTapGestures { offset ->
                    if (!ui.liveView || boxSize.width <= 0 || boxSize.height <= 0) return@detectTapGestures
                    val nx = (offset.x / boxSize.width).coerceIn(0.02f, 0.98f)
                    val ny = (offset.y / boxSize.height).coerceIn(0.02f, 0.98f)
                    tapNorm = Offset(nx, ny)
                    focusPulseId++
                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    LiveController.touchFocus(nx, ny)
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        val frame = ui.frame
        if (frame != null && ui.liveView) {
            Image(
                bitmap = frame,
                contentDescription = "Camera live view",
                modifier = Modifier.fillMaxSize(),
                contentScale = ContentScale.Fit,
            )
        } else {
            Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    if (ui.liveView) "Waiting for live preview…" else "Live view paused",
                    color = StudioMuted,
                    style = MaterialTheme.typography.bodyMedium,
                )
                if (!ui.liveView) {
                    TextButton(onClick = { LiveController.setLiveView(true) }) {
                        Text("Resume preview", color = StudioAccent)
                    }
                }
            }
        }

        // Rule-of-thirds grid overlay
        if (showGrid && ui.liveView) {
            Canvas(Modifier.fillMaxSize()) {
                val stroke = Color.White.copy(alpha = 0.22f)
                val w = size.width
                val h = size.height
                drawLine(stroke, Offset(w / 3f, 0f), Offset(w / 3f, h), strokeWidth = 1f)
                drawLine(stroke, Offset(2f * w / 3f, 0f), Offset(2f * w / 3f, h), strokeWidth = 1f)
                drawLine(stroke, Offset(0f, h / 3f), Offset(w, h / 3f), strokeWidth = 1f)
                drawLine(stroke, Offset(0f, 2f * h / 3f), Offset(w, 2f * h / 3f), strokeWidth = 1f)
            }
        }

        // Animated tap-to-focus reticle
        val target = tapNorm
        if (target != null && reticleAlpha > 0.01f) {
            Canvas(Modifier.fillMaxSize()) {
                val cx = target.x * size.width
                val cy = target.y * size.height
                val boxHalf = 28.dp.toPx()
                val col = (if (focusConfirmed) StudioFocusOk else StudioAccent).copy(alpha = reticleAlpha)
                val topLeft = Offset(cx - boxHalf, cy - boxHalf)
                drawRect(
                    color = col,
                    topLeft = topLeft,
                    size = Size(boxHalf * 2f, boxHalf * 2f),
                    style = Stroke(width = 2.dp.toPx()),
                )
                // Center crosshair ticks
                val tick = 5.dp.toPx()
                drawLine(col, Offset(cx - tick, cy), Offset(cx + tick, cy), strokeWidth = 1.5.dp.toPx())
                drawLine(col, Offset(cx, cy - tick), Offset(cx, cy + tick), strokeWidth = 1.5.dp.toPx())
            }
        }

        // Live Luma Histogram (top-right translucent overlay)
        val hist = ui.histogram
        if (showHistogram && hist != null && ui.liveView) {
            Canvas(
                Modifier
                    .align(Alignment.TopEnd)
                    .padding(8.dp)
                    .size(width = 104.dp, height = 44.dp)
                    .clip(RoundedCornerShape(6.dp))
                    .background(Color.Black.copy(alpha = 0.55f))
                    .padding(4.dp),
            ) {
                val step = size.width / hist.size.coerceAtLeast(1)
                val path = Path().apply {
                    moveTo(0f, size.height)
                    hist.forEachIndexed { idx, v ->
                        lineTo(idx * step, size.height * (1f - v))
                    }
                    lineTo(size.width, size.height)
                    close()
                }
                drawPath(path, Color.White.copy(alpha = 0.78f))
            }
        }

        // Top-left zoom badge when magnified
        if (ui.zoomLevel > 1) {
            Text(
                "${ui.zoomLevel}×",
                color = Color.Black,
                fontSize = 11.sp,
                fontWeight = FontWeight.Bold,
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .padding(8.dp)
                    .clip(RoundedCornerShape(6.dp))
                    .background(StudioAccent)
                    .padding(horizontal = 7.dp, vertical = 2.dp),
            )
        }

        // Subtle tap-to-focus hint when idle
        if (ui.liveView && frame != null && tapNorm == null) {
            Text(
                "Tap image to focus",
                color = Color.White.copy(alpha = 0.65f),
                fontSize = 10.sp,
                modifier = Modifier
                    .align(Alignment.BottomStart)
                    .padding(8.dp)
                    .clip(RoundedCornerShape(4.dp))
                    .background(Color.Black.copy(alpha = 0.45f))
                    .padding(horizontal = 6.dp, vertical = 2.dp),
            )
        }
    }
}

@Composable
private fun ExposureStrip(ui: LiveController.UiState, onPick: (CameraControl) -> Unit) {
    val items = listOf(
        CameraControl("Shutter Speed", Eos.PROP_TV, "TV"),
        CameraControl("Aperture", Eos.PROP_AV, "AV"),
        CameraControl("ISO", Eos.PROP_ISO, "ISO"),
        CameraControl("Exposure Comp", Eos.PROP_EXP_COMP, "EV"),
    )
    Row(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(StudioSurface)
            .border(1.dp, StudioBorder, RoundedCornerShape(12.dp))
            .padding(4.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        items.forEach { ctrl ->
            val value = ui.props[ctrl.prop]?.let { EosValues.label(ctrl.prop, it) } ?: "—"
            val editable = ui.available[ctrl.prop].orEmpty().size > 1
            Column(
                Modifier
                    .weight(1f)
                    .clip(RoundedCornerShape(8.dp))
                    .background(if (editable) StudioTile else Color.Transparent)
                    .clickable(enabled = editable) { onPick(ctrl) }
                    .padding(vertical = 8.dp, horizontal = 4.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text(ctrl.shortTitle, color = StudioMuted, fontSize = 10.sp, fontWeight = FontWeight.Medium, maxLines = 1)
                Text(
                    value,
                    color = if (editable) StudioText else StudioMuted,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.Bold,
                    fontSize = 14.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun ActionDock(
    ui: LiveController.UiState,
    showGrid: Boolean,
    showHistogram: Boolean,
    onToggleGrid: () -> Unit,
    onToggleHist: () -> Unit,
) {
    val haptics = LocalHapticFeedback.current
    Row(
        Modifier
            .fillMaxWidth()
            .padding(vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceEvenly,
    ) {
        // AF trigger button
        DockButton(
            label = "AF",
            active = false,
            onClick = {
                haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                LiveController.doAf()
            },
        ) {
            Icon(Icons.Filled.CenterFocusStrong, contentDescription = "Autofocus", tint = StudioText, modifier = Modifier.size(20.dp))
        }

        // Grid toggle
        DockButton(label = "Grid", active = showGrid, onClick = onToggleGrid) {
            Icon(Icons.Filled.GridOn, contentDescription = "Grid", tint = if (showGrid) StudioAccent else StudioMuted, modifier = Modifier.size(20.dp))
        }

        // Classic double-ring circular camera shutter button
        Box(
            Modifier
                .size(68.dp)
                .clip(CircleShape)
                .border(3.dp, StudioText, CircleShape)
                .padding(5.dp)
                .clip(CircleShape)
                .background(StudioText)
                .clickable {
                    haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                    LiveController.shoot()
                },
            contentAlignment = Alignment.Center,
        ) {
            Box(Modifier.size(16.dp).clip(CircleShape).background(StudioAccent.copy(alpha = 0.25f)))
        }

        // Histogram toggle
        DockButton(label = "Hist", active = showHistogram, onClick = onToggleHist) {
            Icon(Icons.Filled.BarChart, contentDescription = "Histogram", tint = if (showHistogram) StudioAccent else StudioMuted, modifier = Modifier.size(20.dp))
        }

        // Zoom cycle (1× -> 5× -> 10× -> 1×)
        val nextZoom = when (ui.zoomLevel) {
            1 -> 5
            5 -> 10
            else -> 1
        }
        DockButton(label = "${ui.zoomLevel}×", active = ui.zoomLevel > 1, onClick = { LiveController.zoom(nextZoom) }) {
            Text(
                "${ui.zoomLevel}×",
                color = if (ui.zoomLevel > 1) StudioAccent else StudioText,
                fontWeight = FontWeight.Bold,
                fontSize = 13.sp,
            )
        }
    }
}

@Composable
internal fun DockButton(label: String, active: Boolean, onClick: () -> Unit, icon: @Composable () -> Unit) {
    Column(
        Modifier
            .width(52.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(if (active) StudioTile else StudioSurface)
            .border(1.dp, if (active) StudioAccent.copy(alpha = 0.6f) else StudioBorder, RoundedCornerShape(12.dp))
            .clickable(onClick = onClick)
            .padding(vertical = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        icon()
        Text(label, color = if (active) StudioAccent else StudioMuted, fontSize = 10.sp, maxLines = 1)
    }
}

@Composable
private fun ProCategoryBar(selected: ProGroup, onSelect: (ProGroup) -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(StudioSurface)
            .border(1.dp, StudioBorder, RoundedCornerShape(12.dp))
            .padding(4.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        ProGroup.entries.forEach { group ->
            val active = group == selected
            Box(
                Modifier
                    .weight(1f)
                    .clip(RoundedCornerShape(8.dp))
                    .background(if (active) StudioAccent else Color.Transparent)
                    .clickable { onSelect(group) }
                    .padding(vertical = 8.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    group.label,
                    color = if (active) Color.Black else StudioMuted,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun ControlGrid(controls: List<CameraControl>, ui: LiveController.UiState, onPick: (CameraControl) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        controls.chunked(2).forEach { pair ->
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                pair.forEach { ctrl ->
                    val rawVal = ui.props[ctrl.prop]
                    val valueText = rawVal?.let { EosValues.label(ctrl.prop, it) } ?: "—"
                    val editable = ui.available[ctrl.prop].orEmpty().size > 1
                    Column(
                        Modifier
                            .weight(1f)
                            .clip(RoundedCornerShape(12.dp))
                            .background(if (editable) StudioSurface else StudioSurface.copy(alpha = 0.55f))
                            .border(1.dp, StudioBorder, RoundedCornerShape(12.dp))
                            .clickable(enabled = editable) { onPick(ctrl) }
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalArrangement = Arrangement.spacedBy(3.dp),
                    ) {
                        Text(
                            ctrl.title,
                            color = StudioMuted,
                            fontSize = 11.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            valueText,
                            color = if (editable) StudioText else StudioMuted,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                if (pair.size == 1) Spacer(Modifier.weight(1f))
            }
        }
    }
}

@Composable
private fun ManualFocusPad() {
    val haptics = LocalHapticFeedback.current
    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(StudioSurface)
            .border(1.dp, StudioBorder, RoundedCornerShape(12.dp))
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text("Manual Focus Drive (Near ↔ Far)", color = StudioMuted, fontSize = 11.sp, modifier = Modifier.weight(1f))
            Text(
                "Cancel AF",
                color = StudioAccent,
                fontSize = 11.sp,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier
                    .clip(RoundedCornerShape(6.dp))
                    .clickable { LiveController.cancelAf() }
                    .padding(horizontal = 6.dp, vertical = 2.dp),
            )
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            val steps = listOf(
                "<<<" to Eos.LENS_NEAR_3,
                "<<" to Eos.LENS_NEAR_2,
                "<" to Eos.LENS_NEAR_1,
                ">" to Eos.LENS_FAR_1,
                ">>" to Eos.LENS_FAR_2,
                ">>>" to Eos.LENS_FAR_3,
            )
            steps.forEach { (lbl, step) ->
                Box(
                    Modifier
                        .weight(1f)
                        .clip(RoundedCornerShape(8.dp))
                        .background(StudioTile)
                        .border(1.dp, StudioBorder, RoundedCornerShape(8.dp))
                        .clickable {
                            haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            LiveController.driveLens(step)
                        }
                        .padding(vertical = 10.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(lbl, color = StudioText, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold, fontSize = 12.sp, maxLines = 1)
                }
            }
        }
    }
}

@Composable
private fun CameraUtilityCard(ui: LiveController.UiState) {
    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(StudioSurface)
            .border(1.dp, StudioBorder, RoundedCornerShape(12.dp))
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Electronic level", color = StudioText, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                Text("Camera viewfinder level indicator", color = StudioMuted, fontSize = 11.sp)
            }
            Switch(
                checked = ui.props[Eos.PROP_LEVEL] == 1,
                onCheckedChange = { LiveController.setProp(Eos.PROP_LEVEL, if (it) 1 else 0) },
                colors = SwitchDefaults.colors(checkedTrackColor = StudioAccent, checkedThumbColor = Color.Black),
            )
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(
                onClick = { LiveController.setLiveView(!ui.liveView) },
                modifier = Modifier.weight(1f).height(42.dp),
                contentPadding = PaddingValues(horizontal = 8.dp),
            ) {
                Icon(
                    if (ui.liveView) Icons.Filled.VideocamOff else Icons.Filled.Videocam,
                    contentDescription = null,
                    tint = StudioText,
                    modifier = Modifier.size(16.dp),
                )
                Spacer(Modifier.width(6.dp))
                Text(if (ui.liveView) "Pause LV" else "Start LV", color = StudioText, fontSize = 12.sp, maxLines = 1)
            }
            OutlinedButton(
                onClick = { LiveController.syncClock() },
                modifier = Modifier.weight(1f).height(42.dp),
                contentPadding = PaddingValues(horizontal = 8.dp),
            ) {
                Icon(Icons.Filled.Schedule, contentDescription = null, tint = StudioText, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(6.dp))
                Text("Sync clock", color = StudioText, fontSize = 12.sp, maxLines = 1)
            }
        }
    }
}

@Composable
private fun SettingPickerSheet(
    control: CameraControl,
    ui: LiveController.UiState,
    onSelect: (Int) -> Unit,
    onClose: () -> Unit,
) {
    val options = ui.available[control.prop].orEmpty()
    val current = ui.props[control.prop]
    Column(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp)
            .navigationBarsPadding(),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(control.title, color = StudioText, style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f))
            TextButton(onClick = onClose) { Text("Close", color = StudioMuted) }
        }
        if (options.isEmpty()) {
            Text("Locked by the camera's current mode dial.", color = StudioMuted, style = MaterialTheme.typography.bodyMedium)
        } else {
            val cols = if (options.all { EosValues.label(control.prop, it).length <= 8 }) 3 else 2
            LazyVerticalGrid(
                columns = GridCells.Fixed(cols),
                modifier = Modifier.fillMaxWidth().heightIn(max = 360.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
                contentPadding = PaddingValues(bottom = 16.dp),
            ) {
                items(options) { code ->
                    val active = code == current
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .background(if (active) StudioAccent else StudioTile)
                            .border(1.dp, if (active) StudioAccent else StudioBorder, RoundedCornerShape(10.dp))
                            .clickable { onSelect(code) }
                            .padding(horizontal = 10.dp, vertical = 12.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            EosValues.label(control.prop, code),
                            color = if (active) Color.Black else StudioText,
                            fontWeight = if (active) FontWeight.Bold else FontWeight.Medium,
                            fontSize = 13.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
    }
}
