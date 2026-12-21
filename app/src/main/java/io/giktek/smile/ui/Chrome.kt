package io.giktek.smile.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.*
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.ripple.rememberRipple
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay

/**
 * Capture modes. Every listed mode works: a tab that leads nowhere is what makes
 * an app feel unfinished. Portrait was dropped rather than faked - without depth
 * hardware it would be a segmentation blur that fails on hair and glasses.
 */
enum class CaptureMode(val label: String, val ready: Boolean = true) {
    NIGHT("Night"),
    PHOTO("Photo"),
    VIDEO("Video"),
    PRO("Pro"),
}

/**
 * Mode selector. Centres on the active mode rather than scrolling freely, so the
 * selected label always sits directly above the shutter — the iOS behaviour, and the
 * reason it feels anchored rather than like a list.
 */
@Composable
fun ModeTabs(
    selected: CaptureMode,
    onSelect: (CaptureMode) -> Unit,
    modifier: Modifier = Modifier,
) {
    val modes = remember { CaptureMode.entries }
    val state = rememberLazyListState()
    var rowWidth by remember { mutableIntStateOf(0) }

    LaunchedEffect(selected, rowWidth) {
        if (rowWidth > 0) {
            val i = modes.indexOf(selected)
            // Offset by half the row so the chosen item lands in the middle.
            state.animateScrollToItem(i, -rowWidth / 2 + 110)
        }
    }

    LazyRow(
        state = state,
        // Selection is by tap, and the row always re-centres on the active mode.
        // Free scrolling let it drift away from the shutter, which broke the one
        // thing that makes this control feel anchored.
        userScrollEnabled = false,
        modifier = modifier.onSizeChanged { rowWidth = it.width },
        horizontalArrangement = Arrangement.spacedBy(2.dp),
        verticalAlignment = Alignment.CenterVertically,
        contentPadding = PaddingValues(horizontal = 0.dp),
    ) {
        item { Spacer(Modifier.width(140.dp)) }
        items(modes.size) { i ->
            val m = modes[i]
            val active = m == selected
            val colour by animateColorAsState(
                when {
                    active -> Smile.Accent
                    m.ready -> Smile.Bone.copy(alpha = 0.82f)
                    // Unbuilt modes read as present but inactive, not invisible.
                    else -> Smile.Bone.copy(alpha = 0.46f)
                },
                tween(220), label = "tab",
            )
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                modifier = Modifier
                    .clip(RoundedCornerShape(14.dp))
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                    ) { onSelect(m) }
                    .padding(horizontal = 14.dp, vertical = 8.dp),
            ) {
                Text(
                    m.label.uppercase(),
                    color = colour,
                    fontSize = Smile.TabText,
                    letterSpacing = Smile.TabTracking,
                    fontWeight = if (active) FontWeight.SemiBold else FontWeight.Medium,
                )
                Spacer(Modifier.height(5.dp))
                Box(
                    Modifier
                        .size(4.dp)
                        .clip(CircleShape)
                        .background(if (active) Smile.Accent else Color.Transparent)
                )
            }
        }
        item { Spacer(Modifier.width(140.dp)) }
    }
}

/**
 * Shutter. The press response is the single most-felt interaction in a camera app,
 * so it is a spring rather than a tween — it settles like a physical button instead
 * of easing to a stop.
 */
@Composable
fun Shutter(
    recording: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    /** Video mode: a red record button, which squares off while recording. */
    video: Boolean = false,
    /** Night engaged: the ring turns yellow, so a longer capture is expected. */
    night: Boolean = false,
    /** Self-timer running: the button cancels it. */
    countingDown: Boolean = false,
    /** 0..1 while a multi-frame capture runs; null otherwise. */
    progress: Float? = null,
) {
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val scale by animateFloatAsState(
        if (pressed) 0.86f else 1f,
        spring(dampingRatio = 0.45f, stiffness = Spring.StiffnessMedium),
        label = "shutter",
    )
    val square = recording || countingDown
    val innerRadius by animateDpAsState(if (square) 7.dp else Smile.ShutterInner / 2, tween(220), label = "inner")
    val innerSize by animateDpAsState(if (square) 28.dp else Smile.ShutterInner, tween(220), label = "innerSize")
    val ring by animateColorAsState(if (night) Smile.Accent else Smile.Bone, tween(220), label = "ring")
    val fill by animateColorAsState(
        when { video || recording -> Smile.Record; countingDown -> Smile.Bone; else -> Smile.Bone },
        tween(220), label = "fill")

    Box(
        modifier
            .size(Smile.ShutterOuter)
            .alpha(if (enabled) 1f else 0.45f)
            .border(BorderStroke(3.dp, ring), CircleShape)
            .clickable(
                interactionSource = interaction,
                indication = null,
                enabled = enabled,
                onClick = onClick,
            ),
        contentAlignment = Alignment.Center,
    ) {
        // Night: the ring fills as frames come in, so "hold still" has an end.
        progress?.let { p ->
            val anim by animateFloatAsState(p, tween(250), label = "prog")
            androidx.compose.foundation.Canvas(Modifier.matchParentSize()) {
                drawArc(Smile.Accent, -90f, 360f * anim, false,
                    style = androidx.compose.ui.graphics.drawscope.Stroke(4.dp.toPx(),
                        cap = androidx.compose.ui.graphics.StrokeCap.Round))
            }
        }
        Box(
            Modifier
                .size(innerSize)
                .scale(scale)
                .clip(RoundedCornerShape(innerRadius))
                .background(fill)
        )
    }
}

