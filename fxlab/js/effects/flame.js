import { FireSim, FIRE_LIGHT, VSCALE } from '../fire.js';

// Palm flame: real fire, simulated.
//
// The palm is a burner. Each frame its emitter is placed on the tracked palm, aligned
// with the palm's surface, and aimed along the palm's 3D normal (from MediaPipe's world
// landmarks): tilt the palm right and the flame leans right, then curls upward as
// buoyancy takes over - the way a real flame leaves a tilted burner. The fluid lives in
// screen space, so moving the hand leaves the fire trailing and licking behind it, and
// the hand's own velocity is fed in so a swipe drags flame with it.
//
// Light: the fire is emitted into the HDR light buffer. Bloom makes it glow, the same
// light warms the hand and anything near it, heat shimmers the air above (heat haze)
// and soot faintly darkens what is behind the smoke.

function sim(c) {
  if (!c.kit.hdrOK) return null;          // signed velocities need float targets
  const s = c.state;
  if (!s.sim) s.sim = new FireSim(c.kit, c.p.detail);
  s.sim.resize(c.W, c.H);
  return s.sim;
}

const LIGHT = (kit) => kit._fireLight || (kit._fireLight = kit.program(`
  precision highp float; varying vec2 vUv;
  ${FIRE_LIGHT}
  void main() { gl_FragColor = vec4(fireLight(vUv), 1.0); }`));

// Heat haze: the air above a flame refracts by its temperature gradient.
const HAZE = (kit) => kit._fireHaze || (kit._fireHaze = kit.program(`
  precision highp float; varying vec2 vUv;
  uniform sampler2D uField; uniform vec2 uPx; uniform float uHaze; uniform float uSmoke; uniform float uTime;
  void main() {
    float l = texture2D(uField, vUv - vec2(uPx.x * 3.0, 0.0)).r, r = texture2D(uField, vUv + vec2(uPx.x * 3.0, 0.0)).r;
    float b = texture2D(uField, vUv - vec2(0.0, uPx.y * 3.0)).r, t = texture2D(uField, vUv + vec2(0.0, uPx.y * 3.0)).r;
    vec2 g = vec2(r - l, t - b);
    float wob = sin(vUv.y * 180.0 - uTime * 14.0) * 0.5 + 0.5;
    vec4 f = texture2D(uField, vUv);
    // Clamp the offset: a strong gradient at the flame edge must shimmer the air, not
    // tear the image (it was pulling a dark notch out of the palm).
    vec2 off = clamp(g * uHaze * (0.6 + 0.4 * wob) * 0.0025, vec2(-0.004), vec2(0.004));
    gl_FragColor = vec4(off, min(f.b * uSmoke, 0.6), 1.0);
  }`));

