package com.naryzach.camlink.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.clearAndSetSemantics

/** The one place above everything else in the app, tabs and bottom bar included, for a screen that takes the whole display. */
private class OverlayHost {
    class Overlay(val layer: Int, val content: @Composable () -> Unit)

    val all = mutableStateListOf<Overlay>()

    /** Only the top one is there at all: what it covers needs no memory and gets no touches. */
    val shown: Overlay? get() = all.filter { it.layer == all.maxOf { o -> o.layer } }.lastOrNull()
}

private val LocalOverlayHost = staticCompositionLocalOf<OverlayHost> { error("FullScreenOverlay needs an OverlayRoot above it") }

/** Whether an overlay is in its place already. When a static value like this one changes, everything below it is composed again. */
private val LocalInPlace = staticCompositionLocalOf { false }

@Composable
fun OverlayRoot(content: @Composable () -> Unit) {
    val host = remember { OverlayHost() }
    Box(Modifier.fillMaxSize()) {
        // while something covers the app, screen readers should not wander about underneath it
        Box(if (host.shown != null) Modifier.fillMaxSize().clearAndSetSemantics {} else Modifier.fillMaxSize()) {
            CompositionLocalProvider(LocalOverlayHost provides host, content = content)
        }
        host.shown?.let {
            key(it) {
                // Compose forgets a change to something that is only being put in place, when the change comes from another composition such as a page in
                // the Scaffold. An overlay that got its data in that very moment would never show it. So everything is composed once more after that.
                var isInPlace by remember { mutableStateOf(false) }
                CompositionLocalProvider(LocalInPlace provides isInPlace, content = it.content)
                SideEffect { isInPlace = true }
            }
        }
    }
}

/**
 * Shows [content] over the whole app for as long as this call stays in the composition. Used instead of a full-screen Dialog: Android places
 * a dialog window below the status bar however it is asked, which pushed the buttons at its bottom off the screen.
 *
 * When there are several, the one with the highest [layer] shows, and the others come back when it is gone.
 */
@Composable
fun FullScreenOverlay(layer: Int = 0, content: @Composable () -> Unit) {
    val host = LocalOverlayHost.current
    val latest by rememberUpdatedState(content)
    DisposableEffect(host, layer) {
        val mine = OverlayHost.Overlay(layer) { latest() }
        host.all += mine
        onDispose { host.all -= mine }
    }
}
