package com.naryzach.camlink.ui

import android.app.Activity
import android.content.ContextWrapper
import android.content.res.Configuration
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat

/**
 * Full-screen picture viewer you swipe through, shared by the camera's cards, the phone and the NAS: a slim title bar, the picture using all
 * the remaining room, and the actions for the picture on screen underneath. The close button or Back leaves it.
 *
 * [key] must return the same value for the same picture, so the viewer stays on it when the list changes (a new shot arriving, for example).
 * [page] gets `isCurrent` = true only once a swipe has settled on it: load anything expensive only then. When the list empties, it is asked once more for
 * a picture that is gone, before the viewer closes.
 * [note] is a line about the picture. It is right under it, or next to its name when the phone lies on its side, where the picture needs all the height.
 * [onShown] hears about every picture that a swipe has settled on.
 */
@Composable
fun SwipeViewer(
    count: Int,
    initialIndex: Int,
    key: (Int) -> Any,
    title: (Int) -> String,
    subtitle: (Int) -> String,
    onDismiss: () -> Unit,
    onShown: (Int) -> Unit = {},
    topActions: @Composable RowScope.(Int) -> Unit = {},
    note: @Composable (Int) -> Unit = {},
    bottomActions: @Composable ColumnScope.(Int) -> Unit = {},
    page: @Composable BoxScope.(index: Int, isCurrent: Boolean) -> Unit,
) {
    if (count <= 0) {
        LaunchedEffect(Unit) { onDismiss() }
        return
    }
    val pager = rememberPagerState(initialPage = initialIndex.coerceIn(0, count - 1)) { count }
    val shown by rememberUpdatedState(onShown)
    LaunchedEffect(pager) { snapshotFlow { pager.settledPage }.collect { shown(it) } }
    val isWide = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE
    FullScreenOverlay {
        BackHandler(onBack = onDismiss)
        LightBarIcons()
        // always dark, whatever the phone's theme: pictures read best on black, and the buttons must stay visible on it
        MaterialTheme(colorScheme = darkColorScheme(primary = Color(0xFF6BB5FF))) {
            // a Surface, so touches stop here instead of reaching the grid and the tabs underneath
            Surface(Modifier.fillMaxSize(), color = Color.Black, contentColor = Color.White) {
                Column(Modifier.fillMaxSize().safeDrawingPadding()) {
                    val current = pager.currentPage.coerceIn(0, count - 1)
                    Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp, top = 4.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(title(current), style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(
                                listOf("${current + 1} of $count", subtitle(current)).filter { it.isNotEmpty() }.joinToString(" · "),
                                color = Color(0xFFB0B8C5),
                                style = MaterialTheme.typography.bodySmall,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        if (isWide) Box(Modifier.width(300.dp)) { note(current) }
                        topActions(current)
                        IconButton(onClick = onDismiss) { Icon(Icons.Filled.Close, contentDescription = "Close") }
                    }
                    HorizontalPager(
                        state = pager,
                        modifier = Modifier.weight(1f).fillMaxWidth(),
                        beyondViewportPageCount = 1, // the neighbors are ready before you swipe to them
                        pageSpacing = 12.dp,
                        key = { index -> if (index < count) key(index) else index },
                    ) { index ->
                        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                            if (index < count) page(index, index == pager.settledPage)
                        }
                    }
                    Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (!isWide) note(current)
                        bottomActions(current)
                    }
                }
            }
        }
    }
}

/** White status and navigation bar icons while a black screen is up; the previous look comes back afterward. */
@Composable
internal fun LightBarIcons() {
    val view = LocalView.current
    DisposableEffect(view) {
        val activity = generateSequence(view.context) { (it as? ContextWrapper)?.baseContext }.filterIsInstance<Activity>().firstOrNull()
        val bars = activity?.let { WindowCompat.getInsetsController(it.window, view) }
        val darkStatusIcons = bars?.isAppearanceLightStatusBars == true
        val darkNavigationIcons = bars?.isAppearanceLightNavigationBars == true
        bars?.isAppearanceLightStatusBars = false
        bars?.isAppearanceLightNavigationBars = false
        onDispose {
            bars?.isAppearanceLightStatusBars = darkStatusIcons
            bars?.isAppearanceLightNavigationBars = darkNavigationIcons
        }
    }
}
