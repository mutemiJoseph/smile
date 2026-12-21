package io.giktek.smile.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.giktek.smile.CameraSettings
import io.giktek.smile.FlashMode
import io.giktek.smile.GridMode
import io.giktek.smile.NightMode
import io.giktek.smile.VolumeAction

/** A bare icon button: no disc, generous hit area - the iOS top-bar style. */
@Composable
fun IconTap(
    glyph: Glyph,
    tint: Color,
    modifier: Modifier = Modifier,
    size: androidx.compose.ui.unit.Dp = 22.dp,
    onClick: () -> Unit,
) {
    Box(
        modifier
            .size(44.dp)
            .clip(CircleShape)
            .clickable(remember { MutableInteractionSource() }, indication = null, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) { GlyphIcon(glyph, tint, size = size) }
}

/**
 * Top bar. Left: flash. Centre: the chevron that opens the tools tray. Right: night
 * mode and settings. Night only lights up when it will actually be used, as on iOS,
 * so the bar stays quiet in daylight.
 */
@Composable
fun TopBar(
    flash: FlashMode,
    onFlash: () -> Unit,
    nightActive: Boolean,
    nightMode: NightMode,
    onNight: () -> Unit,
    trayOpen: Boolean,
    onChevron: () -> Unit,
    onSettings: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier.fillMaxWidth().padding(horizontal = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconTap(
            when (flash) { FlashMode.AUTO -> Glyph.FlashAuto; FlashMode.ON -> Glyph.FlashOn; FlashMode.OFF -> Glyph.FlashOff },
            if (flash == FlashMode.ON) Smile.Accent else Smile.Bone,
            onClick = onFlash,
        )
        // Balances the two icons on the right, so the chevron sits on the true centre.
        Spacer(Modifier.width(44.dp))
        Spacer(Modifier.weight(1f))
        val turn by animateFloatAsState(if (trayOpen) 180f else 0f, tween(220), label = "chev")
        Box(
            Modifier.size(width = 56.dp, height = 30.dp).clip(RoundedCornerShape(50))
                .background(if (trayOpen) Color(0x33FFFFFF) else Color.Transparent)
                .clickable(remember { MutableInteractionSource() }, indication = null, onClick = onChevron),
            contentAlignment = Alignment.Center,
        ) {
            GlyphIcon(Glyph.Chevron, Smile.Bone, Modifier.graphicsLayer { rotationZ = turn }, 20.dp)
        }
        Spacer(Modifier.weight(1f))
        IconTap(
            if (nightActive || nightMode != NightMode.OFF) Glyph.Night else Glyph.NightOff,
            when {
                nightActive -> Smile.Accent
                nightMode == NightMode.OFF -> Smile.Bone.copy(alpha = 0.6f)
                else -> Smile.Bone.copy(alpha = 0.85f)
            },
            onClick = onNight,
        )
        IconTap(Glyph.Gear, Smile.Bone, onClick = onSettings)
    }
}

/** The tools reachable from the chevron. */
enum class Tool(val label: String, val glyph: Glyph) {
    FLASH("Flash", Glyph.FlashAuto),
    NIGHT("Night", Glyph.Night),
    EXPOSURE("Exposure", Glyph.Exposure),
    TIMER("Timer", Glyph.Timer),
    ASPECT("Aspect", Glyph.Aspect),
    STYLES("Styles", Glyph.Styles),
    EFFECTS("Effects", Glyph.Flame),
}

/** The row of tools; each shows its current value under its name. */
@Composable
fun ToolsTray(
    values: Map<Tool, String>,
    highlighted: Set<Tool>,
    onTool: (Tool) -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier.fillMaxWidth().padding(horizontal = 6.dp),
        horizontalArrangement = Arrangement.SpaceEvenly,
    ) {
        Tool.entries.forEach { t ->
            val on = t in highlighted
            Column(
                Modifier.clip(RoundedCornerShape(12.dp))
                    .clickable(remember { MutableInteractionSource() }, indication = null) { onTool(t) }
                    .padding(horizontal = 4.dp, vertical = 6.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Box(
                    Modifier.size(40.dp).clip(CircleShape)
                        .background(if (on) Smile.Accent.copy(alpha = 0.18f) else Color(0x33FFFFFF)),
                    contentAlignment = Alignment.Center,
                ) { GlyphIcon(t.glyph, if (on) Smile.Accent else Smile.Bone, size = 20.dp) }
                Spacer(Modifier.height(4.dp))
                Text(t.label.uppercase(), color = Smile.Bone.copy(alpha = 0.8f), fontSize = 9.sp,
                    letterSpacing = 0.8.sp)
                Text(values[t] ?: "", color = if (on) Smile.Accent else Smile.Dim, fontSize = 9.sp)
            }
        }
    }
}

/** One tool's choices, as a capsule of options with a close button. */
@Composable
fun <T> OptionStrip(
    title: String,
    options: List<T>,
    selected: T,
    label: (T) -> String,
    onSelect: (T) -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier.fillMaxWidth().padding(horizontal = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(title.uppercase(), color = Smile.Dim, fontSize = 10.sp, letterSpacing = 1.sp,
            modifier = Modifier.width(72.dp))
        Row(
            Modifier.weight(1f).clip(RoundedCornerShape(50)).background(Color(0x40FFFFFF)).padding(3.dp),
            horizontalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            options.forEach { o ->
                val on = o == selected
                val bg by animateColorAsState(if (on) Smile.Accent else Color.Transparent, tween(160), label = "opt")
                Box(
                    Modifier.weight(1f).height(32.dp).clip(RoundedCornerShape(50)).background(bg)
                        .clickable(remember { MutableInteractionSource() }, indication = null) { onSelect(o) },
                    contentAlignment = Alignment.Center,
                ) {
                    Text(label(o), color = if (on) Color.Black else Smile.Bone, fontSize = 12.sp,
                        fontWeight = if (on) FontWeight.SemiBold else FontWeight.Medium)
                }
            }
        }
        IconTap(Glyph.Close, Smile.Bone.copy(alpha = 0.8f), size = 18.dp, onClick = onClose)
    }
}

/** Settings: full-screen, dark, grouped - the iOS Settings > Camera shape. */
@Composable
fun SettingsScreen(
    settings: CameraSettings,
    onClose: () -> Unit,
    onRunProbe: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(modifier.fillMaxSize().background(Color(0xFF07070A)).safeDrawingPadding()) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Text("Camera Settings", color = Smile.Bone, fontSize = 20.sp, fontWeight = FontWeight.SemiBold,
                modifier = Modifier.padding(start = 12.dp).weight(1f))
            Text("Done", color = Smile.Accent, fontSize = 16.sp, fontWeight = FontWeight.SemiBold,
                modifier = Modifier.clip(RoundedCornerShape(8.dp)).clickable { onClose() }
                    .padding(horizontal = 12.dp, vertical = 8.dp))
        }
        Column(Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 16.dp)) {
            Section("Composition") {
                Choice(Glyph.Grid, "Grid", GridMode.entries, settings.grid, { it.label }) { settings.grid = it }
                Toggle(Glyph.Level, "Level", "A horizon guide that turns yellow when level", settings.level) { settings.level = it }
            }
            Section("Capture") {
                Choice(Glyph.Volume, "Volume buttons", VolumeAction.entries, settings.volumeAction, { it.label }) {
                    settings.volumeAction = it
                }
                Toggle(Glyph.Sound, "Shutter sound", null, settings.shutterSound) { settings.shutterSound = it }
                Toggle(Glyph.Mirror, "Mirror front camera", "Selfies saved as you saw them", settings.mirrorFront) {
                    settings.mirrorFront = it
                }
                Toggle(Glyph.Quality, "Maximum quality", "Larger JPEGs with no visible compression", settings.maxQuality) {
                    settings.maxQuality = it
                }
                Toggle(Glyph.Quality, "Detail fusion (experimental)",
                    "Merges several frames into each photo. Hold still for a moment after the shutter",
                    settings.fusion) { settings.fusion = it }
            }
            Section("Preserve settings") {
                Toggle(Glyph.Styles, "Keep shot setup",
                    "Flash, night, timer, aspect, style and exposure carry over between launches",
                    settings.preserve) { settings.preserve = it }
            }
            Section("Diagnostics") {
                Toggle(Glyph.Hud, "Performance HUD", "Frame times, pipeline tier, white balance", settings.showHud) {
                    settings.showHud = it
                }
                Toggle(Glyph.Quality, "Save original frames",
                    "Also keeps the camera's unprocessed frames in DCIM/smile-originals, for tuning the look",
                    settings.saveOriginals) { settings.saveOriginals = it }
                Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).clickable { onRunProbe() }
                    .padding(vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                    GlyphIcon(Glyph.Probe, Smile.Bone, size = 20.dp)
                    Spacer(Modifier.width(14.dp))
                    Text("Run camera capability probe", color = Smile.Bone, fontSize = 15.sp)
                }
            }
            Spacer(Modifier.height(24.dp))
        }
    }
}

