package io.giktek.smile.gl

import android.graphics.Bitmap
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Global translation alignment between bracket frames.
 *
 * Unaligned fusion of a handheld burst ghosts badly, which is worse than the single
 * frame it replaced — so fusion was gated to a still device. This lifts that gate for
 * the dominant component of handheld motion: translation. Rotation and parallax are
 * not corrected, so the motion gate stays as a backstop, just far more permissive.
 *
 * **Alignment must be exposure-invariant.** The frames span −3 EV to +1.2 EV, so raw
 * intensity matching is hopeless: the darkest frame is roughly an eighth as bright as
 * the reference. We therefore match on *local structure* — luma high-passed to remove
 * the brightness pedestal, then normalised to unit variance — which is stable across
 * exposures because edges stay edges.
 *
 * Coarse-to-fine over a 3-level pyramid (6 with sub-pixel refinement for night
 * merging, where registration has to be ~1 px at full resolution): exhaustive search is prohibitive at full
 * resolution, but a ±8 px search on a 48-wide thumbnail costs almost nothing and each
 * refinement only needs ±2 around the previous estimate.
 */
object FrameAlign {

    data class Shift(val dx: Float, val dy: Float, val confidence: Float) {
        val magnitude get() = sqrt(dx * dx + dy * dy)
    }

    private const val BASE_W = 48          // coarsest pyramid level width
    private const val LEVELS = 3
    private const val COARSE_SEARCH = 8
    private const val REFINE_SEARCH = 2

    /** Normalised, high-passed luma at the given width. */
    private fun features(bmp: Bitmap, w: Int): Pair<FloatArray, Int> {
        val h = (bmp.height.toLong() * w / bmp.width).toInt().coerceAtLeast(1)
        val small = Bitmap.createScaledBitmap(bmp, w, h, true)
        val px = IntArray(w * h)
        small.getPixels(px, 0, w, 0, 0, w, h)
        if (small !== bmp) small.recycle()

        val y = FloatArray(w * h)
        for (i in px.indices) {
            val p = px[i]
            y[i] = 0.2126f * ((p shr 16) and 0xFF) +
                   0.7152f * ((p shr 8) and 0xFF) +
                   0.0722f * (p and 0xFF)
        }
        // High-pass with a 3x3 box: removes the exposure pedestal and most of the
        // low-frequency brightness difference between frames, leaving structure.
        val hp = FloatArray(w * h)
        for (j in 0 until h) for (i in 0 until w) {
            var s = 0f; var n = 0
            for (dj in -1..1) for (di in -1..1) {
                val jj = j + dj; val ii = i + di
                if (jj in 0 until h && ii in 0 until w) { s += y[jj * w + ii]; n++ }
            }
            hp[j * w + i] = y[j * w + i] - s / n
        }
        // Normalise to unit variance so the darker frame is not simply quieter.
        var mean = 0f
        for (v in hp) mean += v
        mean /= hp.size
        var varsum = 0f
        for (v in hp) varsum += (v - mean) * (v - mean)
        val sd = sqrt(varsum / hp.size).coerceAtLeast(1e-3f)
        for (i in hp.indices) hp[i] = (hp[i] - mean) / sd
        return hp to h
    }

    /** Mean product over the overlapping region; higher is better. */
    private fun score(a: FloatArray, b: FloatArray, w: Int, h: Int, dx: Int, dy: Int): Float {
        var sum = 0f; var n = 0
        val m = 2   // ignore a border, where the shift pulls in undefined pixels
        for (j in m until h - m) {
            val jb = j + dy
            if (jb < 0 || jb >= h) continue
            for (i in m until w - m) {
                val ib = i + dx
                if (ib < 0 || ib >= w) continue
                sum += a[j * w + i] * b[jb * w + ib]; n++
            }
        }
        return if (n > 0) sum / n else -1f
    }

    /** @return shift in normalised UV, to be ADDED to the moving frame's coords. */
    /**
     * A reference frame whose pyramid is computed once and reused. Night merging
     * aligns every frame to the same reference; recomputing its features for each
     * frame was half the alignment cost.
     */
    class Reference(val bitmap: Bitmap) {
        private val levels = HashMap<Int, Pair<FloatArray, Int>>()
        @Synchronized fun at(width: Int) = levels.getOrPut(width) { features(bitmap, width) }
    }

