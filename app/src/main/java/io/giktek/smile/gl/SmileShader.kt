package io.giktek.smile.gl

/**
 * Single source of truth for the look.
 *
 * The live preview samples a GL_TEXTURE_EXTERNAL_OES texture; the full-resolution
 * still samples an ordinary sampler2D. Those are the *only* differences permitted
 * between the two paths — everything else is shared text, so preview and photo
 * cannot drift apart. That is what WYSIWYG means here, now that the two no longer
 * share one surface.
 *
 * The global tone transfer lives in a 1-D LUT built by [ToneCurve], so this shader
 * does three texture fetches rather than a dozen pow() calls per pixel. These GPUs
 * are bandwidth-bound rather than ALU-bound, but a tiny LUT stays in cache, and
 * keeping the maths on the CPU makes it testable.
 */
object SmileShader {

    const val VERTEX = """
        attribute vec2 aPos;
        attribute vec2 aTex;
        uniform mat4 uTexMatrix;
        varying vec2 vTex;   // camera texture coords (HAL transform applied)
        varying vec2 vUv;    // output-space coords, for the local tone map
        void main() {
            gl_Position = vec4(aPos, 0.0, 1.0);
            vTex = (uTexMatrix * vec4(aTex, 0.0, 1.0)).xy;
            vUv = aTex;
        }
    """

    data class Rgb(val r: Float, val g: Float, val b: Float) {
        fun lerp(o: Rgb, k: Float) = Rgb(r + (o.r - r) * k, g + (o.g - g) * k, b + (o.b - b) * k)
        companion object {
            val WHITE = Rgb(1f, 1f, 1f)
            val LUMA = Rgb(0.2126f, 0.7152f, 0.0722f)
        }
    }

