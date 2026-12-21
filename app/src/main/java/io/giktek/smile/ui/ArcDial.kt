package io.giktek.smile.ui

import androidx.compose.animation.core.FloatExponentialDecaySpec
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.spring
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/** A labelled stop on an [ArcDial]: a long tick, a label, and an optional sublabel. */
data class DialMark(val position: Float, val label: String, val sublabel: String? = null)

/**
 * Position and motion of an [ArcDial], hoisted so that other controls - the zoom
 * pills, pinch - drive the same wheel with the same physics.
 *
 * [value] is read in draw and layer phases only, never in composition, so a drag
 * or fling moves pixels without recomposing anything.
 */
@Stable
class ArcDialState internal constructor(
    initial: Float,
    var range: ClosedFloatingPointRange<Float>,
    val degreesPerUnit: Float,
    var snapPoints: List<Float>,
    /** How close (in units) a fling must land to a snap point to be pulled onto it. */
    private val snapRadius: Float,
    /** Discrete dials (presets) always settle on a snap point. */
    private val alwaysSnap: Boolean,
    private val scope: CoroutineScope,
) {
    var value by mutableFloatStateOf(initial)
        private set

    /** True while a finger is on the wheel or it is still moving. */
    var interacting by mutableStateOf(false)
        private set

    /** Called once the wheel comes to rest after a gesture or [animateTo]. */
    var onSettled: ((Float) -> Unit)? = null

    internal var radiusPx = 1f
    private var job: Job? = null

    private fun unitsFor(px: Float) = px / radiusPx * (180f / PI.toFloat()) / degreesPerUnit

    /** Sets the value immediately, cancelling any motion. For pinch and lens switches. */
    fun jumpTo(v: Float) {
        job?.cancel(); job = null
        interacting = false
        value = v.coerceIn(range.start, range.endInclusive)
    }

    /** A finger touched the wheel: catch it, wherever it is in a fling. */
    fun beginDrag() {
        job?.cancel(); job = null
        interacting = true
    }

    /** Finger moved [dxPx] along the rim. A right drag brings lower values to the apex. */
    fun dragBy(dxPx: Float) {
        var d = -unitsFor(dxPx)
        // Rubber-band past the ends: growing resistance, then a hard stop, so the
        // end of the range is felt rather than the wheel just refusing to move.
        val over = when {
            value < range.start -> range.start - value
            value > range.endInclusive -> value - range.endInclusive
            else -> 0f
        }
        if (over > 0f) d *= (1f - over / RUBBER).coerceIn(0f, 1f) * 0.45f
        value = (value + d).coerceIn(range.start - RUBBER, range.endInclusive + RUBBER)
    }

    /** Finger lifted moving at [velocityPx] px/s along the rim: fling, then settle. */
    fun endDrag(velocityPx: Float) {
        val v = -unitsFor(velocityPx)
        val projected = FloatExponentialDecaySpec(frictionMultiplier = 1.4f)
            .getTargetValue(value, v)
            .coerceIn(range.start, range.endInclusive)
        val snap = snapPoints.minByOrNull { abs(it - projected) }
        val target = if (snap != null && (alwaysSnap || abs(snap - projected) < snapRadius)) snap
                     else projected
        settle(target, v)
    }

    /** Animates to [target] - a tapped zoom stop, an externally changed preset. */
    fun animateTo(target: Float) {
        job?.cancel()
        interacting = true
        settle(target.coerceIn(range.start, range.endInclusive), 0f)
    }

    private fun settle(target: Float, velocity: Float) {
        job = scope.launch {
            // A critically damped spring seeded with the release velocity reads as
            // momentum decaying into a detent, with no bounce past it.
            animate(value, target, velocity, spring(dampingRatio = 1f, stiffness = 140f)) { v, _ ->
                value = v
            }
            interacting = false
            onSettled?.invoke(value)
        }
    }

    private companion object {
        const val RUBBER = 0.25f
    }
}

@Composable
fun rememberArcDialState(
    initial: Float,
    range: ClosedFloatingPointRange<Float>,
    degreesPerUnit: Float,
    snapPoints: List<Float>,
    snapRadius: Float = 0.08f,
    alwaysSnap: Boolean = false,
): ArcDialState {
    val scope = rememberCoroutineScope()
    val density = LocalDensity.current
    val widthDp = LocalConfiguration.current.screenWidthDp
    val state = remember {
        ArcDialState(initial, range, degreesPerUnit, snapPoints, snapRadius, alwaysSnap, scope)
            // Seeded from the screen width, so a drag that starts on the zoom pills -
            // before the wheel has ever been laid out - already maps px to units the
            // same way the wheel will. That is what makes the hand-off seamless.
            .also { it.radiusPx = with(density) { widthDp.dp.toPx() } * RADIUS_OF_WIDTH }
    }
    state.range = range
    state.snapPoints = snapPoints
    return state
}

