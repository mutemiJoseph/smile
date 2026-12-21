package io.giktek.smile.gl

import android.opengl.GLES20
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.ln
import kotlin.math.roundToInt

/**
 * Portrait depth-of-field: the subject stays sharp and its surroundings are blurred, like
 * a wide-aperture lens. The mask comes from [io.giktek.smile.fx.PersonSegmenter]; where
 * there is no person, the point the user focused on is kept sharp instead.
 *
 * The blur is a dual-filter (Kawase) pyramid, so even a heavy blur is smooth and cheap;
 * its coarsest level is a fixed fraction of the frame, so a full-resolution still has the
 * same blur as the viewfinder. The mask is dilated and feathered: a slightly soft edge
 * hides segmentation error better than a precise hard one.
 */
class PortraitBlur {

    private var progDown = 0
    private var progUp = 0
    private var progComposite = 0
    private var maskTex = 0
    private val down = ArrayList<FxRenderer.Target>()
    private val up = ArrayList<FxRenderer.Target>()
    private var w = 0; private var h = 0

    private fun ensurePrograms() {
        if (progDown != 0) return
        progDown = link(DOWN); progUp = link(UP); progComposite = link(COMPOSITE)
        val ids = IntArray(1)
        GLES20.glGenTextures(1, ids, 0); maskTex = ids[0]
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, maskTex)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glPixelStorei(GLES20.GL_UNPACK_ALIGNMENT, 1)
        setMask(ByteArray(1), 1, 1)
    }

    private fun ensure(width: Int, height: Int) {
        ensurePrograms()
        if (width == w && height == h && down.isNotEmpty()) return
        releaseTargets()
        w = width; h = height
        val levels = (ln(minOf(w, h) / 90f) / ln(2f)).roundToInt().coerceIn(2, 6)
        var lw = w / 2; var lh = h / 2
        repeat(levels) {
            down += FxRenderer.Target(lw.coerceAtLeast(2), lh.coerceAtLeast(2), false)
            up += FxRenderer.Target(lw.coerceAtLeast(2), lh.coerceAtLeast(2), false)
            lw /= 2; lh /= 2
        }
    }

    /** Uploads the subject mask: one byte per pixel, first row at the top of the frame. */
    fun setMask(bytes: ByteArray, maskW: Int, maskH: Int) {
        ensurePrograms()
        val buf = ByteBuffer.allocateDirect(bytes.size).order(ByteOrder.nativeOrder()).apply { put(bytes); rewind() }
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, maskTex)
        GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_LUMINANCE, maskW, maskH, 0,
            GLES20.GL_LUMINANCE, GLES20.GL_UNSIGNED_BYTE, buf)
    }

    /**
     * Blurs [srcTex] and composites the sharp subject over it, into [dstFbo].
     * [strength] is 0..1. [person] and [spot] weight the two ways of choosing the subject:
     * the segmentation mask, and a soft disc at ([spotX], [spotY]), upright, y up.
     * [toUpright] maps target coordinates to upright frame coordinates.
     */
    fun render(srcTex: Int, width: Int, height: Int, strength: Float, person: Float, spot: Float,
               spotX: Float, spotY: Float, aspect: Float, toUpright: FloatArray, dstFbo: Int) {
        ensure(width, height)
        GLES20.glDisable(GLES20.GL_BLEND)
        val spread = 0.6f + strength * 1.6f
        var from = srcTex; var fw = width; var fh = height
        for (t in down) {
            t.bind()
            pass(progDown, from, spread / fw, spread / fh)
            from = t.tex; fw = t.w; fh = t.h
        }
        for (i in down.size - 2 downTo 0) {
            val t = up[i]
            t.bind()
            pass(progUp, from, spread / fw, spread / fh)
            from = t.tex; fw = t.w; fh = t.h
        }
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, dstFbo)
        GLES20.glViewport(0, 0, width, height)
        val p = progComposite
        GLES20.glUseProgram(p)
        fun u(n: String) = GLES20.glGetUniformLocation(p, n)
        fun tex(unit: Int, n: String, id: Int) {
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0 + unit)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, id)
            GLES20.glUniform1i(u(n), unit)
        }
        tex(0, "uSharp", srcTex); tex(1, "uBlur", from); tex(2, "uMask", maskTex)
        GLES20.glUniformMatrix3fv(u("uToUp"), 1, false, toUpright, 0)
        GLES20.glUniform2f(u("uRes"), width.toFloat(), height.toFloat())
        GLES20.glUniform1f(u("uAmount"), (strength / 0.18f).coerceIn(0f, 1f))
        GLES20.glUniform2f(u("uChoose"), person, spot)
        GLES20.glUniform2f(u("uSpot"), spotX, spotY)
        GLES20.glUniform1f(u("uAspect"), aspect)
        drawQuad(p)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
    }

    private fun pass(prog: Int, src: Int, dx: Float, dy: Float) {
        GLES20.glUseProgram(prog)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, src)
        GLES20.glUniform1i(GLES20.glGetUniformLocation(prog, "uTex"), 0)
        GLES20.glUniform2f(GLES20.glGetUniformLocation(prog, "uPx"), dx, dy)
        drawQuad(prog)
    }

    private fun drawQuad(prog: Int) {
        val aPos = GLES20.glGetAttribLocation(prog, "aPos")
        GLES20.glEnableVertexAttribArray(aPos)
        GLES20.glVertexAttribPointer(aPos, 2, GLES20.GL_FLOAT, false, 0, QUAD)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glDisableVertexAttribArray(aPos)
    }

    private fun releaseTargets() {
        down.forEach { it.release() }; up.forEach { it.release() }
        down.clear(); up.clear(); w = 0; h = 0
    }

    fun release() {
        releaseTargets()
        for (p in listOf(progDown, progUp, progComposite)) if (p != 0) GLES20.glDeleteProgram(p)
        if (maskTex != 0) GLES20.glDeleteTextures(1, intArrayOf(maskTex), 0)
        progDown = 0; progUp = 0; progComposite = 0; maskTex = 0
    }

    private companion object {
        const val VERTEX = """
            attribute vec2 aPos; varying vec2 vUv;
            void main() { gl_Position = vec4(aPos, 0.0, 1.0); vUv = aPos * 0.5 + 0.5; }
        """
        const val DOWN = """
            precision mediump float; varying vec2 vUv;
            uniform sampler2D uTex; uniform vec2 uPx;
            void main() {
                vec3 c = texture2D(uTex, vUv).rgb * 4.0;
                c += texture2D(uTex, vUv - uPx).rgb + texture2D(uTex, vUv + uPx).rgb;
                c += texture2D(uTex, vUv + vec2(uPx.x, -uPx.y)).rgb + texture2D(uTex, vUv - vec2(uPx.x, -uPx.y)).rgb;
                gl_FragColor = vec4(c / 8.0, 1.0);
            }
        """
        const val UP = """
            precision mediump float; varying vec2 vUv;
            uniform sampler2D uTex; uniform vec2 uPx;
            void main() {
                vec3 c = texture2D(uTex, vUv + vec2(-uPx.x * 2.0, 0.0)).rgb;
                c += texture2D(uTex, vUv + vec2(-uPx.x, uPx.y)).rgb * 2.0;
                c += texture2D(uTex, vUv + vec2(0.0, uPx.y * 2.0)).rgb;
                c += texture2D(uTex, vUv + vec2(uPx.x, uPx.y)).rgb * 2.0;
                c += texture2D(uTex, vUv + vec2(uPx.x * 2.0, 0.0)).rgb;
                c += texture2D(uTex, vUv + vec2(uPx.x, -uPx.y)).rgb * 2.0;
                c += texture2D(uTex, vUv + vec2(0.0, -uPx.y * 2.0)).rgb;
                c += texture2D(uTex, vUv + vec2(-uPx.x, -uPx.y)).rgb * 2.0;
                gl_FragColor = vec4(c / 12.0, 1.0);
            }
        """
        const val COMPOSITE = """
            precision highp float; varying vec2 vUv;
            uniform sampler2D uSharp; uniform sampler2D uBlur; uniform sampler2D uMask;
            uniform mat3 uToUp; uniform vec2 uRes; uniform float uAmount;
            uniform vec2 uChoose; uniform vec2 uSpot; uniform float uAspect;
            void main() {
                vec2 fn = gl_FragCoord.xy / uRes;
                vec2 up = (uToUp * vec3(fn, 1.0)).xy;
                vec2 uv = vec2(up.x, 1.0 - up.y);
                float e = 0.008;
                float m = max(texture2D(uMask, uv).r * 0.6 + 0.1 * (
                    texture2D(uMask, uv + vec2(e, 0.0)).r + texture2D(uMask, uv - vec2(e, 0.0)).r +
                    texture2D(uMask, uv + vec2(0.0, e)).r + texture2D(uMask, uv - vec2(0.0, e)).r), 0.0);
                m = smoothstep(0.30, 0.60, m) * uChoose.x;
                float d = length((up - uSpot) * vec2(uAspect, 1.0));
                m = max(m, smoothstep(0.30, 0.17, d) * uChoose.y);
                vec3 sharp = texture2D(uSharp, fn).rgb;
                gl_FragColor = vec4(mix(sharp, texture2D(uBlur, fn).rgb, (1.0 - m) * uAmount), 1.0);
            }
        """

        fun compile(type: Int, src: String): Int {
            val s = GLES20.glCreateShader(type)
            GLES20.glShaderSource(s, src); GLES20.glCompileShader(s)
            val st = IntArray(1); GLES20.glGetShaderiv(s, GLES20.GL_COMPILE_STATUS, st, 0)
            require(st[0] == GLES20.GL_TRUE) { "portrait shader: ${GLES20.glGetShaderInfoLog(s)}" }
            return s
        }

        fun link(frag: String): Int {
            val p = GLES20.glCreateProgram()
            val v = compile(GLES20.GL_VERTEX_SHADER, VERTEX)
            val f = compile(GLES20.GL_FRAGMENT_SHADER, frag)
            GLES20.glAttachShader(p, v); GLES20.glAttachShader(p, f); GLES20.glLinkProgram(p)
            GLES20.glDeleteShader(v); GLES20.glDeleteShader(f)
            return p
        }

        val QUAD = ByteBuffer.allocateDirect(8 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
            .apply { put(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)); position(0) }
    }
}
