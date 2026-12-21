package io.giktek.smile.ui

import android.hardware.camera2.CameraMetadata
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.giktek.smile.ProSettings
import kotlin.math.abs
import kotlin.math.log2
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.roundToLong

enum class ProParam(val label: String) { EV("EV"), ISO("ISO"), SHUTTER("S"), WB("WB"), FOCUS("FOCUS") }

private val WB_MODES = listOf(
    Triple(CameraMetadata.CONTROL_AWB_MODE_AUTO, "AUTO", "AWB"),
    Triple(CameraMetadata.CONTROL_AWB_MODE_INCANDESCENT, "TUNGSTEN", "2800K"),
    Triple(CameraMetadata.CONTROL_AWB_MODE_FLUORESCENT, "FLUOR", "4000K"),
    Triple(CameraMetadata.CONTROL_AWB_MODE_DAYLIGHT, "DAYLIGHT", "5500K"),
    Triple(CameraMetadata.CONTROL_AWB_MODE_CLOUDY_DAYLIGHT, "CLOUDY", "6500K"),
    Triple(CameraMetadata.CONTROL_AWB_MODE_SHADE, "SHADE", "7500K"),
)

/** The standard third-stop ISO ladder; the wheel's 100 * 2^n lands on these. */
private val ISO_STOPS = listOf(100, 125, 160, 200, 250, 320, 400, 500, 640, 800, 1000, 1250, 1600,
    2000, 2500, 3200, 4000, 5000, 6400)

fun isoAt(units: Float): Int {
    val raw = 100f * 2f.pow(units)
    return ISO_STOPS.minByOrNull { abs(it - raw) } ?: raw.roundToInt()
}

fun formatShutter(ns: Long): String {
    val s = ns / 1e9
    return if (s >= 0.4) "%.1f\"".format(s).replace(".0\"", "\"") else "1/${(1 / s).roundToInt()}"
}

fun formatEv(ev: Float): String = when {
    abs(ev) < 0.05f -> "0"
    else -> "%+.1f".format(ev)
}

/** Values shown on the chips, from the live state. */
fun proValues(pro: ProSettings, ev: Float, aeIso: Int, aeShutterNs: Long): Map<ProParam, String> = mapOf(
    ProParam.EV to formatEv(ev),
    ProParam.ISO to (pro.iso?.toString() ?: "A ${aeIso.takeIf { it > 0 } ?: ""}".trim()),
    ProParam.SHUTTER to (pro.shutterNs?.let(::formatShutter) ?: "A ${if (aeShutterNs > 0) formatShutter(aeShutterNs) else ""}".trim()),
    ProParam.WB to (WB_MODES.firstOrNull { it.first == pro.whiteBalance }?.second ?: "AUTO"),
    ProParam.FOCUS to (if (pro.portrait > 0f) "BLUR %.0f%%".format(pro.portrait * 100)
        else pro.focus?.let { "∞" } ?: "AF"),
)

