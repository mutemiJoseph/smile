import { HAND_CONNECTIONS, POSE_CONNECTIONS } from '../vision.js';

// The tracking reveal: when a person is first locked, a network of lines builds along
// their skeleton, every joint pings, a mesh links neighbouring joints, a target frame
// snaps around them - then it all fades and tracking carries on invisibly. It
// re-triggers when someone re-enters the frame after leaving it.

const CYAN = '62,240,255';

function nearestLinks(pts, k) {
  const links = [];
  pts.forEach((a, i) => {
    pts.map((b, j) => [j, Math.hypot(a[0] - b[0], a[1] - b[1])])
      .filter(([j]) => j !== i).sort((x, y) => x[1] - y[1]).slice(0, k)
      .forEach(([j]) => { if (i < j) links.push([i, j]); });
  });
  return links;
}

export default {
  id: 'reveal',
  name: 'Tracking reveal',
  blurb: 'A tech mesh locks onto the person, pings every joint, then fades - tracking continues.',
  needs: ['pose', 'hand'],
  params: [
    { id: 'build', label: 'Build time (s)', min: 0.3, max: 2, step: 0.05, value: 0.9 },
    { id: 'hold', label: 'Hold (s)', min: 0, max: 4, step: 0.1, value: 1.3 },
    { id: 'fade', label: 'Fade (s)', min: 0.2, max: 2, step: 0.05, value: 0.7 },
    { id: 'mesh', label: 'Mesh links', min: 0, max: 4, step: 1, value: 2 },
    { id: 'persist', label: 'Faint after fade', min: 0, max: 0.4, step: 0.01, value: 0 },
  ],
  actions: [{ id: 'replay', label: 'Replay reveal' }],

  action(id, c) { if (id === 'replay') c.state.t0 = -1; },

  render(c) {
    const { g2, W, H, t, p, state, vision, sfx } = c;
    g2.clearRect(0, 0, W, H);
    const pose = vision.pose();
    const hands = vision.hands();
    const present = !!pose || hands.length > 0;
    if (present) {
      if (state.t0 === undefined || state.t0 < 0 || (state.lastSeen && t - state.lastSeen > 1)) {
        state.t0 = t; sfx.play('scan');
      }
      state.lastSeen = t;
    }
    if (!present || state.t0 === undefined) { c.status('waiting for a person'); return; }
    const age = t - state.t0;
    const total = p.build + p.hold + p.fade;
    const alpha = age < p.build + p.hold ? 1 : Math.max(p.persist, 1 - (age - p.build - p.hold) / p.fade);
    if (alpha <= 0.001) { c.status('tracking (hidden)'); return; }
    const build = Math.min(1, age / p.build);

    const groups = [];
    if (pose) groups.push({ pts: pose.map((l) => [l.x * W, l.y * H, l.visibility ?? 1]), edges: POSE_CONNECTIONS, r: 5 });
    hands.forEach((lm) => groups.push({ pts: lm.map((l) => [l.x * W, l.y * H, 1]), edges: HAND_CONNECTIONS, r: 3 }));

    g2.save();
    g2.globalCompositeOperation = 'lighter';
    g2.lineCap = 'round';
    for (const { pts, edges, r } of groups) {
      // Mesh: each joint linked to its nearest neighbours - the "network" look.
      if (p.mesh > 0) {
        g2.strokeStyle = `rgba(${CYAN},${0.22 * alpha})`; g2.lineWidth = 1;
        for (const [i, j] of nearestLinks(pts, p.mesh)) {
          if (pts[i][2] < 0.5 || pts[j][2] < 0.5) continue;
          g2.beginPath(); g2.moveTo(pts[i][0], pts[i][1]); g2.lineTo(pts[j][0], pts[j][1]); g2.stroke();
        }
      }
      // Skeleton lines grow from start to end, staggered along the chain.
      edges.forEach(({ start, end }, k) => {
        const a = pts[start], b = pts[end];
        if (!a || !b || a[2] < 0.5 || b[2] < 0.5) return;
        const local = Math.max(0, Math.min(1, build * 1.6 - (k / edges.length) * 0.6));
        if (local <= 0) return;
        g2.strokeStyle = `rgba(${CYAN},${0.9 * alpha})`; g2.lineWidth = 2;
        g2.shadowColor = `rgba(${CYAN},1)`; g2.shadowBlur = 12;
        g2.beginPath(); g2.moveTo(a[0], a[1]);
        g2.lineTo(a[0] + (b[0] - a[0]) * local, a[1] + (b[1] - a[1]) * local); g2.stroke();
      });
      // Joints ping once as the line reaches them.
      pts.forEach(([x, y, v], i) => {
        if (v < 0.5) return;
        const at = (i / pts.length) * p.build;
        const since = age - at;
        if (since < 0) return;
        g2.shadowBlur = 0;
        g2.fillStyle = `rgba(255,214,10,${alpha})`;
        g2.beginPath(); g2.arc(x, y, r * 0.7, 0, 7); g2.fill();
        if (since < 0.5) {
          g2.strokeStyle = `rgba(${CYAN},${(1 - since / 0.5) * alpha})`; g2.lineWidth = 1.5;
          g2.beginPath(); g2.arc(x, y, r + since * 40, 0, 7); g2.stroke();
        }
      });
    }
    // Target frame with corner brackets snapping in.
    const all = groups.flatMap((gp) => gp.pts.filter((q) => q[2] > 0.5));
    if (all.length) {
      const xs = all.map((q) => q[0]), ys = all.map((q) => q[1]);
      const pad = 18 * (1 + (1 - build) * 2);
      const x0 = Math.min(...xs) - pad, x1 = Math.max(...xs) + pad, y0 = Math.min(...ys) - pad, y1 = Math.max(...ys) + pad;
      const L = Math.min(40, (x1 - x0) / 4);
      g2.strokeStyle = `rgba(255,214,10,${alpha})`; g2.lineWidth = 2; g2.shadowBlur = 0;
      for (const [cx, cy, sx, sy] of [[x0, y0, 1, 1], [x1, y0, -1, 1], [x0, y1, 1, -1], [x1, y1, -1, -1]]) {
        g2.beginPath(); g2.moveTo(cx + sx * L, cy); g2.lineTo(cx, cy); g2.lineTo(cx, cy + sy * L); g2.stroke();
      }
      g2.globalCompositeOperation = 'source-over';
      g2.font = '600 12px ui-monospace, monospace'; g2.fillStyle = `rgba(255,214,10,${alpha})`;
      const label = pose ? 'HUMAN · LOCKED' : 'HAND · LOCKED';
      g2.fillText(`${label}  ${(all.length).toString().padStart(2, '0')} PTS`, x0, y0 - 8);
    }
    g2.restore();
    c.status(age < total ? 'revealing' : 'tracking');
  },
};
