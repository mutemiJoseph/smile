// smile's sound-effects package: every sound is synthesised, so there is nothing to
// license, nothing to download, and the same algorithm runs in the app (see
// fx/FlameSound.kt). Each sound works live (driven by an effect) and can be
// rendered offline to a WAV for the package.

function noiseBuffer(ac, seconds = 2, type = 'white') {
  const n = Math.floor(ac.sampleRate * seconds);
  const buf = ac.createBuffer(1, n, ac.sampleRate);
  const d = buf.getChannelData(0);
  let b = 0;
  for (let i = 0; i < n; i++) {
    const w = Math.random() * 2 - 1;
    if (type === 'brown') { b = (b + 0.02 * w) / 1.02; d[i] = b * 3.5; } else d[i] = w;
  }
  return buf;
}

function loopNoise(ac, type) {
  const s = ac.createBufferSource();
  s.buffer = noiseBuffer(ac, 3, type);
  s.loop = true;
  s.start();
  return s;
}

/** A short filtered noise burst: crackles, zaps, clicks. */
function burst(ac, out, when, { freq = 2000, q = 4, dur = 0.05, gain = 0.6, type = 'bandpass', pitchDrop = 0 }) {
  const src = ac.createBufferSource();
  src.buffer = noiseBuffer(ac, Math.max(dur * 2, 0.05));
  const f = ac.createBiquadFilter();
  f.type = type; f.frequency.setValueAtTime(freq, when); f.Q.value = q;
  if (pitchDrop) f.frequency.exponentialRampToValueAtTime(Math.max(60, freq * pitchDrop), when + dur);
  const g = ac.createGain();
  g.gain.setValueAtTime(gain, when);
  g.gain.exponentialRampToValueAtTime(0.0001, when + dur);
  src.connect(f).connect(g).connect(out);
  src.start(when); src.stop(when + dur + 0.05);
}

/** Schedules random events ahead of time; works live (rolling) and offline (all at once). */
function scheduler(ac, ratePerSec, fire, offlineDuration) {
  if (offlineDuration) {
    let t = 0;
    while (t < offlineDuration) { t += -Math.log(1 - Math.random()) / ratePerSec(); fire(t); }
    return { stop() {} };
  }
  let next = ac.currentTime + 0.05;
  const id = setInterval(() => {
    while (next < ac.currentTime + 0.2) { fire(next); next += -Math.log(1 - Math.random()) / Math.max(0.1, ratePerSec()); }
  }, 50);
  return { stop() { clearInterval(id); } };
}

