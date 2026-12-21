package io.giktek.smile.gl

import android.graphics.Bitmap
import android.graphics.SurfaceTexture
import android.opengl.*
import java.nio.ByteBuffer
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.view.Surface
import androidx.camera.core.SurfaceOutput
import androidx.camera.core.SurfaceProcessor
import androidx.camera.core.SurfaceRequest
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.util.concurrent.Executor

/**
 * Renders camera frames through a GL shader and out to every CameraX target.
 *
 * The camera delivers frames as GL_TEXTURE_EXTERNAL_OES, where YUV->RGB conversion
 * is done by the texture unit at effectively zero cost. That is why the pipeline
 * samples the external texture directly rather than converting on the CPU or
 * routing through ImageAnalysis, which would cost ~249 MB/s of memory writes at
 * 1080p30 on a device with shared memory bandwidth.
 *
 * Right now the fragment shader is a passthrough. Its purpose is to prove the
 * plumbing and establish a frame-time baseline to measure the real pipeline against.
 */
class GlPassthroughProcessor : SurfaceProcessor {

    data class Stats(
        val fps: Double = 0.0,
        val renderMsAvg: Double = 0.0,
        val renderMsP95: Double = 0.0,
        val frames: Long = 0,
        val inputSize: String = "-",
        val outputs: Int = 0,
        val glVersion: String = "-",
        val tier: String = "full",
        val tierReason: String = "",
        val wbGainR: Float = 1f,
        val wbGainB: Float = 1f,
        val renderer: String = "-",
        val error: String? = null,
    )

    private val _stats = MutableStateFlow(Stats())
    val stats: StateFlow<Stats> = _stats

    private val thread = HandlerThread("smile-gl").apply { start() }
    private val handler = Handler(thread.looper)

    private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
    private var eglConfig: EGLConfig? = null
    private var pbuffer: EGLSurface = EGL14.EGL_NO_SURFACE

    private var texId = 0
    private var surfaceTexture: SurfaceTexture? = null
    /** A linked program plus the attribute/uniform locations both paths bind. */
    private class Prog(val id: Int) {
        val aPos = GLES20.glGetAttribLocation(id, "aPos")
        val aTex = GLES20.glGetAttribLocation(id, "aTex")
        val uTexMatrix = GLES20.glGetUniformLocation(id, "uTexMatrix")
        val uniforms = SmileShader.UNIFORMS.associateWith { GLES20.glGetUniformLocation(id, it) }
    }

    private var progExternal: Prog? = null   // live preview, OES texture
    private var prog2d: Prog? = null         // full-res still, ordinary texture

    /** The look. Applied identically by both paths. */
    @Volatile var params: SmileShader.Params = SmileShader.Params.BASELINE


    private val ltm = LocalToneMap()
    private val chroma = ChromaDenoise()
    private val wb = WhiteBalance()
    private val fusion = ExposureFusion()
    /** Auto white balance on by default; off isolates it for an A/B. */
    @Volatile var autoWhiteBalance = true
    private var chromaTex = 0
    private var srcW = 1; private var srcH = 1
    private val ladder = QualityLadder()

    /**
     * Sensor sensitivity of the current frames, reported from capture metadata.
     * Sets the noise floor that gates clarity and sharpening.
     */
    @Volatile var iso: Int = 400

    /**
     * The user's exposure bias (the sun slider), in stops. Applied in the pipeline
     * rather than through AE compensation: it is instant, it cannot fight our -0.9 EV
     * capture bias, and the preview shows exactly what the photo will be.
     */
    @Volatile var userEv = 0f

    // ------------------------------------------------------------ live effects
    /** Hand tracking source; set while an effect is on. */
    @Volatile var handTracker: io.giktek.smile.fx.HandTracker? = null
    @Volatile var liveEffect = io.giktek.smile.fx.LiveEffect.OFF
    @Volatile var fxParams = io.giktek.smile.fx.FxParams()
    @Volatile var flameSynth: io.giktek.smile.fx.FlameSynth? = null
    @Volatile var electricSynth: io.giktek.smile.fx.ElectricSynth? = null
    /** Test rig: "open" or "fist" scripts a hand; a Bitmap replaces the camera for the tracker. */
    @Volatile var fakeHand: String? = null
    @Volatile var trackerFrame: Bitmap? = null
    private val fx = FxRenderer()
    private val grabber = FrameGrabber()
    private var lastFxNs = 0L
    private var fxStatNs = 0L
    private var ignitionsSeen = 0; private var zapsSeen = 0
    /** The effect is measurably on screen; what the UI's hint reads. */
    @Volatile var fxLit = false; private set
    /** False once it is known this GPU cannot run the effects. */
    val fxSupported get() = fx.supported

    /** Per frame: move the hand and advance the effect. Runs once, before the outputs. */
    private fun stepEffects() {
        val e = liveEffect
        val first = outputs.keys.firstOrNull()?.size ?: return
        val aspect = if (streamRotation(first) % 180 != 0) first.height.toFloat() / first.width
                     else first.width.toFloat() / first.height
        val now = System.nanoTime()
        val dt = if (lastFxNs == 0L) 0.033f else (now - lastFxNs) / 1e9f
        lastFxNs = now
        val ms = android.os.SystemClock.uptimeMillis()
        val hand = fakeHand?.let { io.giktek.smile.fx.FakeHand.pose(it, aspect) } ?: handTracker?.latest
        runCatching { fx.step(e, hand, ms, dt, fxParams, aspect) }
            .onFailure { Log.e(TAG, "fx step failed", it); event("fx failed $it"); liveEffect = io.giktek.smile.fx.LiveEffect.OFF }
        fxLit = fx.active
        flameSynth?.setLevel(if (e == io.giktek.smile.fx.LiveEffect.FLAME) fx.level else 0f)
        electricSynth?.setLevel(if (e == io.giktek.smile.fx.LiveEffect.LIGHTNING) fx.level else 0f)
        if (fx.ignitions != ignitionsSeen) { ignitionsSeen = fx.ignitions; flameSynth?.ignite() }
        if (fx.zaps != zapsSeen) { zapsSeen = fx.zaps; electricSynth?.zap() }
    }

    /** The rotation that makes this camera's sensor upright on a portrait display. */
    @Volatile var sensorRotation = 90

    /** Quarter turn a stream needs before it is upright: a landscape buffer in a portrait UI. */
    private fun streamRotation(size: android.util.Size) = if (size.width > size.height) sensorRotation else 0

    /** Takes this instant's effect light for the photo being shot. */
    fun holdEffectForPhoto() {
        handler.post {
            if (fx.active) runCatching { fx.snapshot() }.onFailure { Log.w(TAG, "fx snapshot failed", it) }
            else fx.clearSnapshot()
        }
    }

