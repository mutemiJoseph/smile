package io.giktek.smile

import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import androidx.camera.camera2.interop.Camera2CameraControl
import androidx.camera.camera2.interop.CaptureRequestOptions
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.Camera
import java.util.concurrent.Executor

/**
 * The one owner of runtime Camera2 request overrides.
 *
 * `Camera2CameraControl.setCaptureRequestOptions` REPLACES the whole option set on
 * every call. With vendor-NR switching, Pro manual exposure, white balance and
 * focus each calling it independently, every call silently undid the others - set
 * ISO 400, the next ISO-driven NR change reverted to auto exposure. Everything goes
 * through this map instead, and the full set is pushed each time.
 */
@OptIn(ExperimentalCamera2Interop::class)
class RequestOptions {
    private val opts = LinkedHashMap<CaptureRequest.Key<*>, Any>()
    private var control: Camera2CameraControl? = null
    private var executor: Executor? = null

    fun attach(cam: Camera, ex: Executor) {
        control = Camera2CameraControl.from(cam.cameraControl)
        executor = ex
        push()
    }

    @Synchronized
    fun <T : Any> set(key: CaptureRequest.Key<T>, value: T?) {
        if (value == null) opts.remove(key) else opts[key] = value
    }

    @Synchronized
    fun push() {
        val b = CaptureRequestOptions.Builder()
        @Suppress("UNCHECKED_CAST")
        opts.forEach { (k, v) -> b.setCaptureRequestOption(k as CaptureRequest.Key<Any>, v) }
        val built = b.build()
        executor?.execute { runCatching { control?.setCaptureRequestOptions(built) } }
    }
}

/** Manual controls for Pro mode. Null fields mean "auto". */
data class ProSettings(
    val iso: Int? = null,
    val shutterNs: Long? = null,
    val whiteBalance: Int = CameraMetadata.CONTROL_AWB_MODE_AUTO,
    /** 0 = infinity, 1 = closest focus; null = autofocus. */
    val focus: Float? = null,
    /** Portrait background blur, 0 = off, 1 = strongest. The lens stays on autofocus. */
    val portrait: Float = 0f,
) {
    val manualExposure get() = iso != null && shutterNs != null

    fun applyTo(o: RequestOptions, minFocusDiopters: Float) {
        if (manualExposure) {
            o.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF)
            o.set(CaptureRequest.SENSOR_SENSITIVITY, iso)
            o.set(CaptureRequest.SENSOR_EXPOSURE_TIME, shutterNs)
        } else {
            o.set(CaptureRequest.CONTROL_AE_MODE, null)
            o.set(CaptureRequest.SENSOR_SENSITIVITY, null)
            o.set(CaptureRequest.SENSOR_EXPOSURE_TIME, null)
        }
        o.set(CaptureRequest.CONTROL_AWB_MODE,
            if (whiteBalance == CameraMetadata.CONTROL_AWB_MODE_AUTO) null else whiteBalance)
        if (focus != null && minFocusDiopters > 0f) {
            o.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_OFF)
            o.set(CaptureRequest.LENS_FOCUS_DISTANCE, focus * minFocusDiopters)
        } else {
            o.set(CaptureRequest.CONTROL_AF_MODE, null)
            o.set(CaptureRequest.LENS_FOCUS_DISTANCE, null)
        }
    }

    fun clear(o: RequestOptions) = ProSettings().applyTo(o, 0f)
}
