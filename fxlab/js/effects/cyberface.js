import { FACE_TESSELATION } from '../vision.js';
import { scratch } from './shared.js';

// Power eyes. What makes glowing eyes look real in film comps (and fake in filters):
//  - the light comes FROM the iris and is clipped by the eyelids: the emitter is the
//    iris disc intersected with the eye opening, so a blink or a squint shuts it
//    (MediaPipe's eyeBlink blendshape drives it as well);
//  - it is HDR: the core is many times brighter than skin, so bloom spreads it and
//    the scene relight casts it onto lids, brow and cheek (light spill);
//  - it has a life: an unsteady 'heartbeat' flicker, and a camera-like afterglow so a
//    turning head drags streaks of light behind the eyes;
//  - a faint anamorphic flare, as a lens would make of a small bright source.
// The face mesh is a brief wireframe scan, then gone (it is the "lock-on", not a look).

const HUES = { Amber: [1.0, 0.55, 0.12], Red: [1.0, 0.13, 0.08], Cyan: [0.2, 0.85, 1.0], Violet: [0.65, 0.3, 1.0] };
const LEFT_EYE = [33, 7, 163, 144, 145, 153, 154, 155, 133, 173, 157, 158, 159, 160, 161, 246];
const RIGHT_EYE = [362, 382, 381, 380, 374, 373, 390, 249, 263, 466, 388, 387, 386, 385, 384, 398];

export default {
  id: 'cyberface',
  name: 'Power eyes',
  blurb: 'Your eyes ignite from within - light spills onto your face and trails as you move.',
  needs: ['face'],
  sound: 'eyes',
  look: { spill: 1.4, glow: 0.7, decay: 0.78, shoulder: 0.85 },
  params: [
    { id: 'color', label: 'Colour', type: 'select', options: Object.keys(HUES), value: 'Red' },
    { id: 'power', label: 'Intensity', min: 0, max: 12, step: 0.1, value: 6 },
    { id: 'iris', label: 'Iris size', min: 0.6, max: 1.8, step: 0.01, value: 1.1 },
    { id: 'flare', label: 'Lens flare', min: 0, max: 2, step: 0.01, value: 0.8 },
    { id: 'trail', label: 'Motion trail', min: 0, max: 0.95, step: 0.01, value: 0.78 },
    { id: 'pulse', label: 'Pulse', min: 0, max: 1, step: 0.01, value: 0.35 },
    { id: 'scan', label: 'Scan time (s)', min: 0, max: 3, step: 0.05, value: 1.1 },
  ],
  actions: [{ id: 'rescan', label: 'Rescan' }],
  action(id, c) { if (id === 'rescan') c.state.t0 = -1; },

  render(c) {
    const { g2, W, H, t, p, state, vision, sfx, post } = c;
    c.look = { decay: p.trail };
    const f = vision.face();
    if (!f || f.length < 478) { sfx.loop('eyes', 0); state.t0 = undefined; c.status('show your face'); return; }
    if (state.t0 === undefined || state.t0 < 0) { state.t0 = t; sfx.play('scan'); }
    const age = t - state.t0;
    const P = (i) => [f[i].x * W, f[i].y * H];

    // Brief lock-on scan (drawn as plain overlay, not light).
    if (age < p.scan + 0.4) {
      const ys = f.map((l) => l.y * H); const top = Math.min(...ys), bot = Math.max(...ys);
      const sweep = top + (bot - top + 30) * Math.min(1, age / Math.max(0.01, p.scan));
      const fade = age < p.scan ? 1 : 1 - (age - p.scan) / 0.4;
      g2.save(); g2.lineWidth = 0.7;
      for (const { start, end } of FACE_TESSELATION) {
        const a = P(start), b = P(end); const y = (a[1] + b[1]) / 2;
        if (y > sweep) continue;
        g2.strokeStyle = `rgba(62,240,255,${Math.max(0.05, 1 - (sweep - y) / 50) * 0.8 * fade})`;
        g2.beginPath(); g2.moveTo(...a); g2.lineTo(...b); g2.stroke();
      }
      g2.restore();
    }

    // Eye light: drawn onto a canvas, then added to HDR light at high gain.
    const light = scratch(state, 'light', W, H); const lg = light.getContext('2d');
    lg.globalCompositeOperation = 'source-over'; lg.clearRect(0, 0, W, H);
    const blend = vision.faceBlend || {};
    const col = HUES[p.color];
    const ignite = Math.min(1, Math.max(0, (age - p.scan * 0.7) / 0.5));
    // An unsteady pulse: two incommensurate sines plus a heartbeat-like double bump.
    const beat = Math.pow(Math.max(0, Math.sin(t * 7.3)), 12) + 0.6 * Math.pow(Math.max(0, Math.sin(t * 7.3 - 0.9)), 12);
    const pulse = 1 - p.pulse * 0.35 + p.pulse * (0.15 * Math.sin(t * 2.3) * Math.sin(t * 3.7) + 0.35 * beat);
    let total = 0;
    for (const [ring, ic, ie, blinkKey] of [[LEFT_EYE, 468, 469, 'eyeBlinkLeft'], [RIGHT_EYE, 473, 474, 'eyeBlinkRight']]) {
      const open = 1 - Math.min(1, (blend[blinkKey] || 0) * 1.2);
      const [x, y] = P(ic); const [ex, ey] = P(ie);
      const r = Math.max(2, Math.hypot(ex - x, ey - y)) * p.iris;
      lg.save();
      // Clip to the eye opening: the lids occlude the light, as they would a real one.
      lg.beginPath(); ring.forEach((i, k) => (k ? lg.lineTo(...P(i)) : lg.moveTo(...P(i)))); lg.closePath(); lg.clip();
      const k = ignite * open * pulse;
      const gr = lg.createRadialGradient(x, y, 0, x, y, r * 1.6);
      gr.addColorStop(0, `rgba(255,255,255,${Math.min(1, k)})`);
      gr.addColorStop(0.35, `rgba(${col.map((v) => Math.round(v * 255)).join(',')},${Math.min(1, k)})`);
      gr.addColorStop(1, `rgba(${col.map((v) => Math.round(v * 255)).join(',')},0)`);
      lg.fillStyle = gr; lg.fillRect(x - r * 2, y - r * 2, r * 4, r * 4);
      lg.restore();
      // Anamorphic flare: a thin horizontal streak, outside the lid clip.
      if (p.flare > 0 && k > 0.01) {
        lg.save(); lg.translate(x, y); lg.scale(1, 0.05);
        const L = r * 18 * p.flare;
        const s = lg.createRadialGradient(0, 0, 0, 0, 0, L);
        s.addColorStop(0, `rgba(${col.map((v) => Math.round(v * 255)).join(',')},${0.25 * k})`);
        s.addColorStop(1, 'rgba(0,0,0,0)');
        lg.fillStyle = s; lg.beginPath(); lg.arc(0, 0, L, 0, 7); lg.fill(); lg.restore();
      }
      total += k;
    }
    // Into HDR: the core lands at `power` x paper white; also into the afterglow so a
    // moving head streaks.
    const g = [p.power, p.power, p.power];
    post.addCanvas(light, post.emis, g);
    post.addCanvas(light, post.inject, g.map((v) => v * 0.25));
    sfx.loop('eyes', Math.min(1, total / 2));
    c.status(age < p.scan ? 'scanning' : 'eyes lit');
  },
  stop(c) { c.sfx.loop('eyes', 0); },
};
