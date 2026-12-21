package io.giktek.smile.fx

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.hypot

/**
 * Landmark smoothing and prediction, as in fxlab/js/track.js.
 *
 * Raw landmarks jitter by a few pixels and arrive late, at 10-20 Hz. The One Euro filter
 * (Casiez et al.) smooths hard when the hand is still and barely at all when it moves,
 * and its speed estimate predicts each point to the moment the frame is drawn, so the
 * effect stays on the hand rather than trailing it.
 */
class HandMotion {
    private class OneEuro {
        private var x = 0f; private var dx = 0f; private var prev = 0f; private var t = -1f
        var v = 0f; private set
        private fun alpha(fc: Float, dt: Float) = 1f / (1f + 1f / (2f * PI.toFloat() * fc * dt))
        fun filter(value: Float, now: Float): Float {
            if (t < 0f) { t = now; prev = value; x = value; return x }
            val dt = (now - t).coerceAtLeast(1e-3f); t = now
            val d = (value - prev) / dt; prev = value
            dx += alpha(1.2f, dt) * (d - dx); v = dx
            x += alpha(1.5f + 4f * abs(v), dt) * (value - x)
            return x
        }
    }

    private var filters = Array(42) { OneEuro() }
    private val value = FloatArray(42)
    private val normal = floatArrayOf(0f, 0f, 1f)
    private var last: HandTracker.Hand? = null
    private var interval = 0.07f

    /** Hand as drawn this frame. Pixels of a [w]x[h] layer, y UP. */
    class Frame(val px: FloatArray, val vel: FloatArray, val size: Float, val nx: Float, val ny: Float)

    /** Feeds the newest detection, if any, and returns where the hand is now. */
    fun at(hand: HandTracker.Hand?, nowMs: Long, w: Int, h: Int): Frame? {
        if (hand == null) { reset(); return null }
        val prev = last
        if (hand !== prev) {
            if (prev != null) {
                val gap = (hand.timeMs - prev.timeMs) / 1000f
                // A gap this long is a new appearance, not a fast move: do not smear across it.
                if (gap > 0.6f) filters = Array(42) { OneEuro() }
                else interval += (gap.coerceIn(0.01f, 0.5f) - interval) * 0.2f
            }
            last = hand
            val t = (hand.timeMs and 0xFFFFFFL) / 1000f
            for (i in 0 until 42) value[i] = filters[i].filter(hand.points[i], t)
            hand.normal?.let { n -> for (i in 0..2) normal[i] += (n[i] - normal[i]) * 0.3f }
        }
        val age = (nowMs - hand.timeMs) / 1000f
        if (age > maxOf(0.3f, interval * 2.5f)) return null
        val lead = age.coerceAtMost(0.12f)
        val px = FloatArray(42); val vel = FloatArray(42)
        for (i in 0 until 21) {
            val vx = filters[i * 2].v; val vy = filters[i * 2 + 1].v
            px[i * 2] = (value[i * 2] + vx * lead) * w
            px[i * 2 + 1] = (1f - (value[i * 2 + 1] + vy * lead)) * h
            vel[i * 2] = vx; vel[i * 2 + 1] = -vy
        }
        return Frame(px, vel, hypot(px[0] - px[18], px[1] - px[19]).coerceAtLeast(8f), normal[0], -normal[1])
    }

    fun reset() { last = null; filters = Array(42) { OneEuro() } }
}
