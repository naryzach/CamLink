package com.naryzach.camlink.ui

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.AnimationState
import androidx.compose.animation.core.AnimationVector2D
import androidx.compose.animation.core.VectorConverter
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.animateDecay
import androidx.compose.animation.core.exponentialDecay
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculateCentroidSize
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.OpenInNew
import androidx.compose.material.icons.filled.Photo
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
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
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.input.pointer.PointerInputScope
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.input.pointer.util.addPointerInputChange
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.naryzach.camlink.data.CameraPrefs
import com.naryzach.camlink.link.GeoText
import com.naryzach.camlink.map.MapPoint
import com.naryzach.camlink.map.MapTiles
import com.naryzach.camlink.map.MapView
import com.naryzach.camlink.map.MapWindow
import com.naryzach.camlink.map.PhotoPlaces
import com.naryzach.camlink.map.Place
import com.naryzach.camlink.map.Spot
import com.naryzach.camlink.map.Tile
import com.naryzach.camlink.map.spotsOf
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.roundToInt

/** A photo on the map. [id] is what its page knows it by. */
class MapPhoto private constructor(val id: Any, val name: String, val takenSec: Long, val place: Place) {
    val point = MapPoint.of(place)

    companion object {
        /** Null when it is not [known] where the photo was taken. */
        fun of(id: Any, name: String, sizeBytes: Long, takenSec: Long, known: Map<String, Place?>): MapPhoto? =
            known[PhotoPlaces.keyOf(name, sizeBytes)]?.let { MapPhoto(id, name, takenSec, it) }
    }
}

/** The map of the Photos page. It can lie above a photo, from which it was opened, or below one that was opened from it. */
class PhotoMapState internal constructor(view: MapView? = null, chosen: Any? = null, isOpen: Boolean = false, isCovered: Boolean = false, turn: Int = 0) {
    var isOpen by mutableStateOf(isOpen)
        private set
    var isCovered by mutableStateOf(isCovered)
        private set

    /** Goes up when a photo is opened from the map. */
    var turn by mutableIntStateOf(turn)
        private set

    /** The photo whose surroundings are listed. */
    internal var chosen by mutableStateOf(chosen)

    /** Null until it is known where to start. */
    internal var view by mutableStateOf(view)

    /** The user has moved the map, so it stays there. */
    internal var isMoved = view != null

    /** Shows where the photo with this id was taken, or where all of them were. */
    fun open(photo: Any?) {
        chosen = photo
        view = null
        isMoved = false
        isCovered = false
        isOpen = true
    }

    fun close() {
        isOpen = false
    }

    /** [photo] is opened from the map, and stays the chosen one for later. */
    internal fun cover(photo: MapPhoto) {
        chosen = photo.id
        isCovered = true
        turn++
    }

    /** The photo that was opened from the map is closed again. */
    fun uncover() {
        isCovered = false
    }

    internal companion object {
        val Saver = listSaver<PhotoMapState, Any?>(
            save = { s -> listOf(s.view?.middle?.x, s.view?.middle?.y, s.view?.zoom, s.chosen, s.isOpen, s.isCovered, s.turn) },
            restore = { f -> PhotoMapState((f[0] as Double?)?.let { MapView(MapPoint(it, f[1] as Double), f[2] as Double) }, f[3], f[4] as Boolean, f[5] as Boolean, f[6] as Int) },
        )
    }
}

@Composable
fun rememberPhotoMapState(): PhotoMapState = rememberSaveable(saver = PhotoMapState.Saver) { PhotoMapState() }

/** Those of [all] whose place is known, also while more and more of them become known. Null until the first look. */
@Composable
fun <T> rememberMapPhotos(all: List<T>, describe: (T, Map<String, Place?>) -> MapPhoto?): State<List<MapPhoto>?> = produceState<List<MapPhoto>?>(null, all) {
    PhotoPlaces.known.collect { known ->
        value = withContext(Dispatchers.Default) { all.mapNotNull { describe(it, known) } }
        delay(500)
    }
}