    data class Params(
        val tone: ToneCurve.Shape = ToneCurve.Shape.BASELINE,
        /**
         * Midtone saturation. 1.0 keeps the HAL's own colour rendering in the mids;
         * at 1.22 the verdict was "too saturated". Shadows and highlights follow at fixed ratios
         * ([satShadow], [satHigh]), the iPhone's measured chroma-by-tone profile;
         * 0 is monochrome.
         */
        // 1.0 -> 1.12 (Dec 21): the iPhone-style reference renders wood, red check
        // and blue fabric far richer than this HAL; skin is protected by keeping
        // the extra in vibrance, which skips skin hues.
        // Pass 3: 1.04. Saturation x vibrance had multiplied the chroma of cream
        // walls by ~1.4 and turned the room yellow.
        val saturation: Float = 1.04f,
        /** Shadow saturation relative to the baseline: shadows stay near neutral. */
        val satShadow: Float = 0.70f,
        /**
         * Highlight saturation relative to the baseline. 1.0: bright areas KEEP their
         * colour. At 0.80 a sunlit cream wall went grey - the opposite of the iPhone,
         * which held it at saturation 0.36 where the Tecno gave 0.11.
         */
        val satHigh: Float = 1.0f,
        /**
         * Atmospheric dehaze, 0..1. Distant landscapes sit under a milky veil that
         * washes out contrast and colour (a wide hedge shot measured green saturation
         * 0.10 where a close-up of the same leaves reads 0.25+). A dark-channel veil
         * subtraction restores both. Gated per scene by [uHaze] so close-ups and dark
         * scenes, which have no veil, are left alone.
         */
        val dehaze: Float = 1.0f,
        /**
         * Extra saturation for green vegetation, the "glossy leaf" look. Narrow to the
         * green hue band so skin and sky are untouched.
         */
        val vegVibrance: Float = 0.6f,
        /** Monochrome channel mix, used when saturation is 0. Luma = classic B&W. */
        val mono: Rgb = Rgb.LUMA,
        /** Multiplicative tint in the shadows, for split toning. */
        val shadowTint: Rgb = Rgb.WHITE,
        /** Multiplicative tint in the highlights. */
        val highTint: Rgb = Rgb.WHITE,
        /** Black lift, 0..0.15: a matte, faded-film floor. */
        val fade: Float = 0f,
        /** Corner darkening, 0..0.5. */
        val vignette: Float = 0f,
        /** Film grain amplitude, 0..0.06; strongest in the mid-tones, like film. */
        val grain: Float = 0f,
        /**
         * Mid-frequency local contrast ("presence"). Distinct from sharpening:
         * it works at the guided filter's 1/8 scale, so it does not compound with
         * the vendor's high-frequency edge enhancement, which this HAL will not
         * let us switch off.
         */
        // Calibrated v3 (tools/sim/look_v3.py): with the S-curve doing more of the
        // work, less clarity is needed to match the iPhone's local contrast.
        // 0.20 -> 0.26 (Dec 2026 pass): with deeper blacks and multi-frame capture
        // the image can carry more depth without lifting noise; verified on the
        // floor and arm captures with tools/rig.
        val clarity: Float = 0.10f,
        /**
         * Fine sharpening on luma, gated by the noise floor so it lifts edges and
         * texture but not grain. The iPhone's crispness is mostly this, done well.
         */
        // 0.14 -> 0.32: one restrained unsharp at ~1 px, still gated by the
        // noise floor; full strength on merged stills only (detailScale).
        // Pass 3: 0.12. The HAL's own edge enhancement is back on (it is tuned for
        // this sensor), so ours is only a light finishing touch.
        val sharpen: Float = 0.12f,
        /**
         * Micro-contrast in the 1-3 px band: the iPhone's "definition". Strongest on
         * multi-frame stills, where the noise it would otherwise lift has been
         * averaged away; single frames and the viewfinder get a reduced share
         * (see GlPassthroughProcessor.detailScale).
         */
        val definition: Float = 0.15f,
        /**
         * Saturation for muted colours only, with skin and near-greys protected.
         * Rich colour without the orange-skin, clipped-red look of a flat boost.
         */
        val vibrance: Float = 0.12f,
        /**
         * Chroma noise reduction, 0..1. Safe to run strong: chroma acuity is low,
         * and coloured speckle is the most recognisable "cheap phone" artifact.
         */
        val chromaNr: Float = 0.85f,
        /**
         * Luma noise reduction, 0..1. Deliberately weak, and weighted toward dark
         * regions where noise actually lives. Luma grain reads as texture; smoothing
         * it away is the watercolour failure every generation gets criticised for.
         */
        val lumaNr: Float = 1.0f,
        /** Local tone map strength, 0 disables it. */
        val ltmStrength: Float = 0.48f,
        /**
         * How hard dark regions are lifted. Lower than before because the auto-key
         * now lifts the whole scene; stacking a strong local lift on top of it
         * flattened shadows into grey.
         */
        // 0.45 -> 0.28: the stronger lift greyed dark clothing, hair and shoes into
        // a milky veil. The iPhone keeps real blacks and lifts faces, not everything.
        // Second pass: 0.65. Dark clothes, furniture and corners are lifted to
        // where the reference shows them (detail visible, still dark); the black
        // level, not the local lift, keeps blacks black.
        // Pass 3: 0.30. At 0.65 dark jackets were lifted to 72/255 on device and
        // their noise and texture turned into grey, blotchy patches.
        val ltmShadow: Float = 0.30f,
        /**
         * How hard bright regions are pulled down. Deliberately much weaker than
         * the shadow lift: measured at 0.30 this compressed p95 by 24 levels and
         * p99 by 29, which is the "flat, unrealistic-looking spots in the brightest
         * parts" artifact labs penalise. Highlights want roll-off, not flattening.
         */
        val ltmHighlight: Float = 0.40f,
        val enabled: Boolean = true,
    ) {
        companion object {
            val IDENTITY = Params(ToneCurve.Shape.NEUTRAL, saturation = 1f,
                clarity = 0f, sharpen = 0f, definition = 0f, vibrance = 0f,
                chromaNr = 0f, lumaNr = 0f, ltmStrength = 0f, enabled = false)
            val BASELINE = Params()
            /** Global curve only, for isolating the local operator in an A/B. */
            val GLOBAL_ONLY = Params(ltmStrength = 0f, clarity = 0f, sharpen = 0f, definition = 0f)
            /** Everything except noise reduction, to isolate the NR contribution. */
            val NO_NR = Params(chromaNr = 0f, lumaNr = 0f)
        }
    }

