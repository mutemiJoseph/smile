package io.giktek.smile

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.util.Log
import android.util.Size
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.CaptureRequest
import androidx.camera.camera2.interop.Camera2Interop
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.*
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.compose.CameraXViewfinder
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.video.Recorder
import androidx.camera.video.VideoCapture
import io.giktek.smile.fx.LiveEffect
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import io.giktek.smile.gl.ExposureFusion
import io.giktek.smile.gl.GlPassthroughProcessor
import io.giktek.smile.gl.SmileEffect
import io.giktek.smile.gl.SmileShader
import io.giktek.smile.ui.*
import androidx.activity.compose.rememberLauncherForActivityResult
import kotlin.math.roundToInt
import io.giktek.smile.ui.CaptureMode
import io.giktek.smile.ui.GalleryChip
import io.giktek.smile.ui.GlassButton
import io.giktek.smile.ui.ModeTabs
import io.giktek.smile.ui.Shutter
import io.giktek.smile.ui.ShutterFlash
import io.giktek.smile.ui.FocusReticle
import io.giktek.smile.ui.Smile
import io.giktek.smile.ui.AspectRatio
import io.giktek.smile.ui.Preset
import io.giktek.smile.ui.PresetArc
import io.giktek.smile.ui.Trim
import io.giktek.smile.ui.withTrim
import io.giktek.smile.ui.TonePad
import io.giktek.smile.ui.IntensitySlider
import io.giktek.smile.ui.ZoomDial
import io.giktek.smile.ui.ZoomPills
import io.giktek.smile.ui.rememberZoomDialState
import io.giktek.smile.ui.unitsToZoom
import io.giktek.smile.ui.zoomToUnits
import androidx.compose.runtime.snapshotFlow
import io.giktek.smile.ui.DevelopingChip
import androidx.compose.foundation.layout.aspectRatio
import io.giktek.smile.ui.tapToFocus
import androidx.camera.core.SurfaceOrientedMeteringPointFactory
import androidx.camera.core.FocusMeteringAction
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.onSizeChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.async
import kotlinx.coroutines.suspendCancellableCoroutine
import java.io.File
import java.util.concurrent.Executors
import kotlin.coroutines.resume

private const val TAG = "smile-camera"

/**
 * Diagnostic captures (the untouched input frame, per-variant sweeps) go to
 * app-private storage and are development scaffolding, not product behaviour. The
 * finished photo always goes to MediaStore regardless.
 *
 * Switched at runtime by a marker file, so calibration needs no special build:
 *   adb shell touch /sdcard/Android/data/io.giktek.smile/files/diag
 */
private fun diagnosticsOn(context: android.content.Context) =
    File(context.getExternalFilesDir(null), "diag").exists()

/**
 * Tuning grid for the fusion sweep. Every entry is applied to the same captured
 * burst, so differences are attributable to the parameters and nothing else.
 */
private val SWEEP = listOf(
    ExposureFusion.Tuning("a_off", strength = 0f),
    ExposureFusion.Tuning("b_noalign", align = false),
    ExposureFusion.Tuning("c_aligned", align = true),
    ExposureFusion.Tuning("d_noalign_hi80", hiLo = 0.80f, align = false),
    ExposureFusion.Tuning("e_aligned_hi80", hiLo = 0.80f, align = true),
)

enum class BindMode(val label: String) {
    SPLIT("PREVIEW|VIDEO + offscreen still"),
    PREVIEW_ONLY("PREVIEW only — no video"),
    FAILED("bind failed"),
}

/**
 * Vendor processing we override.
 *
 * Sharpening: OFF. We sharpen once, noise-gated, at the end; vendor EDGE on top of
 * ours was the "too sharp in places" complaint. Verified honoured on the KM5
 * (probe/tecno-km5-verified.txt, EDGE_MODE test).
 *
 * Noise reduction: left at HIGH_QUALITY here and switched by ISO at runtime (see
 * [VendorNr]). Turning it off everywhere recovered detail in daylight but left a
 * 3x3 filter of ours to handle ISO 1000+ indoors - measured luma noise 5.5x the
 * stock camera's on the same desk. Until multi-frame merge lands, the vendor's
 * NR is the better tool above ~ISO 250.
 */
@OptIn(ExperimentalCamera2Interop::class)
private fun <T> ExtendableBuilder<T>.applyCaptureTuning(caps: CameraCapabilities?) {
    val ext = Camera2Interop.Extender(this)

    // Pass 3: the HAL's own edge enhancement stays on. With it off, every photo
    // depended on our sharpening of a raw, noisy frame, and on device that read
    // softer and grainier than the stock camera. Our look now finishes the HAL's
    // rendering rather than replacing it.
    if (caps != null && CameraMetadata.NOISE_REDUCTION_MODE_HIGH_QUALITY in caps.noiseReductionModes) {
        ext.setCaptureRequestOption(CaptureRequest.NOISE_REDUCTION_MODE,
            CameraMetadata.NOISE_REDUCTION_MODE_HIGH_QUALITY)
    }

    /*
     * Negative exposure compensation, and this is the single most important line in
     * the capture path.
     *
     * Measured against a reference pair of the same scene: the stock Tecno camera
     * clipped 5.20% of the frame to pure white while leaving midtones at p50 71;
     * an iPhone 13 Pro Max clipped 0.25% with midtones at p50 118. The stock camera
     * is not merely tone-mapping differently - it is METERING to lose the highlights,
     * then rendering what is left dark and flat.
     *
     * Clipped pixels are gone; no tone curve recovers them. So we expose BELOW what
     * auto-exposure wants, keeping the highlights, and lift the midtones back in the
     * tone curve and local operator where they can still be moved. That is the HDR+
     * asymmetry applied to a single frame, and it costs nothing in capture time.
     */
    val step = caps?.aeCompensationStepEv ?: 0.0
    if (step > 0.0) {
        // Pass 3: -0.9 -> -0.5 EV. Every stop under is a stop of noise lifted back
        // up afterwards; -0.5 still keeps most highlights the stock camera clips.
        val steps = Math.round(-0.5 / step).toInt()
            .coerceIn(caps!!.aeCompensationRange.first, caps.aeCompensationRange.last)
        ext.setCaptureRequestOption(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, steps)
    }
}