@Composable
private fun Section(title: String, content: @Composable ColumnScope.() -> Unit) {
    Spacer(Modifier.height(18.dp))
    Text(title.uppercase(), color = Smile.Dim, fontSize = 11.sp, letterSpacing = 1.sp,
        modifier = Modifier.padding(start = 4.dp, bottom = 6.dp))
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(Color(0xFF16161B))
        .padding(horizontal = 14.dp, vertical = 4.dp), content = content)
}

@Composable
private fun Toggle(glyph: Glyph, title: String, detail: String?, value: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().padding(vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        GlyphIcon(glyph, Smile.Bone, size = 20.dp)
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            Text(title, color = Smile.Bone, fontSize = 15.sp)
            detail?.let { Text(it, color = Smile.Dim, fontSize = 11.sp, lineHeight = 14.sp) }
        }
        Switch(value, onChange, colors = SwitchDefaults.colors(
            checkedThumbColor = Color.White, checkedTrackColor = Color(0xFF34C759),
            uncheckedThumbColor = Color(0xFFBDBDC2), uncheckedTrackColor = Color(0xFF39393D),
            uncheckedBorderColor = Color.Transparent, checkedBorderColor = Color.Transparent))
    }
}

@Composable
private fun <T> Choice(glyph: Glyph, title: String, options: List<T>, selected: T, label: (T) -> String, onSelect: (T) -> Unit) {
    Column(Modifier.fillMaxWidth().padding(vertical = 10.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            GlyphIcon(glyph, Smile.Bone, size = 20.dp)
            Spacer(Modifier.width(14.dp))
            Text(title, color = Smile.Bone, fontSize = 15.sp)
        }
        Spacer(Modifier.height(8.dp))
        Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(9.dp)).background(Color(0xFF2A2A30)).padding(2.dp)) {
            options.forEach { o ->
                val on = o == selected
                Box(Modifier.weight(1f).height(30.dp).clip(RoundedCornerShape(7.dp))
                    .background(if (on) Color(0xFF5A5A62) else Color.Transparent)
                    .clickable { onSelect(o) }, contentAlignment = Alignment.Center) {
                    Text(label(o), color = Smile.Bone, fontSize = 13.sp,
                        fontWeight = if (on) FontWeight.SemiBold else FontWeight.Normal)
                }
            }
        }
    }
}