/**
 * A map of the world with small pictures where the photos were taken. A tap on one lists all that were taken around there. [note] says what else is going
 * on, [picture] gives the small picture of a photo, and [onOpen] shows it large.
 */
@Composable
fun PhotoMap(state: PhotoMapState, photos: List<MapPhoto>?, note: String, picture: @Composable (MapPhoto) -> ImageBitmap?, onOpen: (MapPhoto) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val tiles = remember { MapTiles(context, scope) }
    FullScreenOverlay(layer = if (state.isCovered) -1 else 1) {
        BackHandler(onBack = state::close)
        // a Surface, so touches stop here instead of reaching what is underneath
        Surface(Modifier.fillMaxSize()) {
            Column(Modifier.fillMaxSize().safeDrawingPadding()) {
                Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp, top = 4.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Where your photos were taken", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, maxLines = 1)
                        Text(
                            listOf(if (photos == null) "" else if (photos.size == 1) "1 photo with a location" else "${photos.size} photos with a location", note)
                                .filter { it.isNotEmpty() }.joinToString(" · "),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    IconButton(onClick = state::close) { Icon(Icons.Filled.Close, contentDescription = "Close the map") }
                }
                MapArea(state, tiles, photos.orEmpty(), picture, onOpen = { state.cover(it); onOpen(it) }, Modifier.weight(1f).fillMaxWidth()) {
                    if (photos != null && photos.isEmpty()) Message("None of these photos has a location${if (note.isEmpty()) "." else " so far."}")
                }
            }
        }
    }
}

