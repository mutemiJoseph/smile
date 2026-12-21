package io.giktek.smile.ui

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.roundToInt

/** The zoom stops worth a button and a labelled tick, clipped to what the lens allows. */
fun zoomStops(max: Float): List<Float> =
    listOf(1f, 2f, 5f, 10f, 15f).filter { it <= max + 0.01f }

/** Dial units for zoom are stops: log2(ratio). */
fun zoomToUnits(z: Float) = (ln(z.toDouble()) / ln(2.0)).toFloat()
fun unitsToZoom(u: Float) = 2f.pow(u)

/** "1×", "2.4×": one decimal below 10, none above, never a trailing ".0". */
fun formatZoom(z: Float, suffix: Boolean = true): String {
    val s = if (z >= 9.95f) z.roundToInt().toString()
            else ((z * 10).roundToInt() / 10f).let { if (it % 1f == 0f) it.toInt().toString() else "%.1f".format(it) }
    return if (suffix) "$s×" else s
}

@Composable
fun rememberZoomDialState(minZoom: Float, maxZoom: Float): ArcDialState = rememberArcDialState(
    initial = 0f,
    range = zoomToUnits(minZoom)..zoomToUnits(maxZoom.coerceAtLeast(minZoom + 0.01f)),
    // 24 deg per stop: wide enough that 10x and 15x - only 0.58 stop apart - keep
    // their focal-length labels clear of each other.
    degreesPerUnit = 24f,
    snapPoints = zoomStops(maxZoom).map(::zoomToUnits),
    // A fling that ends within ~6% of a labelled stop lands exactly on it.
    snapRadius = 0.09f,
)

/**
 * The zoom wheel. Positions are stops (log2 of the ratio): equal turns are equal
 * *ratios*, which is how focal length is perceived and how the iPhone's wheel is spaced.
 */
@Composable
fun ZoomDial(
    state: ArcDialState,
    maxZoom: Float,
    equivFocalMm: Int?,
    modifier: Modifier = Modifier,
) {
    fun mm(z: Float) = equivFocalMm?.let { "${(it * z).roundToInt()}MM" }
    val marks = remember(maxZoom, equivFocalMm) {
        zoomStops(maxZoom).map { DialMark(zoomToUnits(it), formatZoom(it, suffix = false), mm(it)) }
    }
    ArcDial(
        state = state,
        marks = marks,
        // A tick every 1/8 stop: dense like the reference, sparse enough to read.
        minorStep = 0.125f,
        readout = { u ->
            val z = unitsToZoom(u.coerceIn(state.range.start, state.range.endInclusive))
            formatZoom(z) to mm(z)
        },
        modifier = modifier,
    )
}

/**
 * The resting zoom control: a capsule of stops above the shutter, the active one
 * showing the live ratio. Tap glides to a stop; a sideways drag opens the wheel and
 * keeps turning it - same state, same px-to-angle mapping, so there is no jump at
 * the hand-off.
 */
@Composable
fun ZoomPills(
    state: ArcDialState,
    maxZoom: Float,
    onOpenDial: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val stops = zoomStops(maxZoom).take(3)
    // Read here, not in CameraScreen: only this capsule recomposes as zoom changes.
    val zoom = unitsToZoom(state.value.coerceIn(state.range.start, state.range.endInclusive))
    val active = stops.lastOrNull { zoom >= it - 0.01f } ?: stops.first()
    Row(
        modifier
            .clip(RoundedCornerShape(50))
            .background(Color(0x5205050A))
            .pointerInput(state) {
                val tracker = VelocityTracker()
                detectHorizontalDragGestures(
                    onDragStart = { tracker.resetTracking(); onOpenDial(); state.beginDrag() },
                    onDragEnd = { state.endDrag(tracker.calculateVelocity().x) },
                    onDragCancel = { state.endDrag(0f) },
                ) { change, dx ->
                    change.consume()
                    tracker.addPosition(change.uptimeMillis, change.position)
                    state.dragBy(dx)
                }
            }
            .padding(horizontal = 5.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        stops.forEach { stop ->
            val on = stop == active
            val size by animateFloatAsState(if (on) 38f else 30f, tween(180), label = "pill")
            Box(
                Modifier
                    .size(size.dp)
                    .clip(CircleShape)
                    .background(Color(0x8C05050A))
                    .then(if (on) Modifier.border(0.6.dp, Color(0x33FFFFFF), CircleShape) else Modifier)
                    .pointerInput(stop, state) {
                        detectTapGestures(
                            onTap = { state.animateTo(zoomToUnits(stop)) },
                            onLongPress = { onOpenDial() },
                        )
                    },
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    if (on) formatZoom(zoom) else formatZoom(stop, suffix = false),
                    color = if (on) Smile.Accent else Smile.Bone,
                    fontSize = if (on) 12.sp else 11.sp,
                    fontWeight = FontWeight.SemiBold,
                )
            }
        }
    }
}