/**
 * The arched dial, after the iPhone's zoom wheel.
 *
 * Geometry is taken from the reference screenshot: the disc's radius is ~0.56 of the
 * screen width and its chord meets both screen edges at the dial's base, so it reads
 * as one large wheel rising out of the controls.
 *
 * Performance is the design constraint. The first version re-measured every label,
 * redrew every tick and recomposed the camera screen on each drag event - on a
 * Mali-G52 that was the "stuck" feeling. Now the ticks and labels are drawn ONCE
 * onto a layer the size of the whole disc and motion is a `graphicsLayer` rotation
 * of it: a GPU transform, no redraw. End fades and the clear zone around the
 * readout are fixed masks composited over the rotating layer.
 *
 * @param readout the live value at the apex, in the accent colour. Null means "light
 *   up whichever mark is at the apex" instead, which suits discrete choices.
 */
@Composable
fun ArcDial(
    state: ArcDialState,
    marks: List<DialMark>,
    minorStep: Float,
    modifier: Modifier = Modifier,
    readout: ((Float) -> Pair<String, String?>)? = null,
    /** Rim label size: digits read well at 14 sp, words need less. */
    labelSize: androidx.compose.ui.unit.TextUnit = 14.sp,
) {
    val density = LocalDensity.current
    val haptics = LocalHapticFeedback.current
    val measurer = rememberTextMeasurer()

    // A detent tick whenever the apex crosses a labelled stop.
    LaunchedEffect(state, marks) {
        snapshotFlow {
            val v = state.value
            marks.indexOfFirst { abs(it.position - v) < minorStep * 0.5f }
        }.distinctUntilChanged().collect { i ->
            if (i >= 0 && state.interacting) haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
        }
    }

    val labelStyle = TextStyle(fontSize = labelSize, fontWeight = FontWeight.SemiBold,
        letterSpacing = if (labelSize < 13.sp) 1.2.sp else 0.2.sp)
    val readoutStyle = TextStyle(fontSize = 14.sp, fontWeight = FontWeight.SemiBold, letterSpacing = 0.6.sp)
    val subStyle = TextStyle(fontSize = 9.5.sp, fontWeight = FontWeight.Medium, letterSpacing = 0.8.sp)

    // Text measured once per mark set, never per frame.
    val layouts = remember(marks) {
        marks.map { m ->
            Triple(
                measurer.measure(m.label, labelStyle.copy(color = Color.White)),
                measurer.measure(m.label, labelStyle.copy(color = Smile.Accent)),
                m.sublabel?.let { sub ->
                    measurer.measure(sub, subStyle.copy(color = Color.White.copy(alpha = 0.66f))) to
                        measurer.measure(sub, subStyle.copy(color = Smile.Accent))
                },
            )
        }
    }

    // Mark mode: which mark is lit. It changes only when the apex crosses a midpoint,
    // so the label layer redraws a few times per gesture, not every frame.
    val lit by remember(marks, readout == null) {
        derivedStateOf {
            if (readout != null) -1
            else marks.indexOfFirst { abs(it.position - state.value) < 0.5f }
        }
    }

    BoxWithConstraints(modifier.fillMaxWidth()) {
        val widthPx = with(density) { maxWidth.toPx() }
        val radiusPx = widthPx * RADIUS_OF_WIDTH
        val halfW = widthPx / 2f
        val risePx = radiusPx - sqrt(radiusPx * radiusPx - halfW * halfW)
        val topPx = with(density) { TOP_ROOM.toPx() }
        val heightDp = with(density) { (risePx + topPx).toDp() }
        val discPx = (radiusPx * 2f).roundToInt()
        SideEffect { state.radiusPx = radiusPx }

        val inset = with(density) { 5.dp.toPx() }
        val minorLen = with(density) { 9.dp.toPx() }
        val majorLen = with(density) { 17.dp.toPx() }
        val labelR = radiusPx - inset - majorLen - with(density) { 15.dp.toPx() }
        val subR = labelR - with(density) { 17.dp.toPx() }
        val deg = state.degreesPerUnit

        /** A 2R x 2R layer centred on the disc centre, rotated by the dial value. */
        val discLayer = Modifier
            .layout { m, c ->
                val p = m.measure(Constraints.fixed(discPx, discPx))
                layout(c.maxWidth, c.maxHeight) {
                    p.place(((c.maxWidth - discPx) / 2f).roundToInt(), topPx.roundToInt())
                }
            }
            .graphicsLayer {
                rotationZ = -state.value * deg
                transformOrigin = TransformOrigin.Center
            }

        Box(
            Modifier
                .fillMaxWidth()
                .height(heightDp)
                .clipToBounds()
                .pointerInput(state) {
                    // No touch slop: the wheel moves with the finger from the first
                    // pixel, and touching a spinning wheel catches it.
                    val tracker = VelocityTracker()
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        tracker.resetTracking()
                        tracker.addPosition(down.uptimeMillis, down.position)
                        state.beginDrag()
                        while (true) {
                            val event = awaitPointerEvent()
                            val change = event.changes.firstOrNull { it.id == down.id } ?: break
                            if (!change.pressed) break
                            tracker.addPosition(change.uptimeMillis, change.position)
                            val dx = change.positionChange().x
                            if (dx != 0f) { state.dragBy(dx); change.consume() }
                        }
                        state.endDrag(tracker.calculateVelocity().x)
                    }
                },
        ) {
            // The disc: static.
            Canvas(Modifier.fillMaxSize()) {
                val centre = Offset(size.width / 2f, topPx + radiusPx)
                drawCircle(DISC, radiusPx, centre)
                drawCircle(RIM, radiusPx, centre, style = Stroke(width = 1f))
            }

            // Ticks, drawn once at absolute angles and rotated as a layer.
            Box(Modifier.fillMaxSize().edgeFade()) {
                Canvas(discLayer) {
                    val c = Offset(radiusPx, radiusPx)
                    val r = state.range
                    var v = floor(r.start / minorStep) * minorStep
                    while (v <= r.endInclusive + 1e-4f) {
                        if (v >= r.start - 1e-4f && marks.none { abs(it.position - v) < minorStep * 0.5f }) {
                            tick(c, radiusPx - inset, minorLen, v * deg,
                                Color.White.copy(alpha = 0.55f), 1.1.dp.toPx())
                        }
                        v += minorStep
                    }
                    for (m in marks) tick(c, radiusPx - inset, majorLen, m.position * deg, Color.White, 2.dp.toPx())
                }
            }

            // Labels: same rotation, plus a clear zone around the readout so labels
            // dissolve as they approach it instead of colliding with it.
            Box(Modifier.fillMaxSize().edgeFade().apexHole(readout != null, topPx + inset + majorLen)) {
                Canvas(discLayer) {
                    val c = Offset(radiusPx, radiusPx)
                    val litNow = lit
                    marks.forEachIndexed { i, m ->
                        val (plain, accent, sub) = layouts[i]
                        val on = i == litNow
                        rotate(m.position * deg, c) {
                            if (on) tick(c, radiusPx - inset, majorLen, 0f, Smile.Accent, 2.dp.toPx())
                            val t = if (on) accent else plain
                            drawText(t, topLeft = Offset(c.x - t.size.width / 2f, c.y - labelR - t.size.height / 2f))
                            sub?.let { (plainSub, accentSub) ->
                                val s = if (on) accentSub else plainSub
                                drawText(s, topLeft = Offset(c.x - s.size.width / 2f, c.y - subR - s.size.height / 2f))
                            }
                        }
                    }
                }
            }

            // Static overlay: the apex pointer and the live readout. The readout reads
            // the value in the draw phase, so it updates per frame without recomposing.
            Canvas(Modifier.fillMaxSize()) {
                val cx = size.width / 2f
                val tw = 5.dp.toPx(); val th = 6.dp.toPx(); val ty = topPx - 2.dp.toPx()
                drawPath(Path().apply {
                    moveTo(cx - tw, ty); lineTo(cx + tw, ty); lineTo(cx, ty + th); close()
                }, Smile.Accent)
                readout?.invoke(state.value)?.let { (value, sub) ->
                    val apexCentreY = topPx + radiusPx
                    val t = measurer.measure(value, readoutStyle.copy(color = Smile.Accent))
                    drawText(t, topLeft = Offset(cx - t.size.width / 2f, apexCentreY - labelR - t.size.height / 2f))
                    sub?.let {
                        val s = measurer.measure(it, subStyle.copy(color = Smile.Accent))
                        drawText(s, topLeft = Offset(cx - s.size.width / 2f, apexCentreY - subR - s.size.height / 2f))
                    }
                }
            }
        }
    }
}