// ------------------------------------------------------------------ sound designs
export const SOUNDS = {
  fire: {
    name: 'Fire loop', kind: 'loop', seconds: 6,
    note: 'Deep brown-noise roar + hiss + random crackle. Surges when first lit, then settles to a low roar.',
    build(ac, out, offline) {
      const level = ac.createGain(); level.gain.value = offline ? 1 : 0; level.connect(out);
      // Two noise bands: a deep body (low-pass) and an airy hiss (band-pass) - a real
      // fire is both. The hiss rides a slow LFO so the roar breathes.
      const body = loopNoise(ac, 'brown');
      const lp = ac.createBiquadFilter(); lp.type = 'lowpass'; lp.frequency.value = 420; lp.Q.value = 0.7;
      const bodyG = ac.createGain(); bodyG.gain.value = 0.8;
      body.connect(lp).connect(bodyG).connect(level);
      const hiss = loopNoise(ac, 'white');
      const bp = ac.createBiquadFilter(); bp.type = 'bandpass'; bp.frequency.value = 1600; bp.Q.value = 0.5;
      const hissG = ac.createGain(); hissG.gain.value = 0.12;
      hiss.connect(bp).connect(hissG).connect(level);
      const breathe = ac.createOscillator(); breathe.frequency.value = 2.3;
      const bg = ac.createGain(); bg.gain.value = 0.05; breathe.connect(bg).connect(hissG.gain); breathe.start();
      // Onset surge handled in level(): when first lit, the roar overshoots then settles.
      let lv = offline ? 1 : 0, lit = offline;
      const sch = scheduler(ac, () => 6 + 14 * lv, (t) =>
        burst(ac, level, t, { freq: 700 + Math.random() * 3600, q: 5 + Math.random() * 12,
          dur: 0.015 + Math.random() * 0.07, gain: 0.2 + Math.random() * 0.55 }), offline);
      return {
        level(v) {
          const now = ac.currentTime;
          if (v > 0.25 && !lit) {
            // Surge then settle: jump to ~1.7x, decay to v over ~0.9 s.
            lit = true;
            level.gain.cancelScheduledValues(now);
            level.gain.setValueAtTime(Math.max(level.gain.value, 0.01), now);
            level.gain.linearRampToValueAtTime(v * 1.7, now + 0.12);
            level.gain.exponentialRampToValueAtTime(Math.max(v, 0.05), now + 0.95);
          } else if (v <= 0.1) {
            lit = false; level.gain.setTargetAtTime(v, now, 0.12);
          } else if (lit) {
            level.gain.setTargetAtTime(v, now, 0.2);
          }
          lv = v;
        },
        stop() { sch.stop(); body.stop(); hiss.stop(); breathe.stop(); },
      };
    },
  },
  ignite: {
    name: 'Ignition whoomph', kind: 'oneshot', seconds: 1.3,
    note: 'The fast "whoomph" of fire catching: a low-passed noise body that punches in and falls away, with crackle on top.',
    play(ac, out, when = ac.currentTime) {
      // Body: a thick low band that snaps up and decays - the pressure of ignition.
      const s = ac.createBufferSource(); s.buffer = noiseBuffer(ac, 1.3, 'brown');
      const f = ac.createBiquadFilter(); f.type = 'lowpass';
      f.frequency.setValueAtTime(300, when); f.frequency.exponentialRampToValueAtTime(1800, when + 0.1);
      f.frequency.exponentialRampToValueAtTime(500, when + 0.9);
      const g = ac.createGain();
      g.gain.setValueAtTime(0.0001, when); g.gain.exponentialRampToValueAtTime(1.4, when + 0.07);
      g.gain.exponentialRampToValueAtTime(0.0001, when + 1.0);
      s.connect(f).connect(g).connect(out); s.start(when); s.stop(when + 1.3);
      // Crackle burst riding the whoomph.
      for (let i = 0; i < 10; i++) burst(ac, out, when + 0.02 + Math.random() * 0.5,
        { freq: 800 + Math.random() * 3500, q: 6, dur: 0.02 + Math.random() * 0.05, gain: 0.3 + Math.random() * 0.4 });
    },
  },
  electric: {
    name: 'Electric crackle', kind: 'loop', seconds: 5,
    note: 'A continuous arc: a bed of fizzing high-passed static plus dense random snaps, with a faint low arc rumble. No pitched tone.',
    build(ac, out, offline) {
      const level = ac.createGain(); level.gain.value = offline ? 1 : 0; level.connect(out);
      // Fizz bed: white noise, high-passed, flickering - the hiss of a live arc.
      const fizz = loopNoise(ac, 'white');
      const hp = ac.createBiquadFilter(); hp.type = 'bandpass'; hp.frequency.value = 3200; hp.Q.value = 0.4;
      const fg = ac.createGain(); fg.gain.value = 0.05;
      fizz.connect(hp).connect(fg).connect(level);
      // Fast random flicker on the fizz so it sputters rather than hisses steadily.
      const flick = loopNoise(ac, 'white'); const flp = ac.createBiquadFilter(); flp.type = 'lowpass'; flp.frequency.value = 30;
      const flg = ac.createGain(); flg.gain.value = 0.12; flick.connect(flp).connect(flg).connect(fg.gain);
      // Faint low rumble of the discharge.
      const rumble = loopNoise(ac, 'brown'); const rlp = ac.createBiquadFilter(); rlp.type = 'lowpass'; rlp.frequency.value = 160;
      const rg = ac.createGain(); rg.gain.value = 0.06; rumble.connect(rlp).connect(rg).connect(level);
      let lv = offline ? 1 : 0;
      // Dense snaps: short, bright, resonant - the individual sparks. Rate rises with level.
      const sch = scheduler(ac, () => 45 + 110 * lv, (t) =>
        burst(ac, level, t, { freq: 900 + Math.random() * 5000, q: 3 + Math.random() * 7,
          dur: 0.003 + Math.random() * 0.016, gain: 0.35 + Math.random() * 0.65, type: 'bandpass' }), offline);
      return {
        level(v) { lv = v; level.gain.setTargetAtTime(v, ac.currentTime, 0.05); },
        stop() { sch.stop(); fizz.stop(); flick.stop(); rumble.stop(); },
      };
    },
  },
  zap: {
    name: 'Lightning crack', kind: 'oneshot', seconds: 0.7,
    note: 'A sharp broadband CRACK, a scatter of sparks, and a short low thump. No pitched sweep - that read as a laser.',
    play(ac, out, when = ac.currentTime) {
      // The crack: a very short full-band noise transient.
      const c = ac.createBufferSource(); c.buffer = noiseBuffer(ac, 0.08, 'white');
      const cg = ac.createGain(); cg.gain.setValueAtTime(1.0, when); cg.gain.exponentialRampToValueAtTime(0.0001, when + 0.07);
      const cf = ac.createBiquadFilter(); cf.type = 'highpass'; cf.frequency.value = 1200;
      c.connect(cf).connect(cg).connect(out); c.start(when); c.stop(when + 0.1);
      // Spark scatter: a handful of fast snaps over the next ~0.25 s.
      for (let i = 0; i < 8; i++) burst(ac, out, when + 0.01 + Math.random() * 0.22,
        { freq: 2000 + Math.random() * 6000, q: 3, dur: 0.005 + Math.random() * 0.02, gain: 0.3 + Math.random() * 0.5, type: 'bandpass' });
      // Low thump: the body of the discharge, a short filtered-noise thud (not a tone).
      const th = ac.createBufferSource(); th.buffer = noiseBuffer(ac, 0.3, 'brown');
      const tf = ac.createBiquadFilter(); tf.type = 'lowpass'; tf.frequency.setValueAtTime(220, when); tf.frequency.exponentialRampToValueAtTime(70, when + 0.25);
      const tg = ac.createGain(); tg.gain.setValueAtTime(0.0001, when); tg.gain.exponentialRampToValueAtTime(0.5, when + 0.02); tg.gain.exponentialRampToValueAtTime(0.0001, when + 0.3);
      th.connect(tf).connect(tg).connect(out); th.start(when); th.stop(when + 0.32);
    },
  },
  scan: {
    name: 'Tracking scan', kind: 'oneshot', seconds: 1.6,
    note: 'A rising sine sweep under a run of digital blips: the target lock-on.',
    play(ac, out, when = ac.currentTime) {
      const o = ac.createOscillator(); o.type = 'sine';
      o.frequency.setValueAtTime(220, when); o.frequency.exponentialRampToValueAtTime(1760, when + 1.1);
      const g = ac.createGain(); g.gain.setValueAtTime(0.0001, when);
      g.gain.exponentialRampToValueAtTime(0.18, when + 0.1); g.gain.exponentialRampToValueAtTime(0.0001, when + 1.3);
      o.connect(g).connect(out); o.start(when); o.stop(when + 1.4);
      for (let i = 0; i < 9; i++) {
        const b = ac.createOscillator(); b.type = 'square'; b.frequency.value = 1200 + i * 180;
        const bg = ac.createGain(); const t = when + 0.1 + i * 0.12;
        bg.gain.setValueAtTime(0.0001, t); bg.gain.exponentialRampToValueAtTime(0.08, t + 0.005);
        bg.gain.exponentialRampToValueAtTime(0.0001, t + 0.05);
        b.connect(bg).connect(out); b.start(t); b.stop(t + 0.06);
      }
    },
  },
  cloak: {
    name: 'Cloak engage', kind: 'oneshot', seconds: 2.2,
    note: 'Reverse-swell shimmer: band-passed noise rising into a glassy chord.',
    play(ac, out, when = ac.currentTime) {
      const s = ac.createBufferSource(); s.buffer = noiseBuffer(ac, 2.2);
      const f = ac.createBiquadFilter(); f.type = 'bandpass'; f.Q.value = 3;
      f.frequency.setValueAtTime(400, when); f.frequency.exponentialRampToValueAtTime(6000, when + 1.2);
      const g = ac.createGain(); g.gain.setValueAtTime(0.0001, when);
      g.gain.exponentialRampToValueAtTime(0.5, when + 1.1); g.gain.exponentialRampToValueAtTime(0.0001, when + 1.6);
      s.connect(f).connect(g).connect(out); s.start(when); s.stop(when + 2.2);
      [880, 1318.5, 1760].forEach((fr, i) => {
        const o = ac.createOscillator(); o.type = 'sine'; o.frequency.value = fr;
        const og = ac.createGain(); const t = when + 1.0 + i * 0.04;
        og.gain.setValueAtTime(0.0001, t); og.gain.exponentialRampToValueAtTime(0.08, t + 0.05);
        og.gain.exponentialRampToValueAtTime(0.0001, t + 1.1);
        o.connect(og).connect(out); o.start(t); o.stop(t + 1.2);
      });
    },
  },
  shimmer: {
    name: 'Cloak shimmer loop', kind: 'loop', seconds: 5,
    note: 'Quiet, slowly beating high band of noise while something is invisible.',
    build(ac, out, offline) {
      const level = ac.createGain(); level.gain.value = offline ? 1 : 0; level.connect(out);
      const n = loopNoise(ac);
      const f = ac.createBiquadFilter(); f.type = 'bandpass'; f.frequency.value = 5200; f.Q.value = 8;
      const g = ac.createGain(); g.gain.value = 0.12;
      const lfo = ac.createOscillator(); lfo.frequency.value = 0.7; const lg = ac.createGain(); lg.gain.value = 0.08;
      lfo.connect(lg).connect(g.gain); lfo.start();
      n.connect(f).connect(g).connect(level);
      return { level(v) { level.gain.setTargetAtTime(v, ac.currentTime, 0.2); }, stop() { n.stop(); lfo.stop(); } };
    },
  },
  eyes: {
    name: 'Power-eyes hum', kind: 'loop', seconds: 4,
    note: 'Charged low drone with a slow pitch wobble.',
    build(ac, out, offline) {
      const level = ac.createGain(); level.gain.value = offline ? 1 : 0; level.connect(out);
      const o1 = ac.createOscillator(); o1.type = 'sawtooth'; o1.frequency.value = 73.4;
      const o2 = ac.createOscillator(); o2.type = 'sine'; o2.frequency.value = 146.8;
      const f = ac.createBiquadFilter(); f.type = 'lowpass'; f.frequency.value = 700;
      const g = ac.createGain(); g.gain.value = 0.16;
      const lfo = ac.createOscillator(); lfo.frequency.value = 3; const lg = ac.createGain(); lg.gain.value = 4;
      lfo.connect(lg).connect(o1.frequency); lfo.start();
      o1.connect(f); o2.connect(f); f.connect(g).connect(level); o1.start(); o2.start();
      return { level(v) { level.gain.setTargetAtTime(v, ac.currentTime, 0.1); }, stop() { o1.stop(); o2.stop(); lfo.stop(); } };
    },
  },
};

