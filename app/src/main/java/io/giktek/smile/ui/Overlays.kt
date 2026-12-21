package io.giktek.smile.ui

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.giktek.smile.GridMode
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.roundToInt

/** Composition guides over the frame. Hairlines, so they never compete with the image. */
@Composable
fun GridOverlay(mode: GridMode, modifier: Modifier = Modifier) {
    if (mode == GridMode.OFF) return
    Canvas(modifier.fillMaxSize()) {
        val c = Color.White.copy(alpha = 0.32f)
        val w = size.width; val h = size.height
        val sw = 1.dp.toPx()
        fun v(x: Float) = drawLine(c, Offset(x, 0f), Offset(x, h), sw)
        fun hz(y: Float) = drawLine(c, Offset(0f, y), Offset(w, y), sw)
        when (mode) {
            GridMode.THIRDS -> { v(w / 3); v(2 * w / 3); hz(h / 3); hz(2 * h / 3) }
            GridMode.GOLDEN -> {
                val g = 0.382f
                v(w * g); v(w * (1 - g)); hz(h * g); hz(h * (1 - g))
            }
            GridMode.SQUARE -> {
                val s = minOf(w, h)
                val l = (w - s) / 2; val t = (h - s) / 2
                v(l + s / 3); v(l + 2 * s / 3); hz(t + s / 3); hz(t + 2 * s / 3)
                drawRect(c, Offset(l, t), androidx.compose.ui.geometry.Size(s, s),
                    style = androidx.compose.ui.graphics.drawscope.Stroke(sw))
            }
            GridMode.OFF -> Unit
        }
    }
}

/**
 * The level: a broken horizon that closes into one yellow line when the phone is
 * within half a degree of level. Off by default - it is a tool, not furniture.
 */
@Composable
fun LevelOverlay(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    var roll by remember { mutableFloatStateOf(0f) }
    DisposableEffect(Unit) {
        val sm = context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
        val sensor = sm?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
        val l = object : SensorEventListener {
            override fun onSensorChanged(e: SensorEvent) {
                val deg = Math.toDegrees(atan2(e.values[0].toDouble(), e.values[1].toDouble())).toFloat()
                roll = roll * 0.82f + (-deg) * 0.18f
            }
            override fun onAccuracyChanged(s: Sensor?, a: Int) {}
        }
        sensor?.let { sm.registerListener(l, it, SensorManager.SENSOR_DELAY_UI) }
        onDispose { sm?.unregisterListener(l) }
    }
    val off = abs(roll)
    if (off > 30f) return // portrait-held phone pointing down/up: no horizon to show
    val level = off < 0.5f
    Box(modifier, contentAlignment = Alignment.Center) {
        if (level) {
            Box(Modifier.width(120.dp).height(1.5.dp).background(Smile.Accent))
        } else {
            Row(horizontalArrangement = Arrangement.spacedBy(30.dp)) {
                Box(Modifier.width(36.dp).height(1.5.dp).background(Color.White.copy(alpha = 0.7f)))
                Box(Modifier.width(36.dp).height(1.5.dp).background(Color.White.copy(alpha = 0.7f)))
            }
            Box(Modifier.graphicsLayer { rotationZ = roll }.width(60.dp).height(1.5.dp)
                .background(Color.White))
        }
    }
}

/**
 * The focus tracker: a rangefinder ring, not the old square.
 *
 * A thin circle with four inward ticks and a centre point - the focusing aid of the
 * instrument the app icon depicts. It arrives large and contracts onto the subject
 * with a spring (a focus pull you can see), pulses once when it settles, and goes
 * solid while AE/AF is locked.
 *
 * The sun on its rim is a real control. Tapping it opens a vertical exposure scale
 * beside the ring - third-stop ticks from -2 to +2 EV, a zero notch, the live value -
 * and dragging along the scale (or anywhere on the frame) sets exposure in real time.
 * The scale flips to the ring's left near the right edge so it never leaves the frame.
 */