export default {
  id: 'flame',
  name: 'Hand flame',
  blurb: 'Simulated fire engulfing your hand, open or closed. Tilt it and the fire leans; swipe and it trails.',
  needs: ['hand'],
  sound: 'fire',
  look: { spill: 1.1, glow: 0.5, shoulder: 0.82 },
  params: [
    { id: 'size', label: 'Finger width', min: 0.3, max: 2, step: 0.01, value: 1 },
    { id: 'fuel', label: 'Fuel', min: 2, max: 30, step: 0.5, value: 7 },
    { id: 'fingers', label: 'Finger flames', min: 0, max: 1.5, step: 0.01, value: 0.85 },
    { id: 'heat', label: 'Heat', min: 0.5, max: 4, step: 0.05, value: 1.9 },
    { id: 'buoyancy', label: 'Buoyancy', min: 50, max: 900, step: 10, value: 420 },
    { id: 'jet', label: 'Palm push', min: 0, max: 600, step: 10, value: 180 },
    { id: 'turbulence', label: 'Turbulence', min: 0, max: 900, step: 10, value: 320 },
    { id: 'vorticity', label: 'Curl detail', min: 0, max: 60, step: 1, value: 22 },
    { id: 'cool', label: 'Cooling', min: 0.2, max: 4, step: 0.05, value: 1.5 },
    { id: 'burn', label: 'Burn rate', min: 1, max: 20, step: 0.5, value: 7 },
    { id: 'soot', label: 'Soot (yellowness)', min: 0, max: 2, step: 0.01, value: 0.7 },
    { id: 'drag', label: 'Motion drag', min: 0, max: 1.5, step: 0.01, value: 0.6 },
    { id: 'gain', label: 'Brightness', min: 0.5, max: 8, step: 0.1, value: 1.8 },
    { id: 'blue', label: 'Blue root', min: 0, max: 2, step: 0.01, value: 0.55 },
    { id: 'haze', label: 'Heat haze', min: 0, max: 3, step: 0.05, value: 1 },
    { id: 'smoke', label: 'Smoke shade', min: 0, max: 3, step: 0.05, value: 0.6 },
    { id: 'speed', label: 'Time scale', min: 0.3, max: 2, step: 0.01, value: 1 },
    { id: 'hue', label: 'Hue shift', min: 0, max: 1, step: 0.01, value: 0 },
    { id: 'detail', label: 'Sim cells (reload)', min: 128, max: 384, step: 32, value: 224 },
  ],

  render(c) {
    const { kit, W, H, t, dt, p, state, vision, sfx, post } = c;
    const s = sim(c);
    if (!s) { c.status('this browser has no float render targets - fire sim unavailable'); return; }
    state.ign = state.ign || {};
    const hands = vision.handFrames(W, H);

    // Paint the burner: the hand itself. Every finger segment carries its own velocity,
    // so a finger wave ripples through the fire.
    const SC = 4;
    const ew = Math.max(1, Math.round(W / SC)), eh = Math.max(1, Math.round(H / SC));
    const em = state.emitCv || (state.emitCv = document.createElement('canvas'));
    if (em.width !== ew || em.height !== eh) { em.width = ew; em.height = eh; }
    const g = em.getContext('2d');
    g.filter = 'none';
    g.fillStyle = 'rgb(0,128,128)'; g.fillRect(0, 0, ew, eh);   // no fuel, zero velocity
    const enc = (vx, vyUp, w) => `rgb(${Math.round(w * 255)},${Math.round((vx / VSCALE + 0.5) * 255)},${Math.round((vyUp / VSCALE + 0.5) * 255)})`;

    let level = 0;
    hands.slice(0, 2).forEach((h) => {
      const target = h.lost ? 0 : 1;
      const prev = state.ign[h.label] || 0;
      const v = prev + (target - prev) * (1 - Math.exp(-dt * (target > prev ? 6 : 3)));
      state.ign[h.label] = v;
      if (prev < 0.05 && v >= 0.05) sfx.play('ignite');
      level = Math.max(level, v);
      if (v < 0.01) return;
      const n2 = h.normal2;
      // Any hand burns, open or closed, whichever way it faces. The palm's tilt only
      // leans the fire; it never drives it downward, because fire does not hang.
      const fuel = v;
      const jet = { x: n2.x * p.jet, y: Math.max(n2.y, 0.2) * p.jet };
      const vel = (i) => { const q = h.V(i); return { x: q.x * p.drag, y: -q.y * p.drag }; };
      const P = (i) => { const q = h.P(i); return [q.x / SC, q.y / SC]; };
      g.lineCap = 'round'; g.lineJoin = 'round';
      // Palm, with a thick edge: a closed fist is mostly this shape.
      const pv = vel(9);
      g.fillStyle = g.strokeStyle = enc(jet.x + pv.x, jet.y + pv.y, fuel);
      g.lineWidth = (h.size / SC) * 0.3;
      g.beginPath(); [0, 1, 5, 9, 13, 17].forEach((i, k) => (k ? g.lineTo(...P(i)) : g.moveTo(...P(i)))); g.closePath(); g.fill(); g.stroke();
      // Fingers: thinner, slightly less fuel, so tongues of flame lick off each finger.
      const w = (h.size / SC) * 0.2 * p.size;
      [[1, 2, 3, 4], [5, 6, 7, 8], [9, 10, 11, 12], [13, 14, 15, 16], [17, 18, 19, 20]].forEach((f) => {
        for (let k = 0; k < f.length - 1; k++) {
          const a = f[k], b = f[k + 1];
          const va = vel(b);
          g.strokeStyle = enc(jet.x * 0.6 + va.x, jet.y * 0.6 + va.y, fuel * p.fingers * (1 - k * 0.15));
          g.lineWidth = w * (1 - k * 0.12);
          g.beginPath(); g.moveTo(...P(a)); g.lineTo(...P(b)); g.stroke();
        }
      });
    });
    // Soft edges: the fuel feathers off the skin instead of a hard cut-out shape.
    const em2 = state.emitCv2 || (state.emitCv2 = document.createElement('canvas'));
    if (em2.width !== ew || em2.height !== eh) { em2.width = ew; em2.height = eh; }
    const g2b = em2.getContext('2d');
    g2b.filter = 'blur(1.5px)'; g2b.drawImage(em, 0, 0); g2b.filter = 'none';
    state.emitTex = state.emitTex || kit.texture();
    kit.upload(state.emitTex, em2);

    // Fixed sim step so behaviour does not depend on frame rate.
    state.acc = Math.min(0.1, (state.acc || 0) + dt);
    const step = 1 / 60;
    while (state.acc >= step) { s.step(step, t, state.emitTex, p); state.acc -= step; }

    const fieldPx = [1 / s.field.read.w, 1 / s.field.read.h];
    post.emissive();
    LIGHT(kit).use({ uField: s.field.read.tex, uGain: p.gain, uBlue: p.blue, uHue: p.hue, uFieldPx: fieldPx[0] }).draw();
    post.distortion();
    HAZE(kit).use({ uField: s.field.read.tex, uPx: fieldPx, uHaze: p.haze, uSmoke: p.smoke, uTime: t }).draw();
    post.done();

    sfx.loop('fire', level);
    c.status(hands.length ? 'burning' : 'show a hand');
  },

  stop(c) { c.sfx.loop('fire', 0); c.state.sim?.reset(); },
};
