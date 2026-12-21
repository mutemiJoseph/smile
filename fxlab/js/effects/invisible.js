import { handInfo, grayOf } from '../vision.js';
import { paintHandSilhouette, scratch } from './shared.js';

// Invisibility. A segmentation model labels every pixel of the person (hair, body
// skin, face skin, clothes, accessories); the chosen parts become the cloak mask and
// the Cloak redraws them from the learnt background plate, shimmering at the edges.
//
// Selfie multiclass mask order: 0 background, 1 hair, 2 body-skin, 3 face-skin,
// 4 clothes, 5 others.
const PARTS = {
  'Whole body': [1, 2, 3, 4, 5],
  'Clothes only': [4],
  'Skin only': [2, 3],
  'Face & hair': [1, 3, 5],   // 5 = accessories: glasses go with the face
  'Hands': null,     // hand tracker silhouette instead
};

export default {
  id: 'invisible',
  name: 'Invisibility',
  blurb: 'Disappear - fully, or just your clothes, skin, face or hands. Best with the camera on a stand.',
  // Hands need both: the hand tracker says WHERE, the segmenter gives the real outline.
  // Body modes also run pose: its landmarks carry the mask between segmentations.
  needs: (p) => (p.part === 'Hands' ? ['hand', 'segment'] : ['segment', 'pose']),
  usesCloak: true,
  sound: 'shimmer',
  params: [
    { id: 'part', label: 'Hide', type: 'select', options: Object.keys(PARTS), value: 'Whole body' },
    { id: 'strength', label: 'Invisibility', min: 0, max: 1, step: 0.01, value: 1 },
    { id: 'refract', label: 'Refraction', min: 0, max: 3, step: 0.01, value: 1 },
    { id: 'disperse', label: 'Colour fringe', min: 0, max: 1, step: 0.01, value: 0.2 },
    { id: 'shimmer', label: 'Surface ripple', min: 0, max: 1.5, step: 0.01, value: 0.5 },
    { id: 'rim', label: 'Edge sheen', min: 0, max: 1.5, step: 0.01, value: 0.15 },
    { id: 'dilate', label: 'Mask grow (px)', min: 0, max: 24, step: 1, value: 4 },
    { id: 'learn', label: 'Background learning', min: 0.01, max: 0.5, step: 0.01, value: 0.1 },
    { id: 'showMask', label: 'Show mask', type: 'select', options: ['Off', 'On'], value: 'Off' },
  ],
  actions: [{ id: 'plate', label: 'Capture background now' }],
  action(id, c) { if (id === 'plate') { c.cloak.capturePlate(); c.sfx.play('cloak'); } },

  render(c) {
    const { kit, W, H, t, p, state, vision, cloak, src, sfx, g2 } = c;
    g2.clearRect(0, 0, W, H);
    let coverage = 0;
    const seg = vision.results.segment;
    const sw = seg?.w || 256, sh = seg?.h || 256;
    // ---- 1. A new segmentation arrived: cut it into pieces anchored to the tracker.
    // The segmenter is slow; the hand/pose trackers are fast and predicted to the
    // draw time. Each piece of mask remembers the landmarks it was cut with, so it can
    // be moved onto where the body is NOW (step 2) instead of where it was.
    if (seg && seg.masks.length && vision.results.segmentAt !== state.segAt) {
      state.segAt = vision.results.segmentAt;
      state.grayA = vision.results.segmentGray;
      const n = sw * sh;
      const idx = p.part === 'Hands' ? [2] : PARTS[p.part];
      const base = new Float32Array(n);
      for (let i = 0; i < n; i++) {
        let v = 0;
        for (const k of idx) v += seg.masks[k] ? seg.masks[k][i] : 0;
        // Soft threshold: the model is often unsure at hair and limb edges (a bun read
        // 44% hair / 44% background); a hard 50% cut left it visible.
        const t = Math.min(1, Math.max(0, (v - 0.22) / 0.26));
        base[i] = t * t * (3 - 2 * t);
      }
      const piece = (weights) => {
        const cv = document.createElement('canvas'); cv.width = sw; cv.height = sh;
        const g = cv.getContext('2d'); const img = g.createImageData(sw, sh);
        let sum = 0;
        for (let i = 0; i < n; i++) {
          const v = base[i] * (weights ? weights[i * 4] / 255 : 1);
          const b = v * 255; sum += v;
          img.data[i * 4] = b; img.data[i * 4 + 1] = b; img.data[i * 4 + 2] = b; img.data[i * 4 + 3] = 255;
        }
        g.putImageData(img, 0, 0);
        return { cv, sum };
      };
      state.pieces = [];
      if (p.part === 'Hands') {
        for (const h of vision.handT.get(state.segAt, sw, sh)) {
          for (const pc of buildHandPieces(base, sw, sh, h.lm, h.label)) state.pieces.push(pc);
        }
      } else {
        const pose = vision.poseT.get(state.segAt);
        const pc = piece(null);
        // Registration samples: the mask plus a margin (edges carry the signal).
        const pts = [];
        for (let y = 2; y < sh - 2; y += 3) for (let x = 2; x < sw - 2; x += 3) {
          const i = y * sw + x;
          if (base[i] > 0.2 || base[i - 2] > 0.2 || base[i + 2] > 0.2 || base[i - 2 * sw] > 0.2 || base[i + 2 * sw] > 0.2) pts.push(x, y);
        }
        const keep = Math.max(1, Math.floor(pts.length / 2 / 900)); const sample = [];
        for (let i = 0; i < pts.length; i += 2 * keep) sample.push(pts[i], pts[i + 1]);
        state.pieces.push({ ...pc, key: 'body', pts: sample, anchor: pose ? pose.map((q) => [q.x * sw, q.y * sh, q.visibility ?? 1]) : null });
      }
      coverage = Math.min(1, state.pieces.reduce((a, q) => a + q.sum, 0) / n);
      state.coverage = coverage;
    }
    coverage = state.coverage || 0;

    // ---- 2. Every frame: move each piece from its anchor onto the live landmarks.
    if (state.pieces && state.pieces.length) {
      const out = scratch(state, 'warped', sw, sh); const og = out.getContext('2d');
      og.setTransform(1, 0, 0, 1, 0, 0);
      og.globalCompositeOperation = 'source-over'; og.fillStyle = '#000'; og.fillRect(0, 0, sw, sh);
      og.globalCompositeOperation = 'lighter';
      let now = null;
      if (p.part === 'Hands') now = Object.fromEntries(vision.handFrames(sw, sh).map((h) => [h.label, h.lm.map((q) => [q.x * sw, q.y * sh])]));
      else { const pose = vision.pose(); if (pose) now = { body: pose.map((q) => [q.x * sw, q.y * sh, q.visibility ?? 1]) }; }
      const reg = state.grayA ? { grayA: state.grayA, grayC: grayOf(c.source, sw, sh), sw, sh } : null;
      drawWarped(og, state.pieces, now, reg);
      og.setTransform(1, 0, 0, 1, 0, 0);
      cloak.maskFromCanvas(out);
    }
    // Nobody in frame for a moment: that IS the background - capture it outright.
    if (seg && coverage < 0.003) {
      state.empty = (state.empty || 0) + c.dt;
      if (state.empty > 0.7 && !state.captured) { cloak.capturePlate(); state.captured = true; }
    } else { state.empty = 0; if (coverage > 0.02) state.captured = false; }
    // Learn the background only once a mask exists - otherwise everything looks like background.
    if (state.pieces) cloak.update(src, W, H, p.learn, p.dilate);
    c.cam = cloak.composite(src, W, H, t, {
      strength: p.strength, shimmer: p.shimmer, dilate: p.dilate, showMask: p.showMask === 'On' ? 1 : 0,
      refract: p.refract, disperse: p.disperse, rim: p.rim,
    });
    // The engage sound when someone first disappears.
    const active = coverage > 0.02;
    if (active && !state.active) sfx.play('cloak');
    state.active = active;
    sfx.loop('shimmer', active ? 0.6 * p.strength : 0);
    c.status(active ? `cloaked · ${(coverage * 100).toFixed(0)}% of frame` : 'nobody to hide');
  },
  stop(c) { c.sfx.loop('shimmer', 0); },
};

