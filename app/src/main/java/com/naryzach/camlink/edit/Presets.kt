package com.naryzach.camlink.edit

/** A look to start from. */
class Preset(val name: String, private val change: EditSettings.() -> EditSettings) {
    /** The look on top of the untouched photo. How the photo is cropped, its light and its own corrections stay. */
    fun on(now: EditSettings, defaults: EditSettings): EditSettings = defaults.copy(
        exposure = now.exposure, temperature = now.temperature, tint = now.tint,
        sharpening = now.sharpening, sharpenRadius = now.sharpenRadius, sharpenMasking = now.sharpenMasking, noise = now.noise, colorNoise = now.colorNoise,
    ).withFramingOf(now).change()

    companion object {
        private fun mixer(vararg changes: Pair<Int, ColorMix>) = List(EditSettings.COLORS) { i -> changes.firstOrNull { it.first == i }?.second ?: ColorMix() }

        private const val RED = 0
        private const val ORANGE = 1
        private const val YELLOW = 2
        private const val GREEN = 3
        private const val AQUA = 4
        private const val BLUE = 5

        val ALL = listOf(
            Preset("Original") { this },
            Preset("Vivid") { copy(contrast = 15f, vibrance = 40f, saturation = 8f, clarity = 10f) },
            Preset("Landscape") {
                copy(
                    contrast = 8f, highlights = -45f, shadows = 30f, whites = 10f, blacks = -10f, clarity = 18f, dehaze = 12f, vibrance = 30f,
                    mixer = mixer(GREEN to ColorMix(hue = 8f, saturation = -6f), BLUE to ColorMix(saturation = 12f, luminance = -14f)),
                )
            },
            Preset("Portrait") {
                copy(
                    contrast = -6f, highlights = -20f, shadows = 18f, clarity = -8f, texture = -14f, vibrance = 10f,
                    mixer = mixer(RED to ColorMix(saturation = -6f), ORANGE to ColorMix(saturation = -8f, luminance = 12f)),
                )
            },
            Preset("Punch") { copy(contrast = 35f, blacks = -15f, whites = 12f, clarity = 25f, vibrance = 15f) },
            Preset("Action") { copy(contrast = 18f, highlights = -25f, shadows = 15f, clarity = 30f, texture = 20f, vibrance = 28f, dehaze = 8f) },
            Preset("Film") {
                copy(
                    contrast = -8f, curves = ToneCurves(all = listOf(CurvePoint(0f, 0.075f), CurvePoint(0.25f, 0.24f), CurvePoint(0.75f, 0.77f), CurvePoint(1f, 0.955f))),
                    saturation = -10f, gradeShadows = Tone(hue = 215f, strength = 14f), gradeHighlights = Tone(hue = 80f, strength = 16f), grain = 22f, grainSize = 30f,
                )
            },
            Preset("Golden") { copy(contrast = 6f, highlights = -20f, vibrance = 15f, gradeMidtones = Tone(hue = 70f, strength = 18f), gradeHighlights = Tone(hue = 82f, strength = 26f)) },
            Preset("Teal & orange") {
                copy(
                    contrast = 14f, vibrance = 12f, gradeShadows = Tone(hue = 215f, strength = 30f), gradeHighlights = Tone(hue = 62f, strength = 20f),
                    mixer = mixer(BLUE to ColorMix(hue = -25f), AQUA to ColorMix(hue = 10f), YELLOW to ColorMix(hue = -15f)),
                )
            },
            Preset("Faded") {
                copy(
                    contrast = -18f, saturation = -28f, highlights = -10f,
                    curves = ToneCurves(all = listOf(CurvePoint(0f, 0.12f), CurvePoint(0.3f, 0.32f), CurvePoint(1f, 0.93f))),
                )
            },
            Preset("Black & white") { copy(monochrome = true, contrast = 12f, clarity = 8f) },
            Preset("Dramatic B&W") {
                copy(
                    monochrome = true, contrast = 38f, clarity = 30f, blacks = -12f, whites = 12f, dehaze = 10f, vignette = -18f, grain = 12f,
                    greys = List(EditSettings.COLORS) { when (it) { RED -> 10f; ORANGE -> 12f; AQUA -> -25f; BLUE -> -45f; else -> 0f } },
                )
            },
        )
    }
}