@Composable
fun CameraScreen(
    modifier: Modifier = Modifier,
    onOpenProbe: () -> Unit = {},
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current

    val processor = remember { GlPassthroughProcessor().also {
        it.eventLog = File(context.getExternalFilesDir(null), "gl-events.txt").apply { runCatching { writeText("") } }
    } }
    val executor = remember { Executors.newSingleThreadExecutor() }
    val stats by processor.stats.collectAsState()

    var surfaceRequest by remember { mutableStateOf<SurfaceRequest?>(null) }
    var mode by remember { mutableStateOf<BindMode?>(null) }
    var detail by remember { mutableStateOf("") }
    var shotStatus by remember { mutableStateOf("") }
    var lookOn by remember { mutableStateOf(true) }
    var vendorNrOff by remember { mutableStateOf(false) }
    var captureMode by remember { mutableStateOf(CaptureMode.PHOTO) }
    var showDiagnostics by remember { mutableStateOf(false) }
    var flashTrigger by remember { mutableIntStateOf(0) }
    var focusPoint by remember { mutableStateOf<Offset?>(null) }
    var focusKey by remember { mutableIntStateOf(0) }
    var thumbnail by remember { mutableStateOf<ImageBitmap?>(null) }
    // The last thing captured, to open from the chip: (uri, mime type).
    var lastMedia by remember { mutableStateOf<Pair<android.net.Uri, String>?>(null) }
    // At launch, show the newest smile capture so the chip is never a blank box.
    LaunchedEffect(Unit) {
        val found = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            runCatching { LastCapture.find(context) }.getOrNull()
        }
        if (found != null && lastMedia == null) {
            lastMedia = found.first to found.second
            found.third?.let { thumbnail = it.asImageBitmap() }
        }
    }
    var viewSize by remember { mutableStateOf(androidx.compose.ui.unit.IntSize.Zero) }
    var boundCamera by remember { mutableStateOf<androidx.camera.core.Camera?>(null) }
    val settings = remember { CameraSettings(context) }
    val requestOptions = remember { RequestOptions() }
    var videoCapture by remember { mutableStateOf<VideoCapture<Recorder>?>(null) }
    var lensFacing by remember { mutableIntStateOf(CameraSelector.LENS_FACING_BACK) }
    // The zoom wheel shows while it is being used and folds away ~2 s after the
    // last touch, back to the pills - the iPhone's behaviour.
    var dialVisible by remember { mutableStateOf(false) }
    var dialPoke by remember { mutableIntStateOf(0) }
    // The bracket drives manual exposure through the shared capture session, so the
    // live preview visibly sweeps -3EV -> 0 -> +1.2EV. Showing the user the machinery
    // is unacceptable, so the last preview frame is held over the viewfinder for the
    // duration and cross-faded out.
    var frozenFrame by remember { mutableStateOf<ImageBitmap?>(null) }
    var busy by remember { mutableStateOf(false) }
    // 16:9 by default (CameraSettings). FULL fills a 20:9 screen by cropping the
    // sensor's 4:3 frame to 60% of its width - it looked zoomed-in next to the
    // stock camera, and the saved photo did not match the screen.
    val aspect = settings.aspect
    val presetIndex = settings.presetIndex
    // Chrome state: the tools tray, the tool whose options are open, settings.
    var trayOpen by remember { mutableStateOf(false) }
    var activeTool by remember { mutableStateOf<io.giktek.smile.ui.Tool?>(null) }
    var showSettings by remember { mutableStateOf(false) }
    var toast by remember { mutableStateOf("") }
    var toastKey by remember { mutableIntStateOf(0) }
    fun say(text: String) { toast = text; toastKey++ }
    var exposureAdjusting by remember { mutableStateOf(false) }
    var aeLocked by remember { mutableStateOf(false) }
    var countdown by remember { mutableIntStateOf(0) }
    // Night burst progress, 0..1; null when no burst is running.
    var burstProgress by remember { mutableStateOf<Float?>(null) }
    // Live effects. Session-only: an effect left on from yesterday is a surprise.
    var effect by remember { mutableStateOf(LiveEffect.OFF) }
    var handRate by remember { mutableFloatStateOf(0f) }
    var effectLit by remember { mutableStateOf(false) }
    var countdownJob by remember { mutableStateOf<kotlinx.coroutines.Job?>(null) }
    var pro by remember { mutableStateOf(ProSettings()) }
    var proParam by remember { mutableStateOf<io.giktek.smile.ui.ProParam?>(null) }
    var recording by remember { mutableStateOf<androidx.camera.video.Recording?>(null) }
    var recordStartMs by remember { mutableLongStateOf(0L) }
    var recordSeconds by remember { mutableLongStateOf(0L) }
    var frameSize by remember { mutableStateOf(androidx.compose.ui.unit.IntSize.Zero) }
    // Scene brightness, sampled for the UI (night indicator) without recomposing per frame.
    var sceneEv by remember { mutableFloatStateOf(8f) }
    var sceneDark by remember { mutableFloatStateOf(0f) }
    LaunchedEffect(Unit) {
        while (true) {
            sceneEv = processor.sceneEv100; sceneDark = processor.sceneDarkFraction
            kotlinx.coroutines.delay(500)
        }
    }
    // Night engages on its own below ~EV 3 in Photo (iOS-style), always in Night mode.
    val nightActive = captureMode == CaptureMode.NIGHT ||
        (captureMode == CaptureMode.PHOTO && settings.flash != FlashMode.ON &&
            // Auto engages from dusk (EV 4.5), not deep night only: at EV 3 dusk
            // shots were still single frames, and noisy.
            // A dim ROOM (EV 3-4, little of the frame truly dark) stays single-frame.
            (settings.night == NightMode.ON || (settings.night == NightMode.AUTO &&
                (sceneEv < 2.5f || (sceneEv < 4.5f && sceneDark > 0.25f)))))
    var trim by remember { mutableStateOf(Trim()) }
    var developKey by remember { mutableIntStateOf(0) }
    var shutterAt by remember { mutableLongStateOf(0L) }
    var fusionNote by remember { mutableStateOf("") }
    val scope = rememberCoroutineScope()
    // Auto-exposure's current choice, observed from preview metadata. The bracket is
    // built relative to this rather than guessed.
    val aeExposureNs = remember { java.util.concurrent.atomic.AtomicLong(0L) }
    val aeIso = remember { java.util.concurrent.atomic.AtomicInteger(0) }
    var bracket by remember { mutableStateOf<BracketCapture?>(null) }
    var capsRef by remember { mutableStateOf<CameraCapabilities?>(null) }
    val vendorNr = remember { VendorNr(processor) }
    val capture = remember { mutableStateOf<ImageCapture?>(null) }

    // The preview stream is cheap on purpose; ImageCapture is outside the effect and
    // keeps its own full-resolution stream.
    val previewRes = remember { Size(1280, 960) }

    LaunchedEffect(settings.exposureEv) { processor.userEv = settings.exposureEv }
    // Persist whenever the shot setup changes.
    LaunchedEffect(settings.flash, settings.night, settings.timerSeconds, settings.aspect,
        settings.presetIndex, settings.exposureEv, settings.grid, settings.level,
        settings.volumeAction, settings.shutterSound, settings.mirrorFront,
        settings.maxQuality, settings.fusion, settings.preserve, settings.showHud) { settings.save() }
    LaunchedEffect(settings.volumeAction) { CameraKeys.intercept = settings.volumeAction != VolumeAction.OFF }

    val activeParams by remember(presetIndex, trim) {
        derivedStateOf { Preset.ALL[presetIndex].withTrim(trim) }
    }
    LaunchedEffect(lookOn, activeParams) {
        processor.params = if (lookOn) activeParams else SmileShader.Params.IDENTITY
    }

    DisposableEffect(Unit) { onDispose { processor.release(); executor.shutdown() } }



    // Append the frame stats to a file once a second. This device suppresses app
    // logcat, and screenshotting the HUD captures whatever else is on the user's
    // screen, so the log is both more reliable and less intrusive.
    // Captured by reference so the logging coroutine sees current values without
    // being restarted on every status change.
    val shotStatusRef = remember { mutableStateOf("") }
    val fusionNoteRef = remember { mutableStateOf("") }
    LaunchedEffect(shotStatus, fusionNote) {
        shotStatusRef.value = shotStatus; fusionNoteRef.value = fusionNote
    }

    LaunchedEffect(Unit) {
        val log = File(context.getExternalFilesDir(null), "quality-log.txt")
        runCatching { log.writeText("t_s,render_avg_ms,render_p95_ms,fps,frames,tier,reason\n") }
        val t0 = System.currentTimeMillis()
        while (true) {
            kotlinx.coroutines.delay(1000)
            val s = processor.stats.value
            if (s.frames == 0L) continue
            runCatching {
                log.appendText("%.0f,%.2f,%.2f,%.1f,%d,%s,%s\n".format(
                    (System.currentTimeMillis() - t0) / 1000.0,
                    s.renderMsAvg, s.renderMsP95, s.fps, s.frames,
                    s.tier,
                    "wbR=%.3f wbB=%.3f ev100=%.1f iso=%d hand=%.1f/s | %s | %s".format(
                        s.wbGainR, s.wbGainB, processor.sceneEv100, processor.iso,
                        processor.handTracker?.rate ?: 0f,
                        shotStatusRef.value, fusionNoteRef.value)))
            }
        }
    }

    // Video needs its own binding. Preview and video share ONE processed stream
    // (that is what makes recordings look like the viewfinder), and that stream was
    // sized for a cheap 1280x960 preview - so recordings came out 640x480.
    val videoBinding = captureMode == CaptureMode.VIDEO
    val effectOn = effect != LiveEffect.OFF
    // 1080p with a simulated fire runs at 14 fps on the KM5; 720p holds a watchable rate.
    // Never mid-recording: rebinding would end the take.
    var videoHd by remember { mutableStateOf(false) }
    LaunchedEffect(effectOn, recording) { if (recording == null) videoHd = effectOn }
    LaunchedEffect(lensFacing, videoBinding, if (videoBinding) videoHd else false) {
        val provider = suspendCancellableCoroutine<ProcessCameraProvider?> { cont ->
            val f = ProcessCameraProvider.getInstance(context)
            f.addListener({ cont.resume(runCatching { f.get() }.getOrNull()) },
                ContextCompat.getMainExecutor(context))
        } ?: run { mode = BindMode.FAILED; detail = "no camera provider"; return@LaunchedEffect }

        val previewSelector = ResolutionSelector.Builder()
            .apply {
                if (videoBinding) {
                    setAspectRatioStrategy(androidx.camera.core.resolutionselector.AspectRatioStrategy
                        .RATIO_16_9_FALLBACK_AUTO_STRATEGY)
                    setResolutionStrategy(ResolutionStrategy(if (videoHd) Size(1280, 720) else Size(1920, 1080),
                        ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER))
                } else {
                    setResolutionStrategy(ResolutionStrategy(previewRes,
                        ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER))
                }
            }.build()

        // Re-probe for the lens actually being bound: the front camera's capabilities
        // are routinely different, and inheriting the back camera's would silently
        // enable paths the front sensor cannot honour.
        val caps = CameraCapabilities.cameraId(context, lensFacing)
            ?.let { runCatching { CameraCapabilities.probe(context, it) }.getOrNull() }
        vendorNrOff = caps?.canDisableVendorNr == true

        capsRef = caps

        fun newPreview() = Preview.Builder()
            .setResolutionSelector(previewSelector)
            .also { b ->
                b.applyCaptureTuning(caps)
                Camera2Interop.Extender(b).setSessionCaptureCallback(
                    object : CameraCaptureSession.CaptureCallback() {
                        override fun onCaptureStarted(
                            s: CameraCaptureSession, r: CaptureRequest, timestamp: Long, frameNumber: Long,
                        ) {
                            // The zoom this frame is being captured at, known before the
                            // frame arrives - the GL side makes up any difference.
                            val z = if (android.os.Build.VERSION.SDK_INT >= 30)
                                r.get(CaptureRequest.CONTROL_ZOOM_RATIO) else null
                            val ratio = z ?: r.get(CaptureRequest.SCALER_CROP_REGION)?.let { crop ->
                                caps?.activeArrayWidth?.let { it.toFloat() / crop.width().coerceAtLeast(1) }
                            } ?: return
                            processor.onFrameStarted(timestamp, ratio)
                        }

                        override fun onCaptureCompleted(
                            s: CameraCaptureSession, r: CaptureRequest, result: TotalCaptureResult,
                        ) {
                            result.get(CaptureResult.SENSOR_EXPOSURE_TIME)?.let { aeExposureNs.set(it) }
                            // Absolute scene brightness: EV100 = log2(N^2 / t) - log2(ISO / 100).
                            // Decides how bright the photo should be (night stays night).
                            val t = result.get(CaptureResult.SENSOR_EXPOSURE_TIME)
                            val iso = result.get(CaptureResult.SENSOR_SENSITIVITY)
                            val n = result.get(CaptureResult.LENS_APERTURE) ?: 1.8f
                            if (t != null && t > 0 && iso != null && iso > 0) {
                                val ev = (Math.log(n * n / (t / 1e9)) - Math.log(iso / 100.0)) / Math.log(2.0)
                                processor.sceneEv100 = processor.sceneEv100 * 0.9f + ev.toFloat() * 0.1f
                            }
                            result.get(CaptureResult.SENSOR_SENSITIVITY)?.let {
                                aeIso.set(it); processor.iso = it
                                vendorNr.onIso(it)
                            }
                        }
                    })
            }
            .build().also { it.setSurfaceProvider { req -> surfaceRequest = req } }

        fun newCapture() = ImageCapture.Builder()
            // MINIMIZE_LATENCY, deliberately. MAXIMIZE_QUALITY asks the HAL for its
            // own multi-frame processing - exactly the vendor cooking we disable with
            // NOISE_REDUCTION_MODE=OFF and then redo ourselves. We were paying ~a
            // second for work we throw away.
            .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
            // The HAL's JPEG is our input, not the output: at its default quality
            // its 8x8 blocking survives into everything we do afterwards.
            .setJpegQuality(100)
            .also { it.applyCaptureTuning(caps) }
            .build().also { capture.value = it }

        val selector = CameraSelector.Builder().requireLensFacing(lensFacing).build()

        provider.unbindAll()
        val video = VideoCapture.withOutput(Recorder.Builder()
            .setQualitySelector(androidx.camera.video.QualitySelector.from(
                if (videoHd) androidx.camera.video.Quality.HD else androidx.camera.video.Quality.FHD,
                androidx.camera.video.FallbackStrategy.lowerQualityOrHigherThan(androidx.camera.video.Quality.HD)))
            .build())
        // One pipeline per mode. A FULL-level HAL only guarantees a RECORD-size video
        // stream when the still stream is no larger than RECORD; with a 12 MP
        // ImageCapture bound beside it, video was negotiated down to 640x480. Video
        // mode therefore binds preview + video; photo modes bind preview + stills,
        // which also spares them an idle video stream.
        val split = runCatching {
            provider.bindToLifecycle(lifecycleOwner, selector,
                UseCaseGroup.Builder()
                    .addUseCase(newPreview())
                    .apply {
                        if (videoBinding) addUseCase(video).addEffect(SmileEffect(executor, processor))
                        else addUseCase(newCapture()).addEffect(SmileEffect.PreviewOnly(executor, processor))
                    }
                    .build())
        }
        split.getOrNull()?.let { cam ->
            boundCamera = cam
            processor.sensorRotation = cam.cameraInfo.getSensorRotationDegrees(android.view.Surface.ROTATION_0)
            videoCapture = if (videoBinding) video else null
            requestOptions.attach(cam, ContextCompat.getMainExecutor(context))
            vendorNr.attach(caps, requestOptions)
            if (!videoBinding) capture.value?.let { ic -> bracket = BracketCapture(context, cam, ic, executor) }
        }

        if (split.isSuccess) {
            mode = BindMode.SPLIT
            detail = "stills processed offscreen at full resolution"
        } else {
            Log.w(TAG, "preview+video bind failed, dropping video", split.exceptionOrNull())
            provider.unbindAll(); surfaceRequest = null
            val fallback = runCatching {
                provider.bindToLifecycle(lifecycleOwner, selector,
                    UseCaseGroup.Builder()
                        .addUseCase(newPreview())
                        .addUseCase(newCapture())
                        .addEffect(SmileEffect.PreviewOnly(executor, processor))
                        .build())
            }
            mode = if (fallback.isSuccess) BindMode.PREVIEW_ONLY else BindMode.FAILED
            detail = if (fallback.isSuccess) "video unavailable on this HAL"
                     else fallback.exceptionOrNull()?.message ?: "unknown"
        }
    }

    /** Development artefacts, app-private, off by default. */
    fun saveTo(bmp: Bitmap, rotation: Int, stamp: Long, suffix: String) {
        if (!diagnosticsOn(context)) return
        val upright = if (rotation == 0) bmp else rotate(bmp, rotation)
        val f = File(context.getExternalFilesDir(null), "smile_${stamp}_$suffix.jpg")
        runCatching { f.outputStream().use { upright.compress(Bitmap.CompressFormat.JPEG, 95, it) } }
    }

    // Saving is off every thread the user can feel. Rotate, crop and JPEG-encode of
    // 12 MP took ~1 s and ran on the GL thread - freezing the viewfinder - while the
    // shutter stayed locked until the file was written. Now the shutter unlocks the
    // moment the sensor is done and the file is written here, in order.
    val saveExecutor = remember { Executors.newSingleThreadExecutor() }
    val main = remember { ContextCompat.getMainExecutor(context) }
    DisposableEffect(Unit) { onDispose { saveExecutor.shutdown() } }
    // Photos captured but not yet on disk. Each holds ~50 MB of bitmaps, so the
    // shutter only waits once two are in flight.
    var pendingSaves by remember { mutableIntStateOf(0) }

    /** The sensor is done with this shot: the user may shoot again. */
    fun released() = main.execute { busy = false; frozenFrame = null }

    /** The actual photo: into the gallery, where it survives an uninstall. */
    fun deliver(bmp: Bitmap, rotation: Int, how: String) {
        // Snapshot UI state now; the work below runs later, on another thread.
        val ratio = aspect.wOverH
        val mirror = lensFacing == CameraSelector.LENS_FACING_FRONT && settings.mirrorFront
        val quality = if (settings.maxQuality) 100 else 95
        val started = shutterAt
        saveExecutor.execute {
            val saved = runCatching {
                val rotated = if (rotation == 0) bmp else rotate(bmp, rotation)
                // Crop to the framing the user composed with. Without this the
                // viewfinder would be a lie - the preview is letterboxed, the file not.
                val upright = ratio?.let { r ->
                    val w = rotated.width; val h = rotated.height
                    val targetH = (w / r).toInt()
                    if (targetH <= h) Bitmap.createBitmap(rotated, 0, (h - targetH) / 2, w, targetH)
                    else {
                        val targetW = (h * r).toInt().coerceAtMost(w)
                        Bitmap.createBitmap(rotated, (w - targetW) / 2, 0, targetW, h)
                    }
                } ?: rotated
                // Front camera: save the selfie as it looked on screen, if wanted.
                val final = if (mirror) Bitmap.createBitmap(upright, 0, 0, upright.width, upright.height,
                    Matrix().apply { postScale(-1f, 1f) }, true) else upright
                PhotoStore.save(context, final, quality)
            }.getOrNull()
            val ms = System.currentTimeMillis() - started
            main.execute {
                pendingSaves = (pendingSaves - 1).coerceAtLeast(0)
                saved?.uri?.let { lastMedia = it to "image/jpeg" }
                shotStatus = if (saved == null) "Couldn't save — check storage permission"
                             else "Saved · $how · $ms ms"
                if (saved == null) say("Couldn't save photo")
                Log.i(TAG, shotStatus)
            }
        }
    }

    /** A shot that failed after the shutter: unlock, clear its slot, and say so. */
    fun failed(message: String) = main.execute {
        busy = false; frozenFrame = null; shotStatus = message
        pendingSaves = (pendingSaves - 1).coerceAtLeast(0)
        say(message)
    }

    /** Fallback: one frame, the look applied. What we shipped before fusion existed. */
    fun shootSingle(ic: ImageCapture, stamp: Long) {
        val keepOriginals = settings.saveOriginals
        // Callback on the save thread: the JPEG decode used to run on the UI thread.
        ic.takePicture(saveExecutor,
            object : ImageCapture.OnImageCapturedCallback() {
                override fun onCaptureSuccess(image: ImageProxy) {
                    val rot = image.imageInfo.rotationDegrees
                    val bytes = image.planes[0].buffer.let { b ->
                        ByteArray(b.remaining()).also { b.get(it) } }
                    image.close()
                    released()
                    if (keepOriginals) PhotoStore.saveJpegBytes(context, bytes, "smile_${stamp}_in1.jpg")
                    val decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                        ?: return failed("Decode failed")
                    saveTo(decoded, rot, stamp, "1raw")
                    processor.processStill(decoded, activeParams, rot, lensFacing == CameraSelector.LENS_FACING_FRONT) { out ->
                        if (out == null) failed("Processing failed") else deliver(out, rot, "single frame")
                    }
                }
                override fun onError(e: ImageCaptureException) = failed("Capture failed")
            })
    }

    /**
     * A burst at the auto-exposure setting, aligned and merged on the GPU, then the
     * normal look. This is what every iPhone photo is: Deep Fusion and the Photonic
     * Engine merge several frames for each shot in normal light, and Night mode is
     * the same idea with more, longer frames. A single frame from this sensor, with
     * the vendor's noise reduction off, carries 1.5-2x the iPhone's luma noise;
     * merging 3-4 frames brings it level without smoothing texture away.
     *
     * Frames are folded in as they arrive, so only the reference and two frames are
     * ever held. JPEG decoding happens behind the capture rather than inside the
     * capture callback, so the next frame is requested as soon as the sensor is
     * free: the hold-still window is only as long as the exposures themselves.
     */
    fun shootBurst(ic: ImageCapture, stamp: Long, n: Int, label: String, showProgress: Boolean) {
        scope.launch {
            // Noise to expect, in display units, from the ISO: the merge's motion
            // test treats differences beyond ~2 sigma as movement, not noise.
            val sigma = (0.012f + 0.010f * (Math.log(aeIso.get().coerceAtLeast(100) / 100.0) / Math.log(2.0)).toFloat())
                .coerceIn(0.012f, 0.07f)
            val front = lensFacing == CameraSelector.LENS_FACING_FRONT
            // 1. Capture. Only the JPEG bytes are kept (~4 MB each, not 50 MB of
            //    bitmap), and nothing else happens between frames, so the burst - the
            //    time the phone has to be held still - is as short as the sensor allows.
            val shots = ArrayList<ByteArray>(n)
            var rot = 0
            for (i in 0 until n) {
                if (showProgress) {
                    shotStatus = "$label ${i + 1}/$n"
                    burstProgress = i / n.toFloat()
                }
                val jpeg = suspendCancellableCoroutine<Pair<ByteArray, Int>?> { cont ->
                    ic.takePicture(executor, object : ImageCapture.OnImageCapturedCallback() {
                        override fun onCaptureSuccess(image: ImageProxy) {
                            val r = image.imageInfo.rotationDegrees
                            val bytes = image.planes[0].buffer.let { b -> ByteArray(b.remaining()).also { b.get(it) } }
                            image.close()
                            if (cont.isActive) cont.resume(bytes to r)
                        }
                        override fun onError(e: ImageCaptureException) { if (cont.isActive) cont.resume(null) }
                    })
                } ?: continue
                shots += jpeg.first; rot = jpeg.second
            }
            burstProgress = null
            released()   // burst is in: the phone may move now
            if (showProgress) shotStatus = "Merging"
            if (shots.isEmpty()) { failed("Capture failed"); return@launch }
            if (settings.saveOriginals) kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                shots.forEachIndexed { i, b -> PhotoStore.saveJpegBytes(context, b, "smile_${stamp}_in${i + 1}.jpg") }
            }

            val result = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
                // 2. Reference = the sharpest frame, judged on a quick 1/4-size decode.
                //    Indoors each frame is a 1/30 s hand-held exposure and some carry
                //    shake blur; merging onto a blurred reference made the whole photo
                //    soft. Frames clearly blurrier than the best are left out.
                val opts = BitmapFactory.Options().apply { inSampleSize = 4 }
                val sharp = shots.map { b ->
                    BitmapFactory.decodeByteArray(b, 0, b.size, opts)
                        ?.let { sm -> io.giktek.smile.gl.FrameAlign.sharpness(sm).also { sm.recycle() } } ?: 0f
                }
                val refIdx = sharp.indices.maxByOrNull { sharp[it] } ?: 0
                val best = sharp[refIdx]
                val ref = BitmapFactory.decodeByteArray(shots[refIdx], 0, shots[refIdx].size)
                    ?: return@withContext null
                saveTo(ref, rot, stamp, "1raw")
                if (shots.size == 1 || !processor.mergeBegin(ref)) return@withContext ref to 1
                val pyr = io.giktek.smile.gl.FrameAlign.Reference(ref)
                var used = 1
                for (i in shots.indices) {
                    if (i == refIdx || sharp[i] < best * 0.80f) continue
                    val f = BitmapFactory.decodeByteArray(shots[i], 0, shots[i].size) ?: continue
                    if (f.width != ref.width || f.height != ref.height) { f.recycle(); continue }
                    // 3. Align: a global translation, then a 3x3 grid of local shifts
                    //    that follows the small rotation of a hand-held phone.
                    val g = io.giktek.smile.gl.FrameAlign.estimate(pyr, f, levels = 6)
                    val field = io.giktek.smile.gl.FrameAlign.estimateField(pyr, f, g, levels = 6)
                    processor.mergeAdd(f, field, sigma)
                    f.recycle()
                    used++
                }
                val merged = if (used > 1) processor.mergeFinish() else null
                if (merged != null) { saveTo(merged, rot, stamp, "2merged"); ref.recycle(); merged to used }
                else ref to 1
            }
            val (base, used) = result ?: run { failed("Capture failed"); return@launch }
            val how = if (used > 1) "${label.lowercase()} · $used of ${shots.size} frames" else "single frame"
            fusionNote = how
            processor.processStill(base, activeParams, rot, front, frames = used) { out ->
                if (out == null) failed("Processing failed")
                else deliver(out, rot, how)
            }
        }
    }

    /** Night: more frames than the everyday burst, with the hold-still ring. */
    fun shootNight(ic: ImageCapture, stamp: Long) =
        shootBurst(ic, stamp, if (sceneEv < 1.5f) 6 else 4, "Night", showProgress = true)

    /**
     * Frames for an everyday photo, by sensor gain. Bright daylight still merges
     * three: the vendor's noise reduction is off below ISO 160, so even a sunny
     * frame carries grain that a merge removes for free.
     */
    fun fusionFrames(): Int {
        val iso = aeIso.get()
        // Kept short on purpose: every extra frame widens the time the phone must
        // be held still, and hand shake between the first and last frame is what
        // blurred the first version's indoor photos.
        return when {
            iso >= 800 -> 4
            else -> 3
        }
    }

    fun shoot() {
        val ic = capture.value ?: return
        val stamp = System.currentTimeMillis()
        val br = bracket
        val caps = capsRef
        val range = caps?.exposureTimeRangeNs
        // Bracket only where the device both supports manual exposure and auto
        // exposure has reported a base to build the bracket around.
        val capable = br != null && caps?.hasManualSensor == true &&
            range != null && aeExposureNs.get() > 0L && aeIso.get() > 0
        // Only bracket a scene that actually has range to recover. Most frames do not,
        // and a two-second multi-exposure capture for no gain is the wrong default.
        val worthIt = processor.sceneNeedsBracket() && captureMode == CaptureMode.PHOTO &&
            settings.flash == FlashMode.OFF
        if (!capable || !worthIt) {
            shotStatus = "Capturing"
            // Every Photo-mode shot is a short merged burst, iPhone-style, unless
            // the flash is in play (it would fire, or not, frame by frame) or the
            // user switched it off in settings.
            val fuse = settings.fusion && captureMode == CaptureMode.PHOTO &&
                settings.flash == FlashMode.OFF
            if (fuse) {
                val n = fusionFrames()
                shootBurst(ic, stamp, n, "Fusion", showProgress = false)
                return
            }
            fusionNote = when {
                !capable -> "single frame"
                else -> "single frame · ${processor.sceneSummary()}"
            }
            shootSingle(ic, stamp); return
        }

        scope.launch {
            shotStatus = "Capturing"
            // Hold the live frame over the viewfinder before touching exposure.
            processor.grabPreview { bmp -> frozenFrame = bmp?.asImageBitmap() }
            kotlinx.coroutines.delay(60)
            val res = br!!.capture(aeExposureNs.get(), aeIso.get(), range!!)
            // The bracket drives the session's request options directly; put ours back.
            requestOptions.push()
            released()
            if (res.skipped != null || res.frames.size != 3) {
                fusionNote = res.skipped ?: "incomplete bracket"
                shootSingle(ic, stamp); return@launch
            }
            fusionNote = "HDR · " + res.exposuresMs.joinToString(" / ") { "%.1f".format(it) } + " ms"
            shotStatus = "Merging exposures"

            // Keep the source frames so the burst can be re-fused later without
            // recapturing, and sweep at reduced resolution: tuning decisions do not
            // need 12 MP, and every variant must come from these exact pixels.
            res.frames.forEachIndexed { i, f -> saveTo(f, res.rotationDegrees, stamp, "f$i") }
            val small = res.frames.map {
                val w = 1200; val h = it.height * w / it.width
                Bitmap.createScaledBitmap(it, w, h, true)
            }
            processor.fuseSweep(small, SWEEP) { variants ->
                variants.forEach { (n, b) -> saveTo(b, res.rotationDegrees, stamp, "s_$n") }
                fusionNote += "  align " + (processor.lastAlignment() ?: "n/a")
                saveTo(small[1], res.rotationDegrees, stamp, "s_000mid")
                shotStatus = "swept ${variants.size} tunings"
            }
            shotStatus = "fusing…"
            // Reference frames: the mid exposure raw, and the mid exposure with the
            // look, so the fusion's contribution can be isolated from the look's.
            saveTo(res.frames[1], res.rotationDegrees, stamp, "1raw")
            processor.fuse(res.frames) { fused ->
                if (fused == null) {
                    // Fusion failed after a good bracket: still deliver the mid frame
                    // rather than losing the shot entirely.
                    processor.processStill(res.frames[1], activeParams, res.rotationDegrees, lensFacing == CameraSelector.LENS_FACING_FRONT) { out ->
                        if (out == null) failed("Processing failed")
                        else deliver(out, res.rotationDegrees, "single frame (fusion failed)")
                    }
                    return@fuse
                }
                saveTo(fused, res.rotationDegrees, stamp, "3fused_nolook")
                processor.processStill(fused, activeParams, res.rotationDegrees, lensFacing == CameraSelector.LENS_FACING_FRONT) { out ->
                    if (out == null) failed("Processing failed")
                    else deliver(out, res.rotationDegrees, "fused bracket")
                }
            }
        }
    }

    fun focusAt(o: Offset, lock: Boolean = false) {
        val cam = boundCamera ?: return
        if (frameSize.width == 0) return
        focusPoint = o; focusKey++
        processor.portraitFocus = android.graphics.PointF(o.x / frameSize.width, o.y / frameSize.height)
        val factory = SurfaceOrientedMeteringPointFactory(
            frameSize.width.toFloat(), frameSize.height.toFloat())
        val point = factory.createPoint(o.x, o.y)
        runCatching {
            cam.cameraControl.startFocusAndMetering(
                FocusMeteringAction.Builder(point).apply { if (lock) disableAutoCancel() }.build())
        }
        aeLocked = lock
    }

    val shutterSound = remember { android.media.MediaActionSound().also {
        it.load(android.media.MediaActionSound.SHUTTER_CLICK) } }
    DisposableEffect(Unit) { onDispose { shutterSound.release() } }

    fun capturePhoto() {
        val ic = capture.value ?: return
        busy = true; flashTrigger++; shutterAt = System.currentTimeMillis()
        pendingSaves++
        processor.holdEffectForPhoto()
        if (settings.shutterSound) shutterSound.play(android.media.MediaActionSound.SHUTTER_CLICK)
        // The chip updates NOW, from the frame on screen - already rendered with the
        // look, so it is what the saved photo will be. The full-resolution file
        // follows in the background.
        processor.grabPreview { bmp ->
            bmp?.let {
                val w = 140; val h = (it.height.toLong() * w / it.width).toInt().coerceAtLeast(1)
                val small = Bitmap.createScaledBitmap(it, w, h, true)
                main.execute { thumbnail = small.asImageBitmap(); developKey++ }
            }
        }
        if (nightActive && captureMode != CaptureMode.PRO) shootNight(ic, shutterAt) else shoot()
    }

    val audioPermission = rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.RequestPermission()) { }

    fun toggleRecording() {
        recording?.let { it.stop(); recording = null; return }
        val vc = videoCapture ?: run { say("Video unavailable"); return }
        val values = android.content.ContentValues().apply {
            put(android.provider.MediaStore.MediaColumns.DISPLAY_NAME, "smile_${System.currentTimeMillis()}")
            put(android.provider.MediaStore.MediaColumns.MIME_TYPE, "video/mp4")
            if (android.os.Build.VERSION.SDK_INT >= 29)
                put(android.provider.MediaStore.MediaColumns.RELATIVE_PATH, "Movies/smile")
        }
        val out = androidx.camera.video.MediaStoreOutputOptions.Builder(
            context.contentResolver, android.provider.MediaStore.Video.Media.EXTERNAL_CONTENT_URI)
            .setContentValues(values).build()
        var pending = vc.output.prepareRecording(context, out)
        if (ContextCompat.checkSelfPermission(context, android.Manifest.permission.RECORD_AUDIO) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED) pending = pending.withAudioEnabled()
        if (settings.shutterSound) shutterSound.play(android.media.MediaActionSound.START_VIDEO_RECORDING)
        recordStartMs = System.currentTimeMillis(); recordSeconds = 0
        recording = pending.start(ContextCompat.getMainExecutor(context)) { e ->
            if (e is androidx.camera.video.VideoRecordEvent.Finalize) {
                recording = null
                if (!e.hasError()) {
                    lastMedia = e.outputResults.outputUri to "video/mp4"
                    runCatching {
                        if (android.os.Build.VERSION.SDK_INT >= 29) thumbnail = context.contentResolver
                            .loadThumbnail(e.outputResults.outputUri, android.util.Size(140, 248), null).asImageBitmap()
                    }
                    developKey++
                }
                if (settings.shutterSound) shutterSound.play(android.media.MediaActionSound.STOP_VIDEO_RECORDING)
                say(if (e.hasError()) "Video failed" else "Video saved")
            }
        }
    }
    LaunchedEffect(recording) {
        while (recording != null) { recordSeconds = (System.currentTimeMillis() - recordStartMs) / 1000; kotlinx.coroutines.delay(250) }
    }

    /** The shutter: video toggles recording; photos honour the self-timer. */
    fun onShutter() {
        if (captureMode == CaptureMode.VIDEO) { toggleRecording(); return }
        countdownJob?.let { it.cancel(); countdownJob = null; countdown = 0; return }
        if (busy || pendingSaves >= 2) return
        val secs = settings.timerSeconds
        if (secs <= 0) { capturePhoto(); return }
        countdownJob = scope.launch {
            val tone = runCatching { android.media.ToneGenerator(android.media.AudioManager.STREAM_SYSTEM, 60) }.getOrNull()
            for (t in secs downTo 1) {
                countdown = t
                if (settings.shutterSound) tone?.startTone(android.media.ToneGenerator.TONE_PROP_BEEP, 80)
                kotlinx.coroutines.delay(1000)
            }
            countdown = 0; tone?.release(); countdownJob = null
            capturePhoto()
        }
    }

    val zoomState = boundCamera?.cameraInfo?.zoomState?.value
    val minZoom = zoomState?.minZoomRatio ?: 1f
    val maxZoom = zoomState?.maxZoomRatio ?: 1f

    // One source of truth for zoom: the wheel's state. Pills, wheel, pinch and the
    // volume keys all move it; the camera follows it. Nothing here reads its value
    // in composition, so turning the wheel never recomposes the camera screen.
    val zoomDial = rememberZoomDialState(minZoom, maxZoom)
    LaunchedEffect(zoomDial, boundCamera) {
        val cam = boundCamera ?: return@LaunchedEffect
        // snapshotFlow emits at most once per frame, which also throttles the
        // setZoomRatio calls to the display rate instead of the touch rate.
        snapshotFlow {
            unitsToZoom(zoomDial.value.coerceIn(zoomDial.range.start, zoomDial.range.endInclusive)) to
                zoomDial.interacting
        }.collect { (z, moving) ->
            // The viewfinder shows exactly z (GPU crop on top of the HAL's zoom).
            // While the wheel is moving the HAL is held ~12% below the target, so
            // zooming OUT also responds at once - the GPU can only crop further in,
            // never reveal pixels the HAL has already cropped away.
            processor.targetZoom = z
            val hal = if (moving) (z / 1.12f).coerceAtLeast(zoomDial.range.start.let(::unitsToZoom)) else z
            runCatching { cam.cameraControl.setZoomRatio(hal) }
        }
    }
    LaunchedEffect(lensFacing) { zoomDial.jumpTo(0f) }
    val dialBusy = zoomDial.interacting
    LaunchedEffect(dialPoke, dialBusy) {
        if (dialVisible && !dialBusy) {
            kotlinx.coroutines.delay(2000)
            dialVisible = false
        }
    }

    // Hardware keys: shutter or zoom, per the setting.
    LaunchedEffect(Unit) {
        CameraKeys.events.collect { dir ->
            when (settings.volumeAction) {
                VolumeAction.SHUTTER -> onShutter()
                VolumeAction.ZOOM -> { dialVisible = true; dialPoke++; zoomDial.animateTo(zoomDial.value + dir * 0.5f) }
                VolumeAction.OFF -> Unit
            }
        }
    }

    // Flash: still flash mode, or the torch in video.
    LaunchedEffect(settings.flash, capture.value, captureMode, boundCamera) {
        capture.value?.flashMode = when (settings.flash) {
            FlashMode.AUTO -> ImageCapture.FLASH_MODE_AUTO
            FlashMode.ON -> ImageCapture.FLASH_MODE_ON
            FlashMode.OFF -> ImageCapture.FLASH_MODE_OFF
        }
        runCatching { boundCamera?.cameraControl?.enableTorch(captureMode == CaptureMode.VIDEO && settings.flash == FlashMode.ON) }
    }

    // Pro instruments: live histogram, and focus peaking while focus is manual.
    LaunchedEffect(captureMode, pro.focus, pro.portrait) {
        processor.fastStats = captureMode == CaptureMode.PRO
        processor.focusPeaking = captureMode == CaptureMode.PRO && (pro.focus != null || pro.portrait > 0f)
    }
    val histogram by processor.histogram.collectAsState()

    // Live effects: the tracker and the sound live only while an effect is on. The
    // tracker loads a 7.8 MB model, so it is created on demand, off the UI thread.
    LaunchedEffect(effectOn) {
        if (!effectOn) return@LaunchedEffect
        val tracker = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
            io.giktek.smile.fx.HandTracker(context)
        }
        if (!tracker.available) { say("Hand tracking unavailable on this device"); effect = LiveEffect.OFF; return@LaunchedEffect }
        // Test rig, see FakeHand: scripted pose, or a photo in place of the camera.
        val rig = java.io.File(context.getExternalFilesDir(null), "fxfake").takeIf { it.exists() }?.readText()?.trim()
        if (rig == "open" || rig == "fist") processor.fakeHand = rig
        else if (!rig.isNullOrEmpty()) processor.trackerFrame = android.graphics.BitmapFactory.decodeFile(rig)
        processor.handTracker = tracker
        try {
            while (true) {
                handRate = tracker.rate
                effectLit = processor.fxLit
                if (!processor.fxSupported) { say("Effects need a newer GPU"); effect = LiveEffect.OFF }
                kotlinx.coroutines.delay(250)
            }
        } finally {
            processor.handTracker = null
            processor.fakeHand = null; processor.trackerFrame = null
            tracker.close()
            effectLit = false
        }
    }
    LaunchedEffect(effect) { processor.liveEffect = effect }
    LaunchedEffect(settings.fx) {
        processor.fxParams = settings.fx
        settings.save()
    }
    // Sound runs with the effect and the switch, without reloading the tracker.
    LaunchedEffect(effect, settings.fx.sound) {
        if (!settings.fx.sound) return@LaunchedEffect
        val synth = when (effect) {
            LiveEffect.FLAME -> io.giktek.smile.fx.FlameSynth().also { processor.flameSynth = it }
            LiveEffect.LIGHTNING -> io.giktek.smile.fx.ElectricSynth().also { processor.electricSynth = it }
            LiveEffect.OFF -> return@LaunchedEffect
        }
        val loop = io.giktek.smile.fx.SoundLoop(synth).also { it.start() }
        try { kotlinx.coroutines.awaitCancellation() } finally {
            processor.flameSynth = null; processor.electricSynth = null
            loop.stop()
        }
    }

    // Portrait: the blur follows the Pro focus dial; the segmenter lives only while it is up.
    val portraitOn = captureMode == CaptureMode.PRO && pro.portrait > 0f
    LaunchedEffect(portraitOn, pro.portrait) { processor.portraitStrength = if (portraitOn) pro.portrait else 0f }
    LaunchedEffect(portraitOn) {
        if (!portraitOn) return@LaunchedEffect
        val seg = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
            io.giktek.smile.fx.PersonSegmenter(context)
        }
        if (seg.available) processor.segmenter = seg else say("Subject detection unavailable: keeping the focus point sharp")
        try { kotlinx.coroutines.awaitCancellation() } finally {
            processor.segmenter = null
            seg.close()
        }
    }

    // Pro: manual controls go to the request options; outside Pro they are cleared.
    LaunchedEffect(captureMode, pro, boundCamera) {
        if (captureMode == CaptureMode.PRO) pro.applyTo(requestOptions, capsRef?.minFocusDiopters ?: 0f)
        else ProSettings().applyTo(requestOptions, 0f)
        requestOptions.push()
        processor.autoKey = !(captureMode == CaptureMode.PRO && pro.manualExposure)
        // A manual WB must show the HAL's chosen cast; our auto white-balance would
        // otherwise estimate that cast as an error and correct it right back out, so
        // the control looked like it did nothing. Step aside, as auto-key does for
        // manual exposure. (CONTROL_AWB_MODE_AUTO is 1.)
        val manualWb = captureMode == CaptureMode.PRO && pro.whiteBalance != 1
        processor.autoWhiteBalance = !manualWb
    }
    // Leaving a mode closes its panels; video asks for the microphone once.
    LaunchedEffect(captureMode) {
        proParam = null; activeTool = null
        if (captureMode == CaptureMode.VIDEO && ContextCompat.checkSelfPermission(context,
                android.Manifest.permission.RECORD_AUDIO) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            audioPermission.launch(android.Manifest.permission.RECORD_AUDIO)
        }
        if (captureMode != CaptureMode.VIDEO) recording?.stop()
    }

    // Values shown in the tools tray.
    val toolValues = mapOf(
        io.giktek.smile.ui.Tool.FLASH to settings.flash.label,
        io.giktek.smile.ui.Tool.NIGHT to (if (nightActive) "On" else settings.night.label),
        io.giktek.smile.ui.Tool.EXPOSURE to io.giktek.smile.ui.formatEv(settings.exposureEv),
        io.giktek.smile.ui.Tool.TIMER to (if (settings.timerSeconds == 0) "Off" else "${settings.timerSeconds}s"),
        io.giktek.smile.ui.Tool.ASPECT to aspect.label,
        io.giktek.smile.ui.Tool.STYLES to Preset.ALL[presetIndex].name,
        io.giktek.smile.ui.Tool.EFFECTS to effect.label,
    )
    val toolsOn = buildSet {
        if (settings.flash == FlashMode.ON) add(io.giktek.smile.ui.Tool.FLASH)
        if (nightActive) add(io.giktek.smile.ui.Tool.NIGHT)
        if (settings.exposureEv != 0f) add(io.giktek.smile.ui.Tool.EXPOSURE)
        if (settings.timerSeconds > 0) add(io.giktek.smile.ui.Tool.TIMER)
        if (presetIndex != 0) add(io.giktek.smile.ui.Tool.STYLES)
        if (effect != LiveEffect.OFF) add(io.giktek.smile.ui.Tool.EFFECTS)
    }

    Box(
        modifier
            .fillMaxSize()
            .background(Smile.Ink)
            .onSizeChanged { viewSize = it }
    ) {
        val effectiveAspect = if (captureMode == CaptureMode.VIDEO) AspectRatio.R16_9 else aspect
        surfaceRequest?.let { req ->
            val frame = Modifier
                .fillMaxWidth()
                .then(effectiveAspect.wOverH?.let { Modifier.aspectRatio(it) } ?: Modifier.fillMaxSize())
            // Cropped framings sit HIGH, not centred: centring buries the image
            // behind the bottom chrome and wastes the top of the screen. iOS puts the
            // frame just under the top bar and lets the controls own the space below.
            Box(
                Modifier.fillMaxSize().safeDrawingPadding(),
                contentAlignment = if (effectiveAspect == AspectRatio.FULL)
                    Alignment.Center else Alignment.TopCenter,
            ) {
                Box(
                    frame.then(
                        if (effectiveAspect == AspectRatio.FULL) Modifier
                        // A square is short enough that pinning it under the top bar
                        // leaves a dead band above the controls, so it sits lower.
                        else Modifier.padding(top = if (effectiveAspect == AspectRatio.R1_1) 112.dp else 52.dp)
                    )
                    .onSizeChanged { frameSize = it }
                    .viewfinderGestures(
                        exposureActive = { focusPoint != null },
                        onTap = { o ->
                            if (trayOpen || activeTool != null || proParam != null) {
                                // A tap on the image dismisses open panels first.
                                trayOpen = false; activeTool = null; proParam = null
                            } else focusAt(o)
                        },
                        onLongPress = { o -> focusAt(o, lock = true) },
                        onExposureDrag = { dy ->
                            exposureAdjusting = true
                            settings.exposureEv = (settings.exposureEv - dy / 260f).coerceIn(-2f, 2f)
                        },
                        onExposureEnd = {
                            exposureAdjusting = false
                            settings.exposureEv = (settings.exposureEv * 10).roundToInt() / 10f
                        },
                        onPinch = { f ->
                            zoomDial.jumpTo(zoomToUnits(unitsToZoom(zoomDial.value) * f))
                            dialVisible = true; dialPoke++
                        },
                        onSwipe = { dir ->
                            if (recording == null) {
                                val all = CaptureMode.entries
                                captureMode = all[(all.indexOf(captureMode) + dir).coerceIn(0, all.lastIndex)]
                            }
                        },
                    )
                ) {
                    CameraXViewfinder(surfaceRequest = req, modifier = Modifier.fillMaxSize())
                    GridOverlay(settings.grid)
                    if (settings.level) LevelOverlay(Modifier.align(Alignment.Center))
                    FocusExposure(focusPoint, focusKey, settings.exposureEv, exposureAdjusting, aeLocked,
                        onEv = { settings.exposureEv = it }, onAdjusting = { exposureAdjusting = it })
                    LockBadge(aeLocked, Modifier.align(Alignment.TopCenter).padding(top = 10.dp))
                    TimerCountdown(countdown, Modifier.align(Alignment.Center))
                    if (effectOn && !effectLit) {
                        Text("✋  Show your hand to the camera", color = Color.White, fontSize = 13.sp,
                            modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 18.dp)
                                .clip(RoundedCornerShape(50)).background(Color(0x99000000))
                                .padding(horizontal = 14.dp, vertical = 6.dp))
                    }
                    if (burstProgress != null) {
                        Text("Hold still", color = Smile.Accent, fontSize = 15.sp,
                            fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold,
                            modifier = Modifier.align(Alignment.Center)
                                .clip(RoundedCornerShape(50)).background(Color(0x99000000))
                                .padding(horizontal = 14.dp, vertical = 6.dp))
                    }
                    if (captureMode == CaptureMode.PRO) {
                        Histogram(histogram, Modifier.align(Alignment.TopStart).padding(10.dp))
                    }
                }
            }
        }

        frozenFrame?.let { frame ->
            androidx.compose.foundation.Image(
                bitmap = frame,
                contentDescription = null,
                contentScale = androidx.compose.ui.layout.ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
        }
        ShutterFlash(flashTrigger)

        // Top bar - scrim only, no blur: the preview beneath it changes every frame,
        // which is precisely the case platform blur cannot cache.
        Column(
            Modifier.align(Alignment.TopCenter).fillMaxWidth().background(Smile.TopScrim)
                .safeDrawingPadding().padding(top = 2.dp, bottom = 10.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            if (recording != null) {
                Box(Modifier.height(44.dp), contentAlignment = Alignment.Center) { RecordBadge(recordSeconds) }
            } else {
                TopBar(
                    flash = settings.flash,
                    onFlash = { settings.flash = FlashMode.entries[(settings.flash.ordinal + 1) % FlashMode.entries.size]
                        say("Flash ${settings.flash.label}") },
                    nightActive = nightActive,
                    nightMode = settings.night,
                    onNight = {
                        settings.night = if (nightActive) NightMode.OFF else NightMode.ON
                        say("Night ${if (settings.night == NightMode.ON) "on" else "off"}")
                    },
                    trayOpen = trayOpen,
                    onChevron = { trayOpen = !trayOpen; activeTool = null },
                    onSettings = { showSettings = true },
                )
            }
            Toast(toast, toastKey, Modifier.padding(top = 4.dp))
        }

        if (settings.showHud) {
            Hud(stats, mode, detail, shotStatus, lookOn, vendorNrOff && !processor.vendorNr, fusionNote, previewRes,
                Modifier.align(Alignment.TopStart).safeDrawingPadding().padding(top = 96.dp, start = 12.dp)) {
                lookOn = !lookOn
            }
        }

        Column(
            Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .background(Smile.BottomScrim)
                .safeDrawingPadding()
                .padding(top = 40.dp, bottom = 18.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            if (activeTool == io.giktek.smile.ui.Tool.STYLES) {
                // Fine adjustment for the chosen look, above its wheel.
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 28.dp, vertical = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(18.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    TonePad(trim, { trim = it }, size = 84.dp)
                    Column(Modifier.weight(1f)) {
                        Text("INTENSITY", color = Smile.Dim, fontSize = 9.sp, letterSpacing = Smile.TabTracking)
                        IntensitySlider(trim.intensity, { trim = trim.copy(intensity = it) }, Modifier.fillMaxWidth())
                        Text(
                            if (trim.isNeutral) "double-tap pad to reset"
                            else "colour %+.1f   tone %+.1f".format(trim.colour, trim.tone),
                            color = Smile.Dim, fontSize = 9.sp,
                        )
                    }
                }
            }
            // One slot above the shutter, fixed to the bottom: pills and modes, the
            // zoom wheel, the tools tray, one tool's controls, or Pro's - never two at
            // once, and opening any of them never moves the shutter under the thumb.
            Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.BottomCenter) {
                when {
                    activeTool == io.giktek.smile.ui.Tool.STYLES -> PresetArc(
                        presets = Preset.ALL, selectedIndex = presetIndex,
                        onSelect = { settings.presetIndex = it }, modifier = Modifier.fillMaxWidth())
                    activeTool == io.giktek.smile.ui.Tool.EXPOSURE -> io.giktek.smile.ui.ExposureWheel(
                        settings.exposureEv, { settings.exposureEv = it })
                    activeTool == io.giktek.smile.ui.Tool.FLASH -> OptionStrip("Flash", FlashMode.entries,
                        settings.flash, { it.label }, { settings.flash = it }, { activeTool = null })
                    activeTool == io.giktek.smile.ui.Tool.NIGHT -> OptionStrip("Night", NightMode.entries,
                        settings.night, { it.label }, { settings.night = it }, { activeTool = null })
                    activeTool == io.giktek.smile.ui.Tool.EFFECTS -> io.giktek.smile.ui.EffectsPanel(
                        effect, settings.fx,
                        when {
                            !effectOn -> ""
                            effectLit -> "Tracking %.0f Hz".format(handRate)
                            else -> "Looking for a hand"
                        },
                        { effect = it }, { settings.fx = it }, { activeTool = null })
                    activeTool == io.giktek.smile.ui.Tool.TIMER -> OptionStrip("Timer", listOf(0, 3, 5, 10),
                        settings.timerSeconds, { if (it == 0) "Off" else "${it}s" }, { settings.timerSeconds = it },
                        { activeTool = null })
                    activeTool == io.giktek.smile.ui.Tool.ASPECT -> OptionStrip("Aspect",
                        listOf(AspectRatio.R4_3, AspectRatio.R16_9, AspectRatio.R1_1, AspectRatio.FULL),
                        aspect, { it.label }, { settings.aspect = it }, { activeTool = null })
                    trayOpen -> Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        ToolsTray(toolValues, toolsOn, { activeTool = it })
                        Spacer(Modifier.height(6.dp))
                    }
                    captureMode == CaptureMode.PRO -> Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        proParam?.let { pp ->
                            io.giktek.smile.ui.ProWheel(
                                param = pp, pro = pro, ev = settings.exposureEv,
                                maxIso = capsRef?.sensitivityRange?.last ?: 3200,
                                shutterRangeNs = capsRef?.exposureTimeRangeNs,
                                aeIso = aeIso.get(), aeShutterNs = aeExposureNs.get(),
                                hasManualFocus = (capsRef?.minFocusDiopters ?: 0f) > 0f,
                                onPro = { pro = it }, onEv = { settings.exposureEv = it },
                            )
                        }
                        io.giktek.smile.ui.ProChips(
                            io.giktek.smile.ui.proValues(pro, settings.exposureEv, aeIso.get(), aeExposureNs.get()),
                            buildSet {
                                if (pro.manualExposure) { add(io.giktek.smile.ui.ProParam.ISO); add(io.giktek.smile.ui.ProParam.SHUTTER) }
                                if (pro.whiteBalance != android.hardware.camera2.CameraMetadata.CONTROL_AWB_MODE_AUTO) add(io.giktek.smile.ui.ProParam.WB)
                                if (pro.focus != null || pro.portrait > 0f) add(io.giktek.smile.ui.ProParam.FOCUS)
                                if (settings.exposureEv != 0f) add(io.giktek.smile.ui.ProParam.EV)
                            },
                            proParam, { proParam = if (proParam == it) null else it },
                        )
                        Spacer(Modifier.height(4.dp))
                        ModeTabs(captureMode, { captureMode = it }, Modifier.fillMaxWidth())
                    }
                    // The pills stay composed (just hidden) while the wheel is up: a drag
                    // that starts on a pill keeps driving the wheel. Removing them
                    // mid-gesture cancelled the drag, so the wheel opened and froze.
                    else -> Box(contentAlignment = Alignment.BottomCenter) {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            modifier = Modifier.graphicsLayer { alpha = if (dialVisible) 0f else 1f },
                        ) {
                            if (maxZoom > minZoom + 0.01f && recording == null) {
                                ZoomPills(state = zoomDial, maxZoom = maxZoom, onOpenDial = { dialVisible = true; dialPoke++ })
                            }
                            Spacer(Modifier.height(8.dp))
                            if (recording == null) ModeTabs(captureMode, { captureMode = it }, Modifier.fillMaxWidth())
                            else Spacer(Modifier.height(40.dp))
                        }
                        if (dialVisible) ZoomDial(state = zoomDial, maxZoom = maxZoom, equivFocalMm = capsRef?.equivFocalMm)
                    }
                }
            }
            Spacer(Modifier.height(14.dp))
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 30.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                DevelopingChip(thumbnail, developKey, onClick = {
                    // Open THE photo, not the collection: handing a gallery the
                    // whole Images table URI is what showed "cannot load" on the KM5.
                    if (pendingSaves > 0) say("Saving…")
                    else lastMedia?.let { (uri, mime) -> LastCapture.open(context, uri, mime) }
                        ?: say("No photos yet")
                })
                Shutter(
                    recording = recording != null,
                    video = captureMode == CaptureMode.VIDEO,
                    night = nightActive && captureMode != CaptureMode.VIDEO,
                    countingDown = countdown > 0,
                    progress = burstProgress,
                    enabled = (!busy && pendingSaves < 2) || captureMode == CaptureMode.VIDEO,
                    onClick = { onShutter() },
                )
                Box(
                    Modifier.size(Smile.ControlSize).clip(CircleShape).background(Smile.Pane)
                        .border(0.8.dp, Smile.Hairline, CircleShape)
                        .clickable(enabled = recording == null) {
                            lensFacing = if (lensFacing == CameraSelector.LENS_FACING_BACK)
                                CameraSelector.LENS_FACING_FRONT else CameraSelector.LENS_FACING_BACK
                        },
                    contentAlignment = Alignment.Center,
                ) { GlyphIcon(Glyph.Flip, Smile.Bone, size = 22.dp) }
            }
        }

        if (showSettings) {
            SettingsScreen(settings, onClose = { showSettings = false; settings.save() },
                onRunProbe = { showSettings = false; onOpenProbe() })
        }
    }
}