/**
 * Least-squares affine [a b c d e f] taking points `from` to `to` (x' = ax + by + c,
 * y' = dx + ey + f). Points with a third value below 0.5 (low pose visibility) are
 * skipped. Falls back to a pure translation when the points are degenerate.
 */
export function fitAffine(from, to) {
  const P = [];
  for (let i = 0; i < Math.min(from.length, to.length); i++) {
    if ((from[i][2] ?? 1) < 0.5 || (to[i][2] ?? 1) < 0.5) continue;
    P.push([from[i][0], from[i][1], to[i][0], to[i][1]]);
  }
  if (P.length < 3) return null;
  // Normal equations: M * [a b c]^T = vx, M * [d e f]^T = vy, M = sum [x y 1]^T [x y 1].
  const M = [[0, 0, 0], [0, 0, 0], [0, 0, 0]], vx = [0, 0, 0], vy = [0, 0, 0];
  for (const [x, y, X, Y] of P) {
    const r = [x, y, 1];
    for (let i = 0; i < 3; i++) { for (let j = 0; j < 3; j++) M[i][j] += r[i] * r[j]; vx[i] += r[i] * X; vy[i] += r[i] * Y; }
  }
  const solve = (b) => {
    const m = M.map((row, i) => [...row, b[i]]);
    for (let c = 0; c < 3; c++) {
      let piv = c; for (let r = c + 1; r < 3; r++) if (Math.abs(m[r][c]) > Math.abs(m[piv][c])) piv = r;
      if (Math.abs(m[piv][c]) < 1e-6) return null;
      [m[c], m[piv]] = [m[piv], m[c]];
      for (let r = 0; r < 3; r++) if (r !== c) { const f = m[r][c] / m[c][c]; for (let k = c; k < 4; k++) m[r][k] -= f * m[c][k]; }
    }
    return [m[0][3] / m[0][0], m[1][3] / m[1][1], m[2][3] / m[2][2]];
  };
  const a = solve(vx), d = solve(vy);
  if (!a || !d) {
    const cx = P.reduce((s, q) => s + q[2] - q[0], 0) / P.length, cy = P.reduce((s, q) => s + q[3] - q[1], 0) / P.length;
    return [1, 0, cx, 0, 1, cy];
  }
  return [...a, ...d];
}

