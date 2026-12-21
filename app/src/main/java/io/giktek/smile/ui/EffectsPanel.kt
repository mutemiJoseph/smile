package io.giktek.smile.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.giktek.smile.fx.FxParams
import io.giktek.smile.fx.LiveEffect

/** The effects control centre: the FX Lab's panel, in the camera. */
@Composable
fun EffectsPanel(
    effect: LiveEffect,
    params: FxParams,
    status: String,
    onEffect: (LiveEffect) -> Unit,
    onParams: (FxParams) -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier.fillMaxWidth().padding(horizontal = 12.dp).clip(RoundedCornerShape(18.dp))
            .background(Color(0xB8101014)).padding(horizontal = 14.dp, vertical = 10.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("EFFECTS", color = Smile.Dim, fontSize = 10.sp, letterSpacing = 1.sp)
            Spacer(Modifier.width(10.dp))
            Text(status, color = Smile.Accent, fontSize = 11.sp, modifier = Modifier.weight(1f))
            if (effect != LiveEffect.OFF) Pill(if (params.sound) "Sound on" else "Sound off", params.sound) {
                onParams(params.copy(sound = !params.sound))
            }
            Spacer(Modifier.width(6.dp))
            Pill("Reset", false) { onParams(FxParams(sound = params.sound)) }
            Spacer(Modifier.width(6.dp))
            Pill("Done", false, onClose)
        }
        Spacer(Modifier.height(8.dp))
        Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(50)).background(Color(0x40FFFFFF)).padding(3.dp),
            horizontalArrangement = Arrangement.spacedBy(2.dp)) {
            LiveEffect.entries.forEach { e ->
                val on = e == effect
                val bg by animateColorAsState(if (on) Smile.Accent else Color.Transparent, tween(160), label = "fx")
                Box(Modifier.weight(1f).height(32.dp).clip(RoundedCornerShape(50)).background(bg)
                    .clickable(remember { MutableInteractionSource() }, indication = null) { onEffect(e) },
                    contentAlignment = Alignment.Center) {
                    Text(e.label, color = if (on) Color.Black else Smile.Bone, fontSize = 12.sp,
                        fontWeight = if (on) FontWeight.SemiBold else FontWeight.Medium)
                }
            }
        }
        if (effect != LiveEffect.OFF) {
            Spacer(Modifier.height(6.dp))
            Column(Modifier.heightIn(max = 112.dp).verticalScroll(rememberScrollState())) {
                if (effect == LiveEffect.FLAME) {
                    Param("Power", params.fuel, 2f..30f) { onParams(params.copy(fuel = it)) }
                    // Cooling is what a flame's height is: shown the way round people expect.
                    Param("Height", 4.2f - params.cooling, 0.2f..4f) { onParams(params.copy(cooling = 4.2f - it)) }
                    Param("Wildness", params.turbulence, 0f..900f) { onParams(params.copy(turbulence = it)) }
                    Param("Finger flames", params.flameWidth, 0.3f..2f) { onParams(params.copy(flameWidth = it)) }
                    Param("Brightness", params.brightness, 0.5f..8f) { onParams(params.copy(brightness = it)) }
                    Param("Hue", params.hue, 0f..1f) { onParams(params.copy(hue = it)) }
                } else {
                    Row(Modifier.padding(vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        Text("Colour", color = Smile.Bone, fontSize = 12.sp, modifier = Modifier.width(92.dp))
                        FxParams.COLORS.forEachIndexed { i, (_, c) ->
                            Box(Modifier.size(if (i == params.color) 28.dp else 22.dp).clip(CircleShape)
                                .background(Color(c[0], c[1], c[2]))
                                .clickable(remember { MutableInteractionSource() }, indication = null) { onParams(params.copy(color = i)) })
                        }
                    }
                    Param("Intensity", params.power, 1f..12f) { onParams(params.copy(power = it)) }
                    Param("Sparks", params.sparks.toFloat(), 0f..30f) { onParams(params.copy(sparks = it.toInt())) }
                    Param("Spark length", params.sparkLength, 0.1f..1f) { onParams(params.copy(sparkLength = it)) }
                    Param("Reconnect", 4.3f - params.reconnectEvery, 0.3f..4f) { onParams(params.copy(reconnectEvery = 4.3f - it)) }
                    Param("Afterglow", params.afterglow, 0f..0.9f) { onParams(params.copy(afterglow = it)) }
                }
            }
        }
    }
}

@Composable
private fun Pill(text: String, on: Boolean, onClick: () -> Unit) {
    Text(text, color = if (on) Smile.Accent else Smile.Bone, fontSize = 11.sp,
        modifier = Modifier.clip(RoundedCornerShape(50)).background(Color(0x33FFFFFF))
            .clickable(remember { MutableInteractionSource() }, indication = null, onClick = onClick)
            .padding(horizontal = 9.dp, vertical = 5.dp))
}

@Composable
private fun Param(label: String, value: Float, range: ClosedFloatingPointRange<Float>, onValue: (Float) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.height(36.dp)) {
        Text(label, color = Smile.Bone, fontSize = 12.sp, modifier = Modifier.width(92.dp))
        Slider(value, onValue, valueRange = range, modifier = Modifier.weight(1f),
            colors = SliderDefaults.colors(thumbColor = Smile.Accent, activeTrackColor = Smile.Accent,
                inactiveTrackColor = Color(0x40FFFFFF)))
    }
}