    fun estimate(reference: Bitmap, moving: Bitmap, levels: Int = LEVELS): Shift =
        estimate(Reference(reference), moving, levels)

    fun estimate(ref: Reference, moving: Bitmap, levels: Int = LEVELS): Shift {
        val reference = ref.bitmap
        var bestDx = 0; var bestDy = 0; var conf = 0f
        var width = BASE_W
        var subX = 0f; var subY = 0f
        for (level in 0 until levels) {
            val (a, h) = ref.at(width)
            val (b, _) = features(moving, width)
            val range = if (level == 0) COARSE_SEARCH else REFINE_SEARCH
            var best = -Float.MAX_VALUE; var bx = bestDx; var by = bestDy
            for (dy in bestDy - range..bestDy + range) {
                for (dx in bestDx - range..bestDx + range) {
                    if (abs(dx) > width / 3 || abs(dy) > h / 3) continue
                    val s = score(a, b, width, h, dx, dy)
                    if (s > best) { best = s; bx = dx; by = dy }
                }
            }
            bestDx = bx; bestDy = by; conf = best
            if (level == levels - 1 && levels > LEVELS) {
                // Sub-pixel: a parabola through the score at the best offset and its
                // neighbours. Night merging needs ~1 px registration at full size;
                // integer steps at this level are still ~2 px.
                fun para(m: Float, c: Float, p: Float): Float {
                    val d = m - 2 * c + p
                    return if (d < -1e-6f) (0.5f * (m - p) / d).coerceIn(-0.5f, 0.5f) else 0f
                }
                subX = para(score(a, b, width, h, bx - 1, by), best, score(a, b, width, h, bx + 1, by))
                subY = para(score(a, b, width, h, bx, by - 1), best, score(a, b, width, h, bx, by + 1))
            }
            if (level < levels - 1) { bestDx *= 2; bestDy *= 2; width *= 2 }
        }
        // Sign convention, verified numerically rather than reasoned about: `score`
        // pairs reference(i) with moving(i + dx), so the best dx means the content at
        // reference position i sits at moving position i + dx. The shader samples the
        // moving frame at (vUv + offset), so the offset is +dx, NOT -dx.
        //
        // This was inverted originally, which doubled the misregistration instead of
        // removing it. On a 111 px panned burst the match score was 0.0119 unaligned,
        // 0.0236 with the inverted offset, and 0.2798 with the correct one.
        val h = (reference.height.toLong() * width / reference.width).toInt().coerceAtLeast(1)
        return Shift((bestDx + subX) / width, (bestDy + subY) / h, conf)
    }

    /**
     * Shift per tile, in normalised UV like [Shift], on a [n] x [n] grid of tile
     * centres. Handheld frames rotate a little as well as translate; one global
     * translation then leaves the corners 2-7 px out, which the merge averaged into
     * blur. A coarse grid of local translations, interpolated across the frame,
     * follows rotation and mild perspective (the HDR+ approach, much coarser).
     */
    class ShiftField(val n: Int, val dx: FloatArray, val dy: FloatArray) {
        companion object {
            fun uniform(s: Shift, n: Int = 3) = ShiftField(n, FloatArray(n * n) { s.dx }, FloatArray(n * n) { s.dy })
        }
    }

