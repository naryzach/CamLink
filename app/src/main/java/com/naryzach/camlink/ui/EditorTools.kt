package com.naryzach.camlink.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.systemGestureExclusion
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ShowChart
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.AutoFixHigh
import androidx.compose.material.icons.filled.Camera
import androidx.compose.material.icons.filled.Colorize
import androidx.compose.material.icons.filled.Crop
import androidx.compose.material.icons.filled.Deblur
import androidx.compose.material.icons.filled.Flip
import androidx.compose.material.icons.filled.InvertColors
import androidx.compose.material.icons.filled.LightMode
import androidx.compose.material.icons.filled.Palette
import androidx.compose.material.icons.filled.RestartAlt
import androidx.compose.material.icons.filled.Rotate90DegreesCw
import androidx.compose.material.icons.filled.Style
import androidx.compose.material.icons.filled.TripOrigin
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.naryzach.camlink.edit.CROP_SHAPES
import com.naryzach.camlink.edit.ColorMix
import com.naryzach.camlink.edit.CurvePoint
import com.naryzach.camlink.edit.EditSession
import com.naryzach.camlink.edit.EditSettings
import com.naryzach.camlink.edit.Preset
import com.naryzach.camlink.edit.Tables
import com.naryzach.camlink.edit.Tone
import com.naryzach.camlink.raw.Light
import kotlin.math.abs
import kotlin.math.roundToInt

/** The tools of the photo editor, in the order of the row at the bottom. */
internal enum class EditTool(val label: String, val icon: ImageVector) {
    Presets("Presets", Icons.Filled.Style),
    Light("Light", Icons.Filled.LightMode),
    Curve("Curve", Icons.AutoMirrored.Filled.ShowChart),
    Color("Color", Icons.Filled.Palette),
    Mixer("Mixer", Icons.Filled.InvertColors),
    Grading("Grading", Icons.Filled.TripOrigin),
    Effects("Effects", Icons.Filled.AutoFixHigh),
    Detail("Detail", Icons.Filled.Deblur),
    Crop("Crop", Icons.Filled.Crop),
    Lens("Lens", Icons.Filled.Camera),
}

/** The controls of one tool. [picking] is while the next touch on the photo picks a grey spot. */
@Composable
internal fun ToolPanel(tool: EditTool, session: EditSession, picking: Boolean, onPicking: (Boolean) -> Unit, modifier: Modifier = Modifier) {
    Box(modifier) {
        when (tool) {
            EditTool.Presets -> Presets(session)
            EditTool.Light -> LightTool(session)
            EditTool.Curve -> CurveTool(session)
            EditTool.Color -> ColorTool(session, picking, onPicking)
            EditTool.Mixer -> MixerTool(session)
            EditTool.Grading -> GradingTool(session)
            EditTool.Effects -> EffectsTool(session)
            EditTool.Detail -> DetailTool(session)
            EditTool.Crop -> CropTool(session)
            EditTool.Lens -> LensTool(session)
        }
    }
}

@Composable
private fun Controls(content: @Composable () -> Unit) {
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(vertical = 6.dp)) { content() }
}

@Composable
private fun Buttons(content: @Composable RowScope.() -> Unit) {
    Row(
        Modifier.fillMaxWidth().systemGestureExclusion().horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically, content = content,
    )
}

/** A slider for one number of the settings. It goes back to what the photo had before any edits. */
@Composable
private fun Setting(
    session: EditSession, label: String, get: (EditSettings) -> Float, set: EditSettings.(Float) -> EditSettings,
    scale: SliderScale = SliderScale.BOTH_WAYS, step: Float = 1f, colors: List<Color>? = null, text: (Float) -> String = if (scale === SliderScale.UP) ::plain else ::signed,
) {
    val untouched = session.scene?.defaults ?: return
    EditSlider(
        label, get(session.settings), onChange = { session.change(session.settings.set(it), finished = false) }, onDone = session::finish,
        scale = scale, default = get(untouched), step = step, colors = colors, text = text,
    )
}

