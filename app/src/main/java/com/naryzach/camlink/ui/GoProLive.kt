package com.naryzach.camlink.ui

import androidx.compose.foundation.AndroidExternalSurface
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.GridOn
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.naryzach.camlink.eos.LiveController
import com.naryzach.camlink.gopro.GoProMode
import com.naryzach.camlink.gopro.GoProStatus
import com.naryzach.camlink.gopro.PreviewSurface

private val RecordRed = Color(0xFFE5484D)

/** "1:05" or "1:02:05". */
private fun clockText(seconds: Int): String {
    val h = seconds / 3600
    val m = seconds / 60 % 60
    val s = seconds % 60
    return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%d:%02d".format(m, s)
}

/** The line under the camera's name: battery and what still fits on the card in the current mode. */
internal fun goProSummary(status: GoProStatus): List<String> = buildList {
    status.batteryPercent?.let { add("$it% battery") }
    when (status.mode) {
        GoProMode.Photo -> status.photosLeft?.let { add("$it photos left") }
        else -> status.videoSecondsLeft?.takeIf { it > 0 }?.let { s ->
            add(if (s >= 3600) "${s / 3600} h ${s / 60 % 60} min left" else "${s / 60} min left")
        }
    }
}

/** Live View for a GoPro: its video preview, mode, shutter and zoom. Resolution, lens and the rest are set on the camera. */
@Composable
internal fun GoProLive(ui: LiveController.UiState, showGrid: Boolean, onToggleGrid: () -> Unit) {
    val status = ui.goPro ?: GoProStatus()
    val haptics = LocalHapticFeedback.current
    Column(
        Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 12.dp, vertical = 6.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Viewfinder(ui, status, showGrid)

        ModeBar(status.mode, enabled = !status.encoding, onSelect = LiveController::setGoProMode)

        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceEvenly) {
            DockButton(label = "Grid", active = showGrid, onClick = onToggleGrid) {
                Icon(Icons.Filled.GridOn, contentDescription = "Grid", tint = if (showGrid) StudioAccent else StudioMuted, modifier = Modifier.size(20.dp))
            }
            Shutter(status) {
                haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                LiveController.shoot()
            }
            DockButton(label = "Preview", active = ui.liveView, onClick = { LiveController.setLiveView(!ui.liveView) }) {
                Icon(
                    if (ui.liveView) Icons.Filled.Pause else Icons.Filled.PlayArrow,
                    contentDescription = if (ui.liveView) "Pause preview" else "Resume preview",
                    tint = StudioText,
                    modifier = Modifier.size(20.dp),
                )
            }
        }

        if (status.zoomAvailable) Zoom(status.zoomPercent)

        val message = ui.message.ifEmpty { status.problem.orEmpty() }
        if (message.isNotEmpty()) {
            Text(message, color = StudioAccent, style = MaterialTheme.typography.bodySmall, modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp))
        }
    }
}

@Composable
private fun ModeBar(selected: GoProMode?, enabled: Boolean, onSelect: (GoProMode) -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(StudioSurface)
            .border(1.dp, StudioBorder, RoundedCornerShape(12.dp))
            .padding(4.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        for (mode in GoProMode.entries) {
            val on = mode == selected
            Text(
                mode.label,
                color = if (on) StudioAccent else if (enabled) StudioText else StudioMuted,
                fontSize = 13.sp,
                fontWeight = if (on) FontWeight.Bold else FontWeight.Medium,
                textAlign = TextAlign.Center,
                maxLines = 1,
                modifier = Modifier
                    .weight(1f)
                    .clip(RoundedCornerShape(9.dp))
                    .background(if (on) StudioTile else Color.Transparent)
                    .selectable(selected = on, enabled = enabled, role = Role.Tab) { onSelect(mode) }
                    .padding(vertical = 10.dp),
            )
        }
    }
}