    // ------------------------------------------------------------- portrait blur
    /** Background blur from the Pro focus dial, 0 = off. */
    @Volatile var portraitStrength = 0f
    @Volatile var segmenter: io.giktek.smile.fx.PersonSegmenter? = null
    /** Where the user last focused, upright 0..1, y DOWN; null = no choice made. */
    @Volatile var portraitFocus: android.graphics.PointF? = null
    private val portrait = PortraitBlur()
    private val portraitGrabber = FrameGrabber()
    private var maskSeen: io.giktek.smile.fx.PersonSegmenter.Mask? = null
    private var maskSmooth: ByteArray? = null
    private var choosePerson = 1f; private var chooseSpot = 0f
    private var chooseTargetPerson = 1f; private var chooseTargetSpot = 0f

    /** Intermediate targets for the look, by size: effects read it back as a texture. */
    private val scene = HashMap<Long, FxRenderer.Target>()
    private val scene2 = HashMap<Long, FxRenderer.Target>()
    private fun sceneTarget(map: HashMap<Long, FxRenderer.Target>, w: Int, h: Int) =
        map.getOrPut(w.toLong() shl 32 or h.toLong()) { FxRenderer.Target(w, h, false) }

    /** New mask: ease toward it so the blur never pops, and work out what the subject is. */
    private fun updatePortraitMask() {
        val m = segmenter?.latest ?: return
        if (m === maskSeen) return
        maskSeen = m
        val prev = maskSmooth
        val out = if (prev != null && prev.size == m.data.size) ByteArray(prev.size) { i ->
            (((prev[i].toInt() and 255) * 2 + (m.data[i].toInt() and 255) * 3) / 5).toByte()
        } else m.data
        maskSmooth = out
        portrait.setMask(out, m.width, m.height)
        val f = portraitFocus
        var covered = 0
        var i = 0
        while (i < out.size) { if ((out[i].toInt() and 255) > 128) covered++; i += 16 }
        val hasPerson = covered * 16f / out.size > 0.015f
        // A tap on the person, or no tap, keeps the person; a tap on anything else keeps
        // that spot. The segmenter finds people only, so an object gets a soft disc.
        val tappedPerson = f != null && (m.data[(f.y * (m.height - 1)).toInt().coerceIn(0, m.height - 1) * m.width +
            (f.x * (m.width - 1)).toInt().coerceIn(0, m.width - 1)].toInt() and 255) > 128
        val usePerson = hasPerson && (f == null || tappedPerson)
        chooseTargetPerson = if (usePerson) 1f else 0f
        chooseTargetSpot = if (usePerson) 0f else 1f
    }