@Composable
private fun MapArea(
    state: PhotoMapState, tiles: MapTiles, photos: List<MapPhoto>, picture: @Composable (MapPhoto) -> ImageBitmap?, onOpen: (MapPhoto) -> Unit,
    modifier: Modifier, content: @Composable BoxScope.() -> Unit,
) {
    val density = LocalDensity.current
    val scope = rememberCoroutineScope()
    val isAllowed = CameraPrefs.settings.collectAsStateWithLifecycle().value.mapAllowed
    BoxWithConstraints(modifier.clipToBounds().background(Color(0xFFDDE3E8))) {
        val window = remember(constraints.maxWidth, constraints.maxHeight, density.density) {
            MapWindow(constraints.maxWidth, constraints.maxHeight, with(density) { TILE_SIZE.toPx() })
        }
        val pin = with(density) { PIN_SIZE.toPx() }

        // where to look: at one photo, or at all of them, also while there are more and more
        LaunchedEffect(window, photos) {
            if (state.isMoved || photos.isEmpty()) return@LaunchedEffect
            val first = photos.firstOrNull { it.id == state.chosen }
            state.view = if (first != null) window.within(MapView(first.point, MapWindow.NEAR)) else window.showing(photos.map { it.point }, margin = pin * 1.5f)
        }
        LaunchedEffect(window, isAllowed) {
            if (isAllowed) snapshotFlow { state.view?.let { view -> window.tiles(view).map { it.tile } }.orEmpty() }.distinctUntilChanged().collect(tiles::want)
        }
        // photos come apart when the map comes closer: looked at anew with every half step
        var spots by remember { mutableStateOf<List<Spot<MapPhoto>>>(emptyList()) }
        val step by remember { derivedStateOf { state.view?.let { floor(it.zoom * 2) / 2 } } }
        LaunchedEffect(window, photos, step) {
            step?.let { zoom -> spots = withContext(Dispatchers.Default) { spotsOf(photos, pin * 1.15 / window.world(zoom)) { it.point } } }
        }

        fun change(next: (MapView) -> MapView) {
            state.view = state.view?.let(next)
            state.isMoved = true
        }

        // the map moves by itself until it is touched
        val gliding = remember { arrayOfNulls<Job>(1) }
        fun glide(movement: suspend () -> Unit) {
            gliding[0]?.cancel()
            gliding[0] = scope.launch { movement() }
        }
        Box(
            Modifier.fillMaxSize().pointerInput(window) {
                moveAndZoom(
                    onTouch = { gliding[0]?.cancel() },
                    onChange = { by, factor, at -> change { window.moved(it, by.x, by.y, factor, at.x, at.y) } },
                    onLetGo = { speed ->
                        glide {
                            var before = Offset.Zero
                            AnimationState(Offset.VectorConverter, Offset.Zero, AnimationVector2D(speed.x, speed.y)).animateDecay(exponentialDecay(frictionMultiplier = 1.6f)) {
                                val by = value - before
                                before = value
                                change { window.moved(it, by.x, by.y) }
                            }
                        }
                    },
                )
            },
        ) {
            Canvas(
                Modifier.fillMaxSize().pointerInput(window) {
                    detectTapGestures(
                        onTap = { state.chosen = null },
                        onDoubleTap = { at ->
                            glide {
                                var before = 1f
                                animate(1f, 2f) { value, _ ->
                                    val factor = value / before
                                    before = value
                                    change { window.moved(it, 0f, 0f, factor, at.x, at.y) }
                                }
                            }
                        },
                    )
                },
            ) {
                val view = state.view ?: return@Canvas
                for (place in window.tiles(view)) {
                    val left = place.left.roundToInt()
                    val top = place.top.roundToInt()
                    val size = IntSize((place.left + place.size).roundToInt() - left, (place.top + place.size).roundToInt() - top)
                    // until the right one is there, a part of one that shows more of the world
                    val (tile, part) = (0..COARSER).firstNotNullOfOrNull { up ->
                        val above = Tile(place.tile.level - up, place.tile.x shr up, place.tile.y shr up)
                        tiles.ready[above]?.let { it to up }
                    } ?: continue
                    val side = tile.width shr part
                    val inside = (1 shl part) - 1
                    if (side > 0) drawImage(
                        tile, IntOffset((place.tile.x and inside) * side, (place.tile.y and inside) * side), IntSize(side, side), IntOffset(left, top), size,
                        filterQuality = FilterQuality.Medium,
                    )
                }
            }

            val visible by remember(window) {
                derivedStateOf {
                    val view = state.view
                    if (view == null) emptyList() else spots.filter { spot -> window.find(spot.point, view).let { (x, y) -> x in -pin..window.width + pin && y in -pin..window.height + 2 * pin } }
                }
            }
            if (isAllowed) for (spot in visible) {
                val chosen = spot.photos.firstOrNull { it.id == state.chosen }
                val photo = chosen ?: spot.photos.first()
                key(spot.photos.first().id) {
                    Pin(
                        picture(photo), spot.photos.size, isChosen = chosen != null, description = photo.name,
                        Modifier.zIndex(if (chosen != null) 1f else 0f).layout { measurable, limits ->
                            val it = measurable.measure(limits.copy(minWidth = 0, minHeight = 0))
                            layout(it.width, it.height) {
                                // its tip is where the photo was taken
                                val (x, y) = state.view?.let { view -> window.find(spot.point, view) } ?: (0f to 0f)
                                it.place(x.roundToInt() - it.width / 2, y.roundToInt() - it.height)
                            }
                        },
                    ) {
                        state.chosen = photo.id
                        state.isMoved = true
                    }
                }
            }
        }
        tiles.problem?.takeIf { isAllowed }?.let { Message(it, Alignment.TopCenter) }
        content()

        val around = remember(spots, state.chosen) { spots.firstOrNull { spot -> spot.photos.any { it.id == state.chosen } } }
        var covered by remember { mutableIntStateOf(0) }
        Column(Modifier.align(Alignment.BottomCenter).fillMaxWidth().onSizeChanged { covered = it.height }) {
            Source(Modifier.align(Alignment.End))
            if (around != null) SpotList(around, state.chosen, picture, onOpen)
        }
        // the chosen spot comes out from under the list
        LaunchedEffect(window, state.chosen, covered) {
            val hidden = window.find((around ?: return@LaunchedEffect).point, state.view ?: return@LaunchedEffect).second - (window.height - covered)
            if (hidden in 0f..covered.toFloat() + pin) glide {
                var before = 0f
                animate(0f, hidden) { value, _ ->
                    change { window.moved(it, 0f, before - value) }
                    before = value
                }
            }
        }
        if (!isAllowed) AskForMap(onLeave = state::close)
    }
}

