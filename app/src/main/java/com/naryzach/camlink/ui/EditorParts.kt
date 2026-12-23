package com.naryzach.camlink.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.drag
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.systemGestureExclusion
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.naryzach.camlink.edit.CurvePoint
import com.naryzach.camlink.edit.CurvePoints
import com.naryzach.camlink.edit.Histogram
import com.naryzach.camlink.edit.Oklab
import com.naryzach.camlink.edit.Spline
import com.naryzach.camlink.edit.Srgb
import com.naryzach.camlink.edit.Tone
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/** A color by how light and how strong it is and its hue in degrees, on the scale the editor's color tools work with. */
internal fun hueColor(lightness: Float, strength: Float, hue: Float): Color {
    val angle = Math.toRadians(hue.toDouble())
    val c = Oklab.toLinear(lightness, (strength * cos(angle)).toFloat(), (strength * sin(angle)).toFloat())
    return Color(Srgb.encode(c[0].coerceIn(0f, 1f)), Srgb.encode(c[1].coerceIn(0f, 1f)), Srgb.encode(c[2].coerceIn(0f, 1f)))
}

/** How the values of a setting are spread over a slider: the place of a value, from 0 to 1, and the value of a place. */
internal class SliderScale(val place: (Float) -> Float, val value: (Float) -> Float) {
    companion object {
        fun even(from: Float, to: Float) = SliderScale({ (it - from) / (to - from) }, { from + it * (to - from) })

        /** The same distance always changes the value by the same factor. */
        fun byFactor(from: Float, to: Float): SliderScale {
            val all = ln(to / from)
            return SliderScale({ ln(it / from) / all }, { from * exp(it * all) })
        }

        val BOTH_WAYS = even(-100f, 100f)
        val UP = even(0f, 100f)
    }
}

internal fun signed(value: Float): String = value.roundToInt().let { if (it > 0) "+$it" else "$it" }
internal fun plain(value: Float): String = "${value.roundToInt()}"

/**
 * A slider for one setting. The finger can be anywhere on it and moves it by as much as it moves itself, so that a touch while scrolling changes
 * nothing. A double tap puts it back to [default].
 */
