package io.giktek.smile.ui

import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.sp
import kotlin.math.roundToInt

/**
 * The look selector, on the same arched wheel as zoom.
 *
 * Shares ArcDial's physics: it follows the finger 1:1, flings, and always settles on
 * a look - the spring lands on the nearest detent instead of stopping wherever the
 * finger left it. The selection is committed when the wheel comes to rest.
 */
@Composable
fun PresetArc(
    presets: List<Preset>,
    selectedIndex: Int,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    val state = rememberArcDialState(
        initial = selectedIndex.toFloat(),
        range = 0f..presets.lastIndex.toFloat(),
        // Words need more arc than digits.
        degreesPerUnit = 30f,
        snapPoints = presets.indices.map { it.toFloat() },
        alwaysSnap = true,
    )
    val onSelectNow by rememberUpdatedState(onSelect)
    SideEffect {
        state.onSettled = { v -> onSelectNow(v.roundToInt().coerceIn(0, presets.lastIndex)) }
    }

    // Follow external changes (a reset) only while the user is not touching it.
    LaunchedEffect(selectedIndex) {
        if (!state.interacting && state.value.roundToInt() != selectedIndex) {
            state.animateTo(selectedIndex.toFloat())
        }
    }

    val marks = remember(presets) {
        presets.mapIndexed { i, p -> DialMark(i.toFloat(), p.name.uppercase()) }
    }
    // Same structure as the zoom wheel: the live choice in yellow at the apex with
    // its descriptor under it, the other looks around the rim. The first version lit
    // a rim label in place instead; with words that wide it read as clutter.
    ArcDial(
        state = state,
        marks = marks,
        minorStep = 0.25f,
        readout = { v ->
            val p = presets[v.roundToInt().coerceIn(0, presets.lastIndex)]
            p.name.uppercase() to p.tagline
        },
        labelSize = 11.sp,
        modifier = modifier,
    )
}