/** Moving with one finger, zooming with two. A tap is left to others. */
private suspend fun PointerInputScope.moveAndZoom(onTouch: () -> Unit, onChange: (by: Offset, factor: Float, at: Offset) -> Unit, onLetGo: (Velocity) -> Unit) = awaitEachGesture {
    val tracker = VelocityTracker()
    var isMoving = false
    var gone = Offset.Zero
    var grown = 1f
    tracker.addPointerInputChange(awaitFirstDown(requireUnconsumed = false))
    onTouch()
    do {
        val event = awaitPointerEvent()
        val by = event.calculatePan()
        val factor = event.calculateZoom()
        if (!isMoving) {
            gone += by
            grown *= factor
            isMoving = gone.getDistance() > viewConfiguration.touchSlop || abs(1 - grown) * event.calculateCentroidSize(useCurrent = false) > viewConfiguration.touchSlop
        }
        if (isMoving) {
            if (by != Offset.Zero || factor != 1f) onChange(by, factor, event.calculateCentroid(useCurrent = true).takeIf { it != Offset.Unspecified } ?: Offset.Zero)
            event.changes.forEach { if (it.positionChanged()) it.consume() }
        }
        // only the speed of a single finger counts
        event.changes.singleOrNull()?.let(tracker::addPointerInputChange) ?: tracker.resetTracking()
    } while (event.changes.any { it.pressed })
    if (isMoving) onLetGo(tracker.calculateVelocity(viewConfiguration.maximumFlingVelocity.let { Velocity(it, it) }))
}

/** A small picture that points to a place, with a number when it stands for several photos. */
@Composable
private fun Pin(picture: ImageBitmap?, count: Int, isChosen: Boolean, description: String, modifier: Modifier, onClick: () -> Unit) {
    val edge = if (isChosen) MaterialTheme.colorScheme.primary else Color.White
    Box(modifier) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Box(
                Modifier.size(PIN_SIZE).shadow(4.dp, RoundedCornerShape(10.dp)).clip(RoundedCornerShape(10.dp)).background(edge)
                    .clickable(onClickLabel = "List the photos from here", onClick = onClick).padding(3.dp).clip(RoundedCornerShape(7.dp)).background(Color(0xFF5B6673)),
                contentAlignment = Alignment.Center,
            ) {
                Picture(picture, description)
            }
            Canvas(Modifier.size(14.dp, 7.dp)) {
                drawPath(Path().apply { moveTo(0f, 0f); lineTo(size.width, 0f); lineTo(size.width / 2, size.height); close() }, edge)
            }
        }
        if (count > 1) {
            Text(
                "$count",
                color = Color.White,
                fontSize = 10.sp,
                lineHeight = 13.sp,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.align(Alignment.TopEnd).padding(4.dp).background(Color.Black.copy(alpha = 0.7f), CircleShape).padding(horizontal = 5.dp, vertical = 1.dp),
            )
        }
    }
}