/** A round glass control: flip, flash, diagnostics. */
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
fun GlassButton(
    glyph: String,
    modifier: Modifier = Modifier,
    active: Boolean = false,
    onLongClick: (() -> Unit)? = null,
    onClick: () -> Unit,
) {
    Box(
        modifier
            .size(Smile.ControlSize)
            .clip(CircleShape)
            .background(Smile.Pane)
            .border(BorderStroke(0.8.dp, Smile.Hairline), CircleShape)
            .combinedClickable(onClick = onClick, onLongClick = onLongClick),
        contentAlignment = Alignment.Center,
    ) {
        Text(glyph, color = if (active) Smile.Accent else Smile.Bone, fontSize = 15.sp)
    }
}

/** The last photo, as a rounded chip beside the shutter. */
@Composable
fun GalleryChip(
    thumbnail: androidx.compose.ui.graphics.ImageBitmap?,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    Box(
        modifier
            .size(Smile.ControlSize)
            .clip(RoundedCornerShape(11.dp))
            .background(Color(0x33FFFFFF))
            .border(BorderStroke(0.8.dp, Smile.Hairline), RoundedCornerShape(11.dp))
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        if (thumbnail != null) {
            androidx.compose.foundation.Image(
                bitmap = thumbnail,
                contentDescription = "Last photo",
                contentScale = androidx.compose.ui.layout.ContentScale.Crop,
                modifier = Modifier.fillMaxSize().clip(RoundedCornerShape(11.dp)),
            )
        }
    }
}

/** Brief white flash on capture — the feedback that says "that moment, not later". */
@Composable
fun ShutterFlash(trigger: Int, modifier: Modifier = Modifier) {
    var alpha by remember { mutableFloatStateOf(0f) }
    LaunchedEffect(trigger) {
        if (trigger > 0) { alpha = 0.85f; delay(45); alpha = 0f }
    }
    val a by animateFloatAsState(alpha, tween(170), label = "flash")
    if (a > 0.01f) Box(modifier.fillMaxSize().background(Color.White.copy(alpha = a)))
}

/** Focus reticle at the tapped point. */
@Composable
fun FocusReticle(point: Offset?, key: Int, modifier: Modifier = Modifier) {
    if (point == null) return
    var visible by remember(key) { mutableStateOf(true) }
    LaunchedEffect(key) { delay(900); visible = false }
    val scale by animateFloatAsState(if (visible) 1f else 1.25f, tween(260), label = "ret")
    val alpha by animateFloatAsState(if (visible) 1f else 0f, tween(260), label = "retA")
    Box(
        modifier
            .graphicsLayer {
                translationX = point.x - 36.dp.toPx()
                translationY = point.y - 36.dp.toPx()
            }
            .size(72.dp)
            .scale(scale)
            .alpha(alpha)
            .border(BorderStroke(1.2.dp, Smile.Accent), RoundedCornerShape(6.dp))
    )
}

/** Tap-to-focus plumbing kept separate from the visual, so either can change alone. */
fun Modifier.tapToFocus(onTap: (Offset) -> Unit) = this.pointerInput(Unit) {
    detectTapGestures(onTap = onTap)
}

/**
 * Framing options. FULL fills the screen (and crops the sensor's 4:3 frame); the
 * others letterbox the preview so what you see is what gets written — the same
 * WYSIWYG principle the capture pipeline is built on, applied to composition.
 */
enum class AspectRatio(val label: String, val wOverH: Float?) {
    FULL("Full", null),
    R4_3("4:3", 3f / 4f),
    R16_9("16:9", 9f / 16f),
    R1_1("1:1", 1f);

    fun next(): AspectRatio = entries[(ordinal + 1) % entries.size]
}
