package io.giktek.smile

import android.content.Context
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraCharacteristics.*
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata.*
import android.hardware.camera2.params.StreamConfigurationMap
import android.os.Build
import android.util.Size

/**
 * Dumps the Camera2 capability surface of this device.
 *
 * No public dataset exists for what Transsion / Vivo-Y / Redmi budget devices
 * actually expose, so every architectural gate in this project (bracketing,
 * manual post-processing, RAW, full-res capture) is decided by what this returns
 * on real hardware rather than by assumption.
 */
object CameraProbe {

    private val HW_LEVEL = mapOf(
        INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY   to "LEGACY",
        INFO_SUPPORTED_HARDWARE_LEVEL_LIMITED  to "LIMITED",
        INFO_SUPPORTED_HARDWARE_LEVEL_FULL     to "FULL",
        INFO_SUPPORTED_HARDWARE_LEVEL_3        to "LEVEL_3",
        INFO_SUPPORTED_HARDWARE_LEVEL_EXTERNAL to "EXTERNAL",
    )

    private val CAPABILITY = mapOf(
        REQUEST_AVAILABLE_CAPABILITIES_BACKWARD_COMPATIBLE        to "BACKWARD_COMPATIBLE",
        REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR              to "MANUAL_SENSOR",
        REQUEST_AVAILABLE_CAPABILITIES_MANUAL_POST_PROCESSING     to "MANUAL_POST_PROCESSING",
        REQUEST_AVAILABLE_CAPABILITIES_RAW                        to "RAW",
        REQUEST_AVAILABLE_CAPABILITIES_PRIVATE_REPROCESSING       to "PRIVATE_REPROCESSING",
        REQUEST_AVAILABLE_CAPABILITIES_READ_SENSOR_SETTINGS       to "READ_SENSOR_SETTINGS",
        REQUEST_AVAILABLE_CAPABILITIES_BURST_CAPTURE              to "BURST_CAPTURE",
        REQUEST_AVAILABLE_CAPABILITIES_YUV_REPROCESSING           to "YUV_REPROCESSING",
        REQUEST_AVAILABLE_CAPABILITIES_DEPTH_OUTPUT               to "DEPTH_OUTPUT",
        REQUEST_AVAILABLE_CAPABILITIES_CONSTRAINED_HIGH_SPEED_VIDEO to "CONSTRAINED_HIGH_SPEED_VIDEO",
        REQUEST_AVAILABLE_CAPABILITIES_MOTION_TRACKING            to "MOTION_TRACKING",
        REQUEST_AVAILABLE_CAPABILITIES_LOGICAL_MULTI_CAMERA       to "LOGICAL_MULTI_CAMERA",
        REQUEST_AVAILABLE_CAPABILITIES_MONOCHROME                 to "MONOCHROME",
        REQUEST_AVAILABLE_CAPABILITIES_SECURE_IMAGE_DATA          to "SECURE_IMAGE_DATA",
    )

    private val NR_MODE   = mapOf(NOISE_REDUCTION_MODE_OFF to "OFF", NOISE_REDUCTION_MODE_FAST to "FAST",
        NOISE_REDUCTION_MODE_HIGH_QUALITY to "HIGH_QUALITY", NOISE_REDUCTION_MODE_MINIMAL to "MINIMAL",
        NOISE_REDUCTION_MODE_ZERO_SHUTTER_LAG to "ZERO_SHUTTER_LAG")

    private val EDGE_MODE = mapOf(EDGE_MODE_OFF to "OFF", EDGE_MODE_FAST to "FAST",
        EDGE_MODE_HIGH_QUALITY to "HIGH_QUALITY", EDGE_MODE_ZERO_SHUTTER_LAG to "ZERO_SHUTTER_LAG")

    private val TONEMAP   = mapOf(TONEMAP_MODE_CONTRAST_CURVE to "CONTRAST_CURVE", TONEMAP_MODE_FAST to "FAST",
        TONEMAP_MODE_HIGH_QUALITY to "HIGH_QUALITY", TONEMAP_MODE_GAMMA_VALUE to "GAMMA_VALUE",
        TONEMAP_MODE_PRESET_CURVE to "PRESET_CURVE")