/**
 * Switches vendor noise reduction by sensor sensitivity, with hysteresis so a scene
 * hovering at the threshold does not flap between modes.
 *
 * Bright light (low ISO): OFF - the sensor is clean and vendor NR only costs
 * texture. Anything dimmer: HIGH_QUALITY, and our own luma NR steps back so the
 * two do not stack into watercolour.
 */
private const val KEEP_VENDOR_PROCESSING = true

private class VendorNr(private val processor: GlPassthroughProcessor) {
    private var options: RequestOptions? = null
    @Volatile private var on = true
    private var supported = false

    fun attach(caps: CameraCapabilities?, o: RequestOptions) {
        options = o
        supported = caps?.canDisableVendorNr == true &&
            CameraMetadata.NOISE_REDUCTION_MODE_HIGH_QUALITY in caps.noiseReductionModes
        on = true
        processor.vendorNr = true
        // Pass 3: the vendor's edge enhancement and noise reduction stay at their
        // defaults (NR high quality at every ISO). Switching them off made Smile's
        // photos grainier and softer than the stock camera's on a real device.
        o.set(CaptureRequest.EDGE_MODE, null)
    }

    fun onIso(iso: Int) {
        if (!supported || KEEP_VENDOR_PROCESSING) return
        val want = when {
            on && iso < 160 -> false
            !on && iso > 250 -> true
            else -> return
        }
        on = want
        processor.vendorNr = want
        options?.apply {
            set(CaptureRequest.NOISE_REDUCTION_MODE,
                if (want) CameraMetadata.NOISE_REDUCTION_MODE_HIGH_QUALITY else CameraMetadata.NOISE_REDUCTION_MODE_OFF)
            push()
        }
    }
}

