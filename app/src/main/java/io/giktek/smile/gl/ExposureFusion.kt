package io.giktek.smile.gl

import android.graphics.Bitmap
import android.opengl.GLES20
import android.opengl.GLUtils
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Mertens exposure fusion of a bracketed burst.
 *
 * This is the single largest image-quality lever available to us. Budget phones
 * blow highlights because Qualcomm's multi-frame noise reduction averages frames at
 * *normal* exposure — it reduces noise but buys no highlight headroom. Fusing a
 * genuine bracket recovers the highlights the sensor could always see.
 *
 * Mertens needs no HDR radiance reconstruction and no camera response curve: it
 * weights each exposure per pixel by contrast, saturation and well-exposedness, and
 * blends. That makes it far cheaper than a true HDR pipeline and a good fit here.
 *
 * Weights are computed and blurred at 1/4 resolution, then upsampled. Blurring is
 * what prevents seams where the dominant exposure changes; doing it small makes the
 * blur almost free and costs nothing visible, since the weight field is smooth by
 * construction.
 */
class ExposureFusion {

    companion object {
        private const val SCALE = 4

        private const val VERTEX = """
            attribute vec2 aPos;
            attribute vec2 aTex;
            varying vec2 vUv;
            void main() { gl_Position = vec4(aPos, 0.0, 1.0); vUv = aTex; }
        """

        /** Per-pixel Mertens weights for three exposures, normalised to sum to 1. */
        private val WEIGHTS = """
            precision highp float;
            uniform sampler2D uA;
            uniform sampler2D uB;
            uniform sampler2D uC;
            uniform vec2 uTexel;
            uniform vec3 uBias;
            uniform vec4 uGates;   // highlight lo/hi, shadow lo/hi
            uniform vec2 uOffA;    // alignment offsets, UV
            uniform vec2 uOffC;
            varying vec2 vUv;
            const vec3 LUMA = vec3(0.2126, 0.7152, 0.0722);

            float weight(sampler2D s, vec2 uv) {
                vec3 c = texture2D(s, uv).rgb;
                float y = dot(c, LUMA);
                // contrast: response to a small Laplacian
                float lap = abs(4.0 * y
                    - dot(texture2D(s, uv + vec2( uTexel.x, 0.0)).rgb, LUMA)
                    - dot(texture2D(s, uv + vec2(-uTexel.x, 0.0)).rgb, LUMA)
                    - dot(texture2D(s, uv + vec2(0.0,  uTexel.y)).rgb, LUMA)
                    - dot(texture2D(s, uv + vec2(0.0, -uTexel.y)).rgb, LUMA));
                // saturation: spread across channels
                float mu = (c.r + c.g + c.b) / 3.0;
                float sat = sqrt(((c.r-mu)*(c.r-mu) + (c.g-mu)*(c.g-mu) + (c.b-mu)*(c.b-mu)) / 3.0);
                // well-exposedness: penalise anything near black or clipped
                vec3 e = exp(-(c - 0.5) * (c - 0.5) / (2.0 * 0.2 * 0.2));
                float well = e.r * e.g * e.b;
                // small floor so a pixel blown in every frame still has a defined blend
                return max(pow(lap + 0.02, 0.8) * pow(sat + 0.05, 0.6) * well, 1e-4);
            }

            void main() {
                // Recovery-only fusion.
                //
                // Pure Mertens lets all three exposures compete everywhere, which
                // drags midtones toward 0.5 and produces the obviously-tone-mapped
                // look labs penalise. Worse, it pulls highlights down even when the
                // mid frame never clipped - pure loss, since the darker frame has no
                // information to add there.
                //
                // So each outer exposure is gated on the mid frame actually running
                // out of range: the under-exposed frame contributes only where the
                // mid frame approaches saturation, the over-exposed one only where it
                // approaches black. Everywhere else the mid frame stands alone and
                // the image keeps its contrast.
                vec3 m = texture2D(uB, vUv).rgb;
                float midMax = max(m.r, max(m.g, m.b));
                float midY = dot(m, LUMA);
                // Engage late: at 0.70 the gate was recruiting the darker frame across
                // most of a bright scene and costing ~34 levels at p95 on frames that
                // were not clipping at all. Highlight recovery is only worth having
                // where highlights are actually about to be lost.
                float needUnder = smoothstep(uGates.x, uGates.y, midMax);
                float needOver  = 1.0 - smoothstep(uGates.z, uGates.w, midY);

                float wa = weight(uA, vUv + uOffA) * uBias.x * needUnder;
                float wb = weight(uB, vUv) * uBias.y;
                float wc = weight(uC, vUv + uOffC) * uBias.z * needOver;
                float sum = wa + wb + wc;
                gl_FragColor = vec4(wa / sum, wb / sum, wc / sum, 1.0);
            }
        """

        private val BLUR = """
            precision highp float;
            uniform sampler2D uW;
            uniform vec2 uTexel;
            uniform vec2 uDir;
            varying vec2 vUv;
            void main() {
                vec3 s = vec3(0.0);
                float wsum = 0.0;
                for (int i = -5; i <= 5; i++) {
                    float w = exp(-float(i * i) / 12.0);
                    s += texture2D(uW, vUv + uDir * float(i) * uTexel).rgb * w;
                    wsum += w;
                }
                gl_FragColor = vec4(s / wsum, 1.0);
            }
        """

        private val BLEND = """
            precision highp float;
            uniform sampler2D uA;
            uniform sampler2D uB;
            uniform sampler2D uC;
            uniform sampler2D uW;
            uniform float uStrength;
            uniform vec2 uOffA;
            uniform vec2 uOffC;
            varying vec2 vUv;
            void main() {
                vec3 w = texture2D(uW, vUv).rgb;
                w /= max(w.r + w.g + w.b, 1e-5);
                vec3 mid = texture2D(uB, vUv).rgb;
                vec3 o = texture2D(uA, vUv + uOffA).rgb * w.r
                       + mid * w.g
                       + texture2D(uC, vUv + uOffC).rgb * w.b;
                // Blend back toward the mid exposure. This is the direct control on
                // how much dynamic-range compression we accept: full fusion recovers
                // the most shadow detail but flattens the image, and a photograph
                // that looks obviously tone-mapped is worse than one that clips a
                // little. Shadow recovery is retained because that is where the mid
                // frame carries no information to blend back toward.
                gl_FragColor = vec4(clamp(mix(mid, o, uStrength), 0.0, 1.0), 1.0);
            }
        """

        private fun compile(t: Int, src: String): Int {
            val s = GLES20.glCreateShader(t)
            GLES20.glShaderSource(s, src); GLES20.glCompileShader(s)
            val st = IntArray(1); GLES20.glGetShaderiv(s, GLES20.GL_COMPILE_STATUS, st, 0)
            require(st[0] == GLES20.GL_TRUE) { "fusion shader: ${GLES20.glGetShaderInfoLog(s)}" }
            return s
        }

        private fun link(frag: String): Int {
            val p = GLES20.glCreateProgram()
            val v = compile(GLES20.GL_VERTEX_SHADER, VERTEX)
            val f = compile(GLES20.GL_FRAGMENT_SHADER, frag)
            GLES20.glAttachShader(p, v); GLES20.glAttachShader(p, f); GLES20.glLinkProgram(p)
            val st = IntArray(1); GLES20.glGetProgramiv(p, GLES20.GL_LINK_STATUS, st, 0)
            require(st[0] == GLES20.GL_TRUE) { "fusion link: ${GLES20.glGetProgramInfoLog(p)}" }
            GLES20.glDeleteShader(v); GLES20.glDeleteShader(f)
            return p
        }

        private fun fb(a: FloatArray) = ByteBuffer.allocateDirect(a.size * 4)
            .order(ByteOrder.nativeOrder()).asFloatBuffer().apply { put(a); position(0) }

        private val QUAD = fb(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f))
        private val UV = fb(floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f, 1f, 1f))
    }

    private var progW = 0; private var progBlur = 0; private var progBlend = 0

    /**
     * A complete fusion configuration. Named so a sweep can re-fuse one captured
     * burst under many settings, which is the only way to compare tunings without
     * the scene changing underneath the measurement.
     */
    data class Tuning(
        val name: String,
        /**
         * Highlight gate: where the under-exposed frame starts/fully contributes.
         * 0.90 chosen from a controlled sweep over one captured burst (every variant
         * fused from identical pixels). Against 0.84 it keeps the same shadow
         * recovery (+18.1) while cutting highlight loss from -24.6 to -7.9 levels and
         * leaving midtones at +1.2. At 0.70 - all-competing Mertens - the same burst
         * lost 52 levels at p95 and 12 at p50, which is the flat tone-mapped look.
         */
        val hiLo: Float = 0.90f, val hiHi: Float = 0.99f,
        /** Shadow gate: where the over-exposed frame fully/stops contributing. */
        val loLo: Float = 0.04f, val loHi: Float = 0.26f,
        val biasUnder: Float = 1.1f, val biasMid: Float = 1.0f, val biasOver: Float = 1.1f,
        val strength: Float = 0.85f,
        /** Whether to translation-align before fusing; false measures its worth. */
        val align: Boolean = true,
    )

    var tuning = Tuning("default")

    /** Last measured shifts, for reporting. */
    var lastShiftA: FrameAlign.Shift? = null
    var lastShiftC: FrameAlign.Shift? = null

    private fun ensure() {
        if (progW != 0) return
        progW = link(WEIGHTS); progBlur = link(BLUR); progBlend = link(BLEND)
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

    private fun upload(bmp: Bitmap): Int {
        val ids = IntArray(1); GLES20.glGenTextures(1, ids, 0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, ids[0])
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, bmp, 0)
        return ids[0]
    }

    private fun target(w: Int, h: Int): Pair<Int, Int> {
        val ids = IntArray(1); GLES20.glGenTextures(1, ids, 0); val t = ids[0]
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, t)
        GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, w, h, 0,
            GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glGenFramebuffers(1, ids, 0); val f = ids[0]
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, f)
        GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0,
            GLES20.GL_TEXTURE_2D, t, 0)
        return t to f
    }

    private fun bindThree(prog: Int, a: Int, b: Int, c: Int) {
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0); GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, a)
        GLES20.glUniform1i(GLES20.glGetUniformLocation(prog, "uA"), 0)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE1); GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, b)
        GLES20.glUniform1i(GLES20.glGetUniformLocation(prog, "uB"), 1)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE2); GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, c)
        GLES20.glUniform1i(GLES20.glGetUniformLocation(prog, "uC"), 2)
    }

    /** @return the fused bitmap, or null on failure. Call on the GL thread. */
    fun fuse(frames: List<Bitmap>): Bitmap? {
        require(frames.size == 3) { "fusion expects exactly 3 exposures" }
        ensure()
        val w = frames[0].width; val h = frames[0].height
        if (frames.any { it.width != w || it.height != h }) return null
        val lw = maxOf(1, w / SCALE); val lh = maxOf(1, h / SCALE)

        // Estimate before upload: alignment is cheap CPU work on thumbnails, and
        // doing it per fuse() keeps the sweep honest (every variant sees the same
        // correction rather than inheriting one).
        var offA = floatArrayOf(0f, 0f); var offC = floatArrayOf(0f, 0f)
        if (tuning.align) {
            val sa = FrameAlign.estimate(frames[1], frames[0])
            val sc = FrameAlign.estimate(frames[1], frames[2])
            lastShiftA = sa; lastShiftC = sc
            offA = floatArrayOf(sa.dx, sa.dy); offC = floatArrayOf(sc.dx, sc.dy)
        } else { lastShiftA = null; lastShiftC = null }

        val src = frames.map { upload(it) }
        val (wTex, wFbo) = target(lw, lh)
        val (bTex, bFbo) = target(lw, lh)
        val (oTex, oFbo) = target(w, h)
        try {
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, wFbo)
            GLES20.glViewport(0, 0, lw, lh)
            GLES20.glUseProgram(progW)
            bindThree(progW, src[0], src[1], src[2])
            GLES20.glUniform2f(GLES20.glGetUniformLocation(progW, "uTexel"), 1f / lw, 1f / lh)
            GLES20.glUniform3f(GLES20.glGetUniformLocation(progW, "uBias"),
                tuning.biasUnder, tuning.biasMid, tuning.biasOver)
            GLES20.glUniform4f(GLES20.glGetUniformLocation(progW, "uGates"),
                tuning.hiLo, tuning.hiHi, tuning.loLo, tuning.loHi)
            GLES20.glUniform2f(GLES20.glGetUniformLocation(progW, "uOffA"), offA[0], offA[1])
            GLES20.glUniform2f(GLES20.glGetUniformLocation(progW, "uOffC"), offC[0], offC[1])
            draw(progW)

            // separable blur of the weight field, ping-ponging between the two targets
            GLES20.glUseProgram(progBlur)
            GLES20.glUniform2f(GLES20.glGetUniformLocation(progBlur, "uTexel"), 1f / lw, 1f / lh)
            var from = wTex; var toFbo = bFbo; var toTex = bTex
            for (dir in listOf(1f to 0f, 0f to 1f)) {
                GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, toFbo)
                GLES20.glViewport(0, 0, lw, lh)
                GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, from)
                GLES20.glUniform1i(GLES20.glGetUniformLocation(progBlur, "uW"), 0)
                GLES20.glUniform2f(GLES20.glGetUniformLocation(progBlur, "uDir"), dir.first, dir.second)
                draw(progBlur)
                val t = from; from = toTex; toTex = t
                toFbo = if (toFbo == bFbo) wFbo else bFbo
            }

            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, oFbo)
            GLES20.glViewport(0, 0, w, h)
            GLES20.glUseProgram(progBlend)
            bindThree(progBlend, src[0], src[1], src[2])
            GLES20.glActiveTexture(GLES20.GL_TEXTURE3)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, from)
            GLES20.glUniform1i(GLES20.glGetUniformLocation(progBlend, "uW"), 3)
            GLES20.glUniform1f(GLES20.glGetUniformLocation(progBlend, "uStrength"), tuning.strength)
            GLES20.glUniform2f(GLES20.glGetUniformLocation(progBlend, "uOffA"), offA[0], offA[1])
            GLES20.glUniform2f(GLES20.glGetUniformLocation(progBlend, "uOffC"), offC[0], offC[1])
            draw(progBlend)

            val buf = ByteBuffer.allocateDirect(w * h * 4)
            GLES20.glReadPixels(0, 0, w, h, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, buf)
            buf.rewind()
            // glReadPixels returns rows bottom-up, and the quad already renders the
            // uploaded bitmaps flipped, so the two cancel - same as the still path.
            return Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).apply { copyPixelsFromBuffer(buf) }
        } finally {
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            GLES20.glDeleteTextures(3, src.toIntArray(), 0)
            GLES20.glDeleteTextures(3, intArrayOf(wTex, bTex, oTex), 0)
            GLES20.glDeleteFramebuffers(3, intArrayOf(wFbo, bFbo, oFbo), 0)
        }
    }

    fun release() {
        intArrayOf(progW, progBlur, progBlend).filter { it != 0 }.forEach { GLES20.glDeleteProgram(it) }
        progW = 0; progBlur = 0; progBlend = 0
    }
}