@Composable
private fun Presets(session: EditSession) {
    val untouched = session.scene?.defaults ?: return
    val now = session.settings
    // presets leave these alone, so their pictures are only out of date when one of these changes
    LaunchedEffect(now.exposure, now.temperature, now.tint, now.turns, now.flipped, now.angle, now.crop) { session.drawPresets() }
    val reach = with(LocalDensity.current) { 60.dp.toPx() }
    LazyRow(
        Modifier.fillMaxSize().systemGestureExclusion { Rect(0f, it.size.height / 2 - reach, it.size.width.toFloat(), it.size.height / 2 + reach) },
        contentPadding = PaddingValues(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically,
    ) {
        items(Preset.ALL, key = { it.name }) { preset ->
            val on = remember(now, untouched) { preset.on(now, untouched) == now }
            Column(
                Modifier.width(96.dp).semantics(mergeDescendants = true) { selected = on }.clickable { session.change(preset.on(session.settings, untouched)) },
                horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Box(
                    Modifier
                        .size(96.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(StudioTile)
                        .border(if (on) 2.dp else 1.dp, if (on) StudioAccent else StudioBorder, RoundedCornerShape(10.dp)),
                ) {
                    session.presetPictures[preset.name]?.let { Image(it, contentDescription = null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop) }
                }
                Text(preset.name, color = if (on) StudioAccent else StudioText, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center)
            }
        }
    }
}

@Composable
private fun LightTool(session: EditSession) = Controls {
    Buttons { EditChip("Auto", false, session::autoLight, icon = Icons.Filled.AutoAwesome) }
    Setting(session, "Exposure", { it.exposure }, { copy(exposure = it) }, SliderScale.even(-5f, 5f), 0.05f, text = { if (abs(it) < 0.005f) "0.00" else "%+.2f".format(it) })
    Setting(session, "Contrast", { it.contrast }, { copy(contrast = it) })
    Setting(session, "Highlights", { it.highlights }, { copy(highlights = it) })
    Setting(session, "Shadows", { it.shadows }, { copy(shadows = it) })
    Setting(session, "Whites", { it.whites }, { copy(whites = it) })
    Setting(session, "Blacks", { it.blacks }, { copy(blacks = it) })
}

private val CHANNELS = listOf("All" to Color(0xFFE6EAF0), "Red" to Color(0xFFFF6B61), "Green" to Color(0xFF55D27A), "Blue" to Color(0xFF6A9BFF))

@Composable
private fun CurveTool(session: EditSession) {
    var channel by rememberSaveable { mutableIntStateOf(0) }
    val curves = session.settings.curves
    val points = listOf(curves.all, curves.red, curves.green, curves.blue)[channel]
    fun with(points: List<CurvePoint>) = session.settings.let { now ->
        now.copy(
            curves = when (channel) {
                0 -> now.curves.copy(all = points)
                1 -> now.curves.copy(red = points)
                2 -> now.curves.copy(green = points)
                else -> now.curves.copy(blue = points)
            },
        )
    }
    // the right end of the curve has to be pulled too, so it stays away from the edge of the screen, where the phone's own swipe begins
    Row(Modifier.fillMaxSize().padding(start = 16.dp, end = 32.dp, top = 6.dp, bottom = 6.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Column(Modifier.width(76.dp).fillMaxHeight().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            CHANNELS.forEachIndexed { i, (name, _) -> EditChip(name, channel == i, { channel = i }, Modifier.fillMaxWidth()) }
            if (points.isNotEmpty()) EditChip("Reset", false, { session.change(with(emptyList())) }, Modifier.fillMaxWidth())
        }
        CurveBox(
            points, CHANNELS[channel].second, session.histogram, onChange = { session.change(with(it), finished = false) }, onDone = session::finish,
            modifier = Modifier.weight(1f).fillMaxHeight(),
        )
    }
}

/** The usual kinds of light, with their color in kelvin and their tint. */
private val LIGHTS = listOf(
    "Daylight" to Light(5500.0, 10.0), "Cloudy" to Light(6500.0, 10.0), "Shade" to Light(7500.0, 10.0),
    "Tungsten" to Light(2850.0, 0.0), "Fluorescent" to Light(3800.0, 21.0), "Flash" to Light(5500.0, 0.0),
)

/** The gradients say what a slider does to the photo: to the right it gets warmer, or more magenta. */
private val WARMTH = listOf(Color(0xFF3D7BE0), Color(0xFF8FA3B8), Color(0xFFE8B34A))
private val TINT = listOf(Color(0xFF4CAF63), Color(0xFF9AA3B2), Color(0xFFC862B4))

@Composable
private fun ColorTool(session: EditSession, picking: Boolean, onPicking: (Boolean) -> Unit) = Controls {
    val scene = session.scene ?: return@Controls
    val now = session.settings
    Buttons {
        val shot = now.temperature == null && now.tint == null
        EditChip("As shot", shot, { session.useLight(null) })
        EditChip("Auto", false, session::autoColor, icon = Icons.Filled.AutoAwesome)
        EditChip("Pick gray", picking, { onPicking(!picking) }, icon = Icons.Filled.Colorize)
        if (scene.isRaw) for ((name, light) in LIGHTS) {
            EditChip(name, now.temperature == light.temperature.toFloat() && now.tint == light.tint.toFloat(), { session.useLight(light) })
        }
    }
    val light = scene.lightOf(now)
    if (scene.isRaw) {
        EditSlider(
            "Temperature", light.temperature.toFloat(),
            onChange = { session.change(session.settings.copy(temperature = it.takeIf { t -> t != scene.light.temperature.toFloat() }), finished = false) },
            onDone = session::finish, scale = KELVIN, default = scene.light.temperature.toFloat(), step = 50f, colors = WARMTH, text = { "${plain(it)} K" },
        )
    } else {
        // The light of a finished picture is not known. It can only be shifted, in steps that look even.
        val home = 1e6 / scene.light.temperature
        EditSlider(
            "Temperature", if (now.temperature == null) 0f else ((home - 1e6 / light.temperature) / SHIFT).toFloat(),
            onChange = { session.change(session.settings.copy(temperature = if (it == 0f) null else (1e6 / (home - it * SHIFT)).toFloat()), finished = false) },
            onDone = session::finish, colors = WARMTH,
        )
    }
    val mostTint = if (scene.isRaw) 150f else 100f
    EditSlider(
        "Tint", if (now.tint == null && !scene.isRaw) 0f else light.tint.toFloat(),
        onChange = { session.change(session.settings.copy(tint = it.takeIf { t -> t != if (scene.isRaw) scene.light.tint.toFloat() else 0f }), finished = false) },
        onDone = session::finish, scale = SliderScale.even(-mostTint, mostTint), default = if (scene.isRaw) scene.light.tint.toFloat() else 0f, colors = TINT,
    )
    if (!now.monochrome) {
        Setting(session, "Vibrance", { it.vibrance }, { copy(vibrance = it) })
        Setting(session, "Saturation", { it.saturation }, { copy(saturation = it) })
    }
    Buttons { EditChip("Black & white", now.monochrome, { session.change(session.settings.copy(monochrome = !now.monochrome)) }) }
}

private val KELVIN = SliderScale.byFactor(2000f, 15000f)

/** Mireds per step of the temperature slider of a finished picture. */
private const val SHIFT = 0.85

private val COLOR_NAMES = listOf("Red", "Orange", "Yellow", "Green", "Aqua", "Blue", "Purple", "Magenta")

@Composable
private fun MixerTool(session: EditSession) = Controls {
    var color by rememberSaveable { mutableIntStateOf(0) }
    val now = session.settings
    Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp), horizontalArrangement = Arrangement.SpaceBetween) {
        COLOR_NAMES.forEachIndexed { i, name ->
            val changed = if (now.monochrome) now.greys[i] != 0f else now.mixer[i] != ColorMix()
            Column(
                Modifier.weight(1f).semantics(mergeDescendants = true) { contentDescription = name; selected = i == color }.clip(RoundedCornerShape(8.dp)).clickable { color = i }.padding(vertical = 4.dp),
                horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Box(
                    Modifier
                        .size(28.dp)
                        .border(2.dp, if (i == color) Color.White else Color.Transparent, CircleShape)
                        .padding(4.dp)
                        .background(hueColor(LIGHTNESS[i], 0.16f, Tables.HUES_OF_COLORS[i]), CircleShape),
                )
                Box(Modifier.size(4.dp).background(if (changed) StudioAccent else Color.Transparent, CircleShape))
            }
        }
    }
    val hue = Tables.HUES_OF_COLORS[color]
    fun shade(lightness: Float, strength: Float, turn: Float = 0f) = hueColor(lightness, strength, hue + turn)
    if (now.monochrome) {
        Setting(
            session, "${COLOR_NAMES[color]} becomes", { it.greys[color] }, { v -> copy(greys = greys.mapIndexed { i, g -> if (i == color) v else g }) },
            colors = listOf(Color(0xFF2A2A2A), Color(0xFF8A8A8A), Color(0xFFEDEDED)),
        )
    } else {
        fun EditSettings.mixed(change: ColorMix.() -> ColorMix) = copy(mixer = mixer.mapIndexed { i, m -> if (i == color) m.change() else m })
        Setting(session, "Hue", { it.mixer[color].hue }, { v -> mixed { copy(hue = v) } }, colors = listOf(shade(0.7f, 0.15f, -30f), shade(0.7f, 0.15f), shade(0.7f, 0.15f, 30f)))
        Setting(session, "Saturation", { it.mixer[color].saturation }, { v -> mixed { copy(saturation = v) } }, colors = listOf(shade(0.65f, 0f), shade(0.65f, 0.09f), shade(0.65f, 0.18f)))
        Setting(session, "Luminance", { it.mixer[color].luminance }, { v -> mixed { copy(luminance = v) } }, colors = listOf(shade(0.3f, 0.09f), shade(0.62f, 0.14f), shade(0.9f, 0.07f)))
    }
}

/** How light each color of the mixer looks best on its button. */
private val LIGHTNESS = floatArrayOf(0.62f, 0.72f, 0.85f, 0.72f, 0.75f, 0.58f, 0.58f, 0.62f)

@Composable
private fun GradingTool(session: EditSession) = Controls {
    var part by rememberSaveable { mutableIntStateOf(1) }
    val now = session.settings
    fun EditSettings.graded(part: Int, tone: Tone) = when (part) { 0 -> copy(gradeShadows = tone); 1 -> copy(gradeMidtones = tone); else -> copy(gradeHighlights = tone) }
    fun EditSettings.tone(part: Int) = when (part) { 0 -> gradeShadows; 1 -> gradeMidtones; else -> gradeHighlights }
    // the handles of the outer wheels stay clear of the edges of the screen too
    Row(Modifier.fillMaxWidth().systemGestureExclusion().padding(horizontal = 24.dp, vertical = 4.dp)) {
        listOf("Shadows", "Midtones", "Highlights").forEachIndexed { i, name ->
            ToneWheel(
                name, now.tone(i), selected = part == i, onSelect = { part = i }, onChange = { session.change(session.settings.graded(i, it), finished = false) }, onDone = session::finish,
                modifier = Modifier.weight(1f),
            )
        }
    }
    Setting(session, listOf("Shadows", "Midtones", "Highlights")[part] + " luminance", { it.tone(part).luminance }, { v -> graded(part, tone(part).copy(luminance = v)) })
    Setting(session, "Balance", { it.gradeBalance }, { copy(gradeBalance = it) })
}

@Composable
private fun EffectsTool(session: EditSession) = Controls {
    Setting(session, "Texture", { it.texture }, { copy(texture = it) })
    Setting(session, "Clarity", { it.clarity }, { copy(clarity = it) })
    Setting(session, "Dehaze", { it.dehaze }, { copy(dehaze = it) })
    Setting(session, "Vignette", { it.vignette }, { copy(vignette = it) })
    if (session.settings.vignette != 0f) {
        Setting(session, "Vignette midpoint", { it.vignetteMidpoint }, { copy(vignetteMidpoint = it) }, SliderScale.UP)
        Setting(session, "Vignette feather", { it.vignetteFeather }, { copy(vignetteFeather = it) }, SliderScale.UP)
    }
    Setting(session, "Grain", { it.grain }, { copy(grain = it) }, SliderScale.UP)
    if (session.settings.grain != 0f) Setting(session, "Grain size", { it.grainSize }, { copy(grainSize = it) }, SliderScale.UP)
}

@Composable
private fun DetailTool(session: EditSession) = Controls {
    Text(
        "Double-tap the photo to see this at full size.", color = StudioMuted, fontSize = 12.sp, modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
    )
    Setting(session, "Sharpening", { it.sharpening }, { copy(sharpening = it) }, SliderScale.UP)
    if (session.settings.sharpening != 0f) {
        Setting(session, "Sharpening radius", { it.sharpenRadius }, { copy(sharpenRadius = it) }, SliderScale.even(0.5f, 3f), 0.1f, text = { "%.1f".format(it) })
        Setting(session, "Sharpening mask", { it.sharpenMasking }, { copy(sharpenMasking = it) }, SliderScale.UP)
    }
    Setting(session, "Noise reduction", { it.noise }, { copy(noise = it) }, SliderScale.UP)
    Setting(session, "Color noise reduction", { it.colorNoise }, { copy(colorNoise = it) }, SliderScale.UP)
}

@Composable
private fun CropTool(session: EditSession) = Controls {
    val framing = session.framing() ?: return@Controls
    val now = session.settings
    Buttons {
        EditChip("Turn", false, session::turn, icon = Icons.Filled.Rotate90DegreesCw)
        EditChip("Mirror", false, session::mirror, icon = Icons.Filled.Flip)
        if (now.crop != null || now.angle != 0f || now.turns != 0 || now.flipped || session.ratio != null) EditChip("Reset", false, session::resetFrame, icon = Icons.Filled.RestartAlt)
    }
    Buttons {
        val whole = framing.uprightWidth.toFloat() / framing.uprightHeight
        val ratio = session.ratio
        fun isNow(shape: Float) = ratio != null && abs(ratio - shape) < 0.001f
        EditChip("Free", ratio == null, { session.shape(null) })
        EditChip("Original", isNow(whole), { session.shape(whole) })
        // a second touch turns the shape on its side
        val wide = whole >= 1
        for ((name, shape) in CROP_SHAPES) {
            val side = 1 / shape
            val (first, second) = if (wide) shape to side else side to shape
            val turned = name.split(":").let { (a, b) -> "$b:$a" }
            val label = if (isNow(shape)) name else if (isNow(side)) turned else if (wide) name else turned
            EditChip(label, isNow(first) || isNow(second), { session.shape(if (isNow(first)) second else first) })
        }
    }
    EditSlider(
        "Straighten", now.angle, onChange = { session.straighten(it) }, onDone = session::finish, scale = SliderScale.even(-45f, 45f), step = 0.1f, speed = 0.35f,
        text = { "%+.1f°".format((it * 10).roundToInt() / 10f).let { t -> if (t == "+0.0°" || t == "-0.0°") "0.0°" else t } },
    )
}

@Composable
private fun LensTool(session: EditSession) = Controls {
    Setting(session, "Distortion", { it.distortion }, { copy(distortion = it) })
    Setting(session, "Corner brightness", { it.corners }, { copy(corners = it) })
    Text(
        "Distortion straightens lines that a wide lens bends outward (+) or inward (−).", color = StudioMuted, fontSize = 12.sp,
        modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
    )
}