@Composable
fun FocusExposure(
    point: Offset?,
    key: Int,
    exposureEv: Float,
    adjusting: Boolean,
    locked: Boolean,
    onEv: (Float) -> Unit = {},
    onAdjusting: (Boolean) -> Unit = {},
    modifier: Modifier = Modifier,
) {
    if (point == null) return
    val density = LocalDensity.current
    var scaleOpen by remember(key) { mutableStateOf(false) }
    var touchingScale by remember { mutableStateOf(false) }
    var visible by remember(key) { mutableStateOf(true) }
    var lastTouch by remember { mutableLongStateOf(0L) }
    val busy = adjusting || touchingScale
    LaunchedEffect(key, busy, locked, scaleOpen, lastTouch) {
        visible = true
        if (busy) return@LaunchedEffect
        // While locked the AE/AF LOCK badge carries the state; the ring steps back.
        delay(if (scaleOpen) 4000 else if (locked) 1800 else 3500)
        scaleOpen = false
        visible = false
    }
    // Focus pull: start wide and faint, contract onto the subject.
    val pull = remember(key) { androidx.compose.animation.core.Animatable(1.7f) }
    LaunchedEffect(key) {
        pull.snapTo(1.7f)
        pull.animateTo(1f, androidx.compose.animation.core.spring(dampingRatio = 0.55f, stiffness = 380f))
    }
    // One soft pulse when the pull settles - "got it".
    val pulse = remember(key) { androidx.compose.animation.core.Animatable(0f) }
    LaunchedEffect(key) {
        delay(380)
        pulse.animateTo(1f, tween(140)); pulse.animateTo(0f, tween(420))
    }
    val alpha by animateFloatAsState(if (visible) 1f else 0f, tween(280), label = "focusA")
    if (alpha < 0.02f) return

    val ringR = 34.dp
    val scaleH = 168.dp
    BoxWithConstraints(modifier.fillMaxSize()) {
        val ringPx = with(density) { ringR.toPx() }
        val flip = point.x + ringPx + with(density) { 92.dp.toPx() } > constraints.maxWidth
        val side = if (flip) -1f else 1f
        // The ring.
        Canvas(Modifier.fillMaxSize().graphicsLayer { this.alpha = alpha }) {
            val r = ringPx * pull.value
            val c = point
            val a = Smile.Accent
            val sw = (if (locked) 2.2f else 1.4f).dp.toPx()
            drawCircle(a.copy(alpha = 0.95f), r, c, style = androidx.compose.ui.graphics.drawscope.Stroke(sw))
            if (pulse.value > 0f) {
                drawCircle(a.copy(alpha = 0.35f * pulse.value), r + 7.dp.toPx() * pulse.value, c,
                    style = androidx.compose.ui.graphics.drawscope.Stroke(1.dp.toPx()))
            }
            if (locked) drawCircle(a.copy(alpha = 0.10f), r, c)
            val t = 7.dp.toPx()
            for (k in 0 until 4) {
                // Ticks at the diagonals, leaving 3 o'clock clear for the sun.
                val ang = Math.toRadians(45.0 + 90.0 * k)
                val dx = kotlin.math.cos(ang).toFloat(); val dy = kotlin.math.sin(ang).toFloat()
                drawLine(a, Offset(c.x + dx * r, c.y + dy * r), Offset(c.x + dx * (r - t), c.y + dy * (r - t)),
                    strokeWidth = sw, cap = androidx.compose.ui.graphics.StrokeCap.Round)
            }
            drawCircle(a, 1.6.dp.toPx(), c)
        }

        val sunSize = 30.dp
        val sunPx = with(density) { sunSize.toPx() }
        // Sun sits on the rim; while the scale is open it rides the scale instead.
        val trackPx = with(density) { scaleH.toPx() }
        val sunX = point.x + side * (ringPx * pull.value + with(density) { 14.dp.toPx() }) - sunPx / 2
        val evToY = { ev: Float -> point.y - ev / 2f * (trackPx / 2f) }
        val sunY = (if (scaleOpen || exposureEv != 0f) evToY(exposureEv) else point.y) - sunPx / 2

        if (scaleOpen) {
            // The exposure scale: a track with third-stop ticks, centred on the ring.
            val scaleW = 44.dp
            val scaleWPx = with(density) { scaleW.toPx() }
            val left = sunX + sunPx / 2 - scaleWPx / 2
            val top = point.y - trackPx / 2
            Box(
                Modifier
                    .graphicsLayer { translationX = left; translationY = top; this.alpha = alpha }
                    .size(scaleW, scaleH)
                    .pointerInput(Unit) {
                        awaitEachGesture {
                            val down = awaitFirstDown()
                            touchingScale = true; onAdjusting(true)
                            fun setFrom(y: Float) {
                                val ev = (-(y - trackPx / 2f) / (trackPx / 2f) * 2f).coerceIn(-2f, 2f)
                                onEv((ev * 10).roundToInt() / 10f)
                            }
                            setFrom(down.position.y); down.consume()
                            while (true) {
                                val e = awaitPointerEvent()
                                val ch = e.changes.firstOrNull { it.id == down.id } ?: break
                                if (!ch.pressed) break
                                setFrom(ch.position.y); ch.consume()
                            }
                            touchingScale = false; onAdjusting(false); lastTouch = System.currentTimeMillis()
                        }
                    },
            ) {
                Canvas(Modifier.fillMaxSize()) {
                    val cx = size.width / 2
                    val a = Smile.Accent
                    drawLine(a.copy(alpha = 0.55f), Offset(cx, 0f), Offset(cx, size.height), 1.dp.toPx())
                    for (k in -6..6) {
                        val y = size.height / 2 - k / 6f * size.height / 2
                        val major = k % 3 == 0
                        val len = (if (k == 0) 9f else if (major) 6f else 3.5f).dp.toPx()
                        drawLine(a.copy(alpha = if (major) 0.9f else 0.5f),
                            Offset(cx - len, y), Offset(cx + len, y), (if (k == 0) 1.6f else 1f).dp.toPx())
                    }
                }
            }
            // Live value, on the far side of the scale from the ring.
            Text(
                if (abs(exposureEv) < 0.05f) "0.0" else "%+.1f".format(exposureEv),
                color = Smile.Accent, fontSize = 12.sp, fontWeight = FontWeight.SemiBold,
                modifier = Modifier.graphicsLayer {
                    translationX = sunX + sunPx / 2 + side * with(density) { 22.dp.toPx() } -
                        (if (flip) with(density) { 30.dp.toPx() } else 0f)
                    translationY = sunY + sunPx / 2 - with(density) { 8.dp.toPx() }
                    this.alpha = alpha
                },
            )
        }

        // The sun: a button. Tap toggles the scale.
        Box(
            Modifier
                .graphicsLayer { translationX = sunX; translationY = sunY; this.alpha = alpha }
                .size(sunSize)
                .clip(CircleShape)
                .pointerInput(key) {
                    // Tap toggles the scale; a vertical drag on the sun sets exposure
                    // directly, the iOS gesture - whichever the finger does first.
                    val slop = viewConfiguration.touchSlop
                    awaitEachGesture {
                        val down = awaitFirstDown(); down.consume()
                        val startEv = exposureEv
                        var dragging = false
                        var dy = 0f
                        while (true) {
                            val e = awaitPointerEvent()
                            val c = e.changes.firstOrNull { it.id == down.id } ?: break
                            // Read before consuming: a consumed change reports zero.
                            val delta = c.positionChange().y
                            c.consume()
                            if (!c.pressed) break
                            dy += delta
                            if (!dragging && abs(dy) > slop) {
                                dragging = true; touchingScale = true; onAdjusting(true)
                            }
                            if (dragging) {
                                val ev = (startEv - dy / (trackPx / 2f) * 2f).coerceIn(-2f, 2f)
                                onEv((ev * 10).roundToInt() / 10f)
                            }
                        }
                        if (dragging) { touchingScale = false; onAdjusting(false) }
                        else scaleOpen = !scaleOpen
                        lastTouch = System.currentTimeMillis()
                    }
                },
            contentAlignment = Alignment.Center,
        ) {
            Box(Modifier.size(24.dp).clip(CircleShape)
                .background(if (scaleOpen) Smile.Accent.copy(alpha = 0.22f) else Color.Transparent))
            GlyphIcon(Glyph.Sun, Smile.Accent, size = 18.dp)
        }
    }
}