// ------------------------------------------------------------------ mask pieces
// Hand parts: the palm, and each finger as its own piece. Each is warped by its own
// joints, so the mask follows a bending finger, not just the hand as a whole.
const PARTS_OF_HAND = [
  { name: 'palm', idx: [0, 1, 5, 9, 13, 17], fit: 'affine' },
  { name: 'thumb', idx: [1, 2, 3, 4], fit: 'similar' },
  { name: 'index', idx: [5, 6, 7, 8], fit: 'similar' },
  { name: 'middle', idx: [9, 10, 11, 12], fit: 'similar' },
  { name: 'ring', idx: [13, 14, 15, 16], fit: 'similar' },
  { name: 'pinky', idx: [17, 18, 19, 20], fit: 'similar' },
];

// Bones each part owns, for nearest-bone assignment.
const PART_BONES = {
  palm: [[0, 5], [0, 17], [5, 9], [9, 13], [13, 17], [0, 9], [0, 13], [0, 1]],
  thumb: [[1, 2], [2, 3], [3, 4]],
  index: [[5, 6], [6, 7], [7, 8]],
  middle: [[9, 10], [10, 11], [11, 12]],
  ring: [[13, 14], [14, 15], [15, 16]],
  pinky: [[17, 18], [18, 19], [19, 20]],
};

/**
 * Cuts the skin mask into anchored pieces for one hand. `base` = skin confidence
 * (seg resolution, 0..1). Every pixel of a generous hand region goes to the part with
 * the nearest bone, so the pieces tile the hand exactly - nothing lost, nothing
 * doubled. Each piece keeps the landmarks it was cut with.
 */
