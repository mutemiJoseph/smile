package io.giktek.smile.fx

/** Which live effect is on. The look of each is set in the effects control centre. */
enum class LiveEffect(val label: String) { OFF("Off"), FLAME("Flame"), LIGHTNING("Lightning") }

/** Effect controls, named and ranged as in the FX Lab (fxlab/js/effects). */
data class FxParams(
    // Flame
    val flameWidth: Float = 1f,
    val fuel: Float = 5f,
    val cooling: Float = 2.8f,
    val turbulence: Float = 320f,
    val brightness: Float = 1.5f,
    val hue: Float = 0f,
    // Lightning
    val color: Int = 0,
    val power: Float = 5f,
    val sparks: Int = 14,
    val sparkLength: Float = 0.32f,
    val reconnectEvery: Float = 1.3f,
    val afterglow: Float = 0.5f,
    // Both
    val sound: Boolean = true,
) {
    companion object {
        val COLORS = listOf(
            "Thor blue" to floatArrayOf(0.45f, 0.65f, 1.0f),
            "Violet" to floatArrayOf(0.75f, 0.45f, 1.0f),
            "Emerald" to floatArrayOf(0.35f, 1.0f, 0.65f),
            "Red" to floatArrayOf(1.0f, 0.35f, 0.3f),
        )
    }
}
