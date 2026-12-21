package io.giktek.smile.gl

import kotlin.math.pow

/**
 * Builds the global tone transfer function as a 1-D lookup table.
 *
 * All of the image science lives here, on the CPU, where it is testable — the
 * shader just does three texture fetches. That is far cheaper than evaluating
 * pow() per pixel on a bandwidth-bound Mali, and it mirrors exactly what the
 * hardware TONEMAP_CONTRAST_CURVE does, so this curve can later be handed to the
 * ISP for free on devices that honour it (the KM5 does).
 *
 * Per-channel entries exist so white-balance correction can ride the same LUT.
 *
 * Design constraints, from the research:
 *  - Preserve the toe. The previous placeholder scaled contrast about 0.5 in
 *    DISPLAY space, which crushed everything below ~6% input to pure black.
 *  - Roll highlights off smoothly rather than clipping; a plateau in the brights
 *    is the "flat, unrealistic spots" artifact labs penalise.
 *  - Keep a global contrast floor so per-region work later doesn't read as
 *    washed out.
 */
object ToneCurve {

        data class Shape(
        /**
         * Exposure in stops, applied in linear light before the curve. Set per scene
         * by the auto-key estimate, not by presets.
         */
        val exposureEv: Float = 0.0f,
        /**
         * Linear black level, subtracted before the curve. Budget lenses flare, so the
         * darkest pixels of a scene sit well above zero; without this the exposure
         * lift turns them into the milky grey blacks of a cheap photo.
         */
        val blackPoint: Float = 0.0f,
        /** Curve contrast. >1 steepens midtones; the toe stays finite. */
        // v3 calibration (tools/sim/look_v3.py): a real S-curve. iPhone luma spread
        // measures 60-68; v2 at 1.20 sat at ~51 and read flat.
        // Dec 21 2026, second pass: 1.25. The first pass (1.38) crushed dark
        // clothing to black on a real indoor shot; tuned with tools/rig against an
        // iPhone-style rendering of the same bedroom (dark clothes 42/255, walls
        // ~210, p1 7, p99 239), together with the scene white point and the
        // gentler black level in WhiteBalance.
        // Pass 3 (Dec 21, after the second device test): 1.18, a gentle S. Passes
        // 1 and 2 were tuned on simulated input and did not survive real frames.
        val contrast: Float = 1.18f,
        /** Shoulder strength. <1 lengthens the highlight roll-off. */
        val shoulder: Float = 0.86f,
        /**
         * Where linear mid grey (0.18) lands.
         *
         * 0.205 was a timid ~14% lift. The reference pair showed an iPhone rendering
         * the same scene with midtones 65% brighter than the stock camera while
         * clipping 21x less. Paired with the -0.9 EV capture bias, this opens the
         * midtones hard; the shoulder still protects the highlights we bought.
         */
        // Re-tuned with exposure now set per scene: midOut no longer has to fake
        // brightness for dim frames, so it sits where it looks right in daylight.
        val midOut: Float = 0.225f,
        /** Per-channel gain for white balance, in linear light. */
        val gainR: Float = 1f,
        val gainG: Float = 1f,
        val gainB: Float = 1f,
        /**
         * Linear value (after exposure) that maps to display white; 0 = the brightest
         * possible capture value (2^exposureEv). Set per scene from the frame's own
         * highlights, so a scene whose brightest surface is a white wall renders it
         * near white rather than dull grey, while a lamp in frame still rolls off.
         */
        val white: Float = 0f,
    ) {
        companion object {
            val NEUTRAL = Shape(exposureEv = 0f, contrast = 1f, shoulder = 1f, midOut = 0.18f)
            /**
             * The house rendering leans YELLOW, measured off the user's reference
             * pair: the iPhone renders the laptop's silver palm rest at R/B 1.04 and
             * hue 62 deg (R = G > B), where the Tecno renders it 0.96 - slightly blue.
             * That is blue pulled down, not red pushed up, which is why it reads
             * sunny rather than orange.
             */
            // Blue 0.91 -> 0.95: on device the walls of an indoor shot came out
            // cream-yellow (R/B 1.32, G/B 1.17) against the reference's 1.20 / 1.11.
            // Pass 3: no built-in yellow lean at all. On device the walls of a lamp-lit
            // room came out R/B 1.36, G/B 1.23 and even the black-and-white carpet
            // read yellow; the HAL's own white balance already carries the room's
            // warmth, so the baseline adds none.
            val BASELINE = Shape(gainR = 1.0f, gainG = 1.0f, gainB = 1.0f)
        }
    }