export function buildHandPieces(base, sw, sh, lm, key) {
  const rc = document.createElement('canvas'); rc.width = sw; rc.height = sh;
  const rg = rc.getContext('2d', { willReadFrequently: true });
  rg.fillStyle = '#000'; rg.fillRect(0, 0, sw, sh);
  const P = (i) => [lm[i].x * sw, lm[i].y * sh];
  const size = Math.hypot(P(0)[0] - P(9)[0], P(0)[1] - P(9)[1]);
  paintHandSilhouette(rg, lm, sw, sh, size, 2.4);
  const R = rg.getImageData(0, 0, sw, sh).data;
  // Bounding box of the region, to keep the per-pixel work small.
  let x0 = sw, y0 = sh, x1 = 0, y1 = 0;
  for (let y = 0; y < sh; y++) for (let x = 0; x < sw; x++) if (R[(y * sw + x) * 4] > 127) {
    if (x < x0) x0 = x; if (x > x1) x1 = x; if (y < y0) y0 = y; if (y > y1) y1 = y;
  }
  const names = PARTS_OF_HAND.map((q) => q.name);
  const segs = names.map((nm) => PART_BONES[nm].map(([a, b]) => [P(a), P(b)]));
  const owner = new Int8Array(sw * sh).fill(-1);
  for (let y = y0; y <= y1; y++) for (let x = x0; x <= x1; x++) {
    const i = y * sw + x;
    if (R[i * 4] <= 127) continue;
    let best = 1e9, bi = 0;
    for (let k = 0; k < segs.length; k++) for (const [A, B] of segs[k]) {
      const vx = B[0] - A[0], vy = B[1] - A[1];
      const t = Math.max(0, Math.min(1, ((x - A[0]) * vx + (y - A[1]) * vy) / (vx * vx + vy * vy || 1)));
      const dx = x - A[0] - vx * t, dy = y - A[1] - vy * t;
      const d = dx * dx + dy * dy;
      if (d < best) { best = d; bi = k; }
    }
    owner[i] = bi;
  }
  const pieces = [];
  PARTS_OF_HAND.forEach((part, k) => {
    const cv = document.createElement('canvas'); cv.width = sw; cv.height = sh;
    const g = cv.getContext('2d'); const img = g.createImageData(sw, sh);
    let sum = 0;
    const pts = [];
    for (let y = y0; y <= y1; y++) for (let x = x0; x <= x1; x++) {
      const i = y * sw + x;
      if (owner[i] !== k) continue;
      const v = base[i]; const b = v * 255; sum += v;
      img.data[i * 4] = b; img.data[i * 4 + 1] = b; img.data[i * 4 + 2] = b;
      pts.push(x, y);   // region pixels: skin + margin, for image registration
    }
    for (let i = 3; i < img.data.length; i += 4) img.data[i] = 255;
    g.putImageData(img, 0, 0);
    const keep = Math.max(1, Math.floor(pts.length / 2 / 500));
    const sample = [];
    for (let i = 0; i < pts.length; i += 2 * keep) sample.push(pts[i], pts[i + 1]);
    // Every part starts from the WHOLE-hand motion (21 points average out landmark
    // jitter, ~9 px between identical frames); image registration then adjusts each
    // part, which is what lets a bending finger follow the real finger.
    pieces.push({ cv, sum, key, pts: sample, anchor: lm.map((q) => [q.x * sw, q.y * sh]) });
  });
  return pieces;
}

/**
 * Draws pieces moved from their anchors onto the live landmarks. `now[key]` holds a
 * piece's current points (full landmark list, seg px); pieces with no live match are
 * drawn where they were cut.
 */
export function drawWarped(g, pieces, now, reg) {
  const fits = new Map();
  for (const pc of pieces) {
    const cur = now?.[pc.key];
    let A = null;
    if (pc.anchor && cur) {
      if (!fits.has(pc.key)) {
        let H = fitAffine(pc.anchor, cur);
        // Whole-hand refinement against the image: small rotation/scale/shift errors
        // from landmark jitter are what made tilts and zooms land off.
        if (H && reg) {
          const pts = []; pieces.filter((q) => q.key === pc.key).forEach((q) => { if (q.pts) for (let i = 0; i < q.pts.length; i += 6) pts.push(q.pts[i], q.pts[i + 1]); });
          if (pts.length) H = registerAffine(pts, H, reg.grayA, reg.grayC, reg.sw, reg.sh);
        }
        fits.set(pc.key, H);
      }
      A = fits.get(pc.key);
    }
    // Landmarks wobble a few px frame to frame - on a thin finger that is the whole
    // error. Refine by image content: slide the piece +/- a few px to where the live
    // frame best matches what was under it when the mask was cut.
    if (A && reg && pc.pts && pc.pts.length) {
      // Per part: a small shift after the whole-hand fit - a finger moving on its own.
      const [ox, oy] = registerShift(pc.pts, A, reg.grayA, reg.grayC, reg.sw, reg.sh, 4);
      A = [A[0], A[1], A[2] + ox, A[3], A[4], A[5] + oy];
    }
    if (A) g.setTransform(A[0], A[3], A[1], A[4], A[2], A[5]);
    else g.setTransform(1, 0, 0, 1, 0, 0);
    g.drawImage(pc.cv, 0, 0);
  }
  g.setTransform(1, 0, 0, 1, 0, 0);
}

