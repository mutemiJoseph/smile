package io.giktek.smile

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.ImageFormat
import android.hardware.camera2.*
import android.hardware.camera2.CameraMetadata.*
import android.hardware.camera2.CaptureRequest.*
import android.hardware.camera2.params.TonemapCurve
import android.media.Image
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.util.Size
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.abs

/**
 * Proves whether this device's HAL actually honours the controls it advertises.
 *
 * Advertised capability is not demonstrated behaviour: Open Camera's tracker
 * documents HALs that advertise MANUAL_SENSOR and then silently ignore per-request
 * exposure, returning identical frames. Building a pipeline on an advertised-but-
 * ignored control is how you ship a feature that does nothing.
 *
 * Each test issues real captures and measures the resulting frames, so a control
 * only counts as working if the pixels moved.
 */
class HalVerifier(
    private val context: Context,
    private val caps: CameraCapabilities,
) {
    /** Cheap per-frame statistics computed from the Y plane. */
    private data class Metrics(val meanLuma: Double, val detail: Double) {
        override fun toString() = "luma=%.1f detail=%.2f".format(meanLuma, detail)
    }

    private lateinit var thread: HandlerThread
    private lateinit var handler: Handler
    private lateinit var device: CameraDevice
    private lateinit var session: CameraCaptureSession
    private lateinit var reader: ImageReader

    private val log = StringBuilder()
    private fun line(s: String = "") { log.appendLine(s) }

    suspend fun run(): String {
        line("smile — HAL verification")
        line("=".repeat(60))
        line(caps.summary())
        line("Each control below is exercised with real captures; a control counts")
        line("as WORKING only if the measured frames actually changed.")
        line()

        thread = HandlerThread("hal-verify").apply { start() }
        handler = Handler(thread.looper)
        try {
            val size = pickSize()
            line("capture size: $size (YUV_420_888)")
            line()
            reader = ImageReader.newInstance(size.width, size.height, ImageFormat.YUV_420_888, 4)
            device = openCamera()
            session = createSession()

            val base = warmUp() ?: run {
                line("!! could not obtain a baseline auto-exposure frame; aborting")
                return log.toString()
            }
            line("baseline (auto 3A): exposure=${base.first / 1_000_000.0} ms iso=${base.second}")
            if (base.second > 800) {
                line("  WARNING: high ISO - the scene is dim. Sensor noise is high-frequency")
                line("  content, so it inflates the detail metric and can mask a real")
                line("  sharpening difference. Point the camera at a well-lit, textured")
                line("  subject and re-run before trusting test [1].")
            }
            line()

            testEdgeMode(base)
            testNoiseReduction(base)
            testToneCurve(base)
            testExposureBracketing(base)
        } catch (t: Throwable) {
            line()
            line("!! verification aborted: ${t::class.simpleName}: ${t.message}")
        } finally {
            runCatching { session.close() }
            runCatching { device.close() }
            runCatching { reader.close() }
            runCatching { thread.quitSafely() }
        }
        return log.toString()
    }

    // ---------------------------------------------------------------- plumbing

    private fun pickSize(): Size {
        val mgr = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val map = mgr.getCameraCharacteristics(caps.cameraId)
            .get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        val sizes = map?.getOutputSizes(ImageFormat.YUV_420_888)?.toList().orEmpty()
        // small enough to be fast, large enough for the detail metric to mean something
        return sizes.filter { it.width <= 1280 && it.height <= 960 }
            .maxByOrNull { it.width.toLong() * it.height }
            ?: sizes.minByOrNull { it.width.toLong() * it.height }
            ?: Size(640, 480)
    }

    @SuppressLint("MissingPermission")
    private suspend fun openCamera(): CameraDevice = suspendCancellableCoroutine { cont ->
        val mgr = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        mgr.openCamera(caps.cameraId, object : CameraDevice.StateCallback() {
            override fun onOpened(camera: CameraDevice) { cont.resume(camera) }
            override fun onDisconnected(camera: CameraDevice) {
                camera.close(); if (cont.isActive) cont.resumeWithException(IllegalStateException("camera disconnected"))
            }
            override fun onError(camera: CameraDevice, error: Int) {
                camera.close(); if (cont.isActive) cont.resumeWithException(IllegalStateException("camera error $error"))
            }
        }, handler)
    }

    @Suppress("DEPRECATION") // createCaptureSession(List,...) is the minSdk-24 compatible form
    private suspend fun createSession(): CameraCaptureSession = suspendCancellableCoroutine { cont ->
        device.createCaptureSession(listOf(reader.surface), object : CameraCaptureSession.StateCallback() {
            override fun onConfigured(s: CameraCaptureSession) { cont.resume(s) }
            override fun onConfigureFailed(s: CameraCaptureSession) {
                if (cont.isActive) cont.resumeWithException(IllegalStateException("session configure failed"))
            }
        }, handler)
    }

    /** One capture; returns measured frame stats plus the HAL's own result metadata. */
    private suspend fun capture(
        label: String,
        settle: Int = 0,
        configure: (CaptureRequest.Builder) -> Unit,
    ): Pair<Metrics, CaptureResult>? {
        // The HAL applies a changed control over the next frame or two. Measuring
        // immediately reads stale state and makes a working control look ignored.
        repeat(settle) { captureOnce("$label settle", configure) }
        return captureOnce(label, configure)
    }

    private suspend fun captureOnce(
        label: String,
        configure: (CaptureRequest.Builder) -> Unit,
    ): Pair<Metrics, CaptureResult>? {
        val imageDeferred = CompletableDeferred<Metrics>()
        val resultDeferred = CompletableDeferred<CaptureResult>()

        reader.setOnImageAvailableListener({ r ->
            val img = runCatching { r.acquireNextImage() }.getOrNull() ?: return@setOnImageAvailableListener
            try {
                if (!imageDeferred.isCompleted) imageDeferred.complete(measure(img))
            } finally { img.close() }
        }, handler)

        val b = device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE)
        b.addTarget(reader.surface)
        b.set(CONTROL_MODE, CONTROL_MODE_AUTO)
        configure(b)

        return runCatching {
            session.capture(b.build(), object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureCompleted(s: CameraCaptureSession, rq: CaptureRequest, res: TotalCaptureResult) {
                    if (!resultDeferred.isCompleted) resultDeferred.complete(res)
                }
                override fun onCaptureFailed(s: CameraCaptureSession, rq: CaptureRequest, f: CaptureFailure) {
                    resultDeferred.completeExceptionally(IllegalStateException("capture failed: reason ${f.reason}"))
                    imageDeferred.completeExceptionally(IllegalStateException("capture failed"))
                }
            }, handler)

            val m = withTimeoutOrNull(6000) { imageDeferred.await() }
            val r = withTimeoutOrNull(6000) { resultDeferred.await() }
            if (m == null || r == null) { line("  [$label] timed out"); null } else m to r
        }.getOrElse { line("  [$label] ${it.message}"); null }
    }

    /** Repeated measurements of one condition, so effects can be told from noise. */
    private data class Stats(val detail: Double, val detailSd: Double, val luma: Double, val n: Int) {
        override fun toString() = "detail=%.2f±%.2f luma=%.1f (n=%d)".format(detail, detailSd, luma, n)
    }

    private suspend fun sample(
        label: String,
        n: Int = 5,
        configure: (CaptureRequest.Builder) -> Unit,
    ): Stats? {
        repeat(3) { captureOnce("$label settle", configure) }
        val ds = ArrayList<Double>(n); val ls = ArrayList<Double>(n)
        repeat(n) {
            val r = captureOnce("$label $it", configure) ?: return@repeat
            ds += r.first.detail; ls += r.first.meanLuma
        }
        if (ds.size < 2) return null
        val mean = ds.average()
        val sd = kotlin.math.sqrt(ds.sumOf { (it - mean) * (it - mean) } / (ds.size - 1))
        return Stats(mean, sd, ls.average(), ds.size)
    }

    /**
     * An effect counts only if it clears the measurement noise: the difference
     * must exceed twice the pooled standard deviation AND be a meaningful
     * relative change. Otherwise we are reading grain.
     */
    private fun significant(a: Stats, b: Stats): Pair<Boolean, String> {
        val diff = abs(a.detail - b.detail)
        val pooled = kotlin.math.sqrt((a.detailSd * a.detailSd + b.detailSd * b.detailSd) / 2.0)
        val rel = if (b.detail > 0) (a.detail - b.detail) / b.detail else 0.0
        val sig = diff > 2 * pooled && abs(rel) > 0.05
        return sig to ("delta ${"%+.1f".format(rel * 100)}%, noise floor ±${"%.2f".format(2 * pooled)}, " +
            "observed diff ${"%.2f".format(diff)}")
    }

    /** Mean luma and a horizontal-gradient detail proxy, subsampled for speed. */
    private fun measure(img: Image): Metrics {
        val plane = img.planes[0]
        val buf = plane.buffer
        val rowStride = plane.rowStride
        val pixStride = plane.pixelStride
        val w = img.width; val h = img.height
        var sum = 0.0; var grad = 0.0; var n = 0; var gn = 0
        val step = 2
        var y = 0
        while (y < h) {
            val row = y * rowStride
            var x = 0
            var prev = -1
            while (x < w) {
                val idx = row + x * pixStride
                if (idx < buf.limit()) {
                    val v = buf.get(idx).toInt() and 0xFF
                    sum += v; n++
                    if (prev >= 0) { grad += abs(v - prev); gn++ }
                    prev = v
                }
                x += step
            }
            y += step
        }
        return Metrics(if (n > 0) sum / n else 0.0, if (gn > 0) grad / gn else 0.0)
    }

    /** Let 3A settle, then read back what it chose as our locked baseline. */
    private suspend fun warmUp(): Pair<Long, Int>? {
        repeat(4) { capture("warmup") {} }
        val r = capture("baseline") {
            it.set(CONTROL_AE_MODE, CONTROL_AE_MODE_ON)
        } ?: return null
        val exp = r.second.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: 16_000_000L
        val iso = r.second.get(CaptureResult.SENSOR_SENSITIVITY) ?: 400
        return exp to iso
    }

    /** Pin exposure so comparisons aren't confounded by 3A drifting between shots. */
    private fun lockExposure(b: CaptureRequest.Builder, base: Pair<Long, Int>) {
        if (caps.hasManualSensor) {
            b.set(CONTROL_AE_MODE, CONTROL_AE_MODE_OFF)
            b.set(SENSOR_EXPOSURE_TIME, base.first)
            b.set(SENSOR_SENSITIVITY, base.second)
        } else {
            b.set(CONTROL_AE_LOCK, true)
        }
        b.set(CONTROL_AWB_LOCK, true)
    }

    // ------------------------------------------------------------------- tests

    private fun lumaWarn(a: Metrics, b: Metrics) {
        val d = abs(a.meanLuma - b.meanLuma)
        if (d > 4.0) line("      (!) the two frames differ in brightness by ${"%.1f".format(d)}; " +
                          "exposure did not hold, so this comparison is confounded")
    }

    private fun verdict(name: String, changed: Boolean, detail: String) {
        line("  ${if (changed) "WORKING" else "IGNORED "} — $name")
        line("      $detail")
        if (!changed) line("      -> HAL advertises this but the pixels did not move; do not rely on it.")
        line()
    }

    private suspend fun testEdgeMode(base: Pair<Long, Int>) {
        line("[1] EDGE_MODE (vendor sharpening)")
        if (!caps.canDisableVendorEdge) { line("  SKIPPED — EDGE_MODE_OFF not advertised"); line(); return }
        val off = sample("edge off") { lockExposure(it, base); it.set(EDGE_MODE, EDGE_MODE_OFF) }
        val hq  = sample("edge hq")  { lockExposure(it, base)
            it.set(EDGE_MODE, if (EDGE_MODE_HIGH_QUALITY in caps.edgeModes) EDGE_MODE_HIGH_QUALITY else EDGE_MODE_FAST) }
        if (off == null || hq == null) { line("  INCONCLUSIVE — capture failed"); line(); return }
        val (sig, how) = significant(off, hq)
        line("      OFF $off")
        line("      HQ  $hq")
        verdict("EDGE_MODE", sig, how)
    }

    private suspend fun testNoiseReduction(base: Pair<Long, Int>) {
        line("[2] NOISE_REDUCTION_MODE (vendor NR)")
        if (!caps.canDisableVendorNr) { line("  SKIPPED — no OFF/MINIMAL mode advertised"); line(); return }
        val offMode = if (NOISE_REDUCTION_MODE_OFF in caps.noiseReductionModes)
            NOISE_REDUCTION_MODE_OFF else NOISE_REDUCTION_MODE_MINIMAL
        val off = sample("nr off") { lockExposure(it, base); it.set(NOISE_REDUCTION_MODE, offMode) }
        val hq  = sample("nr hq")  { lockExposure(it, base)
            it.set(NOISE_REDUCTION_MODE, if (NOISE_REDUCTION_MODE_HIGH_QUALITY in caps.noiseReductionModes)
                NOISE_REDUCTION_MODE_HIGH_QUALITY else NOISE_REDUCTION_MODE_FAST) }
        if (off == null || hq == null) { line("  INCONCLUSIVE — capture failed"); line(); return }
        val (sig, how) = significant(off, hq)
        line("      OFF $off")
        line("      HQ  $hq")
        // NR suppresses high-frequency content, so OFF should show MORE detail.
        if (sig && off.detail < hq.detail)
            line("      (!) direction is backwards for noise reduction - treat as unreliable")
        verdict("NOISE_REDUCTION_MODE", sig && off.detail > hq.detail, how)
    }

    private suspend fun testToneCurve(base: Pair<Long, Int>) {
        line("[3] TONEMAP_MODE CONTRAST_CURVE (hardware tone curve)")
        if (!caps.canUseHardwareToneCurve) { line("  SKIPPED — not advertised"); line(); return }
        fun curve(points: FloatArray) = TonemapCurve(points, points, points)
        val flat   = floatArrayOf(0f, 0f, 1f, 1f)                  // identity
        val lifted = floatArrayOf(0f, 0.5f, 0.5f, 0.85f, 1f, 1f)   // strong shadow lift

        val a = capture("curve identity", settle = 3) { lockExposure(it, base)
            it.set(TONEMAP_MODE, TONEMAP_MODE_CONTRAST_CURVE); it.set(TONEMAP_CURVE, curve(flat)) }
        val b = capture("curve lifted", settle = 3) { lockExposure(it, base)
            it.set(TONEMAP_MODE, TONEMAP_MODE_CONTRAST_CURVE); it.set(TONEMAP_CURVE, curve(lifted)) }
        if (a == null || b == null) { line("  INCONCLUSIVE — capture failed"); line(); return }
        val d = b.first.meanLuma - a.first.meanLuma
        verdict("TONEMAP_CURVE", d > 8.0,
            "identity ${a.first} | lifted ${b.first} | mean luma ${"%+.1f".format(d)}")
        if (d > 8.0) line("      => global tone curve can run in the ISP at zero GPU cost.").also { line() }
    }

    private suspend fun testExposureBracketing(base: Pair<Long, Int>) {
        line("[4] Exposure bracketing (${caps.bracketMode})")
        when (caps.bracketMode) {
            CameraCapabilities.BracketMode.NONE -> { line("  SKIPPED — no bracketing mechanism"); line(); return }

            CameraCapabilities.BracketMode.MANUAL_EXPOSURE -> {
                val range = caps.exposureTimeRangeNs!!
                val mid = base.first.coerceIn(range.first, range.last)
                val dark = (mid / 4).coerceAtLeast(range.first)
                val bright = (mid * 4).coerceAtMost(range.last)
                val shots = listOf("-2EV" to dark, "0EV" to mid, "+2EV" to bright).map { (nm, t) ->
                    nm to capture("exp $nm", settle = 3) {
                        it.set(CONTROL_AE_MODE, CONTROL_AE_MODE_OFF)
                        it.set(CONTROL_AWB_LOCK, true)
                        it.set(SENSOR_EXPOSURE_TIME, t)
                        it.set(SENSOR_SENSITIVITY, base.second)
                    }
                }
                if (shots.any { it.second == null }) { line("  INCONCLUSIVE — capture failed"); line(); return }
                shots.forEach { (nm, r) ->
                    val got = r!!.second.get(CaptureResult.SENSOR_EXPOSURE_TIME)
                    line("    $nm requested=${"%.2f".format(
                        (if (nm == "-2EV") dark else if (nm == "+2EV") bright else mid) / 1e6)} ms " +
                        "reported=${"%.2f".format((got ?: 0) / 1e6)} ms  ${r.first}")
                }
                val lumas = shots.map { it.second!!.first.meanLuma }
                val spread = lumas.max() - lumas.min()
                // the HAL reporting different exposures is not enough; the pixels must differ
                verdict("per-request exposure", spread > 10.0,
                    "mean luma spread across bracket = ${"%.1f".format(spread)}")
            }

            CameraCapabilities.BracketMode.AE_COMPENSATION -> {
                val steps = (caps.aeCompensationEvSpan / caps.aeCompensationStepEv).toInt()
                val shots = listOf("-" to -steps, "0" to 0, "+" to steps).map { (nm, v) ->
                    nm to capture("ae $nm", settle = 4) {
                        it.set(CONTROL_AE_MODE, CONTROL_AE_MODE_ON)
                        it.set(CONTROL_AE_EXPOSURE_COMPENSATION, v)
                    }
                }
                if (shots.any { it.second == null }) { line("  INCONCLUSIVE — capture failed"); line(); return }
                shots.forEach { (nm, r) -> line("    EV$nm ${r!!.first}") }
                val lumas = shots.map { it.second!!.first.meanLuma }
                verdict("AE compensation", lumas.max() - lumas.min() > 10.0,
                    "mean luma spread = ${"%.1f".format(lumas.max() - lumas.min())}")
            }
        }
    }
}
