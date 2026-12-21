package io.giktek.smile.fx

import android.content.Context
import android.graphics.Bitmap
import android.os.SystemClock
import android.util.Log
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.core.Delegate
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.handlandmarker.HandLandmarker
import com.google.mediapipe.tasks.vision.handlandmarker.HandLandmarkerResult
import kotlin.math.sqrt

/**
 * Live hand tracking with Google MediaPipe, entirely on device - no network, no key.
 *
 * Frames come from the GL pipeline (see GlPassthroughProcessor), already upright and
 * framed exactly as the viewfinder shows them, so a landmark's coordinates ARE screen
 * coordinates; there is no rotation or mirroring to reconcile.
 *
 * Only one frame is in flight at a time. LIVE_STREAM mode would otherwise queue
 * frames faster than a Helio G85 can process them and the tracking would lag ever
 * further behind the hand.
 */
class HandTracker(context: Context) {

    /** One detected hand, in upright frame coordinates (0..1, y DOWN). */
    class Hand(
        /** All 21 landmarks as x0,y0,x1,y1... */
        val points: FloatArray,
        /** Palm normal in 3D (x right, y down, z away), or null if world landmarks were missing. */
        val normal: FloatArray?,
        val timeMs: Long,
    )

    @Volatile var latest: Hand? = null; private set
    /** Detections per second, measured. The whole feature lives or dies on this. */
    @Volatile var rate = 0f; private set
    @Volatile var delegate = "-"; private set
    @Volatile private var inFlight = false
    @Volatile private var submittedAt = 0L
    @Volatile private var lastSubmit = 0L
    private var lastTs = 0L
    private val rateWindow = ArrayDeque<Long>()
    private var landmarker: HandLandmarker? = null

    init {
        // GPU first. Measured on the KM5 with the flame running: GPU 13 Hz at 20 fps, CPU
        // 4 Hz at 25 fps. XNNPACK spreads across all eight cores and runs at the pace of
        // the slowest little core, and a 4 Hz hand is not a hand the fire can follow.
        for (d in listOf(Delegate.GPU, Delegate.CPU)) {
            landmarker = runCatching { create(context, d) }
                .onFailure { Log.w(TAG, "hand landmarker on $d failed", it) }.getOrNull()
            if (landmarker != null) { delegate = d.name; break }
        }
    }

    private fun create(context: Context, d: Delegate): HandLandmarker {
        val options = HandLandmarker.HandLandmarkerOptions.builder()
            .setBaseOptions(BaseOptions.builder()
                .setModelAssetPath("models/hand_landmarker.task")
                .setDelegate(d).build())
            .setRunningMode(RunningMode.LIVE_STREAM)
            .setNumHands(1)
            .setMinHandDetectionConfidence(0.5f)
            .setMinHandPresenceConfidence(0.5f)
            .setMinTrackingConfidence(0.5f)
            .setResultListener { result, _ -> onResult(result) }
            .setErrorListener { e -> Log.w(TAG, "hand tracking error", e); inFlight = false }
            .build()
        return HandLandmarker.createFromOptions(context, options)
    }

    val available get() = landmarker != null
    /**
     * Whether to skip this frame. Paced to ~11 Hz: prediction carries the hand between
     * detections, and each one costs the same GPU that draws the viewfinder.
     */
    val busy get() = inFlight || SystemClock.uptimeMillis() - lastSubmit < 85

    /** Offers a frame; returns false (and the caller keeps ownership) if one is in flight. */
    fun submit(frame: Bitmap): Boolean {
        val lm = landmarker ?: return false
        if (inFlight) return false
        inFlight = true
        lastSubmit = SystemClock.uptimeMillis()
        // Timestamps must strictly increase in LIVE_STREAM mode.
        val ts = SystemClock.uptimeMillis().coerceAtLeast(lastTs + 1)
        lastTs = ts
        submittedAt = ts
        return runCatching { lm.detectAsync(BitmapImageBuilder(frame).build(), ts); true }
            .getOrElse { inFlight = false; false }
    }

    private fun onResult(r: HandLandmarkerResult) {
        inFlight = false
        val now = SystemClock.uptimeMillis()
        rateWindow.addLast(now)
        while (rateWindow.isNotEmpty() && now - rateWindow.first() > 2000) rateWindow.removeFirst()
        rate = rateWindow.size / 2f

        val pts = r.landmarks().firstOrNull() ?: return
        if (pts.size < 21) return
        val out = FloatArray(42)
        for (i in 0 until 21) { out[i * 2] = pts[i].x(); out[i * 2 + 1] = pts[i].y() }
        // Stamped with when the frame was taken: prediction must cover the inference time too.
        latest = Hand(out, palmNormal(r), submittedAt)
    }

    /** Wrist->index knuckle x wrist->pinky knuckle, flipped by handedness to point out of the palm. */
    private fun palmNormal(r: HandLandmarkerResult): FloatArray? {
        val w = r.worldLandmarks().firstOrNull() ?: return null
        if (w.size < 21) return null
        val ax = w[5].x() - w[0].x(); val ay = w[5].y() - w[0].y(); val az = w[5].z() - w[0].z()
        val bx = w[17].x() - w[0].x(); val by = w[17].y() - w[0].y(); val bz = w[17].z() - w[0].z()
        var nx = ay * bz - az * by; var ny = az * bx - ax * bz; var nz = ax * by - ay * bx
        val l = sqrt(nx * nx + ny * ny + nz * nz).takeIf { it > 1e-6f } ?: return null
        val left = r.handednesses().firstOrNull()?.firstOrNull()?.categoryName() == "Left"
        val s = if (left) -1f / l else 1f / l
        nx *= s; ny *= s; nz *= s
        return floatArrayOf(nx, ny, nz)
    }

    fun close() { runCatching { landmarker?.close() }; landmarker = null }

    private companion object { const val TAG = "smile-hand" }
}
