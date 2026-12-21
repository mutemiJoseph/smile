package io.giktek.smile.fx

import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.sqrt

/** Levels and character of the synthesised sounds: no clipping, and noise rather than a tone. */
class EffectSynthsTest {
    private class Stats(val rms: Float, val peak: Float, val zcr: Float, val zcrSpread: Float)

    private fun measure(seconds: Float, next: () -> Float): Stats {
        val n = (seconds * SoundLoop.RATE).toInt()
        val s = FloatArray(n) { next() }
        val win = SoundLoop.RATE / 20
        val rates = (0 until n / win).map { w ->
            (1 until win).count { i -> (s[w * win + i] > 0f) != (s[w * win + i - 1] > 0f) } / win.toFloat()
        }
        val mean = rates.average().toFloat()
        val spread = sqrt(rates.map { (it - mean) * (it - mean) }.average().toFloat())
        return Stats(sqrt(s.map { it * it }.average().toFloat()), s.maxOf { abs(it) }, mean, spread)
    }

    @Test fun fireSurgesThenSettles() {
        val f = FlameSynth(); f.setLevel(1f)
        repeat(SoundLoop.RATE / 3) { f.next() }
        f.ignite()
        val onset = measure(0.8f) { f.next() }
        val settled = measure(3f) { f.next() }.let { measure(1f) { f.next() } }
        println("fire onset rms ${onset.rms} peak ${onset.peak}; settled rms ${settled.rms} peak ${settled.peak} zcr ${settled.zcr}")
        assertTrue("onset louder than settled", onset.rms > settled.rms * 1.2f)
        assertTrue("onset does not clip", onset.peak < 1.0f)
        assertTrue("audible", settled.rms > 0.03f)
    }

    @Test fun electricIsCrackleNotATone() {
        val e = ElectricSynth(); e.setLevel(0.8f)
        repeat(SoundLoop.RATE) { e.next() }
        val bed = measure(3f) { e.next() }
        e.zap()
        val zap = measure(0.3f) { e.next() }
        println("electric rms ${bed.rms} peak ${bed.peak} zcr ${bed.zcr} spread ${bed.zcrSpread}; zap rms ${zap.rms} peak ${zap.peak}")
        assertTrue("crackle does not clip", bed.peak < 1.0f)
        assertTrue("zap does not clip hard", zap.peak < 1.2f)
        assertTrue("audible", bed.rms > 0.03f)
        assertTrue("zap stands out", zap.rms > bed.rms * 1.3f)
        assertTrue("broadband: a tone has near-zero spread", bed.zcr > 0.08f && bed.zcrSpread > 0.01f)
    }
}
