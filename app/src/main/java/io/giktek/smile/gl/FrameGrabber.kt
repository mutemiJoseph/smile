package io.giktek.smile.gl

import android.graphics.Bitmap
import android.opengl.GLES20
import android.opengl.GLES30
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Small, upright copies of the live frame, for on-device ML.
 *
 * Rendered from the camera texture with the viewfinder's own transform, so the copy is
 * exactly what the user sees - rotated, framed and (front camera) mirrored the same -
 * and a detection's coordinates are viewfinder coordinates with no mapping step.
 * Read back through a pixel-buffer pair, one frame late, so the GPU is never waited
 * on; a 192x256 frame is 200 KB, well under a millisecond of bus time.
 */
class FrameGrabber {
    private var prog = 0
    private var tex = 0; private var fbo = 0
    private var w = 0; private var h = 0
    private val pbo = IntArray(2)
    private var index = 0
    private var pending = false
    var async = true

    private fun ensure(width: Int, height: Int) {
        if (prog == 0) prog = link()
        if (width == w && height == h && fbo != 0) return
        releaseTargets()
        w = width; h = height
        val ids = IntArray(1)
        GLES20.glGenTextures(1, ids, 0); tex = ids[0]
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tex)
        GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, w, h, 0,
            GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glGenFramebuffers(1, ids, 0); fbo = ids[0]
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo)
        GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0,
            GLES20.GL_TEXTURE_2D, tex, 0)
        if (async) {
            GLES30.glGenBuffers(2, pbo, 0)
            for (b in pbo) {
                GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, b)
                GLES30.glBufferData(GLES30.GL_PIXEL_PACK_BUFFER, w * h * 4, null, GLES30.GL_STREAM_READ)
            }
            GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, 0)
        }
        pending = false
    }

    /**
     * Renders this frame into the small target and returns the PREVIOUS frame's copy,
     * if one is ready. Leaves the default framebuffer bound.
     */
    fun grab(oesTex: Int, texMatrix: FloatArray, outW: Int, outH: Int, width: Int = 192, rotation: Int = 0): Bitmap? {
        val quarter = rotation % 180 != 0
        val height = (width.toLong() * (if (quarter) outW else outH) / (if (quarter) outH else outW)).toInt().coerceAtLeast(1)
        ensure(width, height)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo)
        GLES20.glViewport(0, 0, w, h)
        GLES20.glUseProgram(prog)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GL_TEXTURE_EXTERNAL_OES, oesTex)
        GLES20.glUniform1i(GLES20.glGetUniformLocation(prog, "uTex"), 0)
        GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(prog, "uTexMatrix"), 1, false, texMatrix, 0)
        val aPos = GLES20.glGetAttribLocation(prog, "aPos")
        val aTex = GLES20.glGetAttribLocation(prog, "aTex")
        GLES20.glEnableVertexAttribArray(aPos)
        GLES20.glVertexAttribPointer(aPos, 2, GLES20.GL_FLOAT, false, 0, QUAD)
        GLES20.glEnableVertexAttribArray(aTex)
        GLES20.glVertexAttribPointer(aTex, 2, GLES20.GL_FLOAT, false, 0,
            when (rotation) { 90 -> UV_90; 270 -> UV_270; else -> UV })
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glDisableVertexAttribArray(aPos); GLES20.glDisableVertexAttribArray(aTex)

        var out: Bitmap? = null
        if (async) {
            val prev = (index + 1) % 2
            if (pending) {
                GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, pbo[prev])
                val mapped = GLES30.glMapBufferRange(GLES30.GL_PIXEL_PACK_BUFFER, 0, w * h * 4, GLES30.GL_MAP_READ_BIT)
                if (mapped is ByteBuffer) {
                    out = toUpright(mapped.order(ByteOrder.nativeOrder()))
                    GLES30.glUnmapBuffer(GLES30.GL_PIXEL_PACK_BUFFER)
                }
            }
            GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, pbo[index])
            GLES30.glReadPixels(0, 0, w, h, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, 0)
            GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, 0)
            index = prev; pending = true
        } else {
            val buf = ByteBuffer.allocateDirect(w * h * 4).order(ByteOrder.nativeOrder())
            GLES20.glReadPixels(0, 0, w, h, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, buf)
            out = toUpright(buf)
        }
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        return out
    }

    /** GL rows come bottom-up; ML models want the image upright. */
    private fun toUpright(src: ByteBuffer): Bitmap {
        src.rewind()
        val row = w * 4
        val flipped = ByteBuffer.allocateDirect(w * h * 4)
        val line = ByteArray(row)
        for (y in h - 1 downTo 0) {
            src.position(y * row); src.get(line); flipped.put(line)
        }
        flipped.rewind()
        return Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).apply { copyPixelsFromBuffer(flipped) }
    }

    private fun releaseTargets() {
        if (fbo != 0) GLES20.glDeleteFramebuffers(1, intArrayOf(fbo), 0)
        if (tex != 0) GLES20.glDeleteTextures(1, intArrayOf(tex), 0)
        if (pbo[0] != 0) GLES30.glDeleteBuffers(2, pbo, 0)
        fbo = 0; tex = 0; pbo[0] = 0; pbo[1] = 0; pending = false
    }

    fun release() {
        releaseTargets()
        if (prog != 0) GLES20.glDeleteProgram(prog); prog = 0
    }

    private companion object {
        const val GL_TEXTURE_EXTERNAL_OES = 0x8D65
        fun fb(a: FloatArray) = ByteBuffer.allocateDirect(a.size * 4).order(ByteOrder.nativeOrder())
            .asFloatBuffer().apply { put(a); position(0) }
        val QUAD = fb(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f))
        val UV = fb(floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f, 1f, 1f))
        // Target corners are upright; these name where each sits in a rotated stream.
        val UV_90 = fb(floatArrayOf(1f, 0f, 1f, 1f, 0f, 0f, 0f, 1f))
        val UV_270 = fb(floatArrayOf(0f, 1f, 0f, 0f, 1f, 1f, 1f, 0f))

        fun link(): Int {
            val vs = """
                attribute vec2 aPos; attribute vec2 aTex;
                uniform mat4 uTexMatrix; varying vec2 vTex;
                void main() { gl_Position = vec4(aPos, 0.0, 1.0); vTex = (uTexMatrix * vec4(aTex, 0.0, 1.0)).xy; }
            """
            val fs = """
                #extension GL_OES_EGL_image_external : require
                precision mediump float;
                uniform samplerExternalOES uTex; varying vec2 vTex;
                void main() { gl_FragColor = texture2D(uTex, vTex); }
            """
            fun compile(t: Int, s: String) = GLES20.glCreateShader(t).also {
                GLES20.glShaderSource(it, s); GLES20.glCompileShader(it)
                val st = IntArray(1); GLES20.glGetShaderiv(it, GLES20.GL_COMPILE_STATUS, st, 0)
                require(st[0] == GLES20.GL_TRUE) { "grabber shader: ${GLES20.glGetShaderInfoLog(it)}" }
            }
            val p = GLES20.glCreateProgram()
            val v = compile(GLES20.GL_VERTEX_SHADER, vs); val f = compile(GLES20.GL_FRAGMENT_SHADER, fs)
            GLES20.glAttachShader(p, v); GLES20.glAttachShader(p, f); GLES20.glLinkProgram(p)
            GLES20.glDeleteShader(v); GLES20.glDeleteShader(f)
            return p
        }
    }
}