    private const val BODY = """
        // highp, not mediump. On Mali, mediump is fp16, whose 10-bit mantissa cannot
        // address single texels in a 4064-px still: neighbours sampled the same
        // texel (blocky "pixelation") and every 1-px NR/sharpen offset rounded to 0
        // or 2 px. Preview at 1280 px got away with it; the still never did.
        precision highp float;
        varying vec2 vTex;

        varying vec2 vUv;

        uniform vec4 uFilm;           // filmic: contrast, contrast*shoulder, b, c
        uniform float uExposure;      // scene exposure gain, linear
        uniform float uBlack;         // linear black point
        uniform vec3 uWb;             // white balance gains, display-encoded
        uniform vec3 uSat;            // saturation: shadows, mids, highlights
        uniform float uHaze;          // dehaze amount, already scaled by per-scene gate
        uniform vec3 uHazeA;          // atmospheric light (veil colour), display space
        uniform float uVeg;           // green-vegetation vibrance
        uniform float uSink;          // "sinking exposure": darken shadows/mids, keep highlights
        uniform vec3 uMono;           // B&W channel mix when saturation is 0
        uniform vec3 uShadowTint;
        uniform vec3 uHighTint;
        uniform float uFade;
        uniform float uVignette;
        uniform float uGrain;
        // Focus peaking: > 0 paints in-focus edges in the accent colour. Viewfinder
        // only - the still path always binds 0.
        uniform float uPeaking;
        uniform float uEnabled;

        uniform sampler2D uAb;        // guided-filter (a, b), 1/8 resolution
        uniform float uLtmStrength;
        uniform float uLtmShadow;
        uniform float uLtmHighlight;
        uniform float uClarity;
        uniform float uSharpen;
        uniform float uDefinition;    // mid-band (1-3 px) micro-contrast
        uniform float uVibrance;      // saturation for muted colours, skin protected
        // Luma noise floor for this frame's ISO: detail below it is grain.
        uniform float uNoise;

        uniform sampler2D uChroma;    // denoised (Cb, Cr) + guide luma, 1/4 resolution
        uniform vec2 uChromaTexel;
        uniform vec2 uSrcTexel;
        uniform float uChromaNr;
        uniform float uLumaNr;

        const float KB = 1.8556;
        const float KR = 1.5748;
        const float GB = 0.0722 * KB / 0.7152;
        const float GR = 0.2126 * KR / 0.7152;

        const vec3 LUMA = vec3(0.2126, 0.7152, 0.0722);

        /**
         * Gain for one region, from its edge-aware local average. Applied
         * multiplicatively to all channels, which preserves hue and keeps local
         * contrast ratios intact - the detail rides on top of the gain rather than
         * being flattened by it.
         *
         * Clamped deliberately: per-region normalisation that equalises everything
         * destroys inter-regional contrast and reads as washed out, which is the
         * most repeated criticism of heavy-handed computational pipelines.
         */
        float localGain(float base) {
            float shadows = 1.0 - smoothstep(0.0, 0.45, base);
            // Start compressing only in genuinely bright regions; a 0.55 threshold
            // caught most of a daylit scene and dragged the whole image down.
            float highs   = smoothstep(0.65, 1.0, base);
            float g = 1.0 + uLtmStrength * (uLtmShadow * shadows - uLtmHighlight * highs);
            return clamp(g, 0.70, 2.0);
        }

        /**
         * Split noise reduction. Chroma is replaced wholesale with the denoised,
         * reduced-resolution version; luma gets a small edge-aware average whose
         * strength falls off as the region brightens, because shadow noise is what
         * is actually objectionable and highlight texture is what we want to keep.
         */
        /**
         * Joint-bilateral upsample of the 1/4-resolution chroma: the four nearest
         * low-res samples, weighted bilinearly AND by how close their luma is to
         * this pixel's. Plain bilinear dragged colour 2-4 px across every edge.
         */
        vec2 chromaAt(float yFull) {
        #ifdef PREVIEW
            return texture2D(uChroma, vUv).rg * 2.0 - 1.0;
        #else
            vec2 p = vUv / uChromaTexel - 0.5;
            vec2 f = fract(p);
            vec2 b = (floor(p) + 0.5) * uChromaTexel;
            vec3 t00 = texture2D(uChroma, b).rgb;
            vec3 t10 = texture2D(uChroma, b + vec2(uChromaTexel.x, 0.0)).rgb;
            vec3 t01 = texture2D(uChroma, b + vec2(0.0, uChromaTexel.y)).rgb;
            vec3 t11 = texture2D(uChroma, b + uChromaTexel).rgb;
            float w00 = (1.0 - f.x) * (1.0 - f.y) * exp(-abs(t00.b - yFull) * 24.0) + 1e-4;
            float w10 = f.x * (1.0 - f.y) * exp(-abs(t10.b - yFull) * 24.0) + 1e-4;
            float w01 = (1.0 - f.x) * f.y * exp(-abs(t01.b - yFull) * 24.0) + 1e-4;
            float w11 = f.x * f.y * exp(-abs(t11.b - yFull) * 24.0) + 1e-4;
            vec2 rg = (t00.rg * w00 + t10.rg * w10 + t01.rg * w01 + t11.rg * w11)
                    / (w00 + w10 + w01 + w11);
            return rg * 2.0 - 1.0;
        #endif
        }

        vec3 denoise(vec3 c, float base) {
            float y = dot(c, LUMA);

            // Shadow-weighted: noise lives in the dark, texture lives in the light.
            float dark = 1.0 - smoothstep(0.10, 0.60, base);
            float amt = uLumaNr * dark;
        #ifndef PREVIEW
            if (amt > 0.01) {
                // Full 3x3 ring. Four taps could only average noise down by ~1/2
                // even at full weight; eight gets meaningfully further, and the
                // bilateral weight is what stops it becoming a box blur.
                vec2 o = uSrcTexel;
                float s0 = dot(texture2D(uTex, vTex + vec2( o.x,  0.0)).rgb, LUMA);
                float s1 = dot(texture2D(uTex, vTex + vec2(-o.x,  0.0)).rgb, LUMA);
                float s2 = dot(texture2D(uTex, vTex + vec2( 0.0,  o.y)).rgb, LUMA);
                float s3 = dot(texture2D(uTex, vTex + vec2( 0.0, -o.y)).rgb, LUMA);
                float s4 = dot(texture2D(uTex, vTex + vec2( o.x,  o.y)).rgb, LUMA);
                float s5 = dot(texture2D(uTex, vTex + vec2(-o.x,  o.y)).rgb, LUMA);
                float s6 = dot(texture2D(uTex, vTex + vec2( o.x, -o.y)).rgb, LUMA);
                float s7 = dot(texture2D(uTex, vTex + vec2(-o.x, -o.y)).rgb, LUMA);

                // Looser similarity threshold in the shadows, where the signal is
                // mostly noise; tighter in the light, where differences are detail.
                float sigma = mix(9.0, 34.0, base);
                float sum = y;
                float wsum = 1.0;
                float w;
                w = exp(-abs(s0 - y) * sigma); sum += s0 * w; wsum += w;
                w = exp(-abs(s1 - y) * sigma); sum += s1 * w; wsum += w;
                w = exp(-abs(s2 - y) * sigma); sum += s2 * w; wsum += w;
                w = exp(-abs(s3 - y) * sigma); sum += s3 * w; wsum += w;
                w = exp(-abs(s4 - y) * sigma) * 0.7; sum += s4 * w; wsum += w;
                w = exp(-abs(s5 - y) * sigma) * 0.7; sum += s5 * w; wsum += w;
                w = exp(-abs(s6 - y) * sigma) * 0.7; sum += s6 * w; wsum += w;
                w = exp(-abs(s7 - y) * sigma) * 0.7; sum += s7 * w; wsum += w;
                y = mix(y, sum / wsum, amt);
            }
        #endif

            vec2 cc = vec2((c.b - dot(c, LUMA)) / KB, (c.r - dot(c, LUMA)) / KR);
            if (uChromaNr > 0.0) {
                vec2 dn = chromaAt(dot(c, LUMA));
                cc = mix(cc, dn, uChromaNr);
            }
            return vec3(y + KR * cc.y, y - GR * cc.y - GB * cc.x, y + KB * cc.x);
        }

        /** Lottes filmic on linear luminance; coefficients come from ToneCurve. */
        float filmic(float y) {
            y = max(y, 1e-7);
            return clamp(pow(y, uFilm.x) / (pow(y, uFilm.y) * uFilm.z + uFilm.w), 0.0, 1.0);
        }

        vec3 smileLook(vec3 c) {
            // Local tone map first, in display space: it is a perceptual operation,
            // and gamma-encoded luma approximates log luminance well enough.
            float luma = dot(c, LUMA);
            vec2 ab = texture2D(uAb, vUv).rg;
            float base = clamp(ab.x * luma + ab.y, 0.0, 1.0);

            // Denoise BEFORE local contrast and clarity, so neither amplifies grain.
            c = clamp(denoise(c, base), 0.0, 1.0);
            luma = dot(c, LUMA);

            // Dehaze (dark-channel prior). The veil is a near-constant bright layer
            // over distant, low-contrast regions; removing it restores contrast and
            // colour. A 5-tap local minimum approximates the dark channel; saturated
            // or genuinely dark pixels have a low dark channel, so they keep a high
            // transmission and are barely touched - the effect self-limits to haze.
            if (uHaze > 0.001) {
                float dk = min(min(c.r, c.g), c.b);
            #ifndef PREVIEW
                vec2 ho = uSrcTexel * 3.0;
                dk = min(dk, min(min(texture2D(uTex, vTex + vec2(ho.x, 0.0)).r, texture2D(uTex, vTex - vec2(ho.x, 0.0)).r),
                                 min(texture2D(uTex, vTex + vec2(0.0, ho.y)).g, texture2D(uTex, vTex - vec2(0.0, ho.y)).g)));
            #endif
                float Ag = max(dot(uHazeA, LUMA), 0.3);
                float tr = clamp(1.0 - 0.6 * uHaze * dk / Ag, 0.25, 1.0);
                c = clamp((c - uHazeA) / tr + uHazeA, 0.0, 1.0);
                luma = dot(c, LUMA);
            }

            c = clamp(c * localGain(base), 0.0, 1.0);

            // Clarity: mid-frequency local contrast from the guided filter's
            // base/detail split, rolled off at both ends and gated by the noise
            // floor so high-ISO mottling is not amplified along with structure.
            float detail = luma - base;
            float room = 1.0 - abs(base * 2.0 - 1.0);
            float gate = smoothstep(uNoise, uNoise * 3.0, abs(detail));
            c = clamp(c + detail * uClarity * room * gate, 0.0, 1.0);

            // High-frequency detail for the final sharpen, measured on the source
            // and applied after tone mapping (one sharpen, at the end).
            float hf = 0.0;
            if (uSharpen > 0.0) {
                vec2 o = uSrcTexel;
            #ifdef PREVIEW
                float blur = (dot(texture2D(uTex, vTex + vec2( o.x,  o.y)).rgb, LUMA)
                            + dot(texture2D(uTex, vTex + vec2(-o.x, -o.y)).rgb, LUMA)) * 0.5;
            #else
                float blur = (dot(texture2D(uTex, vTex + vec2( o.x,  o.y)).rgb, LUMA)
                            + dot(texture2D(uTex, vTex + vec2(-o.x,  o.y)).rgb, LUMA)
                            + dot(texture2D(uTex, vTex + vec2( o.x, -o.y)).rgb, LUMA)
                            + dot(texture2D(uTex, vTex + vec2(-o.x, -o.y)).rgb, LUMA)) * 0.25;
            #endif
                hf = luma - mix(blur, luma, 0.25);
                hf *= smoothstep(uNoise * 0.6, uNoise * 2.0, abs(hf));
            }

            // Definition: the band between ~1 px and ~2.5 px. This is the scale at
            // which the iPhone's rendering reads "crisp" - the edges of letters, the
            // weave in fabric, the grain in wood - and it sits between the 1-px
            // sharpen (which on its own only lifts the finest texture and grain) and
            // clarity (1/8 scale, which is shape and depth). A band-pass, not a
            // high-pass: the finest frequencies, where most sensor noise lives, are
            // excluded by the inner blur, so it adds definition without crunch.
            float mid = 0.0;
            if (uDefinition > 0.0) {
                vec2 o1 = uSrcTexel;
                vec2 o2 = uSrcTexel * 2.5;
                vec2 o3 = uSrcTexel * 1.77;
            #ifdef PREVIEW
                float fineB = luma;
                float wideB = (dot(texture2D(uTex, vTex + vec2( o3.x,  o3.y)).rgb, LUMA)
                             + dot(texture2D(uTex, vTex + vec2(-o3.x,  o3.y)).rgb, LUMA)
                             + dot(texture2D(uTex, vTex + vec2( o3.x, -o3.y)).rgb, LUMA)
                             + dot(texture2D(uTex, vTex + vec2(-o3.x, -o3.y)).rgb, LUMA)) * 0.25;
            #else
                float fineB = (luma * 2.0
                             + dot(texture2D(uTex, vTex + vec2( o1.x, 0.0)).rgb, LUMA)
                             + dot(texture2D(uTex, vTex + vec2(-o1.x, 0.0)).rgb, LUMA)
                             + dot(texture2D(uTex, vTex + vec2(0.0,  o1.y)).rgb, LUMA)
                             + dot(texture2D(uTex, vTex + vec2(0.0, -o1.y)).rgb, LUMA)) / 6.0;
                float wideB = (dot(texture2D(uTex, vTex + vec2( o2.x, 0.0)).rgb, LUMA)
                             + dot(texture2D(uTex, vTex + vec2(-o2.x, 0.0)).rgb, LUMA)
                             + dot(texture2D(uTex, vTex + vec2(0.0,  o2.y)).rgb, LUMA)
                             + dot(texture2D(uTex, vTex + vec2(0.0, -o2.y)).rgb, LUMA)
                             + dot(texture2D(uTex, vTex + vec2( o3.x,  o3.y)).rgb, LUMA)
                             + dot(texture2D(uTex, vTex + vec2(-o3.x,  o3.y)).rgb, LUMA)
                             + dot(texture2D(uTex, vTex + vec2( o3.x, -o3.y)).rgb, LUMA)
                             + dot(texture2D(uTex, vTex + vec2(-o3.x, -o3.y)).rgb, LUMA)) * 0.125;
            #endif
                mid = fineB - wideB;
                // Noise at this scale is about half the per-pixel noise; below the
                // gate it is grain, above it it is structure.
                mid *= smoothstep(uNoise * 0.5, uNoise * 1.6, abs(mid));
            }

            // Tone-map LUMINANCE, then scale the colour by the ratio in DISPLAY
            // space. Per-channel curves (v2) inflated shadow saturation and shifted
            // hue - wood went orange. A linear-light ratio fixed the hue but still
            // raised display saturation whenever it brightened (floor: HLS sat 0.33
            // in, 0.46 out; stock 0.28). Scaling the display-encoded colour keeps
            // hue and perceived saturation exactly as the HAL rendered them, and
            // costs four scalar pow() calls instead of two vec3 conversions.
            vec3 cw = c * uWb;                       // WB, as display-space gains
            float Yd = max(dot(cw, LUMA), 1e-4);
            float Y = max((pow((Yd + 0.055) / 1.055, 2.4) - uBlack) / (1.0 - uBlack), 0.0) * uExposure;
            float Ydo = max(1.055 * pow(filmic(Y), 1.0 / 2.4) - 0.055, 0.0);
            // Colour grows SLOWER than brightness when the curve lifts a pixel
            // (scale^0.55, not scale^1). Scaling colour 1:1 kept hue, but a dark,
            // saturated tone lifted past mid-grey became intense: on a hand shot
            // skin saturation went from p99 0.49 in to 0.96 out - the "burned",
            // sunburnt look. Film and the iPhone both compress colour as they
            // brighten.
            float scale = Ydo / Yd;
            float kc = scale > 1.0 ? pow(scale, 0.55) : scale;
            vec3 t = vec3(Ydo) + (cw - vec3(Yd)) * kc;
            // Soft knee on the largest channel. Pinning it at exactly 1.0 flattened
            // bright skin and fabric into texture-less patches; the knee keeps a
            // gradient right up to white.
            float mxl = max(t.r, max(t.g, t.b));
            float over = (mxl - 0.9) / 0.1;
            float e2 = exp(2.0 * clamp(over, 0.0, 8.0));
            float mt = mxl > 0.9 ? 0.9 + 0.1 * (e2 - 1.0) / (e2 + 1.0) : mxl;
            if (mxl > mt) t = vec3(Ydo) + (t - vec3(Ydo)) * clamp((mt - Ydo) / max(mxl - Ydo, 1e-6), 0.0, 1.0);
            t = clamp(t, 0.0, 1.0);

            // Colour by tonal band, after the iPhone's measured profile: near-neutral
            // shadows, rich mids, clean highlights.
            // Skin: a red-leaning skin tone (hue under ~15 deg, typical of this HAL
            // under warm indoor light: 8.6 deg measured) is turned a few degrees
            // toward warm brown. Narrow on purpose - only red-orange, only
            // moderately saturated, never near white - so lips and red objects
            // barely move. Apple's pipeline treats skin specially too.
            {
                float rb = max(t.r - t.b, 1e-4);
                float hh = clamp((t.g - t.b) / rb, 0.0, 1.0);
                float ss = rb / max(t.r, 1e-4);
                float w = step(t.g, t.r) * step(t.b, t.g)
                    * (1.0 - smoothstep(0.25, 0.45, hh))
                    * smoothstep(0.08, 0.25, ss)
                    * (1.0 - smoothstep(0.88, 1.0, t.r));
                t.g = min(t.g + rb * 0.07 * w, 1.0);
            }
            float monoY = clamp(dot(t, uMono), 0.0, 1.0);   // before colour is removed
            float y = dot(t, LUMA);
            float f = uSat.x + (uSat.y - uSat.x) * smoothstep(0.04, 0.35, y);
            f += (uSat.z - uSat.y) * smoothstep(0.70, 0.95, y);
            t = clamp(vec3(y) + (t - vec3(y)) * f, 0.0, 1.0);
            // Vibrance: lift muted colours, leave already-rich ones and skin alone.
            // A flat saturation boost pushes skin toward orange and clips the
            // colours that were already strong; this is what makes a sky, a shirt
            // or a painted wall read "rich" while faces stay natural. Near-greys
            // are excluded too, so colour noise and slight casts are not amplified.
            if (uVibrance > 0.001 && uSat.y > 0.001) {
                float vmx = max(t.r, max(t.g, t.b));
                float vmn = min(t.r, min(t.g, t.b));
                float vs = (vmx - vmn) / max(vmx, 1e-4);
                float vrb = max(t.r - t.b, 1e-4);
                float vhh = clamp((t.g - t.b) / vrb, 0.0, 1.0);
                float vskin = step(t.g, t.r) * step(t.b, t.g)
                    * smoothstep(0.08, 0.22, vhh) * (1.0 - smoothstep(0.55, 0.75, vhh));
                float vw = smoothstep(0.03, 0.12, vs) * (1.0 - vs) * (1.0 - vs) * (1.0 - 0.75 * vskin);
                // Bright, barely-coloured surfaces (cream walls, white shelves, paper)
                // are left alone: boosting them is what turned a white room yellow.
                vw *= 1.0 - smoothstep(0.55, 0.85, dot(t, LUMA)) * (1.0 - smoothstep(0.15, 0.30, vs));
                float vy = dot(t, LUMA);
                t = clamp(vec3(vy) + (t - vec3(vy)) * (1.0 + uVibrance * vw), 0.0, 1.0);
            }
            // Green vibrance: the glossy-leaf boost, confined to the green hue band so
            // skin and sky stay as they are. Vegetation is where green is the max
            // channel and clearly above the others.
            if (uVeg > 0.001 && uSat.y > 0.001) {
                float gw = clamp((t.g - max(t.r, t.b)) / max(t.g, 1e-4) * 3.0, 0.0, 1.0);
                float ty2 = dot(t, LUMA);
                t = clamp(vec3(ty2) + (t - vec3(ty2)) * (1.0 + uVeg * gw), 0.0, 1.0);
            }
            // Sinking exposure: when the user pulls exposure down, darken the shadows
            // and mid-tones but leave the highlights, so a lit subject pops out of a
            // darkened background instead of the whole frame dimming evenly (Samsung's
            // behaviour). The local-contrast boosts in the params do the "pop".
            if (uSink > 0.001) {
                float yl = dot(t, LUMA);
                float wshad = 1.0 - smoothstep(0.45, 0.92, yl);   // 1 in shadow/mid, ~0 in highlights
                t *= 1.0 - uSink * 0.62 * wshad;
            }
            // Monochrome uses its own channel mix: a red-filter mix darkens skies
            // and foliage for a dramatic print; luma weights give the classic one.
            if (uSat.y <= 0.001) t = vec3(monoY);

            // Split toning: one tint in the shadows, another in the highlights.
            float ty = dot(t, LUMA);
            t = clamp(t * mix(uShadowTint, uHighTint, smoothstep(0.15, 0.85, ty)), 0.0, 1.0);
            // Fade: lift the floor for a matte finish; white stays white.
            t = uFade + t * (1.0 - uFade);
            // Vignette, on the output frame.
            float vr = length(vUv - 0.5) * 1.414;
            t *= 1.0 - uVignette * smoothstep(0.35, 1.05, vr);
            // Grain: a per-pixel hash, weighted to the mids where film shows it most.
            if (uGrain > 0.0) {
                float n = fract(sin(dot(gl_FragCoord.xy, vec2(12.9898, 78.233))) * 43758.5453) - 0.5;
                float gy = dot(t, LUMA);
                t = clamp(t + n * uGrain * 4.0 * gy * (1.0 - gy), 0.0, 1.0);
            }

            // The one sharpen, scaled by the local tone gain so it lands at the
            // strength it was measured at.
            float gain = clamp(sqrt(y / max(luma, 1e-3)), 0.5, 2.0);
            t = clamp(t + clamp(hf, -0.06, 0.06) * uSharpen * gain, 0.0, 1.0);
            // Definition rides on the same gain. Clamped so a hard edge cannot
            // overshoot into a halo, and eased off near white so it never pushes a
            // bright edge into clipping.
            float dy = dot(t, LUMA);
            float droom = 1.0 - smoothstep(0.82, 1.0, dy) * step(0.0, mid);
            t = clamp(t + clamp(mid * 2.0, -0.05, 0.05) * uDefinition * gain * droom, 0.0, 1.0);
            return t;
        }

        void main() {
            vec4 src = texture2D(uTex, vTex);
            vec3 outc = mix(src.rgb, smileLook(src.rgb), uEnabled);
            if (uPeaking > 0.0) {
                // Edge contrast from a 2-texel cross: high only where detail is
                // actually resolved, which is exactly what is in focus.
                vec2 o = uSrcTexel * 1.5;
                float l = dot(texture2D(uTex, vTex - vec2(o.x, 0.0)).rgb, LUMA);
                float r = dot(texture2D(uTex, vTex + vec2(o.x, 0.0)).rgb, LUMA);
                float u = dot(texture2D(uTex, vTex - vec2(0.0, o.y)).rgb, LUMA);
                float d = dot(texture2D(uTex, vTex + vec2(0.0, o.y)).rgb, LUMA);
                float edge = abs(l - r) + abs(u - d);
                outc = mix(outc, vec3(1.0, 0.84, 0.04), smoothstep(0.16, 0.26, edge) * uPeaking);
            }
            // Triangular dither of one 8-bit step. The look lifts shadows and stretches
            // gradients after the HAL has already quantised to 8 bits; without dither a
            // clear sky or a plain wall can break into visible bands.
            vec2 dq = gl_FragCoord.xy;
            float d1 = fract(sin(dot(dq, vec2(12.9898, 78.233))) * 43758.5453);
            float d2 = fract(sin(dot(dq, vec2(39.3468, 11.1353))) * 24634.6345);
            outc += (d1 + d2 - 1.0) / 255.0 * uEnabled;
            gl_FragColor = vec4(clamp(outc, 0.0, 1.0), src.a);
        }
    """

    /** @param external true for the camera's OES texture, false for a decoded still. */
    fun fragment(external: Boolean): String = buildString {
        if (external) appendLine("#extension GL_OES_EGL_image_external : require")
        // The viewfinder has 33 ms; the still has as long as it needs. Same look, same
        // colour, with the per-pixel neighbourhood reads (the expensive part on a Mali
        // G52: 22 camera texture reads per pixel, 36 ms a frame) cut to five.
        if (external) appendLine("#define PREVIEW")
        appendLine(if (external) "uniform samplerExternalOES uTex;" else "uniform sampler2D uTex;")
        append(BODY)
    }

    val UNIFORMS = listOf(
        "uFilm", "uExposure", "uBlack", "uWb", "uSat", "uEnabled",
        "uMono", "uShadowTint", "uHighTint", "uFade", "uVignette", "uHaze", "uHazeA", "uVeg", "uSink", "uGrain", "uPeaking",
        "uAb", "uLtmStrength", "uLtmShadow", "uLtmHighlight", "uClarity", "uSharpen", "uDefinition", "uVibrance", "uNoise",
        "uChroma", "uChromaTexel", "uSrcTexel", "uChromaNr", "uLumaNr",
    )
}
