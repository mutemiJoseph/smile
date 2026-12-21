package io.giktek.smile.fx

import kotlin.math.exp
import kotlin.math.sin
import kotlin.random.Random

/**
 * Fire, synthesised to the FX Lab's design (fxlab/js/audio.js):
 *  - roar: brown noise, low-passed - the airflow of the flame itself;
 *  - hiss: band-passed white noise that breathes at ~2.3 Hz, the gas tearing;
 *  - crackle: sparse resonant pops at random spacing, so it never sounds like a loop;
 *  - ignition: a thick "whoomph" that punches in and falls away.
 *
 * When the fire catches the roar surges to about 1.7x, then settles to a low roar.
 */
class FlameSynth(private val rate: Int = SoundLoop.RATE) : SoundLoop.Synth {
    @Volatile private var level = 0f
    @Volatile private var whoosh = false
    private val rnd = Random(7)
    private var brown = 0f; private var lp = 0f; private var lvl = 0f
    private val hiss = Resonator(1600f, 0.7f, rate)
    private var breathe = 0f
    private var crack = 0f; private val crackRes = Resonator(2000f, 8f, rate)
    private var wEnv = 0f; private var wLp = 0f; private var wPhase = 0f; private var wBrown = 0f
    private var surge = 0f; private var lit = false

    override fun setLevel(v: Float) { level = v.coerceIn(0f, 1f) }
    fun ignite() { whoosh = true }

    private companion object { const val MASTER = 0.25f }   // measured: peak under full scale

    override fun next(): Float {
        lvl += (level - lvl) * 0.0008f
        if (lvl > 0.25f && !lit) { lit = true; surge = 1f }
        if (lvl < 0.1f) lit = false
        surge -= surge / (0.9f * rate)
        val w = rnd.nextFloat() * 2f - 1f
        brown = (brown + w * 0.02f) * 0.998f
        lp += (brown - lp) * 0.08f
        var s = lp * 3.2f * lvl * (1f + 0.8f * surge)
        breathe += 2.3f / rate; if (breathe > 1f) breathe -= 1f
        s += hiss.run(w) * 0.05f * (1f + 0.5f * sin(breathe * 6.2832f)) * lvl
        if (rnd.nextFloat() < (6f + 14f * lvl) / rate) {
            crack = 0.3f + rnd.nextFloat() * 0.7f
            crackRes.tune(700f + rnd.nextFloat() * 3600f, 5f + rnd.nextFloat() * 12f)
        }
        if (crack > 0.001f) {
            s += crackRes.run(w * crack) * 1.4f * lvl
            crack *= 0.9975f
        }
        if (whoosh) { whoosh = false; wEnv = 1f; wPhase = 0f }
        if (wEnv > 0f) {
            wPhase += 1f / rate
            val swell = (wPhase / 0.07f).coerceAtMost(1f) * exp(-wPhase * 4.2f)
            wBrown = (wBrown + w * 0.06f) * 0.995f
            val open = 0.05f + 0.28f * (if (wPhase < 0.1f) wPhase / 0.1f else (1f - (wPhase - 0.1f) / 0.8f).coerceAtLeast(0f))
            wLp += (wBrown - wLp) * open
            s += wLp * swell * 3.2f
            if (wPhase > 1f) wEnv = 0f
        }
        return s * MASTER
    }
}

/**
 * The live arc, to the lab's design: no pitched tone anywhere, because a pitched sweep is
 * what reads as a laser. A sputtering bed of fizz, a faint low rumble, and dense snaps -
 * each snap a few milliseconds of noise through a random resonance. [zap] is the crack
 * of a reconnect: a broadband transient, scattered sparks and a short low thump.
 */
class ElectricSynth(private val rate: Int = SoundLoop.RATE) : SoundLoop.Synth {
    private class Snap(rate: Int) {
        val res = Resonator(2000f, 5f, rate); var gain = 0f; var decay = 0f
    }

    @Volatile private var level = 0f
    @Volatile private var zapNow = false
    private val rnd = Random(3)
    private var lvl = 0f
    private val fizz = Resonator(3200f, 0.4f, rate)
    private var flick = 0f
    private var brown = 0f; private var rumble = 0f
    private val snaps = Array(12) { Snap(rate) }
    private var crack = 0f; private var hpLast = 0f; private var hp = 0f
    private var zapSparks = 0; private var nextSpark = 0
    private var thump = 0f; private var thumpLp = 0f

    override fun setLevel(v: Float) { level = v.coerceIn(0f, 1f) }
    fun zap() { zapNow = true }

    private companion object { const val MASTER = 0.35f }   // measured: peak under full scale

    private fun snap(freq: Float, q: Float, durS: Float, gain: Float) {
        val s = snaps.minBy { it.gain }
        s.res.tune(freq, q); s.gain = gain
        // Exponential fall to -80 dB over the duration.
        s.decay = exp(-9.2f / (durS * rate))
    }

    override fun next(): Float {
        lvl += (level - lvl) * 0.002f
        val w = rnd.nextFloat() * 2f - 1f
        // Sputter: 30 Hz low-passed noise wobbling the fizz.
        flick += ((rnd.nextFloat() * 2f - 1f) - flick) * 0.042f
        var s = fizz.run(w) * (0.09f + flick * 0.5f).coerceAtLeast(0f) * lvl
        brown = (brown + w * 0.02f) * 0.998f
        rumble += (brown - rumble) * 0.022f
        s += rumble * 1.2f * lvl
        if (rnd.nextFloat() < (45f + 110f * lvl) * (if (lvl > 0.02f) 1f else 0f) / rate) {
            snap(900f + rnd.nextFloat() * 5000f, 3f + rnd.nextFloat() * 7f,
                0.003f + rnd.nextFloat() * 0.016f, (0.35f + rnd.nextFloat() * 0.65f) * lvl)
        }
        if (zapNow) {
            zapNow = false; crack = 1f; thump = 1f; zapSparks = 8; nextSpark = 0
        }
        if (zapSparks > 0 && --nextSpark <= 0) {
            zapSparks--
            nextSpark = (rnd.nextFloat() * 0.05f * rate).toInt() + 1
            snap(2000f + rnd.nextFloat() * 5000f, 3f, 0.005f + rnd.nextFloat() * 0.02f, 0.3f + rnd.nextFloat() * 0.5f)
        }
        for (sn in snaps) if (sn.gain > 0.0005f) {
            s += sn.res.run(w * sn.gain) * 1.3f
            sn.gain *= sn.decay
        }
        if (crack > 0.001f) {
            // A first difference is a cheap high-pass: the crack has no body, only edge.
            hp = w - hpLast; hpLast = w
            s += hp * crack * 0.5f
            crack *= exp(-9.2f / (0.07f * rate))
        }
        if (thump > 0.001f) {
            thumpLp += (brown - thumpLp) * 0.04f
            s += thumpLp * thump * 5f
            thump *= exp(-6f / (0.3f * rate))
        }
        return s * MASTER
    }
}

/** A band-pass resonator (Chamberlin state-variable filter). */
class Resonator(freq: Float, q: Float, private val rate: Int) {
    private var f = 0f; private var damp = 0f; private var low = 0f; private var band = 0f
    init { tune(freq, q) }
    fun tune(freq: Float, q: Float) {
        f = (2f * sin(Math.PI.toFloat() * freq / rate)).coerceAtMost(0.95f)
        damp = (1f / q).coerceAtMost(1.9f)
    }
    fun run(x: Float): Float {
        low += f * band
        val high = x - low - damp * band
        band += f * high
        return band
    }
}