    /**
     * Refines [global] per tile at the finest pyramid level the global estimate
     * used. A tile without enough structure (a plain wall) or whose best match is
     * not clearly better than the global shift keeps the global shift.
     */
    fun estimateField(ref: Reference, moving: Bitmap, global: Shift, levels: Int = 6, n: Int = 3): ShiftField {
        var width = BASE_W
        for (l in 1 until levels) width *= 2
        val (a, h) = ref.at(width)
        val (b, _) = features(moving, width)
        val gx = global.dx * width; val gy = global.dy * h
        val ix = Math.round(gx); val iy = Math.round(gy)
        val dxs = FloatArray(n * n); val dys = FloatArray(n * n)
        val search = 5
        for (tj in 0 until n) for (ti in 0 until n) {
            val x0 = ti * width / n; val x1 = (ti + 1) * width / n
            val y0 = tj * h / n; val y1 = (tj + 1) * h / n
            var best = -Float.MAX_VALUE; var bx = ix; var by = iy
            var sum = 0f; var cnt = 0
            for (dy in iy - search..iy + search) for (dx in ix - search..ix + search) {
                val sc = scoreRegion(a, b, width, h, dx, dy, x0, x1, y0, y1)
                sum += sc; cnt++
                if (sc > best) { best = sc; bx = dx; by = dy }
            }
            val atGlobal = scoreRegion(a, b, width, h, ix, iy, x0, x1, y0, y1)
            val mean = sum / cnt.coerceAtLeast(1)
            // Distinct peak, and genuinely better than where the global shift points.
            // Thresholds from the rig (tools/rig/falign.py): full-resolution tile
            // scores are small (0.05-0.6) but the true peak stands far above the mean.
            val reliable = best > 0.05f && best - mean > 0.04f && best > atGlobal + 0.01f
            val k = tj * n + ti
            if (!reliable) { dxs[k] = global.dx; dys[k] = global.dy; continue }
            fun para(m: Float, c: Float, p: Float): Float {
                val d = m - 2 * c + p
                return if (d < -1e-6f) (0.5f * (m - p) / d).coerceIn(-0.5f, 0.5f) else 0f
            }
            val sx = para(scoreRegion(a, b, width, h, bx - 1, by, x0, x1, y0, y1), best,
                scoreRegion(a, b, width, h, bx + 1, by, x0, x1, y0, y1))
            val sy = para(scoreRegion(a, b, width, h, bx, by - 1, x0, x1, y0, y1), best,
                scoreRegion(a, b, width, h, bx, by + 1, x0, x1, y0, y1))
            dxs[k] = (bx + sx) / width; dys[k] = (by + sy) / h
        }
        return ShiftField(n, dxs, dys)
    }

    /** [score] restricted to the reference region [x0, x1) x [y0, y1). */
    private fun scoreRegion(a: FloatArray, b: FloatArray, w: Int, h: Int, dx: Int, dy: Int,
                            x0: Int, x1: Int, y0: Int, y1: Int): Float {
        var sum = 0f; var n = 0
        val m = 2
        for (j in maxOf(y0, m) until minOf(y1, h - m)) {
            val jb = j + dy
            if (jb < 0 || jb >= h) continue
            for (i in maxOf(x0, m) until minOf(x1, w - m)) {
                val ib = i + dx
                if (ib < 0 || ib >= w) continue
                sum += a[j * w + i] * b[jb * w + ib]; n++
            }
        }
        return if (n > 0) sum / n else -1f
    }

    /**
     * Sharpness of a frame: mean absolute Laplacian of luma over the central half,
     * at reduced size. Used to pick the burst's reference (the frame with the least
     * hand-shake blur) and to drop frames that are visibly blurred.
     */
    fun sharpness(bmp: Bitmap, width: Int = 768): Float {
        val h = (bmp.height.toLong() * width / bmp.width).toInt().coerceAtLeast(3)
        val small = Bitmap.createScaledBitmap(bmp, width, h, true)
        val px = IntArray(width * h)
        small.getPixels(px, 0, width, 0, 0, width, h)
        if (small !== bmp) small.recycle()
        val y = FloatArray(width * h)
        for (i in px.indices) {
            val p = px[i]
            y[i] = 0.2126f * ((p shr 16) and 0xFF) + 0.7152f * ((p shr 8) and 0xFF) + 0.0722f * (p and 0xFF)
        }
        var sum = 0.0; var n = 0
        for (j in h / 4 until h * 3 / 4) for (i in width / 4 until width * 3 / 4) {
            val c = y[j * width + i]
            val lap = 4 * c - y[j * width + i - 1] - y[j * width + i + 1] - y[(j - 1) * width + i] - y[(j + 1) * width + i]
            sum += abs(lap); n++
        }
        return (sum / n.coerceAtLeast(1)).toFloat()
    }

    /** Human-readable, in pixels of the full-resolution frame. */
    fun describe(s: Shift, fullWidth: Int, fullHeight: Int) =
        "%+.0f,%+.0f px (conf %.2f)".format(
            s.dx * fullWidth, s.dy * fullHeight, s.confidence)

    fun pixels(s: Shift, fullWidth: Int, fullHeight: Int) =
        sqrt((s.dx * fullWidth).let { it * it } + (s.dy * fullHeight).let { it * it }).roundToInt()
}