@Composable
internal fun EditSlider(
    label: String,
    value: Float,
    onChange: (Float) -> Unit,
    onDone: () -> Unit,
    modifier: Modifier = Modifier,
    scale: SliderScale = SliderScale.BOTH_WAYS,
    default: Float = 0f,
    step: Float = 1f,
    /** Below 1 the finger has to go farther, for settings where little matters much. */
    speed: Float = 1f,
    colors: List<Color>? = null,
    text: (Float) -> String = ::signed,
) {
    val now by rememberUpdatedState(value)
    val home by rememberUpdatedState(default)
    val change by rememberUpdatedState(onChange)
    val done by rememberUpdatedState(onDone)
    val haptics = LocalHapticFeedback.current
    var width by remember { mutableIntStateOf(1) }
    var finger by remember { mutableFloatStateOf(Float.NaN) } // where a drag has got to, finer than the steps

    fun put(place: Float) {
        val near = abs(place - scale.place(home)) < 0.012f // easy to find again
        val next = if (near) home else (scale.value(place) / step).roundToInt() * step
        if (next == now) return
        if (near) haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
        change(next)
    }

    val here = scale.place(value).coerceIn(0f, 1f)
    val start = scale.place(default).coerceIn(0f, 1f)
    Column(
        modifier
            .fillMaxWidth()
            .semantics(mergeDescendants = true) {
                contentDescription = label
                stateDescription = text(value)
                progressBarRangeInfo = ProgressBarRangeInfo(here, 0f..1f)
                setProgress { target ->
                    put(target.coerceIn(0f, 1f))
                    done()
                    true
                }
            }
            .pointerInput(Unit) {
                detectTapGestures(onDoubleTap = {
                    if (now != home) {
                        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        change(home)
                        done()
                    }
                })
            }
            .draggable(
                rememberDraggableState { delta ->
                    // not in onDragStarted: the first movement can come before that, and the slider jumped to its left end for a moment
                    if (finger.isNaN()) finger = scale.place(now).coerceIn(0f, 1f)
                    finger = (finger + delta / width * speed).coerceIn(0f, 1f)
                    put(finger)
                },
                Orientation.Horizontal,
                onDragStopped = {
                    finger = Float.NaN
                    done()
                },
            ),
    ) {
        Row(Modifier.padding(start = 16.dp, end = 16.dp, top = 5.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(label, color = StudioText, fontSize = 13.sp, maxLines = 1, modifier = Modifier.weight(1f))
            Text(text(value), color = if (value == default) StudioMuted else StudioAccent, fontSize = 13.sp, fontFamily = FontFamily.Monospace, maxLines = 1)
        }
        Canvas(
            // at either end the handle is where the phone's own swipe begins, which would leave the editor
            Modifier
                .fillMaxWidth()
                .systemGestureExclusion()
                .padding(start = 16.dp, end = 16.dp, top = 1.dp, bottom = 5.dp)
                .height(22.dp)
                .onSizeChanged { width = it.width.coerceAtLeast(1) },
        ) {
            val middle = size.height / 2
            val radius = 8.dp.toPx()
            val thick = (if (colors == null) 3.dp else 5.dp).toPx()
            val room = size.width - 2 * radius
            fun x(place: Float) = radius + place * room
            if (colors != null) {
                drawRoundRect(Brush.horizontalGradient(colors, radius, size.width - radius), Offset(radius, middle - thick / 2), Size(room, thick), CornerRadius(thick / 2))
            } else {
                drawLine(StudioBorder, Offset(radius, middle), Offset(size.width - radius, middle), thick, StrokeCap.Round)
                if (here != start) drawLine(StudioAccent, Offset(x(start), middle), Offset(x(here), middle), thick, StrokeCap.Round)
            }
            if (start > 0.001f && start < 0.999f) drawLine(StudioMuted, Offset(x(start), middle - 5.dp.toPx()), Offset(x(start), middle + 5.dp.toPx()), 1.5.dp.toPx())
            drawCircle(StudioBg, radius + 1.5.dp.toPx(), Offset(x(here), middle))
            drawCircle(if (value == default) Color(0xFFC9D0DB) else Color.White, radius, Offset(x(here), middle))
        }
    }
}

/** A small button with a word, lit while [selected]. */
@Composable
internal fun EditChip(label: String, selected: Boolean, onClick: () -> Unit, modifier: Modifier = Modifier, icon: ImageVector? = null) {
    Row(
        modifier
            .clip(RoundedCornerShape(10.dp))
            .background(if (selected) StudioAccent.copy(alpha = 0.18f) else StudioTile)
            .border(1.dp, if (selected) StudioAccent.copy(alpha = 0.7f) else Color.Transparent, RoundedCornerShape(10.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 9.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val color = if (selected) StudioAccent else StudioText
        if (icon != null) Icon(icon, contentDescription = null, tint = color, modifier = Modifier.size(16.dp))
        if (label.isNotEmpty()) Text(label, color = color, fontSize = 13.sp, fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium, maxLines = 1)
    }
}

/** How much of the photo is how bright. */
@Composable
internal fun HistogramView(histogram: Histogram, modifier: Modifier = Modifier) {
    Canvas(modifier.graphicsLayer(alpha = 0.99f)) { // a layer of its own, for the colors to add up in
        // a few pure black or white pixels should not flatten everything else
        val most = listOf(histogram.red, histogram.green, histogram.blue).maxOf { c -> (4..251).maxOf { c[it] } }.coerceAtLeast(1) * 1.05f
        for ((counts, color) in listOf(histogram.red to Color(0xFFE0483E), histogram.green to Color(0xFF3FBF5F), histogram.blue to Color(0xFF3F78F0))) {
            val path = Path().apply {
                moveTo(0f, size.height)
                for (i in 0..63) {
                    val sum = (0..3).sumOf { counts[4 * i + it] } / 4f
                    lineTo(size.width * (i + 0.5f) / 64, size.height * (1 - (sum / most).coerceAtMost(1f)))
                }
                lineTo(size.width, size.height)
                close()
            }
            drawPath(path, color, blendMode = BlendMode.Plus)
        }
    }
}

/**
 * The tone curve: from dark to bright across, and what becomes of it upwards. Touching the curve makes a point to drag; dragging it out of the box
 * or a double tap takes it away.
 */
@Composable
internal fun CurveBox(points: List<CurvePoint>, color: Color, histogram: Histogram?, onChange: (List<CurvePoint>) -> Unit, onDone: () -> Unit, modifier: Modifier = Modifier) {
    val now by rememberUpdatedState(points)
    val change by rememberUpdatedState(onChange)
    val done by rememberUpdatedState(onDone)
    var held by remember { mutableIntStateOf(-1) }
    var lastTap by remember { mutableLongStateOf(0L) }
    Canvas(
        modifier
            .semantics { contentDescription = "Tone curve" }
            .pointerInput(Unit) {
                awaitEachGesture {
                    val down = awaitFirstDown()
                    down.consume()
                    val pad = CURVE_PAD.toPx()
                    val w = size.width - 2 * pad
                    val h = size.height - 2 * pad
                    fun x(at: Offset) = (at.x - pad) / w
                    fun y(at: Offset) = 1 - (at.y - pad) / h
                    val reach = 26.dp.toPx()
                    var all = CurvePoints.of(now)
                    val touched = CurvePoints.near(all, x(down.position), y(down.position), reach / w, reach / h)
                    val again = down.uptimeMillis - lastTap < viewConfiguration.doubleTapTimeoutMillis
                    lastTap = down.uptimeMillis
                    if (touched != null && again) {
                        change(CurvePoints.kept(CurvePoints.removed(all, touched)))
                        done()
                        return@awaitEachGesture
                    }
                    val index = touched ?: CurvePoints.added(all, x(down.position).coerceIn(0f, 1f))?.let { (more, at) -> all = more; at } ?: return@awaitEachGesture
                    held = index
                    // the point keeps its distance from the finger, which would hide it
                    val offX = all[index].x - x(down.position)
                    val offY = if (touched == null) 0f else all[index].y - y(down.position)
                    drag(down.id) { move ->
                        move.consume()
                        lastTap = 0L
                        val out = move.position.y < -reach || move.position.y > size.height + reach || move.position.x < -reach || move.position.x > size.width + reach
                        val next = if (out) CurvePoints.removed(all, index) else CurvePoints.moved(all, index, x(move.position) + offX, y(move.position) + offY)
                        change(CurvePoints.kept(next))
                    }
                    held = -1
                    done()
                }
            },
    ) {
        val pad = CURVE_PAD.toPx()
        val w = size.width - 2 * pad
        val h = size.height - 2 * pad
        drawRoundRect(StudioBg, Offset(pad, pad), Size(w, h), CornerRadius(4.dp.toPx()))
        if (histogram != null) {
            val sums = IntArray(64) { i -> (0..3).sumOf { histogram.red[4 * i + it] + histogram.green[4 * i + it] + histogram.blue[4 * i + it] } }
            val most = (1..62).maxOf { sums[it] }.coerceAtLeast(1)
            for (i in 0..63) {
                val high = h * 0.9f * (sums[i].toFloat() / most).coerceAtMost(1f)
                drawRect(StudioTile, Offset(pad + w * i / 64, pad + h - high), Size(w / 64 + 0.5f, high))
            }
        }
        for (i in 1..3) {
            drawLine(StudioBorder, Offset(pad + w * i / 4, pad), Offset(pad + w * i / 4, pad + h), 1f)
            drawLine(StudioBorder, Offset(pad, pad + h * i / 4), Offset(pad + w, pad + h * i / 4), 1f)
        }
        drawLine(StudioBorder, Offset(pad, pad + h), Offset(pad + w, pad), 1f)
        val all = CurvePoints.of(points)
        val spline = Spline(all)
        val path = Path().apply {
            for (i in 0..100) {
                val y = pad + h * (1 - spline.at(i / 100f))
                if (i == 0) moveTo(pad, y) else lineTo(pad + w * i / 100, y)
            }
        }
        drawPath(path, color, style = Stroke(2.dp.toPx()))
        all.forEachIndexed { i, p ->
            val at = Offset(pad + p.x * w, pad + (1 - p.y) * h)
            drawCircle(StudioBg, 7.dp.toPx(), at)
            drawCircle(color, (if (i == held) 7.dp else 5.dp).toPx(), at)
        }
    }
}

private val CURVE_PAD = 10.dp

/** The hues in a circle, stronger towards the edge. */
private val wheel: ImageBitmap by lazy {
    val n = 160
    val pixels = IntArray(n * n) { i ->
        val x = (i % n + 0.5f) / n * 2 - 1
        val y = 1 - (i / n + 0.5f) / n * 2
        val r = hypot(x, y)
        val edge = ((1 - r) * n / 2).coerceIn(0f, 1f)
        val c = hueColor(0.62f, 0.15f * min(r, 1f), Math.toDegrees(atan2(y, x).toDouble()).toFloat())
        android.graphics.Color.argb((255 * edge).roundToInt(), (c.red * 255).roundToInt(), (c.green * 255).roundToInt(), (c.blue * 255).roundToInt())
    }
    android.graphics.Bitmap.createBitmap(pixels, n, n, android.graphics.Bitmap.Config.ARGB_8888).asImageBitmap()
}

/** Picks the tint for part of the brightness range: the hue by the direction from the middle, the strength by the distance. A double tap clears it. */
@Composable
internal fun ToneWheel(label: String, tone: Tone, selected: Boolean, onSelect: () -> Unit, onChange: (Tone) -> Unit, onDone: () -> Unit, modifier: Modifier = Modifier) {
    val now by rememberUpdatedState(tone)
    val select by rememberUpdatedState(onSelect)
    val change by rememberUpdatedState(onChange)
    val done by rememberUpdatedState(onDone)
    var lastTap by remember { mutableLongStateOf(0L) }
    Column(modifier, horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Canvas(
            Modifier
                .widthIn(max = 100.dp)
                .fillMaxWidth()
                .aspectRatio(1f)
                .semantics { contentDescription = "$label tint"; stateDescription = if (tone.strength == 0f) "None" else "${plain(tone.strength)} percent, hue ${plain(tone.hue)}" }
                .pointerInput(Unit) {
                    awaitEachGesture {
                        val down = awaitFirstDown()
                        down.consume()
                        select()
                        val again = down.uptimeMillis - lastTap < viewConfiguration.doubleTapTimeoutMillis
                        lastTap = down.uptimeMillis
                        if (again) {
                            change(now.copy(hue = 0f, strength = 0f))
                            done()
                            return@awaitEachGesture
                        }
                        val radius = size.width / 2f - 6.dp.toPx()
                        val angle = Math.toRadians(now.hue.toDouble())
                        var x = (now.strength / 100 * cos(angle)).toFloat()
                        var y = (now.strength / 100 * sin(angle)).toFloat()
                        drag(down.id) { move ->
                            val by = move.position - move.previousPosition
                            move.consume()
                            lastTap = 0L
                            x += by.x / radius
                            y -= by.y / radius
                            val far = hypot(x, y)
                            if (far > 1) { x /= far; y /= far }
                            val strength = (min(far, 1f) * 100).roundToInt().toFloat()
                            change(now.copy(hue = if (strength == 0f) 0f else Math.toDegrees(atan2(y, x).toDouble()).toFloat().mod(360f), strength = strength))
                        }
                        done()
                    }
                },
        ) {
            val inset = 6.dp.toPx()
            val side = (size.width - 2 * inset).roundToInt()
            drawImage(wheel, dstOffset = IntOffset(inset.roundToInt(), inset.roundToInt()), dstSize = IntSize(side, side))
            drawCircle(if (selected) StudioAccent else StudioBorder, side / 2f + 2.dp.toPx(), style = Stroke(1.5.dp.toPx()))
            val angle = Math.toRadians(tone.hue.toDouble())
            val at = center + Offset((tone.strength / 100 * side / 2 * cos(angle)).toFloat(), -(tone.strength / 100 * side / 2 * sin(angle)).toFloat())
            drawCircle(Color.Black.copy(alpha = 0.6f), 8.dp.toPx(), at)
            drawCircle(Color.White, 6.5.dp.toPx(), at, style = Stroke(2.dp.toPx()))
        }
        Text(label, color = if (selected) StudioAccent else StudioMuted, fontSize = 12.sp, maxLines = 1)
    }
}
