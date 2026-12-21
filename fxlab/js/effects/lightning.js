import { scratch } from './shared.js';

// Lightning on the hand. Bolts are midpoint-displacement fractals: split a segment,
// push the midpoint sideways by a random amount proportional to its length, recurse.
// That one rule gives the jagged, self-similar shape of real discharge; a random
// fork at some splits gives the branches. Every bolt is rebuilt several times a
// second - lightning never holds a shape - which is what makes it feel alive.

function bolt(ax, ay, bx, by, jag, depth, out, branches, branchP) {
  if (depth === 0) { out.push([bx, by]); return; }
  const mx = (ax + bx) / 2, my = (ay + by) / 2;
  const L = Math.hypot(bx - ax, by - ay);
  const nx = -(by - ay) / (L || 1), ny = (bx - ax) / (L || 1);
  const off = (Math.random() - 0.5) * L * jag;
  const px = mx + nx * off, py = my + ny * off;
  bolt(ax, ay, px, py, jag, depth - 1, out, branches, branchP);
  if (branches && Math.random() < branchP && depth > 2) {
    const ang = Math.atan2(by - ay, bx - ax) + (Math.random() - 0.5) * 1.8;
    const bl = L * (0.3 + Math.random() * 0.4);
    const pts = [[px, py]];
    bolt(px, py, px + Math.cos(ang) * bl, py + Math.sin(ang) * bl, jag, depth - 2, pts, null, 0);
    branches.push(pts);
  }
  bolt(px, py, bx, by, jag, depth - 1, out, branches, branchP);
}

function makeBolt(a, b, jag, branchP) {
  const main = [[a[0], a[1]]]; const branches = [];
  bolt(a[0], a[1], b[0], b[1], jag, 6, main, branches, branchP);
  return [main, ...branches];
}

function stroke(g, pts, w, color, blur) {
  g.lineWidth = w; g.strokeStyle = color; g.shadowBlur = blur; g.shadowColor = color;
  g.beginPath(); pts.forEach(([x, y], i) => (i ? g.lineTo(x, y) : g.moveTo(x, y))); g.stroke();
}

/** Draws a set of bolts with the three-layer glow: wide haze, mid glow, white core. */
export function drawBolts(g, bolts, color, width, flash) {
  g.save();
  g.globalCompositeOperation = 'lighter';
  g.lineCap = 'round'; g.lineJoin = 'round';
  for (const set of bolts) {
    set.forEach((pts, i) => {
      const k = i === 0 ? 1 : 0.55;
      // Corona then core; the soft glow comes from the HDR bloom, not canvas shadows.
      stroke(g, pts, width * 2.6 * k, `rgba(${color},${0.35 * flash})`, 0);
      stroke(g, pts, width * 0.8 * k, `rgba(255,255,255,${flash})`, 0);
    });
  }
  g.restore();
}


const COLORS = { 'Thor blue': [0.45, 0.65, 1.0], Violet: [0.75, 0.45, 1.0], Emerald: [0.35, 1.0, 0.65], Red: [1.0, 0.35, 0.3] };
const css = (c) => c.map((v) => Math.round(v * 255)).join(',');

/**
 * Lightning, as light. Real discharge (and the reason filters look fake):
 *  - a CHANNEL forms and is re-struck several times (return strokes) before a new one
 *    forms, so a bolt flickers in place, then jumps - it does not redraw every frame;
 *  - each stroke is a white-hot core wrapped in a coloured corona, and it is far
 *    brighter than anything around it (HDR), so it blooms and LIGHTS the hand;
 *  - the sensor keeps an afterglow of the channel for a few frames.
 */
