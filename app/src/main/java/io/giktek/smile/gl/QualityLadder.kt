package io.giktek.smile.gl

/**
 * Sheds processing work when the GPU can no longer keep up.
 *
 * Measured on the test device: the identical workload costs 4.46 ms cold and
 * 7.02 ms after ninety seconds of continuous shooting — a 58% degradation from
 * thermal throttling on a 12 nm Helio with no vapour chamber. Sustained shooting
 * is the normal case for a camera app, so degrading gracefully is not optional.
 *
 * Driven by **measured frame time**, not the thermal APIs: budget OEMs frequently
 * stub those out, and a number the vendor invented is worse than no number.
 *
 * Hysteresis is deliberately asymmetric. Dropping a tier happens quickly, because
 * dropped frames are visible immediately. Climbing back takes much longer, because
 * under a thermal ceiling an eager controller just oscillates between tiers, which
 * looks far worse than sitting one tier lower.
 */
class QualityLadder {

    enum class Tier(val label: String) {
        FULL("full"),
        REDUCED("reduced"),
        GLOBAL_ONLY("global only"),
        PASSTHROUGH("passthrough"),
    }

    var tier: Tier = Tier.FULL
        private set

    /** Why the ladder last moved, for the HUD and for field diagnosis. */
    var reason: String = "cold start"
        private set

    private var enteredNs = 0L
    private var overSinceNs = 0L
    private var underSinceNs = 0L

    private companion object {
        // Measured steady-state p95 for the full look is ~8.5 ms, so a 9 ms drop
        // threshold sat right on top of it and the ladder lived at the edge.
        // These leave real headroom either side of normal operation.
        // Re-based for the v3 look (~10 ms p95 steady on the KM5). The frame
        // budget at 30 fps is 33 ms; at 13/9 the ladder pinned the preview a tier
        // below the photo for no visible gain, breaking what-you-see-is-what-you-get.
        // Re-based again for the preview shader: 12.5 ms average with a 22 ms p95 and a
        // steady 29.6 fps, so 18 ms dropped a tier from a preview that was keeping up.
        const val DROP_MS = 27.0         // p95 render above this is unsustainable
        const val RAISE_MS = 22.0        // comfortably inside budget
        const val DROP_AFTER_NS = 2_000_000_000L
        const val RAISE_AFTER_NS = 10_000_000_000L
        const val MIN_DWELL_NS = 3_000_000_000L
    }

    /** @return true when the tier changed and the pipeline must reconfigure. */
    fun update(renderMsP95: Double, fps: Double, nowNs: Long): Boolean {
        if (enteredNs == 0L) enteredNs = nowNs
        // Render time only. Frame RATE is not a GPU signal: indoors the sensor
        // lengthens exposure and fps falls to ~24-28 with the GPU idle, and judging
        // on it walked the KM5 down every tier in under a minute at a desk.
        val struggling = renderMsP95 > DROP_MS
        val comfortable = renderMsP95 < RAISE_MS

        if (struggling) { if (overSinceNs == 0L) overSinceNs = nowNs; underSinceNs = 0L }
        else if (comfortable) { if (underSinceNs == 0L) underSinceNs = nowNs; overSinceNs = 0L }
        else { overSinceNs = 0L; underSinceNs = 0L }

        if (nowNs - enteredNs < MIN_DWELL_NS) return false

        if (overSinceNs != 0L && nowNs - overSinceNs >= DROP_AFTER_NS) {
            val next = when (tier) {
                Tier.FULL -> Tier.REDUCED
                Tier.REDUCED -> Tier.GLOBAL_ONLY
                // Global-only is the floor. Passthrough shows the raw feed, metered
                // 0.9 EV dark, which is a broken viewfinder rather than a cheaper one.
                Tier.GLOBAL_ONLY, Tier.PASSTHROUGH -> return false
            }
            return move(next, "p95 ${"%.1f".format(renderMsP95)} ms / ${"%.0f".format(fps)} fps", nowNs)
        }

        if (underSinceNs != 0L && nowNs - underSinceNs >= RAISE_AFTER_NS) {
            val next = when (tier) {
                Tier.PASSTHROUGH -> Tier.GLOBAL_ONLY
                Tier.GLOBAL_ONLY -> Tier.REDUCED
                Tier.REDUCED -> Tier.FULL
                Tier.FULL -> return false
            }
            return move(next, "recovered, p95 ${"%.1f".format(renderMsP95)} ms", nowNs)
        }
        return false
    }

    private fun move(next: Tier, why: String, nowNs: Long): Boolean {
        tier = next; reason = why; enteredNs = nowNs
        overSinceNs = 0L; underSinceNs = 0L
        return true
    }

    /** Pins the tier, for A/B measurement. */
    fun forceTier(t: Tier, nowNs: Long) = move(t, "pinned", nowNs)

    /** The look actually rendered at this tier. */
    fun apply(p: SmileShader.Params): SmileShader.Params = when (tier) {
        Tier.FULL -> p
        // Coarser guided filter and a gentler look: still locally tone mapped,
        // just cheaper. Most of the perceptual benefit survives this step.
        Tier.REDUCED -> p.copy(ltmStrength = p.ltmStrength * 0.8f, clarity = p.clarity * 0.7f, definition = 0f)
        Tier.GLOBAL_ONLY -> p.copy(ltmStrength = 0f, clarity = 0f, sharpen = 0f, definition = 0f)
        Tier.PASSTHROUGH -> p.copy(ltmStrength = 0f, clarity = 0f, sharpen = 0f, definition = 0f, enabled = false)
    }

    /** Guided-filter downsample factor; coarser costs less.  */
    fun ltmScale(): Int = if (tier == Tier.REDUCED) 16 else 8
}
