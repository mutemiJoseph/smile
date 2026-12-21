import { handInfo } from '../vision.js';
import { FINGERS, paintHandSilhouette, scratch } from './shared.js';

// Hand -> skeleton. The bones follow the 21 tracked joints; the skin is either
// turned into X-ray film, removed entirely by the cloak (only floating bones remain),
// or left as is.

function bone(g, x1, y1, x2, y2, w) {
  // Shaft
  g.lineCap = 'round';
  g.strokeStyle = '#eef5ff'; g.lineWidth = w;
  g.beginPath(); g.moveTo(x1, y1); g.lineTo(x2, y2); g.stroke();
  // Marrow shading down the middle gives the shaft volume.
  g.strokeStyle = 'rgba(150,175,210,0.55)'; g.lineWidth = w * 0.32;
  g.beginPath(); g.moveTo(x1, y1); g.lineTo(x2, y2); g.stroke();
  // Condyles: the knobbed ends that make a bone read as a bone, not a stick.
  g.fillStyle = '#f4f8ff';
  for (const [x, y] of [[x1, y1], [x2, y2]]) {
    const dx = x2 - x1, dy = y2 - y1, L = Math.hypot(dx, dy) || 1;
    const nx = -dy / L, ny = dx / L;
    g.beginPath(); g.arc(x + nx * w * 0.32, y + ny * w * 0.32, w * 0.42, 0, 7); g.fill();
    g.beginPath(); g.arc(x - nx * w * 0.32, y - ny * w * 0.32, w * 0.42, 0, 7); g.fill();
  }
}

export default {
  id: 'skeleton',
  name: 'Hand skeleton',
  blurb: 'Your hand becomes its bones: X-ray film, or fully invisible with only the skeleton left.',
  needs: ['hand'],
  usesCloak: true,
  params: [
    { id: 'skin', label: 'Skin', type: 'select', options: ['X-ray', 'Invisible', 'Visible'], value: 'X-ray' },
    { id: 'thickness', label: 'Bone thickness', min: 0.5, max: 1.6, step: 0.01, value: 1 },
    { id: 'glow', label: 'Glow', min: 0, max: 40, step: 1, value: 16 },
    { id: 'xray', label: 'X-ray strength', min: 0, max: 1, step: 0.01, value: 0.85 },
  ],

  render(c) {
    const { g2, W, H, p, state, vision, cloak, kit, src, t, source } = c;
    // Smoothed, predicted landmarks: the bones stay locked to the joints when moving.
    const hands = vision.hands();
    const glowCv = scratch(state, 'glow', W, H); const gg = glowCv.getContext('2d');
    gg.clearRect(0, 0, W, H);
    const skin = p.skin;

    // Invisible skin: cloak the hand silhouettes, then draw bones on top.
    if (skin === 'Invisible') {
      const m = scratch(state, 'mask', W, H); const mg = m.getContext('2d');
      mg.fillStyle = '#000'; mg.fillRect(0, 0, W, H);
      hands.forEach((lm) => paintHandSilhouette(mg, lm, W, H, handInfo(lm, W, H).size, 1.45));
      cloak.maskFromCanvas(m);
      cloak.update(src, W, H, 0.12, 9);
      c.cam = cloak.composite(src, W, H, t, { strength: 1, shimmer: 0.2, dilate: 9, refract: 0.6, rim: 0.3 });
    }

    g2.clearRect(0, 0, W, H);
    for (const lm of hands) {
      const info = handInfo(lm, W, H);
      const P = (i) => [lm[i].x * W, lm[i].y * H];

      if (skin === 'X-ray') {
        // Film negative of the hand, tinted cold blue, clipped to the silhouette.
        const x = scratch(state, 'xray', W, H); const xg = x.getContext('2d');
        xg.globalCompositeOperation = 'source-over'; xg.filter = 'none';
        xg.clearRect(0, 0, W, H);
        paintHandSilhouette(xg, lm, W, H, info.size, 1.05);
        xg.globalCompositeOperation = 'source-in';
        xg.filter = `grayscale(1) invert(${p.xray}) contrast(1.35) brightness(0.95)`;
        xg.drawImage(source, 0, 0, W, H);
        xg.filter = 'none';
        xg.globalCompositeOperation = 'source-atop';
        // Cold film tint over the luminous negative: a back-lit X-ray on a light box.
        xg.fillStyle = 'rgba(40,110,220,0.45)'; xg.fillRect(0, 0, W, H);
        g2.drawImage(x, 0, 0);
      }

      const w = info.size * 0.085 * p.thickness;
      g2.save();
      g2.shadowColor = 'rgba(150,210,255,0.6)'; g2.shadowBlur = 4;
      // Carpals: a small cluster of rounded bones above the wrist.
      const [wx, wy] = P(0);
      g2.fillStyle = '#e9f1ff';
      [5, 9, 13, 17, 1].forEach((k, i) => {
        const [kx, ky] = P(k);
        for (const f of [0.18, 0.34]) {
          g2.beginPath();
          g2.ellipse(wx + (kx - wx) * f, wy + (ky - wy) * f, w * 0.85, w * 0.62, Math.atan2(ky - wy, kx - wx), 0, 7);
          g2.fill();
        }
      });
      // Radius and ulna stubs leaving the frame below the wrist.
      const [mx, my] = P(9); const ax = wx - (mx - wx) * 0.7, ay = wy - (my - wy) * 0.7;
      const nx = -(my - wy), ny = mx - wx, nl = Math.hypot(nx, ny) || 1;
      for (const sgn of [-1, 1]) {
        const ox = (nx / nl) * w * 1.3 * sgn, oy = (ny / nl) * w * 1.3 * sgn;
        bone(g2, wx + ox, wy + oy, ax + ox, ay + oy, w * 1.25);
      }
      // Metacarpals and phalanges, thinning toward the fingertips.
      FINGERS.forEach((f) => {
        for (let k = 0; k < f.length - 1; k++) {
          const a = P(f[k]), b = P(f[k + 1]);
          if (k === 0) {   // metacarpal starts at the carpals, not at the wrist point
            const s = [wx + (b[0] - wx) * 0.38, wy + (b[1] - wy) * 0.38];
            bone(g2, s[0], s[1], b[0], b[1], w * 1.05);
          } else bone(g2, a[0], a[1], b[0], b[1], w * (1 - k * 0.14));
        }
      });
      g2.restore();
      // The bones also go into the light buffer: a soft cold bloom, as if back-lit.
      gg.drawImage(g2.canvas, 0, 0);
    }
    if (hands.length && p.glow > 0) c.post.addCanvas(glowCv, c.post.emis, [0.5 * p.glow / 16, 0.75 * p.glow / 16, 1.1 * p.glow / 16]);
    c.status(hands.length ? `${hands.length} hand${hands.length > 1 ? 's' : ''} · ${skin.toLowerCase()}` : 'show a hand');
  },
};
