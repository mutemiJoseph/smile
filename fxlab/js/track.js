// Landmark smoothing, prediction and hand geometry.
//
// Raw MediaPipe landmarks jitter by a few pixels frame to frame and arrive late (the
// inference time, 15-60 ms). Effects pinned to raw landmarks shiver when still and
// trail behind when moving. Two fixes, both standard:
//  - the One Euro filter (Casiez et al.): a low-pass whose cutoff rises with speed -
//    heavy smoothing when still (no jitter), light when moving (no lag);
//  - constant-velocity prediction from the filter's own speed estimate to the moment
//    the frame is drawn, capped so a sudden stop does not overshoot far.

class LowPass {
  constructor() { this.y = null; }
  run(x, a) { this.y = this.y === null ? x : a * x + (1 - a) * this.y; return this.y; }
}

export class OneEuro {
  constructor(minCutoff = 1.5, beta = 4, dCutoff = 1.2) {
    Object.assign(this, { minCutoff, beta, dCutoff });
    this.x = new LowPass(); this.dx = new LowPass(); this.t = null; this.prev = null; this.v = 0;
  }
  static alpha(fc, dt) { return 1 / (1 + 1 / (2 * Math.PI * fc * dt)); }
  filter(x, t) {
    if (this.t === null) { this.t = t; this.prev = x; this.v = 0; return this.x.run(x, 1); }
    const dt = Math.max(1e-3, t - this.t); this.t = t;
    const d = (x - this.prev) / dt; this.prev = x;
    this.v = this.dx.run(d, OneEuro.alpha(this.dCutoff, dt));
    return this.x.run(x, OneEuro.alpha(this.minCutoff + this.beta * Math.abs(this.v), dt));
  }
}

/** A set of points (x, y, z) smoothed together and predictable to any later time. */
class PointTrack {
  constructor(n, params) {
    this.f = Array.from({ length: n * 3 }, () => new OneEuro(...params));
    this.val = new Float32Array(n * 3); this.t = 0; this.n = n;
  }
  update(pts, t) {
    for (let i = 0; i < this.n; i++) {
      this.val[i * 3] = this.f[i * 3].filter(pts[i].x, t);
      this.val[i * 3 + 1] = this.f[i * 3 + 1].filter(pts[i].y, t);
      this.val[i * 3 + 2] = this.f[i * 3 + 2].filter(pts[i].z || 0, t);
    }
    this.t = t;
  }
  /** Points extrapolated to time t (seconds), lead capped at `maxLead`. */
  at(t, maxLead = 0.08) {
    const lead = Math.min(maxLead, Math.max(0, t - this.t));
    const out = new Array(this.n);
    for (let i = 0; i < this.n; i++) {
      out[i] = {
        x: this.val[i * 3] + this.f[i * 3].v * lead,
        y: this.val[i * 3 + 1] + this.f[i * 3 + 1].v * lead,
        z: this.val[i * 3 + 2] + this.f[i * 3 + 2].v * lead,
      };
    }
    return out;
  }
  velocity(i) { return { x: this.f[i * 3].v, y: this.f[i * 3 + 1].v }; }
}

const sub = (a, b) => ({ x: a.x - b.x, y: a.y - b.y, z: a.z - b.z });
const cross = (a, b) => ({ x: a.y * b.z - a.z * b.y, y: a.z * b.x - a.x * b.z, z: a.x * b.y - a.y * b.x });
const norm = (a) => { const l = Math.hypot(a.x, a.y, a.z) || 1; return { x: a.x / l, y: a.y / l, z: a.z / l }; };

/**
 * Hands: matched across frames by handedness, smoothed, predicted, and given a palm
 * frame. A hand missing from one result coasts on its prediction for 200 ms before
 * it is dropped, so a single missed detection does not blink an effect off.
 */
export class HandTracker {
  constructor() { this.slots = []; this.interval = 0.05; this.lastUpdate = 0; }

