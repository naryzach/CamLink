package com.naryzach.camlink.edit

import org.json.JSONArray
import org.json.JSONObject

/** A point on a tone curve: what goes in and what comes out, both from 0 to 1. */
data class CurvePoint(val x: Float, val y: Float)

/** A tone curve for all colors together, and one for each. A curve without points changes nothing. */
data class ToneCurves(
    val all: List<CurvePoint> = emptyList(),
    val red: List<CurvePoint> = emptyList(),
    val green: List<CurvePoint> = emptyList(),
    val blue: List<CurvePoint> = emptyList(),
)

/** Changes to one of the eight colors of the mixer, each from -100 to 100. */
data class ColorMix(val hue: Float = 0f, val saturation: Float = 0f, val luminance: Float = 0f)

/** A tint for part of the brightness range: a hue in degrees, how strong (0 to 100), and lighter or darker (-100 to 100). */
data class Tone(val hue: Float = 0f, val strength: Float = 0f, val luminance: Float = 0f)

/**
 * The part of the photo to keep, in a frame that has its middle in the middle of the photo and is level with the finished picture. The unit is
 * the photo's longer side.
 */
data class Crop(val left: Float, val top: Float, val right: Float, val bottom: Float) {
    val width: Float get() = right - left
    val height: Float get() = bottom - top
}