// ------------------------------------------------------------------ live engine
export class Sfx {
  constructor() { this.ac = null; this.loops = {}; this.enabled = true; this.master = null; this.stream = null; }

  /** Audio must start from a user gesture; call from a click handler. */
  unlock() {
    if (this.ac) { this.ac.resume(); return; }
    this.ac = new AudioContext();
    this.master = this.ac.createGain();
    this.master.gain.value = 0.8;
    this.master.connect(this.ac.destination);
    this.stream = this.ac.createMediaStreamDestination();   // for recordings
    this.master.connect(this.stream);
  }

  setEnabled(on) { this.enabled = on; if (this.master) this.master.gain.value = on ? 0.8 : 0; }

  /** Continuous sound at a level 0..1; created on first use, silenced at 0. */
  loop(id, level) {
    if (!this.ac) return;
    if (!this.loops[id]) { if (level <= 0.001) return; this.loops[id] = SOUNDS[id].build(this.ac, this.master, false); }
    this.loops[id].level(level);
  }

  play(id) { if (this.ac && this.enabled) SOUNDS[id].play(this.ac, this.master); }

  stopAll() { Object.values(this.loops).forEach((l) => l.stop()); this.loops = {}; }
}

// ------------------------------------------------------------------ WAV export
export async function renderWav(id) {
  const def = SOUNDS[id];
  const rate = 44100;
  const ac = new OfflineAudioContext(1, Math.ceil(def.seconds * rate), rate);
  const out = ac.createGain(); out.gain.value = 0.9; out.connect(ac.destination);
  if (def.kind === 'loop') {
    def.build(ac, out, def.seconds);
    // Loops get a fade in/out so the exported file can be looped cleanly.
    out.gain.setValueAtTime(0, 0); out.gain.linearRampToValueAtTime(0.9, 0.3);
    out.gain.setValueAtTime(0.9, def.seconds - 0.3); out.gain.linearRampToValueAtTime(0, def.seconds);
  } else def.play(ac, out, 0.02);
  const buf = await ac.startRendering();
  return encodeWav(buf.getChannelData(0), rate);
}

function encodeWav(samples, rate) {
  const bytes = new ArrayBuffer(44 + samples.length * 2);
  const v = new DataView(bytes);
  const str = (o, s) => [...s].forEach((c, i) => v.setUint8(o + i, c.charCodeAt(0)));
  str(0, 'RIFF'); v.setUint32(4, 36 + samples.length * 2, true); str(8, 'WAVE');
  str(12, 'fmt '); v.setUint32(16, 16, true); v.setUint16(20, 1, true); v.setUint16(22, 1, true);
  v.setUint32(24, rate, true); v.setUint32(28, rate * 2, true); v.setUint16(32, 2, true); v.setUint16(34, 16, true);
  str(36, 'data'); v.setUint32(40, samples.length * 2, true);
  for (let i = 0; i < samples.length; i++) v.setInt16(44 + i * 2, Math.max(-1, Math.min(1, samples[i])) * 32767, true);
  return new Blob([bytes], { type: 'audio/wav' });
}