private fun rotate(b: Bitmap, deg: Int): Bitmap =
    Bitmap.createBitmap(b, 0, 0, b.width, b.height,
        Matrix().apply { postRotate(deg.toFloat()) }, true)

@Composable
private fun Shutter(modifier: Modifier = Modifier, onClick: () -> Unit) {
    Box(modifier.size(74.dp).clip(CircleShape)
        .background(Color(0x33FFFFFF))
        .border(3.dp, Color(0xF2F2EFEA), CircleShape)
        .clickable(onClick = onClick), contentAlignment = Alignment.Center) {
        Box(Modifier.size(58.dp).clip(CircleShape).background(Color(0xF2F2EFEA)))
    }
}

@Composable
private fun Hud(
    s: GlPassthroughProcessor.Stats,
    mode: BindMode?,
    detail: String,
    shotStatus: String,
    lookOn: Boolean,
    vendorNrOff: Boolean,
    fusionNote: String,
    previewRes: Size,
    modifier: Modifier = Modifier,
    onToggleLook: () -> Unit,
) {
    val ok = mode == BindMode.SPLIT
    Column(
        modifier.clip(RoundedCornerShape(10.dp))
            // Scrim glass, not a real blur: a live preview invalidates every frame,
            // which defeats the caching that makes platform blur affordable.
            .background(Brush.verticalGradient(listOf(Color(0xCC14141A), Color(0x9914141A))))
            .clickable(onClick = onToggleLook)
            .padding(horizontal = 12.dp, vertical = 9.dp)
            .widthIn(max = 290.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(7.dp).clip(RoundedCornerShape(4.dp))
                .background(if (ok) Color(0xFF6FD08C) else Color(0xFFE0A33E)))
            Spacer(Modifier.width(7.dp))
            Text(mode?.label ?: "binding…", fontSize = 11.sp, color = Color(0xFFF2EFEA))
        }
        if (detail.isNotEmpty()) {
            Spacer(Modifier.height(3.dp))
            Text(detail, fontSize = 9.sp, color = Color(0xFF9A93A6), lineHeight = 12.sp)
        }
        Spacer(Modifier.height(8.dp))
        Mono("render  ${"%.2f".format(s.renderMsAvg)} ms avg   p95 ${"%.2f".format(s.renderMsP95)} ms")
        Mono("fps     ${"%.1f".format(s.fps)}        frames ${s.frames}")
        Mono("preview ${s.inputSize}  (asked ${previewRes.width}x${previewRes.height})")
        Mono("gpu     ${s.renderer}")
        if (fusionNote.isNotEmpty()) Mono("fusion  $fusionNote", Color(0xFFBFD8F2))
        Mono("wb      R ${"%.3f".format(s.wbGainR)}  B ${"%.3f".format(s.wbGainB)}")
        Mono("vendorNR ${if (vendorNrOff) "OFF (low ISO, ours)" else "HQ (ISO-switched)"}",
            if (vendorNrOff) Color(0xFF9FE3B4) else Color(0xFFE0C98E))
        Mono("tier    ${s.tier}${if (s.tierReason.isNotEmpty()) "  (${s.tierReason})" else ""}",
            if (s.tier == "full") Color(0xFF9FE3B4) else Color(0xFFE0C98E))
        Mono("look    ${if (lookOn) "ON — tap to A/B" else "OFF (passthrough)"}",
            if (lookOn) Color(0xFF9FE3B4) else Color(0xFFD8D2E0))
        if (shotStatus.isNotEmpty()) { Spacer(Modifier.height(4.dp)); Mono(shotStatus, Color(0xFFBFD8F2)) }
        s.error?.let { Spacer(Modifier.height(4.dp)); Mono("ERR $it", Color(0xFFE8B4B4)) }
    }
}

@Composable
private fun Mono(text: String, color: Color = Color(0xFFD8D2E0)) =
    Text(text, fontFamily = FontFamily.Monospace, fontSize = 10.sp, color = color, lineHeight = 14.sp)

/** Live effects. More follow the flame: background swap, tracking mesh. */