export default {
  id: 'lightning',
  name: 'Lightning hand',
  blurb: 'Sparks crawl and scatter over your hand, then briefly snap together into one arc.',
  needs: ['hand'],
  sound: 'electric',
  look: { spill: 2.2, glow: 0.8, decay: 0.55, shoulder: 0.82 },
  params: [
    { id: 'color', label: 'Colour', type: 'select', options: Object.keys(COLORS), value: 'Thor blue' },
    { id: 'power', label: 'Intensity', min: 1, max: 12, step: 0.1, value: 5 },
    { id: 'sparks', label: 'Crawling sparks', min: 0, max: 30, step: 1, value: 14 },
    { id: 'sparkLen', label: 'Spark length', min: 0.1, max: 1, step: 0.01, value: 0.32 },
    { id: 'sparkLife', label: 'Spark life (s)', min: 0.02, max: 0.3, step: 0.01, value: 0.08 },
    { id: 'every', label: 'Reconnect every (s)', min: 0.3, max: 4, step: 0.05, value: 1.3 },
    { id: 'hold', label: 'Reconnect hold (s)', min: 0.04, max: 0.5, step: 0.01, value: 0.14 },
    { id: 'jag', label: 'Jaggedness', min: 0.1, max: 0.6, step: 0.01, value: 0.38 },
    { id: 'branch', label: 'Branching', min: 0, max: 0.6, step: 0.01, value: 0.12 },
    { id: 'strikes', label: 'Outward strikes', min: 0, max: 4, step: 1, value: 1 },
    { id: 'width', label: 'Thickness', min: 0.5, max: 3, step: 0.05, value: 1 },
    { id: 'trail', label: 'Afterglow', min: 0, max: 0.9, step: 0.01, value: 0.5 },
  ],

  render(c) {
    const { W, H, t, p, state, vision, sfx, post } = c;
    c.look = { decay: p.trail };
    const hands = vision.handFrames(W, H);
    const light = scratch(state, 'light', W, H); const lg = light.getContext('2d');
    lg.clearRect(0, 0, W, H);
    state.h = state.h || {};
    const color = css(COLORS[p.color]);
    let any = false;
    // Bones of the hand, for scattering sparks over its surface.
    const BONES = [[0, 1], [1, 2], [2, 3], [3, 4], [0, 5], [5, 6], [6, 7], [7, 8], [9, 10], [10, 11], [11, 12],
      [13, 14], [14, 15], [15, 16], [0, 17], [17, 18], [18, 19], [19, 20], [5, 9], [9, 13], [13, 17], [0, 9], [0, 13]];
    hands.forEach((h) => {
      any = true;
      let st = state.h[h.label];
      if (!st) st = state.h[h.label] = { sparks: [], nextJoin: t + 0.2, joinUntil: 0 };
      // A point on the hand: a random spot along a random bone, stored in bone-relative
      // terms so the spark rides the hand as it moves.
      const pick = () => ({ b: BONES[Math.floor(Math.random() * BONES.length)], f: Math.random(), o: (Math.random() - 0.5) * 0.25 });
      const where = (q) => {
        const A = h.P(q.b[0]), B = h.P(q.b[1]);
        const dx = B.x - A.x, dy = B.y - A.y, L = Math.hypot(dx, dy) || 1;
        return [A.x + dx * q.f - (dy / L) * q.o * h.size * 0.4, A.y + dy * q.f + (dx / L) * q.o * h.size * 0.4];
      };
      // Crawl: short-lived sparks, each between two nearby points on the skin.
      st.sparks = st.sparks.filter((sp) => t < sp.until);
      while (st.sparks.length < p.sparks) {
        const a = pick();
        const ang = Math.random() * 6.283, len = h.size * p.sparkLen * (0.4 + Math.random());
        st.sparks.push({ a, ang, len, seed: Math.random() * 1e6, until: t + p.sparkLife * (0.5 + Math.random()) });
      }
      // Reconnect: every so often, one full arc snaps across the fingertips, briefly.
      const tips = [4, 8, 12, 16, 20].map((i) => { const q = h.P(i); return [q.x, q.y]; });
      if (t > st.nextJoin) {
        st.joinUntil = t + p.hold; st.nextJoin = t + p.every * (0.6 + Math.random() * 0.8);
        st.joinSeed = Math.random() * 1e6;
        st.strike = p.strikes > 0 && Math.random() < 0.6 ? { i: Math.floor(Math.random() * 5), ang: (Math.random() - 0.5) * 1.2, len: 1.5 + Math.random() * 2 } : null;
        sfx.play('zap');
      }
      const seeded = (seed, fn) => {
        const rnd = Math.random;
        Math.random = () => { seed = (seed * 16807) % 2147483647; return (seed % 1e6) / 1e6; };
        try { return fn(); } finally { Math.random = rnd; }
      };
      const bolts = [];
      for (const sp of st.sparks) {
        const a = where(sp.a);
        // Re-randomise the path a few times over its life: sparks writhe.
        const z = [a[0] + Math.cos(sp.ang) * sp.len, a[1] + Math.sin(sp.ang) * sp.len];
        bolts.push(seeded(sp.seed + Math.floor(t * 40), () => makeBolt(a, z, p.jag, p.branch * 0.5)));
      }
      let flash = 0.55 + 0.45 * Math.random();
      if (t < st.joinUntil) {
        const k = 1 - (st.joinUntil - t) / p.hold;     // 0..1 through the reconnect
        const strong = Math.exp(-k * 3);
        seeded(st.joinSeed + Math.floor(t * 30), () => {
          for (let i = 0; i < 4; i++) bolts.push(makeBolt(tips[i], tips[i + 1], p.jag, p.branch));
          if (st.strike) {
            const palm = [h.palm.x, h.palm.y], from = tips[st.strike.i];
            const ang = Math.atan2(from[1] - palm[1], from[0] - palm[0]) + st.strike.ang;
            bolts.push(makeBolt(from, [from[0] + Math.cos(ang) * h.size * st.strike.len, from[1] + Math.sin(ang) * h.size * st.strike.len], p.jag * 1.2, p.branch * 1.5));
          }
        });
        flash = 0.6 + 0.4 * strong;
      }
      drawBolts(lg, bolts, color, p.width * Math.max(1, h.size / 90), flash);
    });
    const gain = [p.power, p.power, p.power];
    post.addCanvas(light, post.emis, gain);
    post.addCanvas(light, post.inject, gain.map((v) => v * 0.35));
    sfx.loop('electric', any ? 0.8 : 0);
    c.status(any ? 'charged' : 'show a hand');
  },

  sprite: {
    w: 384, h: 384, frames: 16, fps: 16, canvas2d: true,
    draw(g, t, p) {
      const set = [makeBolt([40, 192], [344, 192], p.jag, p.branch), makeBolt([192, 40], [192, 344], p.jag, p.branch)];
      drawBolts(g, set, css(COLORS[p.color]), p.width * 1.6, 0.9);
    },
  },

  stop(c) { c.sfx.loop('electric', 0); },
};
