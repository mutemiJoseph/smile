package io.giktek.smile.gl

import android.graphics.Bitmap
import android.opengl.GLES20
import android.opengl.GLUtils
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Night mode's merge: N frames at the same exposure, aligned and averaged.
 *
 * This is the core of every modern night mode (HDR+, Deep Fusion, Night Sight):
 * sensor noise is independent frame to frame, the scene is not, so averaging N
 * aligned frames cuts noise by ~sqrt(N) without smearing a single edge - the
 * smoothness no single-frame filter can reach without turning texture to paint.
 *
 * Robust, not a plain mean. Each frame's contribution is weighted per pixel by how
 * well it agrees with the reference *beyond the expected noise*: a moving hand, a
 * passing car or residual misalignment disagrees by far more than noise and falls
 * to the reference alone, so motion never ghosts. The comparison uses a small
 * local average, because a single noisy pixel always "disagrees" a little.
 *
 * Accumulates in RGBA8 ping-pong targets with the running weight in alpha (w/8).
 * At <= 8 frames the rounding error stays well under one level - far below the
 * noise being removed - and it avoids depending on float render targets, which
 * budget Mali drivers do not reliably expose.
 */
class BurstMerge {

    companion object {
        private const val VERTEX = """
            attribute vec2 aPos;
            attribute vec2 aTex;
            varying vec2 vUv;
            void main() { gl_Position = vec4(aPos, 0.0, 1.0); vUv = aTex; }
        """

        private const val INIT = """
            precision highp float;
            uniform sampler2D uRef;
            varying vec2 vUv;
            void main() { gl_FragColor = vec4(texture2D(uRef, vUv).rgb, 1.0 / 8.0); }
        """

        private const val FINAL = """
            precision highp float;
            uniform sampler2D uAcc;
            varying vec2 vUv;
            void main() { gl_FragColor = vec4(texture2D(uAcc, vUv).rgb, 1.0); }
        """

        private const val ACCUM = """
            precision highp float;
            uniform sampler2D uRef;
            uniform sampler2D uCur;
            uniform sampler2D uAcc;
            // Shift field: 3x3 tile-centre shifts that align the current frame onto
            // the reference, interpolated bilinearly (FrameAlign.ShiftField).
            uniform vec2 uField[9];
            uniform vec2 uTexel;
            uniform float uSigma;    // expected noise, display units
            varying vec2 vUv;
            const vec3 LUMA = vec3(0.2126, 0.7152, 0.0722);

            vec3 local(sampler2D t, vec2 uv) {
                vec2 o = uTexel;
                return (texture2D(t, uv).rgb * 2.0
                      + texture2D(t, uv + vec2(o.x, 0.0)).rgb + texture2D(t, uv - vec2(o.x, 0.0)).rgb
                      + texture2D(t, uv + vec2(0.0, o.y)).rgb + texture2D(t, uv - vec2(0.0, o.y)).rgb) / 6.0;
            }

            // Disagreement between the reference and the current frame at [c], in
            // units of the noise expected between two 6-tap local averages (~0.67
            // sigma). Using the full per-pixel sigma here, as before, accepted
            // misregistered edges as "noise" and averaged them into a soft blur.
            vec2 fieldAt(vec2 uv) {
                vec2 g = clamp(uv * 3.0 - 0.5, 0.0, 2.0);
                vec2 s = vec2(0.0);
                s += uField[0] * max(0.0, 1.0 - abs(g.x - 0.0)) * max(0.0, 1.0 - abs(g.y - 0.0));
                s += uField[1] * max(0.0, 1.0 - abs(g.x - 1.0)) * max(0.0, 1.0 - abs(g.y - 0.0));
                s += uField[2] * max(0.0, 1.0 - abs(g.x - 2.0)) * max(0.0, 1.0 - abs(g.y - 0.0));
                s += uField[3] * max(0.0, 1.0 - abs(g.x - 0.0)) * max(0.0, 1.0 - abs(g.y - 1.0));
                s += uField[4] * max(0.0, 1.0 - abs(g.x - 1.0)) * max(0.0, 1.0 - abs(g.y - 1.0));
                s += uField[5] * max(0.0, 1.0 - abs(g.x - 2.0)) * max(0.0, 1.0 - abs(g.y - 1.0));
                s += uField[6] * max(0.0, 1.0 - abs(g.x - 0.0)) * max(0.0, 1.0 - abs(g.y - 2.0));
                s += uField[7] * max(0.0, 1.0 - abs(g.x - 1.0)) * max(0.0, 1.0 - abs(g.y - 2.0));
                s += uField[8] * max(0.0, 1.0 - abs(g.x - 2.0)) * max(0.0, 1.0 - abs(g.y - 2.0));
                return s;
            }

            // Catmull-Rom sample of the current frame. A bilinear fetch at a
            // sub-pixel offset is itself a blur; averaging several such fetches
            // softened every merged photo even when alignment was perfect.
            vec3 cubic(sampler2D t, vec2 uv) {
                vec2 size = 1.0 / uTexel;
                vec2 p = uv * size - 0.5;
                vec2 f = fract(p);
                vec2 b = (floor(p) + 0.5) * uTexel;
                vec2 w0 = f * (-0.5 + f * (1.0 - 0.5 * f));
                vec2 w1 = 1.0 + f * f * (-2.5 + 1.5 * f);
                vec2 w2 = f * (0.5 + f * (2.0 - 1.5 * f));
                vec2 w3 = f * f * (-0.5 + 0.5 * f);
                vec3 r = vec3(0.0);
                for (int j = 0; j < 4; j++) {
                    float wy = j == 0 ? w0.y : (j == 1 ? w1.y : (j == 2 ? w2.y : w3.y));
                    float oy = float(j - 1) * uTexel.y;
                    r += wy * (texture2D(t, b + vec2(-uTexel.x, oy)).rgb * w0.x
                             + texture2D(t, b + vec2(0.0, oy)).rgb * w1.x
                             + texture2D(t, b + vec2(uTexel.x, oy)).rgb * w2.x
                             + texture2D(t, b + vec2(2.0 * uTexel.x, oy)).rgb * w3.x);
                }
                return clamp(r, 0.0, 1.0);
            }

            float disagreement(vec2 c, vec3 refL) {
                vec3 d = local(uCur, c) - refL;
                float dl = dot(d, LUMA);
                float dc = length(d - vec3(dl));
                float s = uSigma * 0.67;
                return (dl * dl + 0.5 * dc * dc) / (s * s);
            }

            void main() {
                vec2 cuv = vUv + fieldAt(vUv);
                vec4 acc = texture2D(uAcc, vUv);
                float W = acc.a * 8.0;
                // Outside the moving frame after the shift: nothing to add.
                if (cuv.x < 0.0 || cuv.y < 0.0 || cuv.x > 1.0 || cuv.y > 1.0) { gl_FragColor = acc; return; }
                vec3 refL = local(uRef, vUv);
                // Per-pixel refinement of the global alignment: handheld frames also
                // rotate slightly and have parallax, which one translation cannot
                // absorb, so the best of five 1-px neighbours is taken. Off-centre
                // candidates carry a small penalty so noise alone does not pull a
                // pixel away from the global estimate.
                vec2 best = cuv;
                float e = disagreement(cuv, refL);
                float t;
                vec2 c;
                c = cuv + vec2(uTexel.x, 0.0);  t = disagreement(c, refL) + 0.6; if (t < e) { e = t; best = c; }
                c = cuv - vec2(uTexel.x, 0.0);  t = disagreement(c, refL) + 0.6; if (t < e) { e = t; best = c; }
                c = cuv + vec2(0.0, uTexel.y);  t = disagreement(c, refL) + 0.6; if (t < e) { e = t; best = c; }
                c = cuv - vec2(0.0, uTexel.y);  t = disagreement(c, refL) + 0.6; if (t < e) { e = t; best = c; }
                c = cuv + uTexel;                       t = disagreement(c, refL) + 0.9; if (t < e) { e = t; best = c; }
                c = cuv - uTexel;                       t = disagreement(c, refL) + 0.9; if (t < e) { e = t; best = c; }
                c = cuv + vec2(uTexel.x, -uTexel.y);    t = disagreement(c, refL) + 0.9; if (t < e) { e = t; best = c; }
                c = cuv + vec2(-uTexel.x, uTexel.y);    t = disagreement(c, refL) + 0.9; if (t < e) { e = t; best = c; }
                vec3 cur = cubic(uCur, best);
                // Anything clearly beyond noise falls back to the reference: a moving
                // hand, residual misalignment. A sharp reference beats a soft average.
                float w = exp(-2.0 * max(e - 1.5, 0.0));
                float nW = W + w;
                vec3 avg = (acc.rgb * W + cur * w) / nW;
                gl_FragColor = vec4(avg, nW / 8.0);
            }
        """

        private fun compile(type: Int, src: String): Int {
            val s = GLES20.glCreateShader(type)
            GLES20.glShaderSource(s, src); GLES20.glCompileShader(s)
            val st = IntArray(1); GLES20.glGetShaderiv(s, GLES20.GL_COMPILE_STATUS, st, 0)
            require(st[0] == GLES20.GL_TRUE) { "merge shader: ${GLES20.glGetShaderInfoLog(s)}" }
            return s
        }

        private fun link(frag: String): Int {
            val p = GLES20.glCreateProgram()
            val v = compile(GLES20.GL_VERTEX_SHADER, VERTEX); val f = compile(GLES20.GL_FRAGMENT_SHADER, frag)
            GLES20.glAttachShader(p, v); GLES20.glAttachShader(p, f); GLES20.glLinkProgram(p)
            val st = IntArray(1); GLES20.glGetProgramiv(p, GLES20.GL_LINK_STATUS, st, 0)
            require(st[0] == GLES20.GL_TRUE) { "merge link: ${GLES20.glGetProgramInfoLog(p)}" }
            GLES20.glDeleteShader(v); GLES20.glDeleteShader(f)
            return p
        }

        private fun fb(a: FloatArray) = ByteBuffer.allocateDirect(a.size * 4)
            .order(ByteOrder.nativeOrder()).asFloatBuffer().apply { put(a); position(0) }

        private val QUAD = fb(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f))
        private val UV = fb(floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f, 1f, 1f))
    }

    private var progInit = 0
    private var progAcc = 0
    private var progFinal = 0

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

    private fun texture(w: Int, h: Int, bmp: Bitmap? = null): Int {
        val ids = IntArray(1); GLES20.glGenTextures(1, ids, 0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, ids[0])
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        if (bmp != null) GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, bmp, 0)
        else GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, w, h, 0,
            GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null)
        return ids[0]
    }

    private var ref = 0
    private val acc = IntArray(2)
    private val fbo = IntArray(2)
    private var w = 0; private var h = 0
    private var cur = 0
    private var frames = 0

    /** Must run on the GL thread with a context current. */
    fun begin(reference: Bitmap) {
        if (progAcc == 0) { progInit = link(INIT); progAcc = link(ACCUM); progFinal = link(FINAL) }
        end()
        w = reference.width; h = reference.height
        ref = texture(w, h, reference)
        for (i in 0..1) acc[i] = texture(w, h)
        GLES20.glGenFramebuffers(2, fbo, 0)
        for (i in 0..1) {
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo[i])
            GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0,
                GLES20.GL_TEXTURE_2D, acc[i], 0)
        }
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo[0])
        GLES20.glViewport(0, 0, w, h)
        GLES20.glUseProgram(progInit)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, ref)
        GLES20.glUniform1i(GLES20.glGetUniformLocation(progInit, "uRef"), 0)
        draw(progInit)
        cur = 0; frames = 1
    }

    /** Folds one more frame in. [shift] from [FrameAlign.estimate] against the reference. */
    fun add(frame: Bitmap, shift: FrameAlign.Shift, sigma: Float) =
        add(frame, FrameAlign.ShiftField.uniform(shift), sigma)

    /** Folds one more frame in, aligned per tile by [field]. */
    fun add(frame: Bitmap, field: FrameAlign.ShiftField, sigma: Float) {
        if (frame.width != w || frame.height != h) return
        val tex = texture(w, h, frame)
        val dst = 1 - cur
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo[dst])
        GLES20.glViewport(0, 0, w, h)
        GLES20.glUseProgram(progAcc)
        fun bind(unit: Int, t: Int, name: String) {
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0 + unit)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, t)
            GLES20.glUniform1i(GLES20.glGetUniformLocation(progAcc, name), unit)
        }
        bind(0, ref, "uRef"); bind(1, tex, "uCur"); bind(2, acc[cur], "uAcc")
        val f = FloatArray(18)
        for (k in 0 until 9) {
            val src = if (field.n == 3) k else 0
            f[k * 2] = field.dx[src]; f[k * 2 + 1] = field.dy[src]
        }
        GLES20.glUniform2fv(GLES20.glGetUniformLocation(progAcc, "uField"), 9, f, 0)
        GLES20.glUniform2f(GLES20.glGetUniformLocation(progAcc, "uTexel"), 1f / w, 1f / h)
        GLES20.glUniform1f(GLES20.glGetUniformLocation(progAcc, "uSigma"), sigma)
        draw(progAcc)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glDeleteTextures(1, intArrayOf(tex), 0)
        cur = dst; frames++
    }

    /** Reads the merged frame back. Rows come back bottom-up and cancel the upload's flip. */
    fun finish(): Bitmap {
        // Alpha carried the running weight. Write an opaque copy before reading back,
        // so no Bitmap path ever treats the weight as premultiplied alpha.
        val dst = 1 - cur
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo[dst])
        GLES20.glViewport(0, 0, w, h)
        GLES20.glUseProgram(progFinal)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, acc[cur])
        GLES20.glUniform1i(GLES20.glGetUniformLocation(progFinal, "uAcc"), 0)
        draw(progFinal)
        cur = dst
        val buf = ByteBuffer.allocateDirect(w * h * 4)
        GLES20.glReadPixels(0, 0, w, h, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, buf)
        buf.rewind()
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        out.copyPixelsFromBuffer(buf)
        end()
        return out
    }

    fun end() {
        if (ref != 0) GLES20.glDeleteTextures(1, intArrayOf(ref), 0)
        if (acc[0] != 0) GLES20.glDeleteTextures(2, acc, 0)
        if (fbo[0] != 0) GLES20.glDeleteFramebuffers(2, fbo, 0)
        ref = 0; acc[0] = 0; acc[1] = 0; fbo[0] = 0; fbo[1] = 0
    }

    fun release() {
        end()
        if (progAcc != 0) {
            GLES20.glDeleteProgram(progAcc); GLES20.glDeleteProgram(progInit); GLES20.glDeleteProgram(progFinal)
        }
        progAcc = 0; progInit = 0; progFinal = 0
    }
}
