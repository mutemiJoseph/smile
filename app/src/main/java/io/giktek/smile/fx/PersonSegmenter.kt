package io.giktek.smile.fx

import android.content.Context
import android.graphics.Bitmap
import android.os.SystemClock
import android.util.Log
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.framework.image.ByteBufferExtractor
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.core.Delegate
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.imagesegmenter.ImageSegmenter
import java.nio.ByteOrder

/**
 * Person segmentation for the Portrait blur: a soft mask, 1 on the subject and 0 on
 * the background, used to keep the subject sharp while the background is blurred.
 *
 * MediaPipe's selfie_segmenter, on device - no network, no key, 250 KB. Runs on the
 * CPU by default (the GPU delegate is unreliable on these Mali drivers, exactly as the
 * hand tracker found). One frame in flight at a time; the GL side eases toward each
 * new mask so the blur never pops.
 */
class PersonSegmenter(context: Context) {

    /** The latest mask as an alpha byte array plus its dimensions. */
    class Mask(val data: ByteArray, val width: Int, val height: Int, val timeMs: Long)

    @Volatile var latest: Mask? = null; private set
    @Volatile var rate = 0f; private set
    @Volatile var delegate = "-"; private set
    @Volatile private var inFlight = false
    private var lastTs = 0L
    private val rateWindow = ArrayDeque<Long>()
    private var segmenter: ImageSegmenter? = null

    init {
        for (d in listOf(Delegate.CPU, Delegate.GPU)) {
            segmenter = runCatching { create(context, d) }
                .onFailure { Log.w(TAG, "segmenter on $d failed", it) }.getOrNull()
            if (segmenter != null) { delegate = d.name; break }
        }
    }

    private fun create(context: Context, d: Delegate): ImageSegmenter {
        val options = ImageSegmenter.ImageSegmenterOptions.builder()
            .setBaseOptions(BaseOptions.builder()
                .setModelAssetPath("models/selfie_segmenter.tflite")
                .setDelegate(d).build())
            .setRunningMode(RunningMode.LIVE_STREAM)
            .setOutputCategoryMask(false)
            .setOutputConfidenceMasks(true)
            .setResultListener { result, _ ->
                inFlight = false
                val now = SystemClock.uptimeMillis()
                rateWindow.addLast(now)
                while (rateWindow.isNotEmpty() && now - rateWindow.first() > 2000) rateWindow.removeFirst()
                rate = rateWindow.size / 2f
                val masks = result.confidenceMasks().orElse(null) ?: return@setResultListener
                if (masks.isEmpty()) return@setResultListener
                val m = masks[0]
                val fb = runCatching { ByteBufferExtractor.extract(m) }.getOrNull() ?: return@setResultListener
                val n = m.width * m.height
                // The confidence mask is float32, [0,1]; store as bytes for the GL upload.
                val bytes = ByteArray(n)
                val floats = fb.duplicate().order(ByteOrder.nativeOrder()).asFloatBuffer()
                for (i in 0 until n) bytes[i] = (floats.get(i).coerceIn(0f, 1f) * 255f).toInt().toByte()
                latest = Mask(bytes, m.width, m.height, now)
            }
            .setErrorListener { e -> Log.w(TAG, "segmentation error", e); inFlight = false }
            .build()
        return ImageSegmenter.createFromOptions(context, options)
    }

    val available get() = segmenter != null
    val busy get() = inFlight

    fun submit(frame: Bitmap): Boolean {
        val seg = segmenter ?: return false
        if (inFlight) return false
        inFlight = true
        val ts = SystemClock.uptimeMillis().coerceAtLeast(lastTs + 1)
        lastTs = ts
        return runCatching { seg.segmentAsync(BitmapImageBuilder(frame).build(), ts); true }
            .getOrElse { inFlight = false; false }
    }

    fun close() { runCatching { segmenter?.close() }; segmenter = null }

    private companion object { const val TAG = "smile-seg" }
}
