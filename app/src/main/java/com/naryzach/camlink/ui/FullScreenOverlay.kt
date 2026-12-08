package com.naryzach.camlink.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.clearAndSetSemantics

/** The one place above everything else in the app, tabs and bottom bar included, for a screen that takes the whole display. */
private class OverlayHost {
    var shown by mutableStateOf<(@Composable () -> Unit)?>(null)
}

private val LocalOverlayHost = staticCompositionLocalOf<OverlayHost> { error("FullScreenOverlay needs an OverlayRoot above it") }

@Composable
fun OverlayRoot(content: @Composable () -> Unit) {
    val host = remember { OverlayHost() }
    Box(Modifier.fillMaxSize()) {
        // while something covers the app, screen readers should not wander about underneath it
        Box(if (host.shown != null) Modifier.fillMaxSize().clearAndSetSemantics {} else Modifier.fillMaxSize()) {
            CompositionLocalProvider(LocalOverlayHost provides host, content = content)
        }
        host.shown?.invoke()
    }
}

/**
 * Shows [content] over the whole app for as long as this call stays in the composition. Used instead of a full-screen Dialog: Android places
 * a dialog window below the status bar however it is asked, which pushed the buttons at its bottom off the screen.
 */
@Composable
fun FullScreenOverlay(content: @Composable () -> Unit) {
    val host = LocalOverlayHost.current
    val latest by rememberUpdatedState(content)
    DisposableEffect(host) {
        val mine: @Composable () -> Unit = { latest() }
        host.shown = mine
        onDispose { if (host.shown === mine) host.shown = null }
    }
}
