package io.giktek.smile

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.util.Log
import androidx.camera.camera2.interop.Camera2CameraControl
import androidx.camera.camera2.interop.CaptureRequestOptions
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.Camera
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.Executor
import kotlin.coroutines.resume
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.roundToLong

/**
 * Captures an exposure bracket for fusion.
 *
 * The device must report MANUAL_SENSOR *and* be observed to honour per-request
 * exposure — advertised support is not enough, as this HAL already demonstrated by
 * advertising EDGE_MODE and ignoring it. HalVerifier checks the real behaviour.
 *
 * No frame alignment is performed, so the burst is gated on the device being still.
 * Unaligned fusion of a handheld burst produces ghosting that is far worse than the
 * single frame it replaced, and alignment is a much larger piece of work.
 */
@OptIn(ExperimentalCamera2Interop::class)
class BracketCapture(
    private val context: Context,
    private val camera: Camera,
    private val imageCapture: ImageCapture,
    private val executor: Executor,
) {
    data class Result(
        val frames: List<Bitmap>,
        val rotationDegrees: Int,
        val exposuresMs: List<Double>,
        val skipped: String? = null,
    )

    /**
     * Motion gate, rad/s. Peak alone is a bad discriminator: handheld tremor runs
     * ~0.05-0.3 rad/s and a single notification buzz spikes far above that, so a
     * tight peak threshold rejects perfectly usable bursts. RMS over the burst
     * characterises sustained movement; the peak limit only catches gross motion.
     */
    private val rmsLimit = 0.9f
    private val peakLimit = 3.0f

    private var peakMotion = 0f
    private var sumSq = 0.0
    private var samples = 0
    private val sensors = context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
    private val gyro = sensors?.getDefaultSensor(Sensor.TYPE_GYROSCOPE)
    private val motionListener = object : SensorEventListener {
        override fun onSensorChanged(e: SensorEvent) {
            val m = hypot(hypot(e.values[0], e.values[1]), e.values[2])
            if (m > peakMotion) peakMotion = m
            sumSq += (m * m).toDouble(); samples++
        }
        override fun onAccuracyChanged(s: Sensor?, a: Int) {}
    }

    private suspend fun applyOptions(builder: CaptureRequestOptions.Builder): Boolean =
        suspendCancellableCoroutine { cont ->
            val f = Camera2CameraControl.from(camera.cameraControl)
                .setCaptureRequestOptions(builder.build())
            f.addListener({ cont.resume(runCatching { f.get(); true }.getOrDefault(false)) }, executor)
        }

    private suspend fun takeOne(): Pair<Bitmap, Int>? = suspendCancellableCoroutine { cont ->
        imageCapture.takePicture(executor, object : ImageCapture.OnImageCapturedCallback() {
            override fun onCaptureSuccess(image: ImageProxy) {
                val rot = image.imageInfo.rotationDegrees
                val bytes = image.planes[0].buffer.let { b -> ByteArray(b.remaining()).also { b.get(it) } }
                image.close()
                val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                if (cont.isActive) cont.resume(if (bmp == null) null else bmp to rot)
            }
            override fun onError(e: ImageCaptureException) {
                Log.w(TAG, "bracket frame failed", e)
                if (cont.isActive) cont.resume(null)
            }
        })
    }

    /**
     * @param baseExposureNs the exposure auto-exposure last chose, from preview metadata
     * @param evSteps stops relative to that; the fusion expects three
     */
    suspend fun capture(
        baseExposureNs: Long,
        baseIso: Int,
        exposureRange: LongRange,
        /**
         * Deliberately asymmetric, and this was measured rather than assumed.
         *
         * A symmetric +/-1.5 EV bracket recovered **1.5 levels out of 255** from
         * genuinely blown pixels - nothing. A pixel saturated at the base exposure is
         * still saturated 1.5 stops down unless it was barely over; real blown
         * highlights sit 3-5 stops over. The "recovery" frame had nothing to recover.
         *
         * Highlights therefore need deep underexposure (-3 EV buys ~3 stops of
         * headroom), while shadows need far less help because the base exposure
         * already contains them, just noisily. This is the HDR+ asymmetry: underexpose
         * hard for headroom, then lift.
         */
        evSteps: List<Float> = listOf(-3f, 0f, 1.2f),
    ): Result {
        peakMotion = 0f; sumSq = 0.0; samples = 0
        gyro?.let { sensors?.registerListener(motionListener, it, SensorManager.SENSOR_DELAY_GAME) }
        val frames = ArrayList<Bitmap>(evSteps.size)
        val actual = ArrayList<Double>(evSteps.size)
        var rotation = 0
        try {
            for (ev in evSteps) {
                val want = (baseExposureNs * Math.pow(2.0, ev.toDouble())).roundToLong()
                val t = want.coerceIn(exposureRange.first, exposureRange.last)
                val ok = applyOptions(
                    CaptureRequestOptions.Builder()
                        .setCaptureRequestOption(CaptureRequest.CONTROL_AE_MODE,
                            CameraMetadata.CONTROL_AE_MODE_OFF)
                        .setCaptureRequestOption(CaptureRequest.SENSOR_EXPOSURE_TIME, t)
                        .setCaptureRequestOption(CaptureRequest.SENSOR_SENSITIVITY, baseIso)
                        // Lock focus for the whole bracket. Letting each capture run
                        // its own AF cycle makes the lens refocus between frames, and
                        // focus breathing changes the effective field of view - which
                        // shows up as a scale mismatch that unaligned fusion cannot
                        // absorb. The gyro gate is blind to it, since it is not rotation.
                        .setCaptureRequestOption(CaptureRequest.CONTROL_AF_MODE,
                            CameraMetadata.CONTROL_AF_MODE_OFF)
                        .setCaptureRequestOption(CaptureRequest.CONTROL_AF_TRIGGER,
                            CameraMetadata.CONTROL_AF_TRIGGER_IDLE)
                        .setCaptureRequestOption(CaptureRequest.CONTROL_AWB_LOCK, true)
                )
                if (!ok) return Result(emptyList(), 0, actual, "manual exposure rejected")
                // Let the HAL actually apply the request before the shutter.
                // Shorter settle: every millisecond between frames is a millisecond
                // for the scene or the device to move, and there is no alignment yet.
                withTimeoutOrNull(300) { kotlinx.coroutines.delay(110) }
                val shot = takeOne() ?: return Result(emptyList(), 0, actual, "capture failed")
                frames += shot.first
                rotation = shot.second
                actual += t / 1e6
                val rms = if (samples > 0) Math.sqrt(sumSq / samples).toFloat() else 0f
                if (rms > rmsLimit || peakMotion > peakLimit) {
                    return Result(emptyList(), rotation, actual,
                        "moved: rms %.2f peak %.2f rad/s".format(rms, peakMotion))
                }
            }
        } finally {
            gyro?.let { sensors?.unregisterListener(motionListener) }
            // Hand exposure back to auto.
            applyOptions(
                CaptureRequestOptions.Builder()
                    .setCaptureRequestOption(CaptureRequest.CONTROL_AE_MODE,
                        CameraMetadata.CONTROL_AE_MODE_ON)
                    .setCaptureRequestOption(CaptureRequest.CONTROL_AF_MODE,
                        CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                    .setCaptureRequestOption(CaptureRequest.CONTROL_AWB_LOCK, false)
            )
        }

        // The HAL may clamp a requested exposure; if the bracket collapsed, fusion
        // would just average three identical frames and add nothing.
        val spread = actual.maxOrNull()!! / max(actual.minOrNull()!!, 1e-6)
        if (spread < 1.8) {
            return Result(frames, rotation, actual, "bracket collapsed (spread %.1fx)".format(spread))
        }
        val rms = if (samples > 0) Math.sqrt(sumSq / samples).toFloat() else 0f
        Log.i(TAG, "bracket ok: ${actual.joinToString()} ms, motion rms %.3f peak %.3f".format(rms, peakMotion))
        return Result(frames, rotation, actual)
    }

    private fun max(a: Double, b: Double) = if (a > b) a else b

    companion object { private const val TAG = "smile-bracket" }
}