    private const val MID_IN = 0.18

    // sRGB transfer, exact rather than a 2.2 approximation: the discrepancy lives
    // precisely in the deep shadows this curve exists to protect.
    private fun srgbToLinear(c: Double) =
        if (c <= 0.04045) c / 12.92 else ((c + 0.055) / 1.055).pow(2.4)

    private fun linearToSrgb(c: Double) =
        if (c <= 0.0031308) c * 12.92 else 1.055 * c.pow(1.0 / 2.4) - 0.055

    /**
     * Lottes-style filmic curve, anchored so MID_IN maps exactly to midOut and
     * [white] maps to 1. Anchoring matters: without it the curve drags midtones
     * around whenever contrast changes, and exposure stops being predictable.
     *
     * The white point follows the exposure push. Anchored at 1.0, a +1.5 EV lift
     * clipped everything above 0.35 linear - 6% of an indoor frame went to pure
     * white. Anchored at 2^ev, the brightest captured value still lands at 1 and the
     * shoulder rolls the pushed highlights off instead.
     */
    private fun whiteFor(shape: Shape): Double {
        val full = 2.0.pow(shape.exposureEv.toDouble()).coerceAtLeast(1.0)
        return if (shape.white > 0f) shape.white.toDouble().coerceIn(0.45, full) else full
    }

    private fun coefficients(contrast: Double, shoulder: Double, midOut: Double, white: Double): Pair<Double, Double> {
        val ia = MID_IN.pow(contrast)
        val ida = MID_IN.pow(contrast * shoulder)
        val ha = white.pow(contrast)
        val hda = white.pow(contrast * shoulder)
        val denom = (hda - ida) * midOut
        val b = (-ia + ha * midOut) / denom
        val c = (hda * ia - ha * ida * midOut) / denom
        return b to c
    }

    /**
     * Shader coefficients (contrast, contrast*shoulder, b, c) for the filmic curve
     * the fragment shader evaluates on linear LUMINANCE. The curve used to be a
     * per-channel LUT; mapping each channel separately inflated shadow saturation
     * and shifted hue, so it now runs once on luminance and RGB follows by ratio.
     * Exposure, black point and white balance are separate uniforms.
     */
    fun film(shape: Shape): FloatArray {
        val (b, c) = coefficients(shape.contrast.toDouble(), shape.shoulder.toDouble(),
            shape.midOut.toDouble(), whiteFor(shape))
        return floatArrayOf(shape.contrast, shape.contrast * shape.shoulder, b.toFloat(), c.toFloat())
    }

    /** Evaluate in display space, for tests and for reporting the curve's shape. */
    fun evaluate(shape: Shape, display: Double): Double {
        val (b, c) = coefficients(shape.contrast.toDouble(), shape.shoulder.toDouble(),
            shape.midOut.toDouble(), whiteFor(shape))
        val black = shape.blackPoint.toDouble().coerceIn(0.0, 0.2)
        var x = ((srgbToLinear(display) - black) / (1.0 - black)).coerceAtLeast(0.0) *
            2.0.pow(shape.exposureEv.toDouble())
        x = x.coerceAtLeast(1e-6)
        val toned = x.pow(shape.contrast.toDouble()) /
            (x.pow(shape.contrast.toDouble() * shape.shoulder) * b + c)
        return linearToSrgb(toned.coerceIn(0.0, 1.0))
    }
}