    private val FACING    = mapOf(LENS_FACING_FRONT to "FRONT", LENS_FACING_BACK to "BACK",
        LENS_FACING_EXTERNAL to "EXTERNAL")

    private fun names(values: IntArray?, table: Map<Int, String>) =
        values?.joinToString(", ") { table[it] ?: "UNKNOWN($it)" } ?: "null"

    fun report(context: Context): String = buildString {
        appendLine("smile — Camera2 capability probe")
        appendLine("=".repeat(60))
        appendLine("device       : ${Build.MANUFACTURER} ${Build.MODEL} (${Build.DEVICE})")
        appendLine("android      : ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
        appendLine("board / soc  : ${Build.BOARD} / ${Build.HARDWARE}")
        appendLine("abis         : ${Build.SUPPORTED_ABIS.joinToString(", ")}")
        appendLine()

        val mgr = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val ids = runCatching { mgr.cameraIdList }.getOrElse {
            appendLine("!! cameraIdList failed: $it"); return@buildString
        }
        appendLine("camera ids   : ${ids.joinToString(", ")}")
        appendLine()

        for (id in ids) {
            val c = runCatching { mgr.getCameraCharacteristics(id) }.getOrElse {
                appendLine("-- camera $id: characteristics failed: $it"); continue
            }
            appendLine("-".repeat(60))
            appendLine("CAMERA $id")
            appendLine("-".repeat(60))

            val lvl = c.get(INFO_SUPPORTED_HARDWARE_LEVEL)
            appendLine("  facing                : ${FACING[c.get(LENS_FACING)] ?: "?"}")
            appendLine("  HARDWARE_LEVEL        : ${HW_LEVEL[lvl] ?: "UNKNOWN($lvl)"}   <<< the gate")
            appendLine("  capabilities          : ${names(c.get(REQUEST_AVAILABLE_CAPABILITIES), CAPABILITY)}")
            appendLine()

            appendLine("  -- manual control --")
            appendLine("  exposure time range   : ${c.get(SENSOR_INFO_EXPOSURE_TIME_RANGE)?.let {
                "${it.lower / 1_000_000.0} ms .. ${it.upper / 1_000_000.0} ms" } ?: "null (no MANUAL_SENSOR)"}")
            appendLine("  sensitivity range     : ${c.get(SENSOR_INFO_SENSITIVITY_RANGE) ?: "null"}")
            appendLine("  AE compensation range : ${c.get(CONTROL_AE_COMPENSATION_RANGE) ?: "null"}")
            val step = c.get(CONTROL_AE_COMPENSATION_STEP)
            appendLine("  AE compensation step  : ${step?.let { "$it  (= ${it.toDouble()} EV)" } ?: "null"}")
            c.get(CONTROL_AE_COMPENSATION_RANGE)?.let { r ->
                step?.let { s -> appendLine("  => bracketing span    : ${r.lower * s.toDouble()} .. ${r.upper * s.toDouble()} EV") }
            }
            appendLine("  SYNC_MAX_LATENCY      : ${c.get(SYNC_MAX_LATENCY)?.let {
                when (it) {
                    SYNC_MAX_LATENCY_PER_FRAME_CONTROL -> "PER_FRAME_CONTROL (best)"
                    SYNC_MAX_LATENCY_UNKNOWN -> "UNKNOWN (cannot match results to requests)"
                    else -> "$it frames"
                } } ?: "null"}")
            appendLine()

            appendLine("  -- post-processing control --")
            appendLine("  noise reduction modes : ${names(c.get(NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES), NR_MODE)}")
            appendLine("  edge modes            : ${names(c.get(EDGE_AVAILABLE_EDGE_MODES), EDGE_MODE)}")
            appendLine("  tonemap modes         : ${names(c.get(TONEMAP_AVAILABLE_TONE_MAP_MODES), TONEMAP)}")
            appendLine("  max tonemap curve pts : ${c.get(TONEMAP_MAX_CURVE_POINTS) ?: "null"}")
            appendLine()

            appendLine("  -- zoom --")
            appendLine("  max digital zoom      : ${c.get(SCALER_AVAILABLE_MAX_DIGITAL_ZOOM) ?: "null"}")
            appendLine("  zoom ratio range      : ${
                if (android.os.Build.VERSION.SDK_INT >= 30)
                    c.get(CONTROL_ZOOM_RATIO_RANGE)?.toString() ?: "null"
                else "needs API 30+"}")
            appendLine()

            appendLine("  -- resolution --")
            val pixelArray = c.get(SENSOR_INFO_PIXEL_ARRAY_SIZE)
            appendLine("  sensor pixel array    : ${pixelArray ?: "null"}" +
                (pixelArray?.let { " (${"%.1f".format(it.width * it.height / 1e6)} MP)" } ?: ""))
            val map: StreamConfigurationMap? = c.get(SCALER_STREAM_CONFIGURATION_MAP)
            if (map == null) appendLine("  stream config map     : null")
            else {
                fun sizes(fmt: Int, label: String) {
                    val s: Array<Size>? = runCatching { map.getOutputSizes(fmt) }.getOrNull()
                    val max = s?.maxByOrNull { it.width.toLong() * it.height }
                    appendLine("  max $label".padEnd(24) + ": ${max ?: "unsupported"}" +
                        (max?.let { " (${"%.1f".format(it.width * it.height / 1e6)} MP)  [${s.size} sizes]" } ?: ""))
                }
                sizes(ImageFormat.JPEG, "JPEG")
                sizes(ImageFormat.YUV_420_888, "YUV_420_888")
                sizes(ImageFormat.PRIVATE, "PRIVATE")
                sizes(ImageFormat.RAW_SENSOR, "RAW_SENSOR")
                pixelArray?.let { pa ->
                    val maxJpeg = runCatching { map.getOutputSizes(ImageFormat.JPEG) }.getOrNull()
                        ?.maxByOrNull { it.width.toLong() * it.height }
                    if (maxJpeg != null) {
                        val ratio = (maxJpeg.width.toDouble() * maxJpeg.height) / (pa.width.toDouble() * pa.height)
                        appendLine("  => JPEG vs pixel array: ${"%.2f".format(ratio)}x " +
                            if (ratio < 0.9) "(BINNED - no full-res path)" else "(full-res available)")
                    }
                }
            }
            appendLine()
        }