/** Ticks and labels thin out toward the screen edges, so the wheel reads as curving away. */
private fun Modifier.edgeFade() = this
    .graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
    .drawWithContent {
        drawContent()
        drawRect(
            Brush.horizontalGradient(
                0f to Color.Transparent, 0.2f to Color.Black, 0.8f to Color.Black, 1f to Color.Transparent),
            blendMode = BlendMode.DstIn,
        )
    }

/** A soft hole around the apex readout, cut out of the rotating label layer. */
private fun Modifier.apexHole(enabled: Boolean, labelTopPx: Float) =
    if (!enabled) this else this
        .graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
        .drawWithContent {
            drawContent()
            drawRect(
                Brush.radialGradient(
                    0f to Color.Transparent, 0.62f to Color.Transparent, 1f to Color.Black,
                    center = Offset(size.width / 2f, labelTopPx + 24.dp.toPx()),
                    radius = 48.dp.toPx()),
                blendMode = BlendMode.DstIn,
            )
        }

private val DISC = Color(0x9E0A0A0E)
private val RIM = Color(0x1FFFFFFF)
/** Disc radius as a fraction of screen width, measured off the iPhone reference. */
internal const val RADIUS_OF_WIDTH = 0.56f
/** Headroom above the rim for the pointer triangle. */
private val TOP_ROOM = 8.dp

private fun DrawScope.tick(centre: Offset, fromR: Float, len: Float, degrees: Float, colour: Color, width: Float) {
    val rad = degrees * PI.toFloat() / 180f
    val s = sin(rad); val c = cos(rad)
    drawLine(colour,
        Offset(centre.x + fromR * s, centre.y - fromR * c),
        Offset(centre.x + (fromR - len) * s, centre.y - (fromR - len) * c),
        strokeWidth = width, cap = StrokeCap.Round)
}
