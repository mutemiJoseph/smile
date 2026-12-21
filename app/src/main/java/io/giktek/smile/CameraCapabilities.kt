package io.giktek.smile

import android.content.Context
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraCharacteristics.*
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata.*
import android.util.Size

/**
 * What a given camera can actually be asked to do.
 *
 * Nothing in this app may branch on device model, manufacturer or SDK level to
 * decide image-pipeline behaviour. The Tecno KM5 used during development reports
 * `FULL` with manual sensor, RAW and a 101-point hardware tone curve, but that is
 * one data point and an unusually good one; plenty of target hardware reports
 * `LIMITED` or `LEGACY` and supports none of it.
 *
 * Every capability therefore has a fallback chain ending in something that works
 * on a `LEGACY` device, because the GPU shader path needs nothing but a preview
 * stream.
 */
data class CameraCapabilities(
    val cameraId: String,
    val facing: Int?,
    val hardwareLevel: Int?,
    val capabilities: Set<Int>,
    val aeCompensationRange: IntRange,
    val aeCompensationStepEv: Double,
    val exposureTimeRangeNs: LongRange?,
    val sensitivityRange: IntRange?,
    val syncMaxLatency: Int?,
    val noiseReductionModes: Set<Int>,
    val edgeModes: Set<Int>,
    val tonemapModes: Set<Int>,
    val tonemapMaxCurvePoints: Int,
    val pixelArray: Size?,
    val maxYuv: Size?,
    val maxJpeg: Size?,
    val maxRaw: Size?,
    /**
     * 35 mm-equivalent focal length of the native (1x) field of view, from the lens
     * focal length and the sensor's physical diagonal. Null when the HAL omits either,
     * which budget HALs sometimes do; the zoom dial then shows ratios alone.
     */
    val equivFocalMm: Int? = null,
    /** Active array width, to turn a crop region into a zoom ratio on pre-30 HALs. */
    val activeArrayWidth: Int? = null,
    /** Closest focus in diopters; 0 means fixed focus (no manual focus possible). */
    val minFocusDiopters: Float = 0f,
) {
    /** Ordered worst-to-best so comparisons read naturally. */
    enum class Tier { LEGACY, LIMITED, FULL, LEVEL_3 }

    val tier: Tier = when (hardwareLevel) {
        INFO_SUPPORTED_HARDWARE_LEVEL_3       -> Tier.LEVEL_3
        INFO_SUPPORTED_HARDWARE_LEVEL_FULL    -> Tier.FULL
        INFO_SUPPORTED_HARDWARE_LEVEL_LIMITED -> Tier.LIMITED
        else                                  -> Tier.LEGACY   // incl. EXTERNAL and null
    }

    val hasManualSensor        get() = REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR in capabilities
    val hasManualPostProcess   get() = REQUEST_AVAILABLE_CAPABILITIES_MANUAL_POST_PROCESSING in capabilities
    val hasRaw                 get() = REQUEST_AVAILABLE_CAPABILITIES_RAW in capabilities
    val hasBurst               get() = REQUEST_AVAILABLE_CAPABILITIES_BURST_CAPTURE in capabilities
    val hasPerFrameControl     get() = syncMaxLatency == SYNC_MAX_LATENCY_PER_FRAME_CONTROL

    /** Can we switch off the vendor's sharpening and noise reduction at the HAL? */
    val canDisableVendorEdge   get() = EDGE_MODE_OFF in edgeModes
    val canDisableVendorNr     get() = NOISE_REDUCTION_MODE_OFF in noiseReductionModes ||
                                       NOISE_REDUCTION_MODE_MINIMAL in noiseReductionModes

    /** Can the global tone curve run in the ISP instead of costing GPU budget? */
    val canUseHardwareToneCurve get() =
        hasManualPostProcess && TONEMAP_MODE_CONTRAST_CURVE in tonemapModes && tonemapMaxCurvePoints >= 16

    /** How this device should bracket, best mechanism first. */
    enum class BracketMode { MANUAL_EXPOSURE, AE_COMPENSATION, NONE }

    val bracketMode: BracketMode get() = when {
        hasManualSensor && hasBurst && exposureTimeRangeNs != null -> BracketMode.MANUAL_EXPOSURE
        aeCompensationRange.last > 0 && aeCompensationStepEv > 0.0 -> BracketMode.AE_COMPENSATION
        else                                                      -> BracketMode.NONE
    }

    /** Widest symmetric EV swing available through AE compensation. */
    val aeCompensationEvSpan: Double
        get() = minOf(-aeCompensationRange.first, aeCompensationRange.last) * aeCompensationStepEv

    fun summary() = buildString {
        appendLine("camera $cameraId  tier=$tier")
        appendLine("  disable vendor edge/NR : ${canDisableVendorEdge} / ${canDisableVendorNr}")
        appendLine("  hardware tone curve    : $canUseHardwareToneCurve ($tonemapMaxCurvePoints pts)")
        appendLine("  bracket mode           : $bracketMode (AE span ±${"%.1f".format(aeCompensationEvSpan)} EV)")
        appendLine("  per-frame control      : $hasPerFrameControl")
        appendLine("  raw                    : $hasRaw")
    }

    companion object {
        private fun <T : Comparable<T>> android.util.Range<T>?.orNullRange() = this

        fun probe(context: Context, cameraId: String): CameraCapabilities {
            val mgr = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
            val c: CameraCharacteristics = mgr.getCameraCharacteristics(cameraId)
            val map = c.get(SCALER_STREAM_CONFIGURATION_MAP)
            fun maxOf(fmt: Int): Size? = runCatching { map?.getOutputSizes(fmt) }.getOrNull()
                ?.maxByOrNull { it.width.toLong() * it.height }

            val aeRange = c.get(CONTROL_AE_COMPENSATION_RANGE)
            val expRange = c.get(SENSOR_INFO_EXPOSURE_TIME_RANGE)
            val isoRange = c.get(SENSOR_INFO_SENSITIVITY_RANGE)

            return CameraCapabilities(
                cameraId             = cameraId,
                facing               = c.get(LENS_FACING),
                hardwareLevel        = c.get(INFO_SUPPORTED_HARDWARE_LEVEL),
                capabilities         = c.get(REQUEST_AVAILABLE_CAPABILITIES)?.toSet() ?: emptySet(),
                aeCompensationRange  = (aeRange?.lower ?: 0)..(aeRange?.upper ?: 0),
                aeCompensationStepEv = c.get(CONTROL_AE_COMPENSATION_STEP)?.toDouble() ?: 0.0,
                exposureTimeRangeNs  = expRange?.let { it.lower..it.upper },
                sensitivityRange     = isoRange?.let { it.lower..it.upper },
                syncMaxLatency       = c.get(SYNC_MAX_LATENCY),
                noiseReductionModes  = c.get(NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES)?.toSet() ?: emptySet(),
                edgeModes            = c.get(EDGE_AVAILABLE_EDGE_MODES)?.toSet() ?: emptySet(),
                tonemapModes         = c.get(TONEMAP_AVAILABLE_TONE_MAP_MODES)?.toSet() ?: emptySet(),
                tonemapMaxCurvePoints= c.get(TONEMAP_MAX_CURVE_POINTS) ?: 0,
                pixelArray           = c.get(SENSOR_INFO_PIXEL_ARRAY_SIZE),
                maxYuv               = maxOf(ImageFormat.YUV_420_888),
                maxJpeg              = maxOf(ImageFormat.JPEG),
                maxRaw               = maxOf(ImageFormat.RAW_SENSOR),
                equivFocalMm         = equivalentFocal(c),
                activeArrayWidth     = c.get(SENSOR_INFO_ACTIVE_ARRAY_SIZE)?.width(),
                minFocusDiopters     = c.get(LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f,
            )
        }

        private fun equivalentFocal(c: CameraCharacteristics): Int? {
            val f = c.get(LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull() ?: return null
            val phys = c.get(SENSOR_INFO_PHYSICAL_SIZE) ?: return null
            val diag = kotlin.math.hypot(phys.width.toDouble(), phys.height.toDouble())
            if (f <= 0f || diag <= 0.0) return null
            // 43.27 mm is the diagonal of a 36x24 mm frame.
            return Math.round(f * 43.27 / diag).toInt().takeIf { it in 8..200 }
        }

        /** First camera with the given facing, or null. */
        fun cameraId(context: Context, facing: Int): String? {
            val mgr = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
            return runCatching {
                mgr.cameraIdList.firstOrNull {
                    mgr.getCameraCharacteristics(it).get(LENS_FACING) == facing
                }
            }.getOrNull()
        }

        fun backCameraId(context: Context): String? {
            val mgr = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
            return runCatching {
                mgr.cameraIdList.firstOrNull {
                    mgr.getCameraCharacteristics(it).get(LENS_FACING) == LENS_FACING_BACK
                } ?: mgr.cameraIdList.firstOrNull()
            }.getOrNull()
        }
    }
}
