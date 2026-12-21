package io.giktek.smile

import io.giktek.smile.fx.FxParams
import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.giktek.smile.ui.AspectRatio

enum class FlashMode(val label: String) { AUTO("Auto"), ON("On"), OFF("Off") }

enum class GridMode(val label: String) { OFF("Off"), THIRDS("Thirds"), GOLDEN("Golden"), SQUARE("Square") }

/** What the hardware volume buttons do while the camera is open. */
enum class VolumeAction(val label: String) { SHUTTER("Shutter"), ZOOM("Zoom"), OFF("Volume") }

enum class NightMode(val label: String) { AUTO("Auto"), ON("On"), OFF("Off") }

/**
 * Everything the user can set, as Compose state, persisted to SharedPreferences.
 *
 * Two tiers, after iOS: preferences (grid, level, sounds, buttons) always persist;
 * the "shot setup" (flash, timer, aspect, style, exposure) persists only when
 * Preserve Settings is on - otherwise the camera opens fresh each time, which is
 * what most people expect after handing their phone to someone else.
 */
class CameraSettings(context: Context) {
    private val prefs = context.getSharedPreferences("camera", Context.MODE_PRIVATE)

    private inline fun <reified E : Enum<E>> enumPref(key: String, def: E) =
        runCatching { enumValueOf<E>(prefs.getString(key, def.name)!!) }.getOrDefault(def)

    // -- preferences
    var grid by mutableStateOf(enumPref("grid", GridMode.OFF))
    var level by mutableStateOf(prefs.getBoolean("level", false))
    var volumeAction by mutableStateOf(enumPref("volume", VolumeAction.SHUTTER))
    var shutterSound by mutableStateOf(prefs.getBoolean("sound", true))
    var mirrorFront by mutableStateOf(prefs.getBoolean("mirror", true))
    var maxQuality by mutableStateOf(prefs.getBoolean("maxQuality", false))
    /**
     * Merge a short burst for every Photo-mode shot (Deep Fusion-style). Off by
     * default until it has been tuned on real frames from this phone.
     */
    var fusion by mutableStateOf(prefs.getBoolean("fusion3", false))
    /** Also keep the camera's untouched frames, for tuning (DCIM/smile-originals). */
    var saveOriginals by mutableStateOf(prefs.getBoolean("saveOriginals", false))
    var preserve by mutableStateOf(prefs.getBoolean("preserve", true))
    var showHud by mutableStateOf(prefs.getBoolean("hud", false))

    // -- shot setup (restored only when [preserve] is on)
    private val keep = preserve
    var flash by mutableStateOf(if (keep) enumPref("flash", FlashMode.OFF) else FlashMode.OFF)
    var night by mutableStateOf(if (keep) enumPref("night", NightMode.AUTO) else NightMode.AUTO)
    var timerSeconds by mutableStateOf(if (keep) prefs.getInt("timer", 0) else 0)
    var aspect by mutableStateOf(if (keep) enumPref("aspect", AspectRatio.R16_9) else AspectRatio.R16_9)
    var presetIndex by mutableStateOf(if (keep) prefs.getInt("preset", 0) else 0)
    var exposureEv by mutableStateOf(if (keep) prefs.getFloat("ev", 0f) else 0f)
    var fx by mutableStateOf(loadFx())

    private fun loadFx(): FxParams {
        val d = FxParams()
        fun f(k: String, v: Float) = prefs.getFloat("fx.$k", v)
        return FxParams(
            flameWidth = f("width", d.flameWidth), fuel = f("fuel", d.fuel), cooling = f("cool", d.cooling),
            turbulence = f("turb", d.turbulence), brightness = f("bright", d.brightness), hue = f("hue", d.hue),
            color = prefs.getInt("fx.color", d.color), power = f("power", d.power), sparks = prefs.getInt("fx.sparks", d.sparks),
            sparkLength = f("len", d.sparkLength), reconnectEvery = f("every", d.reconnectEvery),
            afterglow = f("glow", d.afterglow), sound = prefs.getBoolean("fx.sound", d.sound),
        )
    }

    fun save() {
        prefs.edit()
            .putFloat("fx.width", fx.flameWidth).putFloat("fx.fuel", fx.fuel).putFloat("fx.cool", fx.cooling)
            .putFloat("fx.turb", fx.turbulence).putFloat("fx.bright", fx.brightness).putFloat("fx.hue", fx.hue)
            .putInt("fx.color", fx.color).putFloat("fx.power", fx.power).putInt("fx.sparks", fx.sparks)
            .putFloat("fx.len", fx.sparkLength).putFloat("fx.every", fx.reconnectEvery)
            .putFloat("fx.glow", fx.afterglow).putBoolean("fx.sound", fx.sound)
            .apply()
        prefs.edit()
            .putString("grid", grid.name).putBoolean("level", level)
            .putString("volume", volumeAction.name).putBoolean("sound", shutterSound)
            .putBoolean("mirror", mirrorFront).putBoolean("maxQuality", maxQuality)
            .putBoolean("fusion3", fusion).putBoolean("saveOriginals", saveOriginals)
            .putBoolean("preserve", preserve).putBoolean("hud", showHud)
            .putString("flash", flash.name).putString("night", night.name)
            .putInt("timer", timerSeconds).putString("aspect", aspect.name)
            .putInt("preset", presetIndex).putFloat("ev", exposureEv)
            .apply()
    }
}