    /**
     * Everything that happens after the look: portrait blur, then effect light. Takes the
     * look in [src] and writes the final picture to [dstFbo].
     */
    private fun finishPicture(src: Int, w: Int, h: Int, toUp: FloatArray, aspect: Float, strength: Float, withFx: Boolean, frozen: Boolean, dstFbo: Int) {
        val f = portraitFocus
        val sx = f?.x ?: 0.5f; val sy = 1f - (f?.y ?: 0.5f)
        if (strength > 0f && withFx) {
            val t = sceneTarget(scene2, w, h)
            portrait.render(src, w, h, strength, choosePerson, chooseSpot, sx, sy, aspect, toUp, t.fbo)
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, dstFbo); GLES20.glViewport(0, 0, w, h)
            fx.composite(t.tex, w, h, toUp, frozen)
        } else if (strength > 0f) {
            portrait.render(src, w, h, strength, choosePerson, chooseSpot, sx, sy, aspect, toUp, dstFbo)
        } else {
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, dstFbo); GLES20.glViewport(0, 0, w, h)
            fx.composite(src, w, h, toUp, frozen)
        }
    }

    /** Paint in-focus edges on the viewfinder (Pro, manual focus). Never in photos. */
    @Volatile var focusPeaking = false

    /** Sample the scene often (every 6 frames) for a live histogram, not every 45. */
    @Volatile var fastStats = false

    private val _histogram = MutableStateFlow(FloatArray(WhiteBalance.HIST_BINS))
    val histogram: StateFlow<FloatArray> = _histogram

    /** Scene auto-brightness. Off in Pro with manual exposure: the user's ISO and shutter are the brightness. */
    @Volatile var autoKey = true

    /** Absolute scene brightness from capture metadata; sets the exposure target. */
    @Volatile var sceneEv100: Float = 7f
        set(v) { field = v; wb.sceneEv100 = v }

    /**
     * Whether the HAL's own noise reduction is running. When it is, our luma NR
     * backs off to a light touch: stacking two denoisers is what turns texture
     * into watercolour.
     */
    @Volatile var vendorNr: Boolean = true

    /** True while a still is being rendered: the preview's quality ladder does not apply. */
    private var renderingStill = false

    /**
     * Params after the quality ladder and the scene estimate have had their say.
     *
     * The ladder exists to keep the PREVIEW at frame rate. It must never touch a
     * still: a still has no frame budget, and on the KM5 the ladder had walked down
     * to passthrough within a minute of a dim indoor preview - so every photo after
     * that was saved with no look at all, just the raw frame metered 0.9 EV dark.
     */
    private fun effective(): SmileShader.Params {
        val p0 = if (renderingStill) params else ladder.apply(params)
        val p1 = if (vendorNr) p0.copy(lumaNr = p0.lumaNr * 0.35f) else p0
        // Night rendering, automatic - no mode switch needed. In the dark the local
        // shadow lift is what made light sources "scatter": it raised the dim area
        // around every lamp into a glow. Clarity and sharpening, tuned for daylight,
        // only amplify noise there. Highlights are held back from white so lights
        // keep their colour, as Samsung's night photos do.
        val n = WhiteBalance.nightness(sceneEv100, wb.darkFraction).toFloat()
        val p = if (n <= 0f) p1 else p1.copy(
            ltmShadow = p1.ltmShadow * (1f - 0.85f * n),
            ltmHighlight = p1.ltmHighlight + 0.25f * n,
            clarity = p1.clarity * (1f - 0.7f * n),
            sharpen = p1.sharpen * (1f - 0.6f * n),
            definition = p1.definition * (1f - 0.5f * n),
            saturation = if (p1.saturation <= 0.001f) 0f else p1.saturation * (1f + 0.10f * n),
            tone = p1.tone.copy(shoulder = p1.tone.shoulder - 0.06f * n),
        )
        // User exposure. Brightening (userEv > 0) is a straight exposure gain.
        // Dimming (userEv < 0) is "sinking exposure", after Samsung: instead of
        // darkening everything evenly, it protects the highlights, deepens the
        // shadows and raises local contrast, so a lit subject pops out of a darkened
        // background (Chiaroscuro) rather than the whole frame just going dark.
        val dim = (-userEv).coerceIn(0f, 2f) / 2f          // 0 at 0 EV, 1 at -2 EV
        // Local-contrast pops that make the lit subject stand out of a sunk background.
        // The highlight-preserving darkening itself is done in the shader (uSink), so
        // highlights stay put while shadows and mids sink - not a flat exposure cut.
        val pe = if (userEv >= 0f) p else p.copy(
            clarity = p.clarity + 0.30f * dim,
            ltmShadow = p.ltmShadow + 0.40f * dim,
            ltmHighlight = p.ltmHighlight + 0.25f * dim,
            ltmStrength = (p.ltmStrength + 0.20f * dim).coerceAtMost(1.0f),
            saturation = if (p.saturation <= 0.001f) 0f else p.saturation * (1f + 0.12f * dim),
        )
        sinkAmount = if (userEv >= 0f) 0f else dim
        if (!pe.enabled) return pe
        // Quantise so the 1024-entry LUT is only rebuilt on a meaningful change,
        // rather than on every tiny drift of the estimate.
        fun q(v: Float, step: Float) = Math.round(v / step) * step
        // Brightening is a real exposure gain; dimming keeps only a small global cut
        // (the rest is the highlight-preserving sink in the shader).
        val userExp = if (userEv >= 0f) userEv else userEv * 0.2f
        val ev = pe.tone.exposureEv + (if (autoKey) q(wb.exposureEv, 0.05f) else 0f) + userExp
        // White point from the scene's own highlights (see ToneCurve.Shape.white):
        // the brightest real content lands just under white, with ~10% headroom
        // for the shoulder. Only with auto exposure; Pro's manual exposure keeps
        // the fixed mapping so its ISO and shutter mean what they say.
        val white = if (autoKey) q(wb.highLevel * Math.pow(2.0, ev.toDouble()).toFloat() * 1.18f, 0.01f) else 0f
        return pe.copy(tone = pe.tone.copy(
            gainR = if (autoWhiteBalance) pe.tone.gainR * q(wb.gainR, 0.004f) else pe.tone.gainR,
            gainB = if (autoWhiteBalance) pe.tone.gainB * q(wb.gainB, 0.004f) else pe.tone.gainB,
            exposureEv = ev,
            blackPoint = q(wb.blackPoint, 0.0005f),
            white = white,
        ))
    }

    /** Set by [effective]: how hard the shader should "sink" shadows/mids (0..1). */
    @Volatile private var sinkAmount = 0f

    /**
     * Frames merged into the still being rendered; 1 for single frames and the
     * viewfinder. Averaging N aligned frames cuts noise by about sqrt(N), so the
     * gates that tell grain from detail can open further and the definition band
     * can run at full strength without lifting noise.
     */
    private var stillFrames = 1

    /** Share of the look's [SmileShader.Params.definition] this render may use. */
    private fun detailScale(): Float = when {
        !renderingStill -> 0.6f      // viewfinder: a downscaled, vendor-denoised stream
        stillFrames >= 3 -> 1.0f
        stillFrames == 2 -> 0.8f
        else -> 0.35f                // a lone frame: definition would mostly lift grain
    }

    /** Share of the 1-px sharpen: full on merged stills, less where grain is high. */
    private fun sharpenScale(): Float = when {
        !renderingStill -> 0.8f
        stillFrames >= 2 -> 1.0f
        else -> 0.6f
    }

    /** Luma noise floor (display units) for the current ISO. */
    private fun noiseFloor(): Float {
        val stops = (kotlin.math.ln(iso.coerceAtLeast(100) / 100f) / kotlin.math.ln(2f)).coerceIn(0f, 5f)
        // Calibrated v3: at ISO ~1600 indoors a 0.014 floor still let the final
        // sharpen lift grain; 0.020 put noise level with the stock camera.
        val single = 0.008f + 0.016f * stops / 5f
        // A merge removes noise, not detail; it never quite reaches 1/sqrt(N)
        // because moving areas fall back to fewer frames, hence the 0.6 floor.
        val merged = if (renderingStill && stillFrames > 1)
            (1f / kotlin.math.sqrt(stillFrames.toFloat())).coerceAtLeast(0.6f) else 1f
        return single * merged
    }
    private var abTex = 0

    private val outputs = LinkedHashMap<SurfaceOutput, EGLSurface>()

    private val stMatrix = FloatArray(16)
    private val outMatrix = FloatArray(16)

    /**
     * Zoom the user is asking for right now, from the wheel or pinch.
     *
     * The HAL applies zoom several frames late and in steps, so a viewfinder that
     * only shows the HAL's zoom trails the finger - the wheel moved at 60 fps while
     * the picture lurched behind it. Every frame records the zoom it was actually
     * captured at ([onFrameStarted]); the difference is applied here as a crop in
     * texture space, so the picture tracks the finger exactly and sharpens as the
     * HAL catches up.
     */
    @Volatile var targetZoom = 1f
    private val frameZoom = java.util.concurrent.ConcurrentHashMap<Long, Float>()
    @Volatile private var lastFrameZoom = 1f
    private val zoomM = FloatArray(16)
    private val zoomed = FloatArray(16)

    /** Called from the capture callback as each frame starts exposing. */
    fun onFrameStarted(timestampNs: Long, zoom: Float) {
        frameZoom[timestampNs] = zoom
        lastFrameZoom = zoom
        if (frameZoom.size > 48) {
            val cutoff = timestampNs - 1_000_000_000L
            frameZoom.keys.filter { it < cutoff }.forEach { frameZoom.remove(it) }
        }
    }

    /** Folds the outstanding zoom into [m], scaling about the frame centre. */
    private fun applyZoomCompensation(m: FloatArray, timestampNs: Long) {
        val captured = frameZoom.remove(timestampNs) ?: lastFrameZoom
        val extra = (targetZoom / captured).coerceIn(1f, 4f)
        if (extra < 1.001f) return
        android.opengl.Matrix.setIdentityM(zoomM, 0)
        android.opengl.Matrix.translateM(zoomM, 0, 0.5f, 0.5f, 0f)
        android.opengl.Matrix.scaleM(zoomM, 0, 1f / extra, 1f / extra, 1f)
        android.opengl.Matrix.translateM(zoomM, 0, -0.5f, -0.5f, 0f)
        android.opengl.Matrix.multiplyMM(zoomed, 0, m, 0, zoomM, 0)
        System.arraycopy(zoomed, 0, m, 0, 16)
    }

    private val renderTimes = ArrayDeque<Double>()
    private var lastFrameNs = 0L
    private var frameCount = 0L
    private var glVersion = "-"
    private var rendererName = "-"

    /**
     * Surface lifecycle events, to a file. This device suppresses app logcat, and
     * lifecycle bugs (a frozen viewfinder after a lens flip) are invisible otherwise.
     */
    @Volatile var eventLog: java.io.File? = null
    private fun event(msg: String) {
        Log.i(TAG, msg)
        runCatching { eventLog?.appendText("${System.currentTimeMillis() % 100000} $msg\n") }
    }

    // ------------------------------------------------------------ SurfaceProcessor

    override fun onInputSurface(request: SurfaceRequest) {
        event("input request ${request.resolution}")
        handler.post {
            try {
                ensureEgl()
                releaseInput()

                texId = createExternalTexture()
                val st = SurfaceTexture(texId).apply {
                    setDefaultBufferSize(request.resolution.width, request.resolution.height)
                    setOnFrameAvailableListener({ handler.post { drawFrame() } }, handler)
                }
                surfaceTexture = st
                val surface = Surface(st)
                request.provideSurface(surface, { it.run() }, {
                    surface.release()
                    st.release()
                })
                _stats.value = _stats.value.copy(
                    inputSize = "${request.resolution.width}x${request.resolution.height}",
                    glVersion = glVersion, renderer = rendererName,
                )
            } catch (t: Throwable) {
                event("input FAILED ${t}")
                Log.e(TAG, "onInputSurface failed", t)
                _stats.value = _stats.value.copy(error = "input: ${t.message}")
                request.willNotProvideSurface()
            }
        }
    }

    override fun onOutputSurface(output: SurfaceOutput) {
        handler.post {
            try {
                ensureEgl()
                val surface = output.getSurface({ it.run() }) { /* close event */
                    handler.post {
                        event("output closed size=${output.size} (left ${outputs.size - 1})")
                        outputs.remove(output)?.let { destroyWindowSurface(it) }
                        output.close()
                        _stats.value = _stats.value.copy(outputs = outputs.size)
                    }
                }
                event("output added targets=${output.targets} size=${output.size} (now ${outputs.size + 1})")
                attachOutput(output, surface, retries = 3)
            } catch (t: Throwable) {
                event("output FAILED ${t}")
                Log.e(TAG, "onOutputSurface failed", t)
                _stats.value = _stats.value.copy(error = "output: ${t.message}")
            }
        }
    }

    /**
     * Destroys a window surface safely. A surface destroyed while it is the current
     * draw target is only MARKED for deletion and stays attached to its window - so
     * on a lens flip, when CameraX hands the same viewfinder window back, the new
     * surface failed with EGL_BAD_ALLOC and the viewfinder froze on the last frame of
     * the old camera. Releasing it from the context first makes the destroy real.
     */
    private fun destroyWindowSurface(s: EGLSurface) {
        if (s == EGL14.EGL_NO_SURFACE) return
        EGL14.eglMakeCurrent(eglDisplay, pbuffer, pbuffer, eglContext)
        EGL14.eglDestroySurface(eglDisplay, s)
    }

    /** Creates the window surface for [output], retrying briefly if the window is still busy. */
    private fun attachOutput(output: SurfaceOutput, surface: Surface, retries: Int) {
        // Never create a window surface while another window surface is current.
        EGL14.eglMakeCurrent(eglDisplay, pbuffer, pbuffer, eglContext)
        val eglSurface = EGL14.eglCreateWindowSurface(
            eglDisplay, eglConfig, surface, intArrayOf(EGL14.EGL_NONE), 0
        )
        val err = EGL14.eglGetError()
        if (eglSurface == EGL14.EGL_NO_SURFACE || err != EGL14.EGL_SUCCESS) {
            if (retries > 0) {
                event("output surface busy (0x${Integer.toHexString(err)}), retrying")
                handler.postDelayed({ runCatching { attachOutput(output, surface, retries - 1) }
                    .onFailure { event("output FAILED $it") } }, 80)
                return
            }
            throw IllegalStateException("eglCreateWindowSurface failed: EGL error 0x${Integer.toHexString(err)}")
        }
        outputs[output] = eglSurface
        _stats.value = _stats.value.copy(outputs = outputs.size, error = null)
    }

    fun release() {
        handler.post {
            releaseInput()
            outputs.values.forEach { destroyWindowSurface(it) }
            outputs.keys.forEach { it.close() }
            outputs.clear()
            ltm.release(); chroma.release(); wb.release(); fusion.release(); burst.release()
            grabber.release(); portraitGrabber.release(); fx.release(); portrait.release()
            (scene.values + scene2.values).forEach { it.release() }; scene.clear(); scene2.clear()
            progExternal?.let { GLES20.glDeleteProgram(it.id) }; progExternal = null
            prog2d?.let { GLES20.glDeleteProgram(it.id) }; prog2d = null
            if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
                EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                if (pbuffer != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(eglDisplay, pbuffer)
                if (eglContext != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(eglDisplay, eglContext)
                EGL14.eglTerminate(eglDisplay)
            }
            eglDisplay = EGL14.EGL_NO_DISPLAY
            thread.quitSafely()
        }
    }

    // --------------------------------------------------------------------- render

    private fun drawFrame() {
        val st = surfaceTexture ?: return
        if (outputs.isEmpty()) { st.updateTexImage(); return }

        val t0 = System.nanoTime()
        st.updateTexImage()
        st.getTransformMatrix(stMatrix)
        val frameTs = st.timestamp
        val captured = frameZoom.remove(frameTs)
        stepEffects()
        var grabbed = false; var segGrabbed = false
        choosePerson += (chooseTargetPerson - choosePerson) * 0.15f
        chooseSpot += (chooseTargetSpot - chooseSpot) * 0.15f

        for ((output, eglSurface) in outputs) {
            if (eglSurface == EGL14.EGL_NO_SURFACE) continue
            if (!EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)) {
                if (frameCount % 30L == 0L) event("makeCurrent failed 0x${Integer.toHexString(EGL14.eglGetError())}")
                continue
            }

            output.updateTransformMatrix(outMatrix, stMatrix)
            captured?.let { frameZoom[frameTs] = it }
            applyZoomCompensation(outMatrix, frameTs)

            val size = output.size
            srcW = size.width; srcH = size.height
            val eff = effective()
            abTex = if (eff.ltmStrength > 0f)
                ltm.compute(GL_TEXTURE_EXTERNAL_OES, texId, outMatrix, size.width, size.height, true)
            else 0
            chromaTex = if (eff.chromaNr > 0f)
                chroma.compute(GL_TEXTURE_EXTERNAL_OES, texId, outMatrix, size.width, size.height, true)
            else 0
            // Even async, each estimate costs a couple of passes plus a buffer map.
            // At 45 frames (~1.5 s) the spikes are rare enough to stay out of the
            // p95 window, and white balance has no need to react faster than that.
            if (eff.enabled && frameCount % (if (fastStats) 6L else 45L) == 0L) {
                wb.update(GL_TEXTURE_EXTERNAL_OES, texId, outMatrix, size.width, size.height, true)
            }

            // ML reads the frame exactly as this output frames it (zoom compensation
            // included), once per camera frame and only when the model can take it.
            val tracker = handTracker
            if (liveEffect != io.giktek.smile.fx.LiveEffect.OFF && tracker != null && !grabbed && !tracker.busy) {
                grabbed = true
                val still = trackerFrame
                if (still != null) tracker.submit(still)
                else runCatching { grabber.grab(texId, outMatrix, size.width, size.height, 320, streamRotation(size)) }
                    .getOrNull()?.let { tracker.submit(it) }
            }
            val blur = portraitStrength
            val seg = segmenter
            if (blur > 0f && seg != null && !seg.busy && !segGrabbed) {
                segGrabbed = true
                val still = trackerFrame
                if (still != null) seg.submit(still)
                else runCatching { portraitGrabber.grab(texId, outMatrix, size.width, size.height, 256, streamRotation(size)) }
                    .getOrNull()?.let { seg.submit(it) }
            }
            val aspect = size.width.toFloat() / size.height
            val withFx = fx.active

            val p = progExternal ?: continue
            if (blur > 0f || withFx) {
                val t = sceneTarget(scene, size.width, size.height)
                t.bind()
                GLES20.glUseProgram(p.id)
                GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
                GLES20.glBindTexture(GL_TEXTURE_EXTERNAL_OES, texId)
                drawQuad(p, outMatrix)
                runCatching {
                    if (blur > 0f) updatePortraitMask()
                    finishPicture(t.tex, size.width, size.height, FxTransform.viewToUpright(streamRotation(size)), aspect, blur, withFx, false, 0)
                }.onFailure { event("finish failed $it"); liveEffect = io.giktek.smile.fx.LiveEffect.OFF; portraitStrength = 0f }
            } else {
                GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
                GLES20.glViewport(0, 0, size.width, size.height)
                GLES20.glClearColor(0f, 0f, 0f, 1f)
                GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
                GLES20.glUseProgram(p.id)
                GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
                GLES20.glBindTexture(GL_TEXTURE_EXTERNAL_OES, texId)
                drawQuad(p, outMatrix)
            }

            EGLExt.eglPresentationTimeANDROID(eglDisplay, eglSurface, st.timestamp)
            EGL14.eglSwapBuffers(eglDisplay, eglSurface)
        }

        val renderMs = (System.nanoTime() - t0) / 1e6
        record(renderMs)
        if ((fakeHand != null || trackerFrame != null) && frameCount % 60L == 0L) {
            val s = _stats.value
            event("fx ${liveEffect} level %.2f fps %.1f cpu %.1f/%.1f ms tier %s hand %.1f Hz %s seg %.1f Hz out %s".format(
                fx.level, 60e9 / (System.nanoTime() - fxStatNs).coerceAtLeast(1), s.renderMsAvg, s.renderMsP95, s.tier,
                handTracker?.rate ?: 0f, handTracker?.delegate ?: "-", segmenter?.rate ?: 0f, s.inputSize))
            fxStatNs = System.nanoTime()
        }
    }

    /** Binds look parameters and issues the full-screen quad. Shared by both paths. */
    private fun drawQuad(p: Prog, texMatrix: FloatArray) {
        val q = effective()

        GLES20.glUniform1f(p.uniforms["uLtmStrength"]!!, q.ltmStrength)
        GLES20.glUniform1f(p.uniforms["uLtmShadow"]!!, q.ltmShadow)
        GLES20.glUniform1f(p.uniforms["uLtmHighlight"]!!, q.ltmHighlight)
        GLES20.glUniform1f(p.uniforms["uClarity"]!!, q.clarity)
        GLES20.glUniform1f(p.uniforms["uSharpen"]!!, q.sharpen * sharpenScale())
        GLES20.glUniform1f(p.uniforms["uDefinition"]!!, q.definition * detailScale())
        GLES20.glUniform1f(p.uniforms["uVibrance"]!!, q.vibrance)
        GLES20.glUniform1f(p.uniforms["uNoise"]!!, noiseFloor())
        GLES20.glUniform1f(p.uniforms["uChromaNr"]!!, q.chromaNr)
        GLES20.glUniform1f(p.uniforms["uLumaNr"]!!, q.lumaNr)
        GLES20.glUniform2f(p.uniforms["uSrcTexel"]!!, 1f / srcW, 1f / srcH)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE3)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, chromaTex)
        GLES20.glUniform1i(p.uniforms["uChroma"]!!, 3)
        GLES20.glUniform2f(p.uniforms["uChromaTexel"]!!,
            1f / chroma.w.coerceAtLeast(1), 1f / chroma.h.coerceAtLeast(1))
        GLES20.glActiveTexture(GLES20.GL_TEXTURE2)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, abTex)
        GLES20.glUniform1i(p.uniforms["uAb"]!!, 2)

        GLES20.glUniformMatrix4fv(p.uTexMatrix, 1, false, texMatrix, 0)
        GLES20.glUniform1f(p.uniforms["uEnabled"]!!, if (q.enabled) 1f else 0f)

        // Tone: filmic on luminance, plus exposure, black point and white balance.
        // Recomputed per draw - a handful of pow() calls, cheaper than any cache.
        val t = q.tone
        val film = ToneCurve.film(t)
        GLES20.glUniform4f(p.uniforms["uFilm"]!!, film[0], film[1], film[2], film[3])
        GLES20.glUniform1f(p.uniforms["uExposure"]!!,
            Math.pow(2.0, t.exposureEv.toDouble()).toFloat())
        GLES20.glUniform1f(p.uniforms["uBlack"]!!, t.blackPoint.coerceIn(0f, 0.2f))
        // Gains are estimated in linear light; the shader applies them to the
        // display-encoded colour, so convert once here.
        fun disp(g: Float) = Math.pow(g.toDouble(), 1.0 / 2.4).toFloat()
        GLES20.glUniform3f(p.uniforms["uWb"]!!, disp(t.gainR), disp(t.gainG), disp(t.gainB))
        // Saturation by band, relative to the calibrated 1.0 midtone baseline.
        val k = q.saturation
        GLES20.glUniform3f(p.uniforms["uSat"]!!, q.satShadow * k, q.saturation, q.satHigh * k)
        // Dehaze: the per-scene haze gate (from the WB grid) times the look's strength.
        GLES20.glUniform1f(p.uniforms["uHaze"]!!, wb.hazeAmount * q.dehaze)
        GLES20.glUniform3f(p.uniforms["uHazeA"]!!, wb.hazeAr, wb.hazeAg, wb.hazeAb)
        GLES20.glUniform1f(p.uniforms["uVeg"]!!, q.vegVibrance)
        GLES20.glUniform1f(p.uniforms["uSink"]!!, sinkAmount)
        GLES20.glUniform3f(p.uniforms["uMono"]!!, q.mono.r, q.mono.g, q.mono.b)
        GLES20.glUniform3f(p.uniforms["uShadowTint"]!!, q.shadowTint.r, q.shadowTint.g, q.shadowTint.b)
        GLES20.glUniform3f(p.uniforms["uHighTint"]!!, q.highTint.r, q.highTint.g, q.highTint.b)
        GLES20.glUniform1f(p.uniforms["uFade"]!!, q.fade)
        GLES20.glUniform1f(p.uniforms["uVignette"]!!, q.vignette)
        GLES20.glUniform1f(p.uniforms["uGrain"]!!, q.grain)
        GLES20.glUniform1f(p.uniforms["uPeaking"]!!, if (renderingStill || !focusPeaking) 0f else 1f)

        GLES20.glEnableVertexAttribArray(p.aPos)
        GLES20.glVertexAttribPointer(p.aPos, 2, GLES20.GL_FLOAT, false, 0, QUAD)
        GLES20.glEnableVertexAttribArray(p.aTex)
        GLES20.glVertexAttribPointer(p.aTex, 2, GLES20.GL_FLOAT, false, 0, UV)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glDisableVertexAttribArray(p.aPos)
        GLES20.glDisableVertexAttribArray(p.aTex)
    }

    /**
     * Re-fuses one captured burst under several tunings. Because every variant comes
     * from identical source frames, differences between them are attributable to the
     * parameters alone - which single captures of a changing scene can never show.
     */
    fun fuseSweep(
        frames: List<Bitmap>,
        tunings: List<ExposureFusion.Tuning>,
        onDone: (List<Pair<String, Bitmap>>) -> Unit,
    ) {
        handler.post {
            val out = ArrayList<Pair<String, Bitmap>>()
            runCatching {
                ensureEgl()
                EGL14.eglMakeCurrent(eglDisplay, pbuffer, pbuffer, eglContext)
                val saved = fusion.tuning
                for (t in tunings) {
                    fusion.tuning = t
                    fusion.fuse(frames)?.let { out += t.name to it }
                }
                fusion.tuning = saved
            }.onFailure { Log.e(TAG, "sweep failed", it) }
            onDone(out)
        }
    }

    /**
     * Whether the scene has dynamic range a bracket could actually recover.
     *
     * Thresholds raised sharply once the capture path started metering -0.9 EV below
     * auto-exposure: highlights are now protected at the sensor, so most scenes that
     * previously clipped no longer do, and a multi-second bracket for them is pure
     * cost. Bracketing is reserved for scenes still clipping despite the bias - a
     * window in frame, a lamp pointed at the lens.
     *
     * Clipping remains the trigger rather than shadows: blown highlights are
     * unrecoverable, whereas a dim scene has its shadows in the base exposure already,
     * just noisily, and the local tone map plus the split NR handle that.
     */
    /** Share of the frame that is genuinely dark; tells night from a dim room. */
    val sceneDarkFraction get() = wb.darkFraction

    fun sceneNeedsBracket(): Boolean =
        wb.clippedFraction > 0.025f || (wb.darkFraction > 0.30f && wb.clippedFraction > 0.012f)

    fun sceneSummary(): String =
        "clip %.1f%% dark %.0f%%".format(wb.clippedFraction * 100, wb.darkFraction * 100)

    /** Grabs the current preview frame, already processed, for a capture freeze. */
    fun grabPreview(onDone: (Bitmap?) -> Unit) {
        handler.post {
            val st = surfaceTexture
            val out = runCatching {
                if (st == null || progExternal == null || srcW <= 1) return@runCatching null
                ensureEgl()
                EGL14.eglMakeCurrent(eglDisplay, pbuffer, pbuffer, eglContext)
                val w = (srcW / 2).coerceAtLeast(160)
                val h = (srcH / 2).coerceAtLeast(120)
                val ids = IntArray(1)
                GLES20.glGenTextures(1, ids, 0); val dst = ids[0]
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, dst)
                GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, w, h, 0,
                    GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null)
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
                GLES20.glGenFramebuffers(1, ids, 0); val fbo = ids[0]
                GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo)
                GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0,
                    GLES20.GL_TEXTURE_2D, dst, 0)
                GLES20.glViewport(0, 0, w, h)
                val p = progExternal!!
                GLES20.glUseProgram(p.id)
                GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
                GLES20.glBindTexture(GL_TEXTURE_EXTERNAL_OES, texId)
                drawQuad(p, outMatrix)
                val blur = portraitStrength; val withFx = fx.active
                if (blur > 0f || withFx) {
                    val t = sceneTarget(scene, w, h)
                    GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo)   // making t bound it
                    val from = t.tex
                    GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, from)
                    GLES20.glCopyTexSubImage2D(GLES20.GL_TEXTURE_2D, 0, 0, 0, 0, 0, w, h)
                    finishPicture(from, w, h, FxTransform.viewToUpright(if (w > h) sensorRotation else 0), w.toFloat() / h, blur, withFx, false, fbo)
                }
                GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo)
                val buf = ByteBuffer.allocateDirect(w * h * 4)
                GLES20.glReadPixels(0, 0, w, h, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, buf)
                buf.rewind()
                GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
                GLES20.glDeleteFramebuffers(1, intArrayOf(fbo), 0)
                GLES20.glDeleteTextures(1, intArrayOf(dst), 0)
                val raw = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                    .apply { copyPixelsFromBuffer(buf) }
                // glReadPixels returns rows bottom-up. The still path gets away with
                // ignoring that because its source bitmap was uploaded top-down and
                // the two cancel; here the source is the external texture already
                // oriented for display, so nothing cancels and the grab comes back
                // inverted. Flip it once, explicitly.
                val flip = android.graphics.Matrix().apply { postScale(1f, -1f) }
                Bitmap.createBitmap(raw, 0, 0, w, h, flip, true).also { raw.recycle() }
            }.getOrElse { Log.w(TAG, "preview grab failed", it); null }
            onDone(out)
        }
    }

    /** Last measured inter-frame shift, in pixels of the fused frame. */
    fun lastAlignment(): String? {
        val a = fusion.lastShiftA ?: return null
        val c = fusion.lastShiftC ?: return null
        return "A %+.3f,%+.3f  C %+.3f,%+.3f uv".format(a.dx, a.dy, c.dx, c.dy)
    }

    private val burst = BurstMerge()

    /** Night burst, step 1: the reference frame. Runs on the GL thread. */
    suspend fun mergeBegin(reference: Bitmap): Boolean = onGl {
        ensureEgl(); EGL14.eglMakeCurrent(eglDisplay, pbuffer, pbuffer, eglContext)
        burst.begin(reference); true
    } ?: false

    /** Night burst, step 2: fold in one aligned frame. */
    suspend fun mergeAdd(frame: Bitmap, shift: FrameAlign.Shift, sigma: Float) = onGl {
        EGL14.eglMakeCurrent(eglDisplay, pbuffer, pbuffer, eglContext)
        burst.add(frame, shift, sigma)
    }

    /** Burst step 2, aligned per tile. */
    suspend fun mergeAdd(frame: Bitmap, field: FrameAlign.ShiftField, sigma: Float) = onGl {
        EGL14.eglMakeCurrent(eglDisplay, pbuffer, pbuffer, eglContext)
        burst.add(frame, field, sigma)
    }

    /** Night burst, step 3: the merged frame, ready for [processStill]. */
    suspend fun mergeFinish(): Bitmap? = onGl {
        EGL14.eglMakeCurrent(eglDisplay, pbuffer, pbuffer, eglContext)
        burst.finish()
    }

    /** Runs [block] on the GL thread and returns its result; null if it threw. */
    private suspend fun <T> onGl(block: () -> T): T? =
        kotlinx.coroutines.suspendCancellableCoroutine { cont ->
            handler.post {
                val r = runCatching(block).onFailure { Log.e(TAG, "gl task failed", it) }.getOrNull()
                if (cont.isActive) cont.resumeWith(Result.success(r))
            }
        }

    /** Fuses a bracket on the GL thread. The look is applied afterwards, by processStill. */
    fun fuse(frames: List<Bitmap>, onDone: (Bitmap?) -> Unit) {
        handler.post {
            val out = runCatching {
                ensureEgl()
                EGL14.eglMakeCurrent(eglDisplay, pbuffer, pbuffer, eglContext)
                fusion.fuse(frames)
            }.getOrElse { Log.e(TAG, "fusion failed", it); null }
            onDone(out)
        }
    }

    /**
     * Runs the full-resolution still through the SAME shader, offscreen.
     *
     * The preview stream is deliberately cheap, so the still cannot come from it.
     * Rendering the captured frame through an FBO with the sampler2D variant keeps
     * the transform identical while letting capture stay at sensor resolution.
     */
    fun processStill(
        src: Bitmap,
        override: SmileShader.Params? = null,
        /** Clockwise rotation that makes [src] upright; places effects correctly. */
        rotation: Int = 0,
        /** The viewfinder is mirrored (front camera): effects positions are too. */
        mirrored: Boolean = false,
        /** Frames merged into [src]: lowers the noise gates and frees the definition band. */
        frames: Int = 1,
        onDone: (Bitmap?) -> Unit,
    ) {
        // Snapshot now: this work is posted to the GL thread, and callers routinely
        // restore params on the calling thread before it runs. The effect was taken at
        // the shutter moment (holdEffectForPhoto) - the photo shows what was on screen.
        val requested = override ?: params
        val blurAtShutter = portraitStrength
        handler.post {
            var tex = 0; var fbo = 0; var dst = 0
            try {
                ensureEgl()
                EGL14.eglMakeCurrent(eglDisplay, pbuffer, pbuffer, eglContext)
                val w = src.width; val h = src.height

                val ids = IntArray(1)
                GLES20.glGenTextures(1, ids, 0); tex = ids[0]
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tex)
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
                GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, src, 0)

                GLES20.glGenTextures(1, ids, 0); dst = ids[0]
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, dst)
                GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, w, h, 0,
                    GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null)
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)

                GLES20.glGenFramebuffers(1, ids, 0); fbo = ids[0]
                GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo)
                GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0,
                    GLES20.GL_TEXTURE_2D, dst, 0)
                val fb = GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER)
                require(fb == GLES20.GL_FRAMEBUFFER_COMPLETE) { "incomplete FBO: 0x${Integer.toHexString(fb)}" }

                val t0 = System.nanoTime()
                srcW = w; srcH = h
                val saved = params
                params = requested
                renderingStill = true
                stillFrames = frames.coerceAtLeast(1)
                val savedScene = wb.snapshot()
                val savedLtmScale = ltm.scale
                ltm.scale = 8
                // The still is a different framing and exposure from the preview, so
                // estimate from the captured frame itself, synchronously, before
                // anything reads the estimate.
                if (requested.enabled) {
                    wb.estimateNow(GLES20.GL_TEXTURE_2D, tex, IDENTITY, w, h, false)
                }
                val eff = effective()
                Log.i(TAG, "still scene: wb R %.3f B %.3f lift %.2f EV black %.4f ev100 %.1f conf %.2f".format(
                    wb.gainR, wb.gainB, wb.exposureEv, wb.blackPoint, sceneEv100, wb.lastConfidence))
                Log.i(TAG, "still key: lift %.2f EV haze %.2f ev100 %.1f dark%% %.0f".format(
                    wb.exposureEv, wb.hazeAmount, sceneEv100, wb.darkFraction * 100))
                abTex = if (eff.ltmStrength > 0f)
                    ltm.compute(GLES20.GL_TEXTURE_2D, tex, IDENTITY, w, h, false)
                else 0
                chromaTex = if (eff.chromaNr > 0f)
                    chroma.compute(GLES20.GL_TEXTURE_2D, tex, IDENTITY, w, h, false)
                else 0

                GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo)
                GLES20.glViewport(0, 0, w, h)
                val p = prog2d ?: throw IllegalStateException("2d program missing")
                GLES20.glUseProgram(p.id)
                GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tex)
                // No flip: the quad renders the uploaded bitmap upside-down into the
                // FBO, and glReadPixels returns rows bottom-up. The two cancel, so an
                // explicit flip here would invert the result.
                drawQuad(p, IDENTITY)
                val withFx = fx.hasSnapshot
                if (withFx || blurAtShutter > 0f) {
                    val m = FxTransform.stillToUpright(rotation)
                    if (mirrored) { m[0] = -m[0]; m[3] = -m[3]; m[6] = 1f - m[6] }
                    val upAspect = if (rotation % 180 != 0) h.toFloat() / w else w.toFloat() / h
                    val t = sceneTarget(scene, w, h)
                    runCatching {
                        // The look is in [dst]; the finished picture goes to the scene target.
                        finishPicture(dst, w, h, m, upAspect, blurAtShutter, withFx, true, t.fbo)
                        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, t.fbo)
                    }.onFailure {
                        Log.w(TAG, "effects on still failed", it)
                        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo)
                    }
                    fx.clearSnapshot()
                }

                val buf = ByteBuffer.allocateDirect(w * h * 4)
                GLES20.glReadPixels(0, 0, w, h, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, buf)
                buf.rewind()
                val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                out.copyPixelsFromBuffer(buf)
                params = saved
                renderingStill = false
                stillFrames = 1
                wb.restore(savedScene)
                ltm.scale = savedLtmScale
                Log.i(TAG, "still ${w}x${h} processed in ${"%.1f".format((System.nanoTime() - t0) / 1e6)} ms")
                scene.remove(w.toLong() shl 32 or h.toLong())?.release()
                scene2.remove(w.toLong() shl 32 or h.toLong())?.release()
                onDone(out)
            } catch (t: Throwable) {
                renderingStill = false
                stillFrames = 1
                Log.e(TAG, "processStill failed", t)
                _stats.value = _stats.value.copy(error = "still: ${t.message}")
                onDone(null)
            } finally {
                GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
                if (fbo != 0) GLES20.glDeleteFramebuffers(1, intArrayOf(fbo), 0)
                if (tex != 0) GLES20.glDeleteTextures(1, intArrayOf(tex), 0)
                if (dst != 0) GLES20.glDeleteTextures(1, intArrayOf(dst), 0)
            }
        }
    }

    private fun record(renderMs: Double) {
        frameCount++
        if (fastStats && frameCount % 6L == 1L) _histogram.value = wb.histogram
        renderTimes.addLast(renderMs)
        while (renderTimes.size > 90) renderTimes.removeFirst()

        val now = System.nanoTime()
        val fps = if (lastFrameNs != 0L) 1e9 / (now - lastFrameNs) else 0.0
        lastFrameNs = now

        if (frameCount % 10L == 0L && renderTimes.isNotEmpty()) {
            val sorted = renderTimes.sorted()
            val p95 = sorted[(sorted.size * 0.95).toInt().coerceAtMost(sorted.size - 1)]
            // Only let the ladder judge once the window is actually full, so a
            // cold-start spike cannot immediately drop a tier.
            // Not while an effect or portrait runs: the frame time is then theirs, and
            // dropping the look would not buy it back.
            if (renderTimes.size >= 60 && !fx.active && portraitStrength == 0f && ladder.update(p95, fps, now)) {
                ltm.scale = ladder.ltmScale()
                // Critical: discard the measurement window on a tier change.
                // Without this the next evaluation still sees frame times from the
                // *previous*, more expensive tier, concludes the drop did not help,
                // and drops again - cascading to passthrough in a few seconds
                // regardless of whether the first step was already sufficient.
                renderTimes.clear()
                Log.i(TAG, "quality tier -> ${ladder.tier.label} (${ladder.reason})")
            }
            _stats.value = _stats.value.copy(
                fps = fps,
                renderMsAvg = renderTimes.average(),
                renderMsP95 = p95,
                tier = ladder.tier.label,
                tierReason = ladder.reason,
                wbGainR = wb.gainR,
                wbGainB = wb.gainB,
                frames = frameCount,
                outputs = outputs.size,
                glVersion = glVersion,
                renderer = rendererName,
            )
        }
    }

    // ------------------------------------------------------------------ gl set-up

    private fun ensureEgl() {
        if (eglDisplay != EGL14.EGL_NO_DISPLAY) return

        eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        require(eglDisplay != EGL14.EGL_NO_DISPLAY) { "no EGL display" }
        val ver = IntArray(2)
        require(EGL14.eglInitialize(eglDisplay, ver, 0, ver, 1)) { "eglInitialize failed" }

        // Prefer an ES3 context; fall back to ES2 so weak/older drivers still work.
        var clientVersion = 3
        var cfg = chooseConfig(EGL_OPENGL_ES3_BIT_KHR)
        if (cfg == null) { clientVersion = 2; cfg = chooseConfig(EGL14.EGL_OPENGL_ES2_BIT) }
        requireNotNull(cfg) { "no suitable EGL config" }
        eglConfig = cfg

        eglContext = EGL14.eglCreateContext(
            eglDisplay, cfg, EGL14.EGL_NO_CONTEXT,
            intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, clientVersion, EGL14.EGL_NONE), 0
        )
        if (eglContext == EGL14.EGL_NO_CONTEXT && clientVersion == 3) {
            clientVersion = 2
            eglContext = EGL14.eglCreateContext(
                eglDisplay, cfg, EGL14.EGL_NO_CONTEXT,
                intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0
            )
        }
        require(eglContext != EGL14.EGL_NO_CONTEXT) { "eglCreateContext failed" }

        pbuffer = EGL14.eglCreatePbufferSurface(
            eglDisplay, cfg, intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE), 0
        )
        require(EGL14.eglMakeCurrent(eglDisplay, pbuffer, pbuffer, eglContext)) { "eglMakeCurrent failed" }

        wb.useAsync = clientVersion >= 3
        grabber.async = clientVersion >= 3
        portraitGrabber.async = clientVersion >= 3
        glVersion = "ES$clientVersion (${GLES20.glGetString(GLES20.GL_VERSION)})"
        rendererName = GLES20.glGetString(GLES20.GL_RENDERER) ?: "-"
        Log.i(TAG, "EGL ready: $glVersion on $rendererName")

        progExternal = Prog(buildProgram(external = true))
        prog2d = Prog(buildProgram(external = false))
    }

    private fun chooseConfig(renderableType: Int): EGLConfig? {
        val attrs = intArrayOf(
            EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, renderableType,
            EGL_RECORDABLE_ANDROID, 1,
            EGL14.EGL_NONE
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val num = IntArray(1)
        val ok = EGL14.eglChooseConfig(eglDisplay, attrs, 0, configs, 0, 1, num, 0)
        return if (ok && num[0] > 0) configs[0] else null
    }

    private fun createExternalTexture(): Int {
        val ids = IntArray(1)
        GLES20.glGenTextures(1, ids, 0)
        GLES20.glBindTexture(GL_TEXTURE_EXTERNAL_OES, ids[0])
        GLES20.glTexParameteri(GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        return ids[0]
    }

    private fun releaseInput() {
        surfaceTexture?.setOnFrameAvailableListener(null)
        surfaceTexture = null
        if (texId != 0) { GLES20.glDeleteTextures(1, intArrayOf(texId), 0); texId = 0 }
    }

    private fun buildProgram(external: Boolean): Int {
        val vs = compile(GLES20.GL_VERTEX_SHADER, SmileShader.VERTEX)
        val fs = compile(GLES20.GL_FRAGMENT_SHADER, SmileShader.fragment(external))
        val p = GLES20.glCreateProgram()
        GLES20.glAttachShader(p, vs); GLES20.glAttachShader(p, fs); GLES20.glLinkProgram(p)
        val status = IntArray(1)
        GLES20.glGetProgramiv(p, GLES20.GL_LINK_STATUS, status, 0)
        require(status[0] == GLES20.GL_TRUE) { "link failed: ${GLES20.glGetProgramInfoLog(p)}" }
        GLES20.glDeleteShader(vs); GLES20.glDeleteShader(fs)
        return p
    }

    private fun compile(type: Int, src: String): Int {
        val s = GLES20.glCreateShader(type)
        GLES20.glShaderSource(s, src); GLES20.glCompileShader(s)
        val status = IntArray(1)
        GLES20.glGetShaderiv(s, GLES20.GL_COMPILE_STATUS, status, 0)
        require(status[0] == GLES20.GL_TRUE) { "compile failed: ${GLES20.glGetShaderInfoLog(s)}" }
        return s
    }

    private fun checkEgl(op: String) {
        val e = EGL14.eglGetError()
        require(e == EGL14.EGL_SUCCESS) { "$op failed: EGL error 0x${Integer.toHexString(e)}" }
    }

    companion object {
        private const val TAG = "smile-gl"
        private const val GL_TEXTURE_EXTERNAL_OES = 0x8D65
        private const val EGL_RECORDABLE_ANDROID = 0x3142
        private const val EGL_OPENGL_ES3_BIT_KHR = 0x0040

        /** Still path texture matrix; the preview gets its own from the HAL. */
        private val IDENTITY = floatArrayOf(
            1f, 0f, 0f, 0f,
            0f, 1f, 0f, 0f,
            0f, 0f, 1f, 0f,
            0f, 0f, 0f, 1f,
        )

        private val QUAD = floatBuffer(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f))
        private val UV   = floatBuffer(floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f, 1f, 1f))

        private fun floatBuffer(a: FloatArray) =
            java.nio.ByteBuffer.allocateDirect(a.size * 4)
                .order(java.nio.ByteOrder.nativeOrder())
                .asFloatBuffer().apply { put(a); position(0) }
    }
}