/** "AE/AF LOCK", pinned to the top of the frame while the lock holds. */
@Composable
fun LockBadge(visible: Boolean, modifier: Modifier = Modifier) {
    AnimatedVisibility(visible, modifier, enter = fadeIn(), exit = fadeOut()) {
        Text(
            "AE/AF LOCK",
            color = Color.Black, fontSize = 11.sp, fontWeight = FontWeight.SemiBold,
            letterSpacing = 0.8.sp,
            modifier = Modifier.clip(RoundedCornerShape(4.dp)).background(Smile.Accent)
                .padding(horizontal = 8.dp, vertical = 3.dp),
        )
    }
}

/** Big countdown numerals for the self-timer. */
@Composable
fun TimerCountdown(remaining: Int, modifier: Modifier = Modifier) {
    if (remaining <= 0) return
    val scale by animateFloatAsState(1f, tween(300), label = "count")
    Text(
        remaining.toString(),
        color = Color.White, fontSize = 96.sp, fontWeight = FontWeight.Light,
        modifier = modifier.graphicsLayer { scaleX = scale; scaleY = scale; alpha = 0.92f },
    )
}

/** A short-lived status pill under the top bar ("Saved", "Night · hold still"). */
@Composable
fun Toast(text: String, key: Int, modifier: Modifier = Modifier) {
    var shown by remember(key) { mutableStateOf(text.isNotEmpty()) }
    LaunchedEffect(key) { if (text.isNotEmpty()) { shown = true; delay(1800); shown = false } }
    AnimatedVisibility(shown && text.isNotEmpty(), modifier, enter = fadeIn(), exit = fadeOut()) {
        Text(
            text, color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.Medium,
            modifier = Modifier.clip(RoundedCornerShape(50)).background(Color(0x99000000))
                .padding(horizontal = 12.dp, vertical = 5.dp),
        )
    }
}