@Composable
private fun Viewfinder(ui: LiveController.UiState, status: GoProStatus, showGrid: Boolean) {
    // the picture's own shape once it is known; 16:9 is what most modes use
    val known = ui.coordWidth != CANON_WIDTH && ui.coordHeight > 0
    val ratio = if (known) ui.coordWidth.toFloat() / ui.coordHeight else 16f / 9f
    val shape = if (ratio >= 1f) Modifier.fillMaxWidth().aspectRatio(ratio) else Modifier.height(440.dp).aspectRatio(ratio, matchHeightConstraintsFirst = true)
    Box(
        shape
            .clip(RoundedCornerShape(14.dp))
            .background(Color.Black)
            .border(1.dp, StudioBorder, RoundedCornerShape(14.dp)),
        contentAlignment = Alignment.Center,
    ) {
        if (ui.liveView) {
            // its own layer on the screen: video does not have to wait for the app to redraw
            AndroidExternalSurface(Modifier.fillMaxSize()) {
                onSurface { surface, _, _ ->
                    PreviewSurface.current.value = surface
                    surface.onDestroyed { PreviewSurface.current.compareAndSet(this, null) }
                }
            }
            if (!known) Text("Waiting for live preview…", color = StudioMuted, style = MaterialTheme.typography.bodyMedium)
        } else {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text("Live preview is off", color = StudioMuted, style = MaterialTheme.typography.bodyMedium, textAlign = TextAlign.Center)
                TextButton(onClick = { LiveController.setLiveView(true) }) { Text("Start preview", color = StudioAccent) }
            }
        }
        if (showGrid && ui.liveView && known) {
            Canvas(Modifier.fillMaxSize()) {
                val line = Color.White.copy(alpha = 0.22f)
                for (i in 1..2) {
                    drawLine(line, Offset(size.width * i / 3f, 0f), Offset(size.width * i / 3f, size.height), strokeWidth = 1f)
                    drawLine(line, Offset(0f, size.height * i / 3f), Offset(size.width, size.height * i / 3f), strokeWidth = 1f)
                }
            }
        }
        if (status.encoding) {
            Row(
                Modifier
                    .align(Alignment.TopStart)
                    .padding(8.dp)
                    .clip(RoundedCornerShape(6.dp))
                    .background(Color.Black.copy(alpha = 0.55f))
                    .padding(horizontal = 8.dp, vertical = 3.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Box(Modifier.size(9.dp).clip(CircleShape).background(RecordRed))
                Text(clockText(status.recordedSeconds), color = StudioText, fontSize = 12.sp, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold)
            }
        }
    }
}

/** White for a photo; red for video and time lapse, and a square while recording. */
@Composable
private fun Shutter(status: GoProStatus, onClick: () -> Unit) {
    val photo = status.mode == GoProMode.Photo
    val label = when {
        status.encoding -> "Stop"
        photo -> "Take photo"
        else -> "Record"
    }
    Box(
        Modifier
            .size(68.dp)
            .clip(CircleShape)
            .border(3.dp, StudioText, CircleShape)
            .clickable(onClick = onClick)
            .semantics { contentDescription = label },
        contentAlignment = Alignment.Center,
    ) {
        val inside = if (photo && !status.encoding) StudioText else RecordRed
        Box(
            Modifier
                .size(if (status.encoding) 26.dp else 54.dp)
                .clip(if (status.encoding) RoundedCornerShape(5.dp) else CircleShape)
                .background(inside),
        )
    }
}

@Composable
private fun Zoom(percent: Int) {
    // while the finger is on it the slider shows where the finger is, not what the camera last said
    var dragging by remember { mutableStateOf<Float?>(null) }
    Row(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(StudioSurface)
            .padding(horizontal = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text("Zoom", color = StudioMuted, fontSize = 12.sp)
        Slider(
            value = dragging ?: percent.toFloat(),
            onValueChange = { dragging = it },
            onValueChangeFinished = {
                dragging?.let { LiveController.setGoProZoom(it.toInt()) }
                dragging = null
            },
            valueRange = 0f..100f,
            colors = SliderDefaults.colors(thumbColor = StudioAccent, activeTrackColor = StudioAccent, inactiveTrackColor = StudioTile),
            modifier = Modifier.weight(1f),
        )
        Text("${(dragging ?: percent.toFloat()).toInt()}%", color = StudioText, fontSize = 12.sp, fontFamily = FontFamily.Monospace)
    }
}

/** [LiveController.UiState]'s width before any preview has arrived. */
private const val CANON_WIDTH = 6000