/** Least-squares rotation + uniform scale + translation (stable with few points). */
export function fitSimilarity(from, to) {
  const n = Math.min(from.length, to.length);
  if (n < 2) return null;
  let fx = 0, fy = 0, tx = 0, ty = 0;
  for (let i = 0; i < n; i++) { fx += from[i][0]; fy += from[i][1]; tx += to[i][0]; ty += to[i][1]; }
  fx /= n; fy /= n; tx /= n; ty /= n;
  let a = 0, b = 0, d = 0;
  for (let i = 0; i < n; i++) {
    const x = from[i][0] - fx, y = from[i][1] - fy, X = to[i][0] - tx, Y = to[i][1] - ty;
    a += x * X + y * Y; b += x * Y - y * X; d += x * x + y * y;
  }
  if (d < 1e-6) return [1, 0, tx - fx, 0, 1, ty - fy];
  const c = a / d, s = b / d;
  return [c, -s, tx - (c * fx - s * fy), s, c, ty - (s * fx + c * fy)];
}

/**
 * Best integer shift (|dx|,|dy| <= r) aligning grayA at pts, mapped by affine A, onto
 * grayC - minimising mean absolute difference with each sample's mean removed (so a
 * brightness change between frames does not bias it). Coarse-to-fine: steps 4, 2, 1.
 */
export function registerShift(pts, A, grayA, grayC, sw, sh, r, withCost = false) {
  const n = pts.length / 2;
  const va = new Float32Array(n), xs = new Float32Array(n), ys = new Float32Array(n);
  let ma = 0;
  for (let i = 0; i < n; i++) {
    const x = pts[i * 2], y = pts[i * 2 + 1];
    va[i] = grayA[y * sw + x]; ma += va[i];
    xs[i] = A[0] * x + A[1] * y + A[2]; ys[i] = A[3] * x + A[4] * y + A[5];
  }
  ma /= n;
  const cost = (dx, dy) => {
    let mc = 0, cnt = 0;
    const vc = new Float32Array(n);
    for (let i = 0; i < n; i++) {
      const X = Math.round(xs[i] + dx), Y = Math.round(ys[i] + dy);
      if (X < 0 || Y < 0 || X >= sw || Y >= sh) { vc[i] = -1; continue; }
      vc[i] = grayC[Y * sw + X]; mc += vc[i]; cnt++;
    }
    if (cnt < n * 0.6) return Infinity;
    mc /= cnt;
    let e = 0;
    for (let i = 0; i < n; i++) if (vc[i] >= 0) e += Math.abs(va[i] - ma - (vc[i] - mc));
    return e / cnt;
  };
  let best = [0, 0], bc = cost(0, 0);
  for (const step of [4, 2, 1]) {
    const [bx, by] = best;
    const span = step === 4 ? r : step * 2;
    for (let dy = by - span; dy <= by + span; dy += step) for (let dx = bx - span; dx <= bx + span; dx += step) {
      if (Math.abs(dx) > r || Math.abs(dy) > r) continue;
      const c = cost(dx, dy); if (c < bc) { bc = c; best = [dx, dy]; }
    }
  }
  return withCost ? [best[0], best[1], bc] : best;
}

/**
 * Refines a whole-hand affine by image content: tries small rotations and scales
 * about the hand's centre, each with the best shift, keeps the lowest-cost one.
 */
export function registerAffine(pts, A, grayA, grayC, sw, sh) {
  // Centre of the mapped points: rotate/scale about it, not the image origin.
  let cx = 0, cy = 0; const n = pts.length / 2;
  for (let i = 0; i < n; i++) { const x = pts[i * 2], y = pts[i * 2 + 1]; cx += A[0] * x + A[1] * y + A[2]; cy += A[3] * x + A[4] * y + A[5]; }
  cx /= n; cy /= n;
  let best = A, bc = Infinity;
  for (const deg of [-8, -6, -4, -2, 0, 2, 4, 6, 8]) for (const sc of [0.95, 1, 1.05]) {
    const r = deg * Math.PI / 180, c = Math.cos(r) * sc, s = Math.sin(r) * sc;
    // M = T(c) * RS * T(-c) * A
    const B = [
      c * A[0] - s * A[3], c * A[1] - s * A[4], c * (A[2] - cx) - s * (A[5] - cy) + cx,
      s * A[0] + c * A[3], s * A[1] + c * A[4], s * (A[2] - cx) + c * (A[5] - cy) + cy,
    ];
    const [dx, dy, cost] = registerShift(pts, B, grayA, grayC, sw, sh, 12, true);
    if (cost < bc) { bc = cost; best = [B[0], B[1], B[2] + dx, B[3], B[4], B[5] + dy]; }
  }
  return best;
}
