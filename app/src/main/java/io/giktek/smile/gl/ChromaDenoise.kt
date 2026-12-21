package io.giktek.smile.gl

import android.opengl.GLES20
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Chroma noise reduction, done at reduced resolution.
 *
 * Luma and chroma noise are not equally costly. Chroma noise reads as coloured
 * speckle and is the single most "cheap phone" artifact there is, while human
 * chroma acuity is low enough that smoothing colour hard is nearly invisible.
 * Luma grain, by contrast, reads as texture — and every generation of both Apple
 * and Samsung has been criticised for smoothing it away into watercolour.
 *
 * So: colour is denoised aggressively and at 1/4 resolution (cheap, and the
 * downsample is itself a strong low-pass), while luma is treated separately and
 * very gently in the main shader.
 */
class ChromaDenoise {

    companion object {
        private const val VERTEX = """
            attribute vec2 aPos;
            attribute vec2 aTex;
            varying vec2 vUv;
            void main() { gl_Position = vec4(aPos, 0.0, 1.0); vUv = aTex; }
        """

        /** BT.709 luma, and the Cb/Cr scalings that go with it. */
        private const val COLOUR = """
            const vec3 LUMA = vec3(0.2126, 0.7152, 0.0722);
            const float KB = 1.8556;
            const float KR = 1.5748;
        """

        /** Pass 1: downsample to 1/4 and convert to chroma, stored centred on 0.5. */
        private fun extract(external: Boolean) = buildString {
            if (external) appendLine("#extension GL_OES_EGL_image_external : require")
            appendLine("precision highp float;")
            appendLine(if (external) "uniform samplerExternalOES uTex;" else "uniform sampler2D uTex;")
            append("""
                uniform mat4 uTexMatrix;
                uniform vec2 uTexel;
                varying vec2 vUv;
                $COLOUR
                void main() {
                    vec3 acc = vec3(0.0);
                    for (int y = 0; y < 2; y++) {
                        for (int x = 0; x < 2; x++) {
                            vec2 o = (vec2(float(x), float(y)) * 2.0 - 1.0) * uTexel;
                            acc += texture2D(uTex, (uTexMatrix * vec4(vUv + o, 0.0, 1.0)).xy).rgb;
                        }
                    }
                    vec3 c = acc * 0.25;
                    float y = dot(c, LUMA);
                    // Luma rides along in .b: it guides both the blur and the
                    // upsample, so colour stops at the edges luma draws.
                    gl_FragColor = vec4((c.b - y) / KB * 0.5 + 0.5,
                                        (c.r - y) / KR * 0.5 + 0.5, y, 1.0);
                }
            """.trimIndent())
        }

        /**
         * Pass 2: a wide chroma blur, cross-bilateral on luma.
         *
         * A plain Gaussian here spans ~8 full-resolution pixels, and at 100% that
         * showed as red/blue fringes along every dark cable and bezel - colour
         * smeared off one surface onto the next. Weighting each tap by luma
         * similarity keeps the blur inside a surface while still averaging the
         * speckle within it.
         */
        private val BLUR = """
            precision highp float;
            uniform sampler2D uChroma;
            uniform vec2 uTexel;
            uniform vec2 uDir;
            varying vec2 vUv;
            void main() {
                vec3 c0 = texture2D(uChroma, vUv).rgb;
                vec2 s = vec2(0.0);
                float wsum = 0.0;
                for (int i = -4; i <= 4; i++) {
                    vec3 t = texture2D(uChroma, vUv + uDir * float(i) * uTexel).rgb;
                    float w = exp(-float(i * i) / 8.0) * exp(-abs(t.b - c0.b) * 24.0);
                    s += t.rg * w;
                    wsum += w;
                }
                gl_FragColor = vec4(s / wsum, c0.b, 1.0);
            }
        """

        private fun compile(type: Int, src: String): Int {
            val s = GLES20.glCreateShader(type)
            GLES20.glShaderSource(s, src); GLES20.glCompileShader(s)
            val st = IntArray(1)
            GLES20.glGetShaderiv(s, GLES20.GL_COMPILE_STATUS, st, 0)
            require(st[0] == GLES20.GL_TRUE) { "chroma shader: ${GLES20.glGetShaderInfoLog(s)}" }
            return s
        }

        private fun link(fragment: String): Int {
            val p = GLES20.glCreateProgram()
            val v = compile(GLES20.GL_VERTEX_SHADER, VERTEX)
            val f = compile(GLES20.GL_FRAGMENT_SHADER, fragment)
            GLES20.glAttachShader(p, v); GLES20.glAttachShader(p, f); GLES20.glLinkProgram(p)
            val st = IntArray(1)
            GLES20.glGetProgramiv(p, GLES20.GL_LINK_STATUS, st, 0)
            require(st[0] == GLES20.GL_TRUE) { "chroma link: ${GLES20.glGetProgramInfoLog(p)}" }
            GLES20.glDeleteShader(v); GLES20.glDeleteShader(f)
            return p
        }

        private fun buf(a: FloatArray) = ByteBuffer.allocateDirect(a.size * 4)
            .order(ByteOrder.nativeOrder()).asFloatBuffer().apply { put(a); position(0) }

        private val QUAD = buf(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f))
        private val UV = buf(floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f, 1f, 1f))
        const val SCALE = 4
    }

    private var progExternal = 0
    private var prog2d = 0
    private var progBlur = 0
    /** Working (1/4) resolution, for the main shader's guided upsample. */
    var w = 0; private set
    var h = 0; private set
    private val tex = IntArray(2)
    private val fbo = IntArray(2)
    private var allocated = false

    private fun ensure(srcW: Int, srcH: Int) {
        if (progBlur == 0) {
            progExternal = link(extract(true)); prog2d = link(extract(false)); progBlur = link(BLUR)
        }
        val nw = maxOf(1, srcW / SCALE); val nh = maxOf(1, srcH / SCALE)
        if (allocated && nw == w && nh == h) return
        releaseTargets()
        w = nw; h = nh
        GLES20.glGenTextures(2, tex, 0); GLES20.glGenFramebuffers(2, fbo, 0)
        for (i in 0..1) {
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tex[i])
            GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, w, h, 0,
                GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null)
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

    /** @return texture holding denoised (Cb, Cr) at 1/4 resolution. */
    fun compute(srcTarget: Int, srcTex: Int, texMatrix: FloatArray,
                srcW: Int, srcH: Int, external: Boolean): Int {
        ensure(srcW, srcH)

        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo[0])
        GLES20.glViewport(0, 0, w, h)
        val ex = if (external) progExternal else prog2d
        GLES20.glUseProgram(ex)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(srcTarget, srcTex)
        GLES20.glUniform1i(GLES20.glGetUniformLocation(ex, "uTex"), 0)
        GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(ex, "uTexMatrix"), 1, false, texMatrix, 0)
        GLES20.glUniform2f(GLES20.glGetUniformLocation(ex, "uTexel"), 1f / srcW, 1f / srcH)
        draw(ex)

        // separable blur, so a 9-tap radius costs 18 taps rather than 81
        GLES20.glUseProgram(progBlur)
        GLES20.glUniform1i(GLES20.glGetUniformLocation(progBlur, "uChroma"), 0)
        GLES20.glUniform2f(GLES20.glGetUniformLocation(progBlur, "uTexel"), 1f / w, 1f / h)
        for ((i, dir) in listOf(1f to 0f, 0f to 1f).withIndex()) {
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo[(i + 1) % 2])
            GLES20.glViewport(0, 0, w, h)
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tex[i % 2])
            GLES20.glUniform2f(GLES20.glGetUniformLocation(progBlur, "uDir"), dir.first, dir.second)
            draw(progBlur)
        }
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        // The vertical pass (i = 1) reads tex[1] and writes fbo[0], i.e. tex[0]: that
        // is the fully blurred result. Returning tex[1] handed the main shader the
        // horizontal pass only, so colour noise was smoothed in one direction and
        // left as vertical streaks of speckle.
        return tex[0]
    }

    private fun releaseTargets() {
        if (!allocated) return
        GLES20.glDeleteFramebuffers(2, fbo, 0); GLES20.glDeleteTextures(2, tex, 0)
        allocated = false
    }

    fun release() {
        releaseTargets()
        intArrayOf(progExternal, prog2d, progBlur).filter { it != 0 }
            .forEach { GLES20.glDeleteProgram(it) }
        progExternal = 0; prog2d = 0; progBlur = 0
    }
}
