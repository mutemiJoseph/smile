package io.giktek.smile.gl

import android.opengl.GLES20
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Edge-aware local tone mapping: "each region of the image its own optimized tone
 * curve", which is how Apple describes its own local operator.
 *
 * Implemented as a **fast guided filter** (He et al.). A naive blur as the base
 * layer produces halos at high-contrast edges — the single most recognisable
 * artifact of bad local tone mapping, and one labs penalise explicitly. The guided
 * filter's linear model q = a*I + b is edge-preserving by construction.
 *
 * Costs are kept down by computing the model at 1/8 resolution and relying on
 * bilinear upsampling of (a, b) rather than of the smoothed image — the standard
 * fast-guided-filter trick. At 960x720 that is a 120x90 working set.
 *
 * Only (a, b) are stored, never I^2: both live in [0,1] and survive RGBA8, whereas
 * a squared-luma texture would be swamped by 8-bit quantisation at the variance
 * magnitudes that matter here.
 */
class LocalToneMap {

    companion object {

        private const val LUMA = "const vec3 LUMA = vec3(0.2126, 0.7152, 0.0722);"

        private const val VERTEX = """
            attribute vec2 aPos;
            attribute vec2 aTex;
            varying vec2 vUv;
            void main() {
                gl_Position = vec4(aPos, 0.0, 1.0);
                vUv = aTex;
            }
        """

        /** Pass 1: luma, downsampled. 16 bilinear taps cover an 8x8 source region. */
        private fun downsampleSrc(external: Boolean) = buildString {
            if (external) appendLine("#extension GL_OES_EGL_image_external : require")
            appendLine("precision highp float;")
            appendLine(if (external) "uniform samplerExternalOES uTex;" else "uniform sampler2D uTex;")
            append("""
                uniform mat4 uTexMatrix;
                uniform vec2 uTexel;
                varying vec2 vUv;
                $LUMA
                void main() {
                    float s = 0.0;
                    for (int y = 0; y < 4; y++) {
                        for (int x = 0; x < 4; x++) {
                            vec2 o = (vec2(float(x), float(y)) * 2.0 - 3.0) * uTexel;
                            vec2 uv = (uTexMatrix * vec4(vUv + o, 0.0, 1.0)).xy;
                            s += dot(texture2D(uTex, uv).rgb, LUMA);
                        }
                    }
                    gl_FragColor = vec4(s / 16.0, 0.0, 0.0, 1.0);
                }
            """.trimIndent())
        }

        /**
         * Pass 2: the guided-filter linear model over a 7x7 window.
         * highp matters here: variance is E[I^2] - E[I]^2, and at mediump (fp16 on
         * Mali) that subtraction loses the small variances this filter keys on.
         */
        private val MODEL = """
            precision highp float;
            uniform sampler2D uLow;
            uniform vec2 uTexel;
            uniform float uEps;
            varying vec2 vUv;
            void main() {
                float sum = 0.0;
                float sumSq = 0.0;
                for (int y = -3; y <= 3; y++) {
                    for (int x = -3; x <= 3; x++) {
                        float v = texture2D(uLow, vUv + vec2(float(x), float(y)) * uTexel).r;
                        sum += v;
                        sumSq += v * v;
                    }
                }
                float mean = sum / 49.0;
                float varI = max(sumSq / 49.0 - mean * mean, 0.0);
                float a = varI / (varI + uEps);
                gl_FragColor = vec4(a, mean * (1.0 - a), 0.0, 1.0);
            }
        """

        /** Pass 3: smooth the model coefficients, as the guided filter requires. */
        private val SMOOTH = """
            precision highp float;
            uniform sampler2D uAb;
            uniform vec2 uTexel;
            varying vec2 vUv;
            void main() {
                vec2 s = vec2(0.0);
                for (int y = -2; y <= 2; y++) {
                    for (int x = -2; x <= 2; x++) {
                        s += texture2D(uAb, vUv + vec2(float(x), float(y)) * uTexel).rg;
                    }
                }
                gl_FragColor = vec4(s / 25.0, 0.0, 1.0);
            }
        """

        private fun compile(type: Int, src: String): Int {
            val s = GLES20.glCreateShader(type)
            GLES20.glShaderSource(s, src); GLES20.glCompileShader(s)
            val st = IntArray(1)
            GLES20.glGetShaderiv(s, GLES20.GL_COMPILE_STATUS, st, 0)
            require(st[0] == GLES20.GL_TRUE) { "LTM shader: ${GLES20.glGetShaderInfoLog(s)}" }
            return s
        }

        private fun link(fragment: String): Int {
            val p = GLES20.glCreateProgram()
            val v = compile(GLES20.GL_VERTEX_SHADER, VERTEX)
            val f = compile(GLES20.GL_FRAGMENT_SHADER, fragment)
            GLES20.glAttachShader(p, v); GLES20.glAttachShader(p, f); GLES20.glLinkProgram(p)
            val st = IntArray(1)
            GLES20.glGetProgramiv(p, GLES20.GL_LINK_STATUS, st, 0)
            require(st[0] == GLES20.GL_TRUE) { "LTM link: ${GLES20.glGetProgramInfoLog(p)}" }
            GLES20.glDeleteShader(v); GLES20.glDeleteShader(f)
            return p
        }

        private fun quad(a: FloatArray) = ByteBuffer.allocateDirect(a.size * 4)
            .order(ByteOrder.nativeOrder()).asFloatBuffer().apply { put(a); position(0) }

        private val QUAD = quad(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f))
        private val UV = quad(floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f, 1f, 1f))
    }

    private var progDownExternal = 0
    private var progDown2d = 0
    private var progModel = 0
    private var progSmooth = 0

    private var lowW = 0; private var lowH = 0
    private val tex = IntArray(3)      // 0: luma, 1: model, 2: smoothed model
    private val fbo = IntArray(3)
    private var allocated = false

    /** Edge threshold. Larger keeps more as "flat region" and smooths harder. */
    var eps = 0.0025f

    /** Guided-filter working resolution divisor; raised by the quality ladder. */
    var scale = 8

    private fun ensurePrograms() {
        if (progModel != 0) return
        progDownExternal = link(downsampleSrc(true))
        progDown2d = link(downsampleSrc(false))
        progModel = link(MODEL)
        progSmooth = link(SMOOTH)
    }

    private fun ensureTargets(w: Int, h: Int) {
        val nw = maxOf(1, w / scale); val nh = maxOf(1, h / scale)
        if (allocated && nw == lowW && nh == lowH) return
        releaseTargets()
        lowW = nw; lowH = nh
        GLES20.glGenTextures(3, tex, 0)
        GLES20.glGenFramebuffers(3, fbo, 0)
        for (i in 0..2) {
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tex[i])
            GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, lowW, lowH, 0,
                GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo[i])
            GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0,
                GLES20.GL_TEXTURE_2D, tex[i], 0)
            val st = GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER)
            require(st == GLES20.GL_FRAMEBUFFER_COMPLETE) { "LTM FBO incomplete: 0x${Integer.toHexString(st)}" }
        }
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        allocated = true
    }

    private fun drawQuad(prog: Int) {
        val aPos = GLES20.glGetAttribLocation(prog, "aPos")
        val aTex = GLES20.glGetAttribLocation(prog, "aTex")
        GLES20.glEnableVertexAttribArray(aPos)
        GLES20.glVertexAttribPointer(aPos, 2, GLES20.GL_FLOAT, false, 0, QUAD)
        GLES20.glEnableVertexAttribArray(aTex)
        GLES20.glVertexAttribPointer(aTex, 2, GLES20.GL_FLOAT, false, 0, UV)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glDisableVertexAttribArray(aPos)
        GLES20.glDisableVertexAttribArray(aTex)
    }

    /**
     * Runs the three low-resolution passes and returns the texture holding the
     * smoothed (a, b) coefficients, to be sampled bilinearly at full resolution.
     */
    fun compute(srcTarget: Int, srcTex: Int, texMatrix: FloatArray, w: Int, h: Int, external: Boolean): Int {
        ensurePrograms()
        ensureTargets(w, h)

        // Pass 1 — downsample to luma
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo[0])
        GLES20.glViewport(0, 0, lowW, lowH)
        val down = if (external) progDownExternal else progDown2d
        GLES20.glUseProgram(down)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(srcTarget, srcTex)
        GLES20.glUniform1i(GLES20.glGetUniformLocation(down, "uTex"), 0)
        GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(down, "uTexMatrix"), 1, false, texMatrix, 0)
        GLES20.glUniform2f(GLES20.glGetUniformLocation(down, "uTexel"), 1f / w, 1f / h)
        drawQuad(down)

        // Pass 2 — guided-filter linear model
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo[1])
        GLES20.glViewport(0, 0, lowW, lowH)
        GLES20.glUseProgram(progModel)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tex[0])
        GLES20.glUniform1i(GLES20.glGetUniformLocation(progModel, "uLow"), 0)
        GLES20.glUniform2f(GLES20.glGetUniformLocation(progModel, "uTexel"), 1f / lowW, 1f / lowH)
        GLES20.glUniform1f(GLES20.glGetUniformLocation(progModel, "uEps"), eps)
        drawQuad(progModel)

        // Pass 3 — smooth the coefficients
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo[2])
        GLES20.glViewport(0, 0, lowW, lowH)
        GLES20.glUseProgram(progSmooth)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tex[1])
        GLES20.glUniform1i(GLES20.glGetUniformLocation(progSmooth, "uAb"), 0)
        GLES20.glUniform2f(GLES20.glGetUniformLocation(progSmooth, "uTexel"), 1f / lowW, 1f / lowH)
        drawQuad(progSmooth)

        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        return tex[2]
    }

    private fun releaseTargets() {
        if (!allocated) return
        GLES20.glDeleteFramebuffers(3, fbo, 0)
        GLES20.glDeleteTextures(3, tex, 0)
        allocated = false
    }

    fun release() {
        releaseTargets()
        intArrayOf(progDownExternal, progDown2d, progModel, progSmooth)
            .filter { it != 0 }.forEach { GLES20.glDeleteProgram(it) }
        progDownExternal = 0; progDown2d = 0; progModel = 0; progSmooth = 0
    }
}
