package io.giktek.smile.ui

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import androidx.compose.animation.core.*
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.roundToInt

/**
 * The 2-D trim pad: colour across, tone up.
 *
 * The surface is tinted along both axes so the control shows what it does before you
 * touch it — cool to warm left-to-right, deeper to brighter bottom-to-top. A pad with
 * no visual gradient is just a square with a dot in it.
 *
 * Double-tap resets. Any adjustment you cannot undo in one gesture is one people avoid.
 */
@Composable
fun TonePad(
    trim: Trim,
    onChange: (Trim) -> Unit,
    modifier: Modifier = Modifier,
    size: androidx.compose.ui.unit.Dp = 112.dp,
) {
    val density = LocalDensity.current
    val px = with(density) { size.toPx() }
    // The gesture blocks below live as long as the pad; reading `trim` directly
    // there captured its first value, so every drag restarted from the original
    // position and the pad appeared dead.
    val trimNow by rememberUpdatedState(trim)
    val onChangeNow by rememberUpdatedState(onChange)

    Box(
        modifier
            .size(size)
            .clip(RoundedCornerShape(18.dp))
            .background(
                Brush.linearGradient(
                    0f to Color(0xFF3E5A7A),      // cool, deep
                    0.5f to Color(0xFF2A2A30),
                    1f to Color(0xFFB98A46),      // warm, bright
                )
            )
            .border(0.8.dp, Smile.Hairline, RoundedCornerShape(18.dp))
            .pointerInput(Unit) {
                detectTapGestures(
                    onDoubleTap = { onChangeNow(trimNow.copy(colour = 0f, tone = 0f)) },
                    // A tap puts the puck where you tapped.
                    onTap = { o ->
                        onChangeNow(trimNow.copy(
                            colour = ((o.x - px / 2f) / (px / 2f)).coerceIn(-1f, 1f),
                            tone = (-(o.y - px / 2f) / (px / 2f)).coerceIn(-1f, 1f)))
                    },
                )
            }
            .pointerInput(Unit) {
                detectDragGestures { change, delta ->
                    change.consume()
                    val t = trimNow
                    onChangeNow(
                        t.copy(
                            colour = (t.colour + delta.x / (px / 2f)).coerceIn(-1f, 1f),
                            // Screen Y grows downward; tone grows upward.
                            tone = (t.tone - delta.y / (px / 2f)).coerceIn(-1f, 1f),
                        )
                    )
                }
            },
    ) {
        // Faint crosshair so the neutral position is findable without dragging.
        Canvas(Modifier.fillMaxSize()) {
            val c = this.size
            drawLine(Color(0x26FFFFFF), Offset(c.width / 2, 0f), Offset(c.width / 2, c.height))
            drawLine(Color(0x26FFFFFF), Offset(0f, c.height / 2), Offset(c.width, c.height / 2))
        }
        Box(
            Modifier
                .graphicsLayer {
                    translationX = trim.colour * px / 2f
                    translationY = -trim.tone * px / 2f
                }
                .align(Alignment.Center)
                .size(18.dp)
                .clip(CircleShape)
                .background(Smile.Bone)
                .border(1.dp, Color(0x55000000), CircleShape)
        )
    }
}

/** Preset strength. 0 leaves the baseline rendering untouched. */
@Composable
fun IntensitySlider(
    value: Float,
    onChange: (Float) -> Unit,
    modifier: Modifier = Modifier,
) {
    val density = LocalDensity.current
    var width by remember { mutableFloatStateOf(1f) }
    val onChangeNow by rememberUpdatedState(onChange)
    Box(
        modifier
            .height(32.dp)
            // Absolute position, not deltas from a captured value: tap or drag and
            // the knob goes where the finger is.
            .pointerInput(Unit) {
                detectTapGestures { o -> onChangeNow((o.x / width).coerceIn(0f, 1f)) }
            }
            .pointerInput(Unit) {
                detectDragGestures(onDragStart = { o -> onChangeNow((o.x / width).coerceIn(0f, 1f)) }) { change, _ ->
                    change.consume()
                    onChangeNow((change.position.x / width).coerceIn(0f, 1f))
                }
            },
        contentAlignment = Alignment.CenterStart,
    ) {
        Canvas(Modifier.fillMaxSize()) {
            width = size.width
            val y = size.height / 2
            val r = with(density) { 1.5.dp.toPx() }
            drawLine(Color(0x33FFFFFF), Offset(0f, y), Offset(size.width, y), strokeWidth = r * 2)
            drawLine(Smile.Accent, Offset(0f, y), Offset(size.width * value, y), strokeWidth = r * 2)
            drawCircle(Smile.Bone, with(density) { 7.dp.toPx() }, Offset(size.width * value, y))
        }
    }
}

/**
 * The gallery chip, with a develop animation.
 *
 * A new photo fades up from flat grey the way an instant print does. It is pure
 * decoration, and it is also the clearest possible signal that the shot is saved —
 * which is exactly the question a shutter press leaves open.
 */
@Composable
fun DevelopingChip(
    thumbnail: ImageBitmap?,
    developKey: Int,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val develop = remember { Animatable(1f) }
    LaunchedEffect(developKey) {
        if (developKey > 0) {
            develop.snapTo(0f)
            develop.animateTo(1f, tween(1100, easing = FastOutSlowInEasing))
        }
    }
    Box(
        modifier
            .size(Smile.ControlSize)
            .clip(RoundedCornerShape(11.dp))
            .background(Color(0x33FFFFFF))
            .border(0.8.dp, Smile.Hairline, RoundedCornerShape(11.dp))
            .pointerInput(Unit) { detectTapGestures { onClick() } },
        contentAlignment = Alignment.Center,
    ) {
        if (thumbnail != null) {
            androidx.compose.foundation.Image(
                bitmap = thumbnail,
                contentDescription = "Last photo",
                contentScale = androidx.compose.ui.layout.ContentScale.Crop,
                modifier = Modifier
                    .fillMaxSize()
                    .clip(RoundedCornerShape(11.dp))
                    .graphicsLayer { alpha = develop.value },
            )
            if (develop.value < 0.99f) {
                Box(
                    Modifier
                        .fillMaxSize()
                        .background(Color(0xFF8E8A86).copy(alpha = 1f - develop.value))
                )
            }
        }
    }
}
