package io.giktek.smile.fx

import android.os.SystemClock
import kotlin.math.cos
import kotlin.math.sin

/**
 * A scripted hand for testing effects on a phone lying on a desk: put `open` or `fist` in
 * files/fxfake. Moves in a slow figure of eight so tracking and trailing can be measured.
 */
object FakeHand {
    private val OPEN = floatArrayOf(
        0f, 0f, -.32f, -.14f, -.56f, -.34f, -.72f, -.52f, -.86f, -.66f,
        -.34f, -.72f, -.40f, -1.02f, -.43f, -1.2f, -.45f, -1.36f,
        -.08f, -.78f, -.09f, -1.13f, -.10f, -1.34f, -.11f, -1.52f,
        .16f, -.74f, .19f, -1.06f, .21f, -1.25f, .23f, -1.41f,
        .38f, -.64f, .47f, -.88f, .53f, -1.03f, .58f, -1.17f,
    )
    private val FIST = floatArrayOf(
        0f, 0f, -.30f, -.14f, -.48f, -.34f, -.36f, -.50f, -.18f, -.54f,
        -.34f, -.72f, -.38f, -.92f, -.26f, -.78f, -.24f, -.62f,
        -.08f, -.78f, -.09f, -.98f, -.05f, -.80f, -.04f, -.62f,
        .16f, -.74f, .19f, -.92f, .15f, -.76f, .12f, -.60f,
        .36f, -.64f, .40f, -.80f, .32f, -.68f, .28f, -.54f,
    )

    fun pose(kind: String, aspect: Float): HandTracker.Hand {
        val now = SystemClock.uptimeMillis()
        val t = now / 1000f
        val cx = 0.5f + 0.18f * sin(t * 1.1f); val cy = 0.68f + 0.06f * sin(t * 2.2f)
        val size = 0.25f
        val src = if (kind == "fist") FIST else OPEN
        val tilt = 0.25f * cos(t * 0.8f)
        val c = cos(tilt); val s = sin(tilt)
        val out = FloatArray(42)
        for (i in 0 until 21) {
            val x = src[i * 2]; val y = src[i * 2 + 1]
            out[i * 2] = cx + (x * c - y * s) * size / aspect
            out[i * 2 + 1] = cy + (x * s + y * c) * size
        }
        return HandTracker.Hand(out, floatArrayOf(0f, -0.3f, -0.95f), now)
    }
}