  update(result, t) {
    // Typical time between detections; "lost" and "drop" are judged against it, so a
    // slow machine (or the adaptive cadence) is not mistaken for a vanished hand.
    if (this.lastUpdate) this.interval = this.interval * 0.8 + Math.min(3, t - this.lastUpdate) * 0.2;
    this.lastUpdate = t;
    const grace = Math.max(0.2, this.interval * 2.5);
    const seen = new Set();
    (result.landmarks || []).forEach((lm, i) => {
      const label = result.handedness?.[i] || String(i);
      const wrist = lm[0];
      let slot = this.slots.find((s) => s.label === label && !seen.has(s));
      if (!slot) {
        slot = this.slots.filter((s) => !seen.has(s))
          .sort((a, b) => Math.hypot(a.wrist.x - wrist.x, a.wrist.y - wrist.y) - Math.hypot(b.wrist.x - wrist.x, b.wrist.y - wrist.y))[0];
        if (slot && Math.hypot(slot.wrist.x - wrist.x, slot.wrist.y - wrist.y) > 0.25) slot = null;
      }
      if (!slot) { slot = { label, pts: new PointTrack(21, [1.5, 4, 1.2]), normal: new PointTrack(1, [1.0, 0.8, 1.2]), born: t }; this.slots.push(slot); }
      slot.label = label; slot.wrist = wrist; slot.seen = t;
      slot.pts.update(lm, t);
      const w = result.world?.[i];
      if (w) {
        // Palm normal from the 3D world landmarks: wrist->index-knuckle x wrist->pinky-knuckle.
        // Sign flips with handedness so it always points OUT of the palm.
        let n = norm(cross(sub(w[5], w[0]), sub(w[17], w[0])));
        if (label === 'Left') n = { x: -n.x, y: -n.y, z: -n.z };
        slot.normal.update([n], t);
      }
      seen.add(slot);
    });
    this.slots = this.slots.filter((s) => seen.has(s) || t - s.seen < grace);
  }

  /** Smoothed, predicted hands at time t (s), with derived palm geometry in pixels. */
  get(t, W, H) {
    return this.slots.map((s) => {
      const lm = s.pts.at(t);
      const P = (i) => ({ x: lm[i].x * W, y: lm[i].y * H });
      const d = (a, b) => Math.hypot(P(a).x - P(b).x, P(a).y - P(b).y);
      const extended = [[8, 6], [12, 10], [16, 14], [20, 18]].filter(([tip, pip]) => d(tip, 0) > d(pip, 0) * 1.12).length;
      const palmIdx = [0, 5, 9, 13, 17];
      const palm = { x: palmIdx.reduce((a, i) => a + P(i).x, 0) / 5, y: palmIdx.reduce((a, i) => a + P(i).y, 0) / 5 };
      const n = norm(s.normal.at(t)[0]);
      const v = s.pts.velocity(9);
      return {
        lm, label: s.label, P, palm, size: d(0, 9), open: extended >= 3, extended,
        // Palm normal in 3D (x right, y down, z away from camera) ...
        normal: n,
        // ... and its on-screen direction, y UP, as used by the GL effects.
        normal2: { x: n.x, y: -n.y },
        // Palm velocity on screen, pixels per second, y DOWN.
        vel: { x: v.x * W, y: v.y * H },
        // Velocity of any landmark, px/s, y DOWN - fingers move on their own.
        V: (i) => { const q = s.pts.velocity(i); return { x: q.x * W, y: q.y * H }; },
        // 'lost' = not re-detected for a while. Inference may run only every few frames
        // (adaptive cadence), so this must be well above one inference interval.
        age: t - s.born, lost: t - s.seen > Math.max(0.4, this.interval * 2.5),
      };
    });
  }
}

/** One smoothed point set (face mesh, pose), dropped 250 ms after it is last seen. */
export class SetTracker {
  constructor(params = [1.2, 3, 1.2]) { this.params = params; this.track = null; this.seen = 0; }
  update(pts, t) {
    if (!pts) return;
    if (!this.track || this.track.n !== pts.length) this.track = new PointTrack(pts.length, this.params);
    this.track.update(pts, t); this.seen = t;
    this.extra = pts.map((p) => p.visibility ?? 1);
  }
  get(t) {
    if (!this.track || t - this.seen > 0.25) return null;
    const out = this.track.at(t);
    if (this.extra) out.forEach((p, i) => { p.visibility = this.extra[i]; });
    return out;
  }
}