/** Recording time, red dot, top centre - only while recording. */
@Composable
fun RecordBadge(seconds: Long, modifier: Modifier = Modifier) {
    Row(
        modifier.clip(RoundedCornerShape(6.dp)).background(Smile.Record)
            .padding(horizontal = 10.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text("%02d:%02d:%02d".format(seconds / 3600, (seconds / 60) % 60, seconds % 60),
            color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
    }
}

/**
 * Every viewfinder touch, in one place, so the gestures cannot fight each other:
 * tap focuses, hold locks AE/AF, a vertical drag after focusing sets exposure,
 * two fingers zoom, a horizontal swipe changes mode.
 */
fun Modifier.viewfinderGestures(
    exposureActive: () -> Boolean,
    onTap: (Offset) -> Unit,
    onLongPress: (Offset) -> Unit,
    onExposureDrag: (dyPx: Float) -> Unit,
    onExposureEnd: () -> Unit,
    onPinch: (zoomFactor: Float) -> Unit,
    onSwipe: (direction: Int) -> Unit,
) = pointerInput(Unit) {
    val slop = viewConfiguration.touchSlop
    val swipeMin = 80.dp.toPx()
    awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = false)
        var mode = 0 // 0 undecided, 1 exposure, 2 pinch, 3 swipe
        var total = Offset.Zero
        var lastSpan = 0f

        // A child control (the sun, the exposure scale) owns this touch: stay out.
        var childOwned = down.isConsumed

        /** Feeds one pointer event through the gesture; true when all fingers are up. */
        fun step(e: androidx.compose.ui.input.pointer.PointerEvent): Boolean {
            if (e.changes.any { it.isConsumed && it.pressed && mode == 0 }) childOwned = true
            val pressed = e.changes.filter { it.pressed }
            if (childOwned) return pressed.isEmpty()
            if (pressed.isEmpty()) {
                when (mode) {
                    0 -> onTap(down.position)
                    1 -> onExposureEnd()
                    3 -> if (abs(total.x) > swipeMin) onSwipe(if (total.x < 0) 1 else -1)
                }
                return true
            }
            if (pressed.size >= 2) {
                val span = hypot(pressed[0].position.x - pressed[1].position.x,
                    pressed[0].position.y - pressed[1].position.y)
                if (mode != 2) { if (mode == 1) onExposureEnd(); mode = 2; lastSpan = span }
                else if (lastSpan > 0f) { onPinch(span / lastSpan); lastSpan = span }
                pressed.forEach { it.consume() }
                return false
            }
            if (mode == 2) return false // one finger lifted mid-pinch: ignore the rest
            val c = pressed.first()
            total += c.positionChange()
            if (mode == 0 && hypot(total.x, total.y) > slop) {
                mode = if (abs(total.y) > abs(total.x) && exposureActive()) 1 else 3
            }
            if (mode == 1) { onExposureDrag(c.positionChange().y); c.consume() }
            if (mode == 3) c.consume()
            return false
        }

        val ended = withTimeoutOrNull(viewConfiguration.longPressTimeoutMillis) {
            while (!step(awaitPointerEvent(PointerEventPass.Main))) Unit
            true
        }
        if (ended == true) return@awaitEachGesture
        // Held still past the long-press timeout: lock focus and exposure.
        if (mode == 0 && !childOwned) { onLongPress(down.position); mode = 4 }
        while (true) {
            val e = awaitPointerEvent(PointerEventPass.Main)
            if (mode == 4) { if (e.changes.none { it.pressed }) break else continue }
            if (step(e)) break
        }
    }
}

/**
 * Live luma histogram for Pro mode - Halide's technical readout. Clipped ends glow
 * in the accent colour, which is the part of a histogram people actually act on.
 */
@Composable
fun Histogram(bins: FloatArray, modifier: Modifier = Modifier) {
    Canvas(
        modifier.size(104.dp, 46.dp).clip(RoundedCornerShape(6.dp)).background(Color(0x8C000000))
    ) {
        if (bins.isEmpty()) return@Canvas
        val peak = bins.max().coerceAtLeast(1e-3f)
        val bw = size.width / bins.size
        val pad = 4.dp.toPx()
        val h = size.height - pad * 2
        bins.forEachIndexed { i, v ->
            // sqrt so a dominant tone does not flatten the rest of the curve.
            val bh = kotlin.math.sqrt(v / peak) * h
            val edge = i == 0 || i == bins.lastIndex
            drawRect(
                if (edge && v > 0.02f) Smile.Accent else Color.White.copy(alpha = 0.75f),
                Offset(i * bw, size.height - pad - bh),
                androidx.compose.ui.geometry.Size(bw * 0.9f, bh),
            )
        }
    }
}