@Composable
private fun Picture(picture: ImageBitmap?, description: String) {
    if (picture != null) Image(picture, contentDescription = description, modifier = Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
    else Icon(Icons.Filled.Photo, contentDescription = description, tint = Color.White.copy(alpha = 0.8f), modifier = Modifier.size(22.dp))
}

/** The photos that were taken around one place. */
@Composable
private fun SpotList(spot: Spot<MapPhoto>, chosen: Any?, picture: @Composable (MapPhoto) -> ImageBitmap?, onOpen: (MapPhoto) -> Unit) {
    val context = LocalContext.current
    val photo = spot.photos.firstOrNull { it.id == chosen } ?: spot.photos.first()
    Surface(Modifier.fillMaxWidth(), shape = RoundedCornerShape(topStart = 16.dp, topEnd = 16.dp), shadowElevation = 8.dp) {
        Column(Modifier.padding(vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(
                        listOf(if (spot.photos.size == 1) photo.name else "${spot.photos.size} photos", days(spot.photos)).filter { it.isNotEmpty() }.joinToString(" · "),
                        style = MaterialTheme.typography.titleSmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        GeoText.position(photo.place.latitude, photo.place.longitude),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                    )
                }
                IconButton(onClick = { openInMapApp(context, photo.place) }) { Icon(Icons.Filled.OpenInNew, contentDescription = "Open in your map app") }
            }
            key(spot.photos.first().id) {
                val list = rememberLazyListState(initialFirstVisibleItemIndex = spot.photos.indexOf(photo).coerceAtLeast(0))
                LazyRow(state = list, contentPadding = PaddingValues(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    items(spot.photos, key = { it.id }) {
                        Box(
                            Modifier.size(84.dp).clip(RoundedCornerShape(8.dp)).background(Color(0xFF5B6673))
                                .then(if (it.id == photo.id && spot.photos.size > 1) Modifier.border(3.dp, MaterialTheme.colorScheme.primary, RoundedCornerShape(8.dp)) else Modifier)
                                .clickable(onClickLabel = "Open the photo") { onOpen(it) },
                            contentAlignment = Alignment.Center,
                        ) {
                            Picture(picture(it), it.name)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun BoxScope.Message(text: String, where: Alignment = Alignment.Center) {
    Card(Modifier.align(where).padding(16.dp)) { Text(text, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp)) }
}

/** Whose map it is. OpenStreetMap wants that to be seen at all times. */
@Composable
private fun Source(modifier: Modifier) {
    val context = LocalContext.current
    Text(
        "\u00A9 OpenStreetMap contributors",
        color = Color(0xFF1B3A57),
        fontSize = 10.sp,
        lineHeight = 13.sp,
        modifier = modifier.background(Color.White.copy(alpha = 0.8f)).clickable { show(context, "https://www.openstreetmap.org/copyright") }.padding(horizontal = 6.dp, vertical = 2.dp),
    )
}

/** Before the first map: the only thing in CamLink that asks somebody else's server for something. */
@Composable
private fun BoxScope.AskForMap(onLeave: () -> Unit) {
    Card(Modifier.align(Alignment.Center).padding(24.dp)) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("Load the map from OpenStreetMap?", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            Text(
                "CamLink has no map of its own. It gets the part you look at from openstreetmap.org, whose server then knows which area that is. Your photos stay with you.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Row(Modifier.align(Alignment.End), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(onClick = onLeave) { Text("Not now", maxLines = 1) }
                Button(onClick = { CameraPrefs.update { it.copy(mapAllowed = true) } }) { Text("Load the map", maxLines = 1) }
            }
        }
    }
}

private fun openInMapApp(context: Context, place: Place) = show(context, "%.6f,%.6f".format(Locale.US, place.latitude, place.longitude).let { "geo:$it?q=$it" })

private fun show(context: Context, address: String) {
    runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(address))) }
        .onFailure { Toast.makeText(context, "There is no app on this phone that can show it.", Toast.LENGTH_LONG).show() }
}

/** The day or the days on which [photos] were taken. */
private fun days(photos: List<MapPhoto>): String {
    val times = photos.map { it.takenSec }.filter { it > 0 }
    if (times.isEmpty()) return ""
    fun day(sec: Long) = DAY.format(Instant.ofEpochSecond(sec).atZone(ZoneId.systemDefault()))
    val first = day(times.min())
    val last = day(times.max())
    return if (first == last) first else "$first \u2013 $last"
}

private val DAY = DateTimeFormatter.ofPattern("MMM d, yyyy", Locale.US)
private val PIN_SIZE = 50.dp

/** OpenStreetMap's tiles are made for coarser screens: smaller than this, their writing could not be read on a phone. */
private val TILE_SIZE = 190.dp

/** How many levels up to look for something to show in place of a tile that is not there yet. */
private const val COARSER = 5