/** The row of Pro parameters; the selected one has its wheel open below. */
@Composable
fun ProChips(
    values: Map<ProParam, String>,
    manual: Set<ProParam>,
    selected: ProParam?,
    onSelect: (ProParam) -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(modifier.fillMaxWidth().padding(horizontal = 10.dp), horizontalArrangement = Arrangement.SpaceEvenly) {
        ProParam.entries.forEach { p ->
            val on = p == selected
            val manualOn = p in manual
            Column(
                Modifier.clip(RoundedCornerShape(10.dp))
                    .background(if (on) Color(0x33FFFFFF) else Color.Transparent)
                    .then(if (manualOn) Modifier.border(0.8.dp, Smile.Accent.copy(alpha = 0.7f), RoundedCornerShape(10.dp)) else Modifier)
                    .clickable(remember { MutableInteractionSource() }, indication = null) { onSelect(p) }
                    .padding(horizontal = 9.dp, vertical = 5.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text(p.label, color = if (on) Smile.Accent else Smile.Bone.copy(alpha = 0.6f), fontSize = 9.sp, letterSpacing = 1.sp)
                Text(values[p] ?: "", color = if (manualOn || on) Smile.Accent else Smile.Bone,
                    fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
            }
        }
    }
}

/** Exposure bias wheel, -2..+2 EV in thirds. Shared by the Exposure tool and Pro. */
@Composable
fun ExposureWheel(ev: Float, onEv: (Float) -> Unit, modifier: Modifier = Modifier) {
    val thirds = (-6..6).map { it / 3f }
    val state = rememberArcDialState(ev, -2f..2f, 22f, thirds, alwaysSnap = true)
    LaunchedEffect(state) { snapshotFlow { state.value }.collect { onEv((it * 30).roundToInt() / 30f) } }
    val marks = remember { (-2..2).map { DialMark(it.toFloat(), if (it > 0) "+$it" else "$it") } }
    ArcDial(state, marks, 1f / 3f, modifier, readout = { v -> "${formatEv(v)} EV" to "EXPOSURE" })
}

/**
 * The wheel for one Pro parameter. Every wheel has an AUTO detent at its low end,
 * so returning to automatic is the same gesture as everything else - no separate
 * reset button to hunt for.
 */
@Composable
fun ProWheel(
    param: ProParam,
    pro: ProSettings,
    ev: Float,
    maxIso: Int,
    shutterRangeNs: LongRange?,
    aeIso: Int,
    aeShutterNs: Long,
    hasManualFocus: Boolean,
    onPro: (ProSettings) -> Unit,
    onEv: (Float) -> Unit,
    modifier: Modifier = Modifier,
) {
    val proNow by rememberUpdatedState(pro)
    key(param) {
        when (param) {
            ProParam.EV -> ExposureWheel(ev, onEv, modifier)

            ProParam.ISO -> {
                // Units: stops above ISO 100. AUTO detent one stop below.
                val top = log2((maxIso.coerceAtMost(6400)) / 100f)
                val snaps = listOf(-1f) + (0..(top * 3).toInt()).map { it / 3f }
                val init = pro.iso?.let { log2(it / 100f) } ?: -1f
                val state = rememberArcDialState(init, -1f..top, 20f, snaps, alwaysSnap = true)
                LaunchedEffect(state) {
                    snapshotFlow { state.value }.collect { u ->
                        val iso = if (u < -0.5f) null else isoAt(u)
                        onPro(if (iso == null) proNow.copy(iso = null, shutterNs = null)
                              else proNow.copy(iso = iso, shutterNs = proNow.shutterNs ?: aeShutterNs.takeIf { it > 0 } ?: 33_333_333L))
                    }
                }
                val marks = remember(top) {
                    listOf(DialMark(-1f, "A", "AUTO")) +
                        listOf(100, 200, 400, 800, 1600, 3200, 6400).filter { log2(it / 100f) <= top + 0.01f }
                            .map { DialMark(log2(it / 100f), it.toString()) }
                }
                ArcDial(state, marks, 1f / 3f, modifier, readout = { u ->
                    if (u < -0.5f) "AUTO" to (if (aeIso > 0) "ISO $aeIso" else "ISO")
                    else "ISO ${isoAt(u)}" to "SENSITIVITY"
                }, labelSize = 12.sp)
            }

            ProParam.SHUTTER -> {
                // Units: log2(seconds). 1/4000 .. 1/8 s. Capped at 1/8 s on purpose:
                // a longer exposure drops the LIVE preview to a few fps ("freezes"),
                // and this app is what-you-see-is-what-you-get. For genuine low light
                // use Night mode, which stacks frames instead of one long exposure.
                val lo = log2(((shutterRangeNs?.first ?: 250_000L).coerceAtLeast(250_000L)) / 1e9f)
                val hi = log2(((shutterRangeNs?.last ?: 125_000_000L).coerceAtMost(125_000_000L)) / 1e9f)
                val auto = lo - 1f
                val snaps = listOf(auto) + generateSequence(lo) { it + 1f / 3f }.takeWhile { it <= hi + 1e-3f }.toList()
                val init = pro.shutterNs?.let { log2(it / 1e9f) } ?: auto
                val state = rememberArcDialState(init, auto..hi, 14f, snaps, alwaysSnap = true)
                LaunchedEffect(state) {
                    snapshotFlow { state.value }.collect { u ->
                        val ns = if (u < auto + 0.5f) null else (2.0.pow(u.toDouble()) * 1e9).roundToLong()
                        onPro(if (ns == null) proNow.copy(iso = null, shutterNs = null)
                              else proNow.copy(shutterNs = ns, iso = proNow.iso ?: aeIso.takeIf { it > 0 } ?: 400))
                    }
                }
                val marks = remember(lo, hi) {
                    listOf(DialMark(auto, "A", "AUTO")) +
                        listOf(2000, 500, 125, 30, 8, 2).map { DialMark(log2(1f / it), "1/$it") }
                            .filter { it.position in lo..hi } +
                        listOf(DialMark(0f, "1\"")).filter { 0f <= hi + 1e-3f }
                }
                ArcDial(state, marks, 1f / 3f, modifier, readout = { u ->
                    if (u < auto + 0.5f) "AUTO" to (if (aeShutterNs > 0) formatShutter(aeShutterNs) else "SHUTTER")
                    else formatShutter((2.0.pow(u.toDouble()) * 1e9).roundToLong()) to "SHUTTER"
                }, labelSize = 11.sp)
            }

            ProParam.WB -> {
                val init = WB_MODES.indexOfFirst { it.first == pro.whiteBalance }.coerceAtLeast(0).toFloat()
                val state = rememberArcDialState(init, 0f..(WB_MODES.size - 1f), 30f,
                    WB_MODES.indices.map { it.toFloat() }, alwaysSnap = true)
                LaunchedEffect(state) {
                    snapshotFlow { state.value.roundToInt() }.collect { i ->
                        onPro(proNow.copy(whiteBalance = WB_MODES[i.coerceIn(0, WB_MODES.lastIndex)].first))
                    }
                }
                val marks = remember { WB_MODES.mapIndexed { i, m -> DialMark(i.toFloat(), m.second) } }
                ArcDial(state, marks, 0.25f, modifier, readout = { v ->
                    val m = WB_MODES[v.roundToInt().coerceIn(0, WB_MODES.lastIndex)]
                    m.second to m.third
                }, labelSize = 11.sp)
            }

            ProParam.FOCUS -> {
                // AF | infinity | PORTRAIT 0..100%. Past infinity the lens returns to
                // autofocus on the subject, and the dial is how hard the surroundings blur.
                val init = when {
                    pro.portrait > 0f -> pro.portrait
                    pro.focus != null -> 0f
                    else -> -0.25f
                }
                val state = rememberArcDialState(init, -0.25f..1f, 70f,
                    listOf(-0.25f, 0f, 1f), snapRadius = 0.06f)
                LaunchedEffect(state) {
                    snapshotFlow { state.value }.collect { u ->
                        onPro(when {
                            u < -0.12f -> proNow.copy(focus = null, portrait = 0f)
                            u < 0.02f -> proNow.copy(focus = if (hasManualFocus) 0f else null, portrait = 0f)
                            else -> proNow.copy(focus = null, portrait = u.coerceIn(0f, 1f))
                        })
                    }
                }
                val marks = remember {
                    // A fixed-focus lens (most selfie cameras) has no infinity, only the blur.
                    listOf(DialMark(-0.25f, "AF"), DialMark(0f, if (hasManualFocus) "∞" else "0"),
                        DialMark(0.5f, "BLUR"), DialMark(1f, "MAX"))
                }
                ArcDial(state, marks, 0.05f, modifier, readout = { u ->
                    when {
                        u < -0.12f -> "AF" to "AUTOFOCUS"
                        u < 0.02f -> (if (hasManualFocus) "∞" else "AF") to "FOCUS"
                        else -> "%.0f%%".format(u * 100) to "PORTRAIT BLUR"
                    }
                }, labelSize = 11.sp)
            }
        }
    }
}