        appendLine("=".repeat(60))
        appendLine("Decoded for the plan:")
        val back = ids.firstOrNull {
            runCatching { mgr.getCameraCharacteristics(it).get(LENS_FACING) == LENS_FACING_BACK }.getOrDefault(false)
        }
        if (back == null) appendLine("  no back camera found") else {
            val c = mgr.getCameraCharacteristics(back)
            val caps = c.get(REQUEST_AVAILABLE_CAPABILITIES)?.toSet() ?: emptySet()
            val lvl = c.get(INFO_SUPPORTED_HARDWARE_LEVEL)
            val legacy = lvl == INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY
            fun yn(b: Boolean) = if (b) "YES" else "no"
            appendLine("  GPU shader pipeline   : YES (always available)")
            appendLine("  AE-comp bracketing    : ${yn(!legacy && (c.get(CONTROL_AE_COMPENSATION_RANGE)?.upper ?: 0) > 0)}")
            appendLine("  manual sensor control : ${yn(REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR in caps)}")
            appendLine("  manual post-process   : ${yn(REQUEST_AVAILABLE_CAPABILITIES_MANUAL_POST_PROCESSING in caps)}")
            appendLine("  RAW / DNG             : ${yn(REQUEST_AVAILABLE_CAPABILITIES_RAW in caps)}")
            appendLine("  burst capture         : ${yn(REQUEST_AVAILABLE_CAPABILITIES_BURST_CAPTURE in caps)}")
        }
    }
}