/** Everything the editor can change. The sliders go from -100 to 100 or from 0 to 100, and the defaults change nothing. */
data class EditSettings(
    /** In stops. */
    val exposure: Float = 0f,
    val contrast: Float = 0f,
    val highlights: Float = 0f,
    val shadows: Float = 0f,
    val whites: Float = 0f,
    val blacks: Float = 0f,
    val curves: ToneCurves = ToneCurves(),

    /** The color of the light in kelvin, and its tint. Null is how the photo was taken. */
    val temperature: Float? = null,
    val tint: Float? = null,
    val vibrance: Float = 0f,
    val saturation: Float = 0f,
    val mixer: List<ColorMix> = List(COLORS) { ColorMix() },
    val monochrome: Boolean = false,
    /** How light each of the eight colors becomes in black and white. */
    val greys: List<Float> = List(COLORS) { 0f },
    val gradeShadows: Tone = Tone(),
    val gradeMidtones: Tone = Tone(),
    val gradeHighlights: Tone = Tone(),
    val gradeBalance: Float = 0f,

    val texture: Float = 0f,
    val clarity: Float = 0f,
    val dehaze: Float = 0f,
    val vignette: Float = 0f,
    val vignetteMidpoint: Float = 50f,
    val vignetteFeather: Float = 50f,
    val grain: Float = 0f,
    val grainSize: Float = 25f,

    val sharpening: Float = 0f,
    val sharpenRadius: Float = 1f,
    val sharpenMasking: Float = 0f,
    val noise: Float = 0f,
    val colorNoise: Float = 0f,

    /** Quarter turns to the right, after the photo has been put the way the camera was held. */
    val turns: Int = 0,
    val flipped: Boolean = false,
    /** Degrees to the right, -45 to 45. */
    val angle: Float = 0f,
    val crop: Crop? = null,
    /** Corrections for the lens: straighter lines and brighter corners. */
    val distortion: Float = 0f,
    val corners: Float = 0f,
) {
    /** The same with the framing of [other]: what stays when a look is replaced. */
    fun withFramingOf(other: EditSettings) = copy(
        turns = other.turns, flipped = other.flipped, angle = other.angle, crop = other.crop, distortion = other.distortion, corners = other.corners,
    )

    fun toJson(): JSONObject {
        val json = JSONObject().put("version", VERSION)
        val plain = EditSettings()
        for ((name, get) in NUMBERS) if (get(this) != get(plain)) json.put(name, get(this).toDouble())
        temperature?.let { json.put("temperature", it.toDouble()) }
        tint?.let { json.put("tint", it.toDouble()) }
        for ((name, points) in listOf("curve" to curves.all, "curveRed" to curves.red, "curveGreen" to curves.green, "curveBlue" to curves.blue)) {
            if (points.isNotEmpty()) json.put(name, array(points.flatMap { listOf(it.x, it.y) }))
        }
        if (mixer != plain.mixer) json.put("mixer", array(mixer.flatMap { listOf(it.hue, it.saturation, it.luminance) }))
        if (monochrome) json.put("monochrome", true)
        if (greys != plain.greys) json.put("greys", array(greys))
        for ((name, tone) in listOf("gradeShadows" to gradeShadows, "gradeMidtones" to gradeMidtones, "gradeHighlights" to gradeHighlights)) {
            if (tone != Tone()) json.put(name, array(listOf(tone.hue, tone.strength, tone.luminance)))
        }
        if (turns != 0) json.put("turns", turns)
        if (flipped) json.put("flipped", true)
        crop?.let { json.put("crop", array(listOf(it.left, it.top, it.right, it.bottom))) }
        return json
    }

    companion object {
        /** The colors of the mixer, in order. */
        const val COLORS = 8
        private const val VERSION = 1

        private val NUMBERS: List<Pair<String, (EditSettings) -> Float>> = listOf(
            "exposure" to { it.exposure }, "contrast" to { it.contrast }, "highlights" to { it.highlights }, "shadows" to { it.shadows },
            "whites" to { it.whites }, "blacks" to { it.blacks }, "vibrance" to { it.vibrance }, "saturation" to { it.saturation },
            "gradeBalance" to { it.gradeBalance }, "texture" to { it.texture }, "clarity" to { it.clarity }, "dehaze" to { it.dehaze },
            "vignette" to { it.vignette }, "vignetteMidpoint" to { it.vignetteMidpoint }, "vignetteFeather" to { it.vignetteFeather },
            "grain" to { it.grain }, "grainSize" to { it.grainSize }, "sharpening" to { it.sharpening }, "sharpenRadius" to { it.sharpenRadius },
            "sharpenMasking" to { it.sharpenMasking }, "noise" to { it.noise }, "colorNoise" to { it.colorNoise }, "angle" to { it.angle },
            "distortion" to { it.distortion }, "corners" to { it.corners },
        )

        private fun array(values: List<Float>) = JSONArray().also { a -> values.forEach { a.put(it.toDouble()) } }

        /** Reads what [toJson] wrote. Anything missing, or from a newer version of the app, is left as it is in an unedited photo. */
        fun fromJson(json: JSONObject): EditSettings {
            fun number(name: String, default: Float, least: Float, most: Float): Float {
                val v = json.optDouble(name, default.toDouble())
                return if (v.isNaN()) default else v.toFloat().coerceIn(least, most)
            }
            fun slider(name: String, default: Float = 0f) = number(name, default, -100f, 100f)
            fun part(name: String, default: Float = 0f) = number(name, default, 0f, 100f)
            fun numbers(name: String): List<Float>? = json.optJSONArray(name)?.let { a -> List(a.length()) { a.optDouble(it, 0.0).toFloat().let { v -> if (v.isFinite()) v else 0f } } }
            fun curve(name: String): List<CurvePoint> = numbers(name).orEmpty().chunked(2).filter { it.size == 2 }
                .map { CurvePoint(it[0].coerceIn(0f, 1f), it[1].coerceIn(0f, 1f)) }.distinctBy { it.x }.sortedBy { it.x }.takeIf { it.size >= 2 }.orEmpty()
            fun tone(name: String): Tone = numbers(name)?.takeIf { it.size == 3 }
                ?.let { Tone(it[0].coerceIn(0f, 360f), it[1].coerceIn(0f, 100f), it[2].coerceIn(-100f, 100f)) } ?: Tone()
            return EditSettings(
                exposure = number("exposure", 0f, -5f, 5f),
                contrast = slider("contrast"), highlights = slider("highlights"), shadows = slider("shadows"), whites = slider("whites"), blacks = slider("blacks"),
                curves = ToneCurves(curve("curve"), curve("curveRed"), curve("curveGreen"), curve("curveBlue")),
                temperature = if (json.has("temperature")) number("temperature", 6500f, 2000f, 15000f) else null,
                tint = if (json.has("tint")) number("tint", 0f, -150f, 150f) else null,
                vibrance = slider("vibrance"), saturation = slider("saturation"),
                mixer = numbers("mixer")?.takeIf { it.size == 3 * COLORS }?.map { it.coerceIn(-100f, 100f) }?.chunked(3)?.map { ColorMix(it[0], it[1], it[2]) } ?: List(COLORS) { ColorMix() },
                monochrome = json.optBoolean("monochrome", false),
                greys = numbers("greys")?.takeIf { it.size == COLORS }?.map { it.coerceIn(-100f, 100f) } ?: List(COLORS) { 0f },
                gradeShadows = tone("gradeShadows"), gradeMidtones = tone("gradeMidtones"), gradeHighlights = tone("gradeHighlights"), gradeBalance = slider("gradeBalance"),
                texture = slider("texture"), clarity = slider("clarity"), dehaze = slider("dehaze"),
                vignette = slider("vignette"), vignetteMidpoint = part("vignetteMidpoint", 50f), vignetteFeather = part("vignetteFeather", 50f),
                grain = part("grain"), grainSize = part("grainSize", 25f),
                sharpening = part("sharpening"), sharpenRadius = number("sharpenRadius", 1f, 0.5f, 3f), sharpenMasking = part("sharpenMasking"),
                noise = part("noise"), colorNoise = part("colorNoise"),
                turns = json.optInt("turns", 0).mod(4), flipped = json.optBoolean("flipped", false), angle = number("angle", 0f, -45f, 45f),
                crop = numbers("crop")?.takeIf { it.size == 4 && it.all { v -> v in -1.5f..1.5f } && it[2] - it[0] > 0.01f && it[3] - it[1] > 0.01f }
                    ?.let { Crop(it[0], it[1], it[2], it[3]) },
                distortion = slider("distortion"), corners = slider("corners"),
            )
        }
    }
}
