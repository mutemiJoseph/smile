package io.giktek.smile.ui

import io.giktek.smile.gl.SmileShader
import io.giktek.smile.gl.SmileShader.Rgb
import io.giktek.smile.gl.ToneCurve

/**
 * Looks the user can dial in, on top of the baseline rendering.
 *
 * Every preset is a *parameter set*, not separate code - they all run through the same
 * shader as the default, so they cost nothing at render time and the preview shows
 * exactly what the photo will be.
 *
 * The first set was too timid: several looks were the baseline with a nudge, and on a
 * phone screen they were hard to tell apart. Each look now has a distinct character
 * built from tools the baseline does not use - split toning, a matte fade, a
 * vignette, and for black-and-white a channel mix - so the wheel reads as genuinely
 * different choices rather than seven shades of the same photo.
 */
data class Preset(
    val name: String,
    val params: SmileShader.Params,
    /** One line under the name at the wheel's apex, as focal length sits under zoom. */
    val tagline: String = "",
) {
    companion object {
        private val base = ToneCurve.Shape.BASELINE
        private val P = SmileShader.Params.BASELINE

        val ALL: List<Preset> = listOf(
            Preset("Natural", P, "SUNNY STANDARD"),

            // More of everything that makes the baseline lively: contrast, colour that
            // carries into the highlights, and presence.
            Preset("Vivid", P.copy(
                // Measured on device the first cut was only +12% saturation over
                // Natural - indistinguishable on a phone screen.
                tone = base.copy(contrast = 1.62f, midOut = 0.27f),
                saturation = 1.40f, satShadow = 0.75f, satHigh = 1.10f, clarity = 0.55f,
            ), "RICH CONTRAST"),

            // Golden hour on demand: warm light, cream highlights, a breath of fade.
            Preset("Golden", P.copy(
                // First cut moved hue by 1 degree: the glow needs to live in the light.
                tone = base.copy(gainR = 1.10f, gainG = 1.03f, gainB = 0.76f, midOut = 0.285f),
                saturation = 1.16f, satHigh = 1.12f,
                shadowTint = Rgb(1.02f, 1.0f, 0.96f), highTint = Rgb(1.08f, 1.02f, 0.84f), fade = 0.03f,
            ), "WARM GLOW"),

            // The teal-and-orange grade: cool shadows, warm skin and highlights,
            // a lower-contrast, wide-latitude curve and a vignette to hold the eye in.
            Preset("Cinematic", P.copy(
                tone = base.copy(contrast = 1.18f, shoulder = 0.82f, midOut = 0.235f),
                saturation = 0.95f, clarity = 0.24f, ltmShadow = 0.65f, ltmHighlight = 0.28f,
                shadowTint = Rgb(0.90f, 1.0f, 1.10f), highTint = Rgb(1.07f, 1.0f, 0.90f),
                fade = 0.025f, vignette = 0.28f,
            ), "TEAL & ORANGE"),

            // Faded film: milky blacks, warm-green shadows, creamy highlights.
            Preset("Vintage", P.copy(
                tone = base.copy(contrast = 1.05f, midOut = 0.26f, gainR = 1.06f, gainB = 0.86f),
                saturation = 0.72f, clarity = 0.12f, ltmShadow = 0.75f,
                shadowTint = Rgb(1.0f, 1.04f, 0.94f), highTint = Rgb(1.05f, 1.02f, 0.92f),
                fade = 0.09f, vignette = 0.22f, grain = 0.030f, vibrance = 0f,
            ), "FADED FILM"),

            // Clean, cool and crisp: blue-leaning balance, extra presence.
            Preset("Cool", P.copy(
                tone = base.copy(gainR = 0.95f, gainB = 1.07f, contrast = 1.36f),
                saturation = 1.04f, clarity = 0.40f,
                highTint = Rgb(0.98f, 1.0f, 1.03f),
            ), "CRISP BLUE"),

            // Deep-contrast black and white. A red-filter mix darkens blue skies and
            // green foliage and lifts skin; a hard curve crushes the blacks; strong
            // clarity and a heavy vignette make it a print, not a desaturated photo.
            Preset("Noir", P.copy(
                tone = base.copy(contrast = 1.85f, shoulder = 0.80f, midOut = 0.22f),
                saturation = 0f, mono = Rgb(0.55f, 0.40f, 0.05f),
                clarity = 0.65f, ltmShadow = 0.25f, ltmHighlight = 0.45f, vignette = 0.42f,
                grain = 0.035f,
            ), "DEEP CONTRAST"),

            // Classic black and white: balanced luma mix, gentle curve, open shadows.
            Preset("Mono", P.copy(
                tone = base.copy(contrast = 1.22f, midOut = 0.26f),
                saturation = 0f, mono = Rgb.LUMA, clarity = 0.30f, ltmShadow = 0.6f, grain = 0.020f,
            ), "CLASSIC B&W"),
        )

        val DEFAULT = ALL.first()
    }
}

/**
 * Fine adjustment on top of a preset - the 2-D pad and its intensity slider.
 *
 * Mirrors Apple's control surface (Y = tone, X = colour, plus a strength slider)
 * because those are the two axes people actually reach for.
 */
data class Trim(
    /** -1 cool … +1 warm. */
    val colour: Float = 0f,
    /** -1 deeper and contrastier … +1 brighter and flatter. */
    val tone: Float = 0f,
    /** 0 = baseline rendering, 1 = the preset at full strength. */
    val intensity: Float = 1f,
) {
    val isNeutral get() = colour == 0f && tone == 0f && intensity == 1f
}

/** Applies a trim, and scales the preset's character by intensity. */
fun Preset.withTrim(t: Trim): SmileShader.Params {
    val base = SmileShader.Params.BASELINE
    val k = t.intensity.coerceIn(0f, 1f)
    fun lerp(a: Float, b: Float) = a + (b - a) * k
    val tone = params.tone
    return params.copy(
        tone = tone.copy(
            // Ranges big enough to see: the first pass moved contrast by 0.06 and
            // colour by 7%, which on a phone screen looked like the pad did nothing.
            contrast = lerp(base.tone.contrast, tone.contrast) - 0.22f * t.tone,
            midOut = lerp(base.tone.midOut, tone.midOut) + 0.05f * t.tone,
            gainR = lerp(base.tone.gainR, tone.gainR) * (1f + 0.12f * t.colour),
            gainG = lerp(base.tone.gainG, tone.gainG) * (1f + 0.02f * t.colour),
            gainB = lerp(base.tone.gainB, tone.gainB) * (1f - 0.14f * t.colour),
        ),
        // Monochrome stays monochrome at any intensity; interpolating toward the
        // baseline's saturation would quietly bring the colour back.
        saturation = if (params.saturation <= 0.001f) 0f else lerp(base.saturation, params.saturation),
        satShadow = lerp(base.satShadow, params.satShadow),
        satHigh = lerp(base.satHigh, params.satHigh),
        clarity = lerp(base.clarity, params.clarity),
        definition = lerp(base.definition, params.definition),
        vibrance = lerp(base.vibrance, params.vibrance),
        ltmShadow = lerp(base.ltmShadow, params.ltmShadow),
        ltmHighlight = lerp(base.ltmHighlight, params.ltmHighlight),
        shadowTint = base.shadowTint.lerp(params.shadowTint, k),
        highTint = base.highTint.lerp(params.highTint, k),
        fade = lerp(base.fade, params.fade),
        vignette = lerp(base.vignette, params.vignette),
        grain = lerp(base.grain, params.grain),
    )
}
