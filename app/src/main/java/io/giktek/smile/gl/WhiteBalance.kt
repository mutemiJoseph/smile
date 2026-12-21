package io.giktek.smile.gl

import android.opengl.GLES20
import android.opengl.GLES30
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/**
 * Illuminant estimation and white-balance correction.
 *
 * Budget AWB drifting is an instant "cheap phone" tell — DXOMARK's budget-device
 * reports are full of pink/blue casts outdoors and failures in mixed lighting, and
 * the vendor camera app often compensates in software we are bypassing. So we must
 * own this rather than inherit it.
 *
 * Uses **Shades of Gray** (Minkowski p = 6) rather than plain grey-world. Grey-world
 * assumes the whole scene averages to neutral, which collapses on a scene dominated
 * by one colour; the Minkowski norm weights brighter pixels more and is consistently
 * better in the literature without the fragility of white-patch.
 *
 * Correction is applied through the per-channel entries of the tone LUT, so it costs
 * nothing at render time — the same three texture fetches as before.
 */
class WhiteBalance {

    companion object {
        /** Statistics are gathered from a 32x32 reduction: 1024 samples is ample. */
        private const val GRID = 32
        private const val P = 6.0
        const val HIST_BINS = 48
        /**
         * Fraction of the measured residual cast that is corrected. The HAL has
         * already balanced the frame; at 0.5 a white chair and white socks on an
         * orange floor read as a cool cast and the frame came out 6% warmer on
         * neutrals than the stock camera (whose balance the iPhone reference
         * matches to within 1%). We now nudge, not re-balance.
         */
        private const val STRENGTH = 0.25
        /** Fraction of the correction applied when the cast is warm. */
        private const val WARM_KEEP = 0.3
        /** Most the auto-key will lift a scene; beyond this it is lifting noise. */
        private const val MAX_LIFT_EV = 1.4

        /**
         * Linear key to aim for, by absolute scene brightness. Calibrated to iPhone
         * 13 Pro Max medians: daylight ~130/255, indoors ~117, night 25-60. Indoors
         * the iPhone still renders near daylight brightness; only real night
         * (EV100 <= ~2) is allowed to stay dark.
         */
        /**
         * 0 in normal light, 1 for a night scene. Brightness alone cannot tell: a
         * lamp-lit room on this phone measures EV 3-4, the same as dusk. What differs
         * is the frame - at night most of it is genuinely dark (63% of a dusk frame
         * below 20/255; a lit desk scene 0-3%) - so both must agree.
         */
        fun nightness(ev100: Float, darkFraction: Float): Double {
            fun ss(a: Double, b: Double, x: Double): Double {
                val t = ((x - a) / (b - a)).coerceIn(0.0, 1.0); return t * t * (3 - 2 * t)
            }
            return ss(5.0, 1.5, ev100.toDouble()) * ss(0.15, 0.45, darkFraction.toDouble())
        }

        /**
         * Where to put the scene's mid-tone (geometric-mean luminance, linear).
         *
         * Keyed off [nightness], NOT EV alone. A lamp-lit room and dusk both measure
         * EV 3-4 (see above), so an EV-only target metered a well-lit indoor frame as
         * dark as night and the auto-key pulled it a full stop under - the "dark spots
         * indoors unless in direct sunlight" the whole frame suffered. The dark
         * fraction is what separates the two: a lit room keeps the bright target and
         * stays iPhone-bright; only a genuinely dark frame (true night) drops toward
         * black so the sky and mood are kept.
         */
        fun keyTarget(ev100: Double, darkFraction: Float): Double {
            val n = nightness(ev100.toFloat(), darkFraction)
            // Pass 3: 0.16 -> 0.135. A lamp-lit room came out at median 119/255 on
            // device against ~94 for the iPhone-style reference of the same room.
            return 0.135 - (0.135 - 0.055) * n
        }

        private const val VERTEX = """
            attribute vec2 aPos;
            attribute vec2 aTex;
            varying vec2 vUv;
            void main() { gl_Position = vec4(aPos, 0.0, 1.0); vUv = aTex; }
        """

        private fun reduceSrc(external: Boolean) = buildString {
            if (external) appendLine("#extension GL_OES_EGL_image_external : require")
            appendLine("precision highp float;")
            appendLine(if (external) "uniform samplerExternalOES uTex;" else "uniform sampler2D uTex;")
            append("""
                uniform mat4 uTexMatrix;
                uniform vec2 uTexel;
                varying vec2 vUv;
                void main() {
                    vec3 acc = vec3(0.0);
                    for (int y = 0; y < 4; y++) {
                        for (int x = 0; x < 4; x++) {
                            vec2 o = (vec2(float(x), float(y)) * 2.0 - 3.0) * uTexel;
                            acc += texture2D(uTex, (uTexMatrix * vec4(vUv + o, 0.0, 1.0)).xy).rgb;
                        }
                    }
                    gl_FragColor = vec4(acc / 16.0, 1.0);
                }
            """.trimIndent())
        }

        private val REDUCE2 = """
            precision highp float;
            uniform sampler2D uTex;
            uniform vec2 uTexel;
            varying vec2 vUv;
            void main() {
                vec3 acc = vec3(0.0);
                for (int y = 0; y < 4; y++) {
                    for (int x = 0; x < 4; x++) {
                        vec2 o = (vec2(float(x), float(y)) * 2.0 - 3.0) * uTexel;
                        acc += texture2D(uTex, vUv + o).rgb;
                    }
                }
                gl_FragColor = vec4(acc / 16.0, 1.0);
            }
        """

        private fun compile(t: Int, src: String): Int {
            val s = GLES20.glCreateShader(t)
            GLES20.glShaderSource(s, src); GLES20.glCompileShader(s)
            val st = IntArray(1); GLES20.glGetShaderiv(s, GLES20.GL_COMPILE_STATUS, st, 0)
            require(st[0] == GLES20.GL_TRUE) { "wb shader: ${GLES20.glGetShaderInfoLog(s)}" }
            return s
        }

        private fun link(frag: String): Int {
            val p = GLES20.glCreateProgram()
            val v = compile(GLES20.GL_VERTEX_SHADER, VERTEX)
            val f = compile(GLES20.GL_FRAGMENT_SHADER, frag)
            GLES20.glAttachShader(p, v); GLES20.glAttachShader(p, f); GLES20.glLinkProgram(p)
            val st = IntArray(1); GLES20.glGetProgramiv(p, GLES20.GL_LINK_STATUS, st, 0)
            require(st[0] == GLES20.GL_TRUE) { "wb link: ${GLES20.glGetProgramInfoLog(p)}" }
            GLES20.glDeleteShader(v); GLES20.glDeleteShader(f)
            return p
        }

        private fun fb(a: FloatArray) = ByteBuffer.allocateDirect(a.size * 4)
            .order(ByteOrder.nativeOrder()).asFloatBuffer().apply { put(a); position(0) }

        private val QUAD = fb(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f))
        private val UV = fb(floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f, 1f, 1f))
    }

    private var progExternal = 0; private var prog2d = 0; private var prog2 = 0
    private val tex = IntArray(2); private val fbo = IntArray(2)
    private var midW = 0; private var midH = 0
    private var allocated = false
    private val pixels: ByteBuffer =
        ByteBuffer.allocateDirect(GRID * GRID * 4).order(ByteOrder.nativeOrder())

    /**
     * A synchronous glReadPixels stalls the whole pipeline: measured p95 frame time
     * went from 7 ms to 17-38 ms with a 4 KB readback twice a second, which is
     * enough to make the quality ladder start shedding tiers for no real reason.
     *
     * With ES3 the read is issued into a pixel buffer object and collected on the
     * *next* update, so the GPU is never waited on. One update period of latency
     * (~0.7 s) is irrelevant for white balance, which is temporally smoothed anyway.
     */
    var useAsync = false
    private val pbo = IntArray(2)
    private var pboIndex = 0
    private var pboPending = false

    /** Smoothed gains, normalised to green. */
    var gainR = 1f; private set
    var gainB = 1f; private set
    /** Last raw estimate, for diagnostics. */
    var lastConfidence = 0f; private set

    /**
     * Scene statistics, free because the 32x32 reduction is already being read back
     * for white balance. Used to decide whether a bracket is worth taking at all:
     * a scene with nothing clipped and nothing crushed has no dynamic range to
     * recover, so bracketing it costs two seconds and buys nothing.
     */
    var clippedFraction = 0f; private set
    var darkFraction = 0f; private set

    /**
     * Haze amount 0..1 and the atmospheric-light (veil) colour, display space, from
     * the dark channel of the preview grid. Drives the shader's dehaze. A clear or
     * dark scene has a low dark channel and scores ~0; a milky landscape scores high.
     */
    var hazeAmount = 0f; private set
    var hazeAr = 1f; private set
    var hazeAg = 1f; private set
    var hazeAb = 1f; private set

    /**
     * Apple's warm signature is a deliberate house characteristic across six
     * generations, not drift — but "yellower than competitors in sunny conditions"
     * is also named its main image-quality limitation, so the warmth is backed off
     * as the scene brightens.
     */
    var warmth = 0.01f

    private fun ensure(w: Int, h: Int) {
        if (prog2 == 0) {
            progExternal = link(reduceSrc(true)); prog2d = link(reduceSrc(false)); prog2 = link(REDUCE2)
        }
        val nw = max(GRID, w / 8); val nh = max(GRID, h / 8)
        if (allocated && nw == midW && nh == midH) return
        release(keepPrograms = true)
        midW = nw; midH = nh
        GLES20.glGenTextures(2, tex, 0); GLES20.glGenFramebuffers(2, fbo, 0)
        val sizes = arrayOf(midW to midH, GRID to GRID)
        for (i in 0..1) {
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tex[i])
            GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA,
                sizes[i].first, sizes[i].second, 0, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo[i])
            GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0,
                GLES20.GL_TEXTURE_2D, tex[i], 0)
        }
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        allocated = true
    }

    private fun draw(prog: Int) {
        val aPos = GLES20.glGetAttribLocation(prog, "aPos")
        val aTex = GLES20.glGetAttribLocation(prog, "aTex")
        GLES20.glEnableVertexAttribArray(aPos)
        GLES20.glVertexAttribPointer(aPos, 2, GLES20.GL_FLOAT, false, 0, QUAD)
        GLES20.glEnableVertexAttribArray(aTex)
        GLES20.glVertexAttribPointer(aTex, 2, GLES20.GL_FLOAT, false, 0, UV)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glDisableVertexAttribArray(aPos); GLES20.glDisableVertexAttribArray(aTex)
    }

    /** Reduce, read back 4 KB, re-estimate. Call sparingly, not every frame. */
    fun update(srcTarget: Int, srcTex: Int, texMatrix: FloatArray,
               w: Int, h: Int, external: Boolean) {
        ensure(w, h)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo[0])
        GLES20.glViewport(0, 0, midW, midH)
        val p1 = if (external) progExternal else prog2d
        GLES20.glUseProgram(p1)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0); GLES20.glBindTexture(srcTarget, srcTex)
        GLES20.glUniform1i(GLES20.glGetUniformLocation(p1, "uTex"), 0)
        GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(p1, "uTexMatrix"), 1, false, texMatrix, 0)
        GLES20.glUniform2f(GLES20.glGetUniformLocation(p1, "uTexel"), 1f / w, 1f / h)
        draw(p1)

        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo[1])
        GLES20.glViewport(0, 0, GRID, GRID)
        GLES20.glUseProgram(prog2)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0); GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tex[0])
        GLES20.glUniform1i(GLES20.glGetUniformLocation(prog2, "uTex"), 0)
        GLES20.glUniform2f(GLES20.glGetUniformLocation(prog2, "uTexel"), 1f / midW, 1f / midH)
        draw(prog2)

        if (useAsync) readAsync() else readSync()
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
    }

    private fun readSync() {
        pixels.rewind()
        GLES20.glReadPixels(0, 0, GRID, GRID, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, pixels)
        estimate(pixels)
    }

    private fun readAsync() {
        if (pbo[0] == 0) {
            GLES30.glGenBuffers(2, pbo, 0)
            for (b in pbo) {
                GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, b)
                GLES30.glBufferData(GLES30.GL_PIXEL_PACK_BUFFER, GRID * GRID * 4,
                    null, GLES30.GL_STREAM_READ)
            }
        }
        // Collect the request issued last time - by now the GPU has finished it.
        val prev = (pboIndex + 1) % 2
        if (pboPending) {
            GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, pbo[prev])
            val mapped = GLES30.glMapBufferRange(
                GLES30.GL_PIXEL_PACK_BUFFER, 0, GRID * GRID * 4, GLES30.GL_MAP_READ_BIT)
            if (mapped is ByteBuffer) {
                estimate(mapped.order(ByteOrder.nativeOrder()))
                GLES30.glUnmapBuffer(GLES30.GL_PIXEL_PACK_BUFFER)
            }
        }
        // Issue this frame's read; returns immediately.
        GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, pbo[pboIndex])
        GLES30.glReadPixels(0, 0, GRID, GRID, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, 0)
        GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, 0)
        pboIndex = prev
        pboPending = true
    }

    private val lin = DoubleArray(GRID * GRID * 3)
    private val lumaSorted = DoubleArray(GRID * GRID)

    private fun srgbToLinear(c: Double) =
        if (c <= 0.04045) c / 12.92 else ((c + 0.055) / 1.055).pow(2.4)

    /**
     * Luma histogram of the last frame, display-encoded, [HIST_BINS] bins summing to
     * 1. Free: it comes from the same 32x32 readback white balance already does.
     */
    @Volatile var histogram = FloatArray(HIST_BINS); private set

    private fun estimate(src: ByteBuffer) {
        src.rewind()
        val total = GRID * GRID
        var clipped = 0; var dark = 0
        var darkSum = 0.0; var brightY = -1.0; var aR = 1.0; var aG = 1.0; var aB = 1.0
        var brightSatSum = 0.0; var brightWsum = 0.0
        val hist = FloatArray(HIST_BINS)
        for (i in 0 until total) {
            val r = (src.get().toInt() and 0xFF) / 255.0
            val g = (src.get().toInt() and 0xFF) / 255.0
            val b = (src.get().toInt() and 0xFF) / 255.0
            src.get()
            val y = 0.2126 * r + 0.7152 * g + 0.0722 * b
            hist[(y * (HIST_BINS - 1)).toInt().coerceIn(0, HIST_BINS - 1)] += 1f / total
            if (max(r, max(g, b)) > 0.96) clipped++
            if (y < 0.06) dark++
            // Dark channel (display space): min of the three channels. Its mean over
            // the frame is the standard haziness indicator; the veil colour is the
            // brightest low-saturation cell.
            val dc = min(r, min(g, b)); darkSum += dc
            val mxc = max(r, max(g, b)); val mnc = min(r, min(g, b))
            val csat = if (mxc > 0.0) (mxc - mnc) / mxc else 0.0
            // Saturation of the bright regions, weighted toward the brightest (y^4).
            val bw = y * y * y * y; brightSatSum += csat * bw; brightWsum += bw
            if (y > brightY && csat < 0.25) { brightY = y; aR = r; aG = g; aB = b }
            // Statistics in LINEAR light. The gains are applied in linear light by
            // the tone LUT, and a ratio measured on gamma-encoded values is the
            // wrong magnitude there - roughly the 2.2th root of the real one.
            val lr = srgbToLinear(r); val lg = srgbToLinear(g); val lb = srgbToLinear(b)
            lin[i * 3] = lr; lin[i * 3 + 1] = lg; lin[i * 3 + 2] = lb
            lumaSorted[i] = 0.2126 * lr + 0.7152 * lg + 0.0722 * lb
        }
        histogram = hist
        clippedFraction = clipped / total.toFloat()
        darkFraction = dark / total.toFloat()
        val darkMean = darkSum / total
        // smoothstep(0.16, 0.30): dark scenes (~0.12) -> 0, hazy wide shots (~0.24) -> mid.
        val hz = ((darkMean - 0.16) / 0.14).coerceIn(0.0, 1.0)
        // A real haze veil is DESATURATED (grey/white sky light); a warm close-up
        // subject filling the frame (skin, wood) also lifts the dark channel but its
        // bright regions are saturated. Gate the haze by how grey the bright regions
        // are, so skin close-ups are not dehazed (which looked harsh/over-contrasty).
        val brightSat = if (brightWsum > 0) brightSatSum / brightWsum else 0.0
        val veil = ((0.22 - brightSat) / 0.18).coerceIn(0.0, 1.0)
        // Atmospheric haze is an outdoor-daylight phenomenon. A bright, low-contrast
        // indoor frame (or a dim room with a window) also raises the dark channel, but
        // there is no veil there to remove - dehazing it just subtracts a white layer
        // that is not present and crushes the room to black, which came and went as the
        // phone moved between a wall and a window. Gate by absolute scene brightness:
        // off indoors (EV100 <= 7), full for true outdoor daylight (EV100 >= 10).
        val od = ((sceneEv100 - 7.0) / 3.0).coerceIn(0.0, 1.0)
        val outdoor = od * od * (3 - 2 * od)
        val target = hz * hz * (3 - 2 * hz) * veil * outdoor
        // Temporal smoothing, like the WB gains: without it the dehaze contrast and
        // veil colour snapped to a new value every update, so the whole preview
        // pulsed as the phone moved. Stills (instant) take the value as-is.
        val ha = if (instant) 1.0 else 0.15
        hazeAmount = (hazeAmount * (1 - ha) + target * ha).toFloat()
        if (brightY > 0) {
            // Neutralise the veil toward its own luma: a bright coloured patch (a wall,
            // a sign) must not swing the dehaze colour as it passes through frame.
            val la = 0.2126 * aR + 0.7152 * aG + 0.0722 * aB
            val nr = aR * 0.35 + la * 0.65; val ng = aG * 0.35 + la * 0.65; val nb = aB * 0.35 + la * 0.65
            hazeAr = (hazeAr * (1 - ha) + nr * ha).toFloat()
            hazeAg = (hazeAg * (1 - ha) + ng * ha).toFloat()
            hazeAb = (hazeAb * (1 - ha) + nb * ha).toFloat()
        }
        lumaSorted.sort()

        estimateExposure()

        // Exclude the brightest 8% outright. Shades of Gray weights bright pixels
        // hardest, and the brightest thing indoors is usually a light source - a
        // window, a monitor - whose colour is not the illuminant on everything
        // else. Measured on the KM5 at a desk: a laptop screen in frame drove the
        // old estimate to R 1.24 / B 0.80 and turned the room orange.
        val yCap = lumaSorted[(total * 0.92).toInt()]
        var sr = 0.0; var sg = 0.0; var sb = 0.0; var n = 0
        for (i in 0 until total) {
            val r = lin[i * 3]; val g = lin[i * 3 + 1]; val b = lin[i * 3 + 2]
            val y = 0.2126 * r + 0.7152 * g + 0.0722 * b
            // Near-black is noise; near-clipped reads falsely neutral; strongly
            // coloured objects are signal, not illuminant.
            if (y < 0.004 || y > yCap) continue
            val mx = max(r, max(g, b)); val mn = min(r, min(g, b))
            if (mx > 0.9 || (mx > 0.0 && (mx - mn) / mx > 0.50)) continue
            sr += r.pow(P); sg += g.pow(P); sb += b.pow(P); n++
        }
        lastConfidence = n / total.toFloat()
        if (n < 40) return   // not enough evidence; keep the previous estimate

        val er = (sr / n).pow(1.0 / P)
        val eg = (sg / n).pow(1.0 / P)
        val eb = (sb / n).pow(1.0 / P)
        if (er <= 1e-6 || eg <= 1e-6 || eb <= 1e-6) return

        // The HAL has already white-balanced this frame; we are correcting its
        // residual error, not replacing it. So apply half the measured correction,
        // capped: a genuinely tinted scene - a sunset, a lamp-lit room - is not an
        // error, and neutralising it destroys the photograph.
        // Asymmetric, after the iPhone: a WARM cast is mostly kept (morning sun on a
        // wall should stay cream - on the reference pair the iPhone held that wall
        // at saturation 0.36 where the Tecno neutralised it to 0.11), while a COOL
        // cast - shade, overcast, LED - is corrected in full.
        val rr = (eg / er).coerceIn(0.80, 1.25)
        val bb = (eg / eb).coerceIn(0.80, 1.25)
        var r = 1.0 + (rr - 1.0) * STRENGTH * (if (rr < 1.0) WARM_KEEP else 1.0)
        var b = 1.0 + (bb - 1.0) * STRENGTH * (if (bb > 1.0) WARM_KEEP else 1.0)

        // Apple's warm signature, backed off as the scene brightens.
        val meanY = lumaSorted[total / 2]
        val warm = warmth * (1.0 - (meanY - 0.10).coerceIn(0.0, 0.25) / 0.25 * 0.5)
        r *= 1.0 + warm
        b *= 1.0 - warm * 0.8

        // Temporal smoothing for the preview: white balance that twitches frame to
        // frame is worse than one slightly wrong but stable. Stills take the
        // estimate as-is, since they are one frame by definition.
        val a = if (instant) 1.0 else 0.25
        gainR = (gainR * (1 - a) + r * a).toFloat()
        gainB = (gainB * (1 - a) + b * a).toFloat()
    }

    /**
     * Auto-key: the exposure lift that puts this scene's midtones where an iPhone
     * puts them, plus the black level to subtract first.
     *
     * The capture is metered 0.9 EV under auto-exposure to keep highlights, and a
     * dim room under that bias came out with median luma 46/255 against the
     * iPhone's 118 for a comparable scene. A fixed curve cannot fix both a dim room
     * and a sunlit street, so the lift is measured per scene.
     *
     * The key is the geometric mean of the middle 90% of the frame - a window or a
     * black monitor cannot drag it - and the lift is capped so the brightest 2% still
     * lands inside the curve's shoulder rather than past it.
     */
    private fun estimateExposure() {
        val total = lumaSorted.size
        var logSum = 0.0; var count = 0
        for (i in (total * 0.05).toInt() until (total * 0.95).toInt()) {
            logSum += kotlin.math.ln(lumaSorted[i].coerceAtLeast(1e-4)); count++
        }
        val key = kotlin.math.exp(logSum / count.coerceAtLeast(1))
        val p98 = lumaSorted[(total * 0.98).toInt()].coerceAtLeast(1e-3)
        var ev = kotlin.math.log2(keyTarget(sceneEv100.toDouble(), darkFraction) / key)
        ev = minOf(ev, kotlin.math.log2(2.4 / p98))
        // Negative lift is allowed: at night auto-exposure drags a black sky up to
        // grey, and the iPhone keeps it black (night median ~25/255).
        // At night the lift is capped hard. The old 1.4 EV lift raised the sky from
        // 41/255 to 92 and lifted the lens-flare veil around every light into a
        // haze - the "old vintage camera" glow. Samsung's night photos keep the sky
        // near black and light sources clean; the photo should look like night.
        val n = nightness(sceneEv100, darkFraction)
        ev = ev.coerceIn(-1.0, MAX_LIFT_EV * (1 - n) + 0.8 * n)
        // Black level: 85% of the darkest half-percent, capped - a genuinely dark
        // subject must not be mistaken for flare.
        // At night the black point comes from a higher percentile, so the flare
        // veil and the noise floor go to black instead of grey.
        // 0.85 -> 0.30 of the darkest half-percent (Dec 21): at 0.85 the black
        // point sat on the darkest real content and dark clothing went to 0/255.
        val black = (lumaSorted[(total * (0.005 + 0.025 * n)).toInt()] * (0.75 + 0.2 * n))
            .coerceIn(0.0, 0.02 + 0.02 * n)

        // Brightest real content (99.5th percentile, linear), above the black level:
        // where the tone curve's white point goes, so the scene's whites reach
        // near-white instead of stopping at grey (p99 ~212/255 measured on an indoor
        // shot, where the iPhone reference reaches ~239).
        val hi = ((lumaSorted[(total * 0.995).toInt().coerceAtMost(total - 1)] - black) / (1.0 - black))
            .coerceIn(0.02, 1.0)

        val a = if (instant) 1.0 else 0.12
        exposureEv = (exposureEv * (1 - a) + ev * a).toFloat()
        blackPoint = (blackPoint * (1 - a) + black * a).toFloat()
        highLevel = (highLevel * (1 - a) + hi * a).toFloat()
    }

    /**
     * Absolute scene brightness (EV at ISO 100), from the capture's exposure time,
     * sensitivity and aperture. Decides how bright the photo should be, which the
     * frame's own pixels cannot: auto-exposure has already normalised them.
     */
    @Volatile var sceneEv100 = 7f

    /** Scene lift in stops and linear black level, from the last estimate. */
    var exposureEv = 0f; private set
    var blackPoint = 0f; private set
    /** Linear luminance of the brightest real content, black-subtracted, before exposure. */
    var highLevel = 1f; private set

    /** True while estimating a still: no temporal smoothing. */
    private var instant = false

    /** Everything a still estimate overwrites, so the preview can resume smoothly. */
    data class Snapshot(val r: Float, val b: Float, val ev: Float, val black: Float,
                        val clip: Float, val dark: Float)
    fun snapshot() = Snapshot(gainR, gainB, exposureEv, blackPoint, clippedFraction, darkFraction)
    fun restore(s: Snapshot) {
        gainR = s.r; gainB = s.b; exposureEv = s.ev; blackPoint = s.black
        clippedFraction = s.clip; darkFraction = s.dark
    }

    /**
     * Synchronous, unsmoothed estimate for a still. The async path returns the
     * PREVIOUS request's result, so a still estimated that way was silently using
     * the preview's statistics, not its own.
     */
    fun estimateNow(srcTarget: Int, srcTex: Int, texMatrix: FloatArray,
                    w: Int, h: Int, external: Boolean) {
        val wasAsync = useAsync
        useAsync = false; instant = true
        try { update(srcTarget, srcTex, texMatrix, w, h, external) }
        finally { useAsync = wasAsync; instant = false }
    }

    fun release(keepPrograms: Boolean = false) {
        if (allocated) {
            GLES20.glDeleteFramebuffers(2, fbo, 0); GLES20.glDeleteTextures(2, tex, 0)
            allocated = false
        }
        if (pbo[0] != 0) { GLES30.glDeleteBuffers(2, pbo, 0); pbo[0] = 0; pbo[1] = 0 }
        pboPending = false
        if (!keepPrograms) {
            intArrayOf(progExternal, prog2d, prog2).filter { it != 0 }
                .forEach { GLES20.glDeleteProgram(it) }
            progExternal = 0; prog2d = 0; prog2 = 0
        }
    }
}
