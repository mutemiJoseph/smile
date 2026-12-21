import { NOISE_GLSL } from '../gl.js';

// Finger chains, wrist outward. Used for silhouettes and bones.
export const FINGERS = [[0, 1, 2, 3, 4], [0, 5, 6, 7, 8], [0, 9, 10, 11, 12], [0, 13, 14, 15, 16], [0, 17, 18, 19, 20]];

/**
 * Paints an approximate hand silhouette: tapered capsules along each finger plus the
 * palm polygon. Coarse by design - the mask is dilated and feathered afterwards, and
 * a slightly generous mask hides a hand far better than a tight one that leaks skin.
 */
export function paintHandSilhouette(c, lm, W, H, size, grow = 1) {
  const P = (i) => [lm[i].x * W, lm[i].y * H];
  c.fillStyle = '#fff'; c.strokeStyle = '#fff'; c.lineCap = 'round'; c.lineJoin = 'round';
  c.beginPath();
  for (const i of [0, 1, 2, 5, 9, 13, 17]) { const [x, y] = P(i); i === 0 ? c.moveTo(x, y) : c.lineTo(x, y); }
  c.closePath(); c.fill();
  c.lineWidth = size * 0.7 * grow; c.stroke();
  FINGERS.forEach((f, fi) => {
    for (let k = 1; k < f.length - 1; k++) {
      const [x1, y1] = P(f[k]); const [x2, y2] = P(f[k + 1]);
      c.lineWidth = size * (fi === 0 ? 0.40 : 0.36) * (1 - k * 0.05) * grow;
      c.beginPath(); c.moveTo(x1, y1); c.lineTo(x2, y2); c.stroke();
    }
  });
}

/** An offscreen 2D canvas kept at frame size. */
export function scratch(state, key, W, H) {
  let cv = state[key];
  if (!cv || cv.width !== W || cv.height !== H) {
    cv = state[key] = document.createElement('canvas');
    cv.width = W; cv.height = H;
  }
  return cv;
}

/**
 * The cloak: makes a masked region show what is BEHIND it.
 *
 * It keeps a "clean plate" - an estimate of the background - learnt continuously from
 * every pixel that is NOT masked, so the moment you step aside the plate fills in. The
 * masked region is then drawn from the plate, with a refraction shimmer concentrated at
 * the edges (the Predator look) that also hides small mask errors.
 *
 * Where no clean background has been seen yet (the first frame, a still photo, a
 * subject who never moves), the hole is INPAINTED instead: a push-pull pyramid
 * averages only the unmasked pixels at ever-coarser scales, then fills back down,
 * so the region is rebuilt smoothly from its own surroundings. The plate carries
 * a per-pixel confidence (alpha) saying how much of it is real background; the
 * composite blends plate and inpaint by it.
 *
 * Works best with a steady camera (a phone on a stand): the plate is a picture of the
 * background, so if the camera moves the plate no longer lines up and the inpaint
 * does more of the work. "Capture plate" with nobody in frame gives a perfect plate.
 */
export class Cloak {
  constructor(kit) {
    this.kit = kit;
    this.plates = null;
    this.idx = 0;
    this.fresh = true;
    this.maskTex = kit.texture();
    this.maskIsBytes = false;
    const MASK = `
      uniform sampler2D uMask; uniform vec2 uPx; uniform float uDilate; uniform float uBytes;
      float m0(vec2 uv) { return texture2D(uMask, uv).r; }
      float maskAt(vec2 uv) {
        // Dilate (max of a ring), then feather (mean of a wider ring).
        vec2 o = uPx * uDilate;
        float m = m0(uv);
        m = max(m, max(m0(uv + vec2(o.x, 0.0)), m0(uv - vec2(o.x, 0.0))));
        m = max(m, max(m0(uv + vec2(0.0, o.y)), m0(uv - vec2(0.0, o.y))));
        m = max(m, max(m0(uv + o * 0.7), m0(uv - o * 0.7)));
        float f = 0.0;
        for (int i = 0; i < 8; i++) {
          float a = float(i) * 0.785;
          f += m0(uv + vec2(cos(a), sin(a)) * o * 1.6);
        }
        return smoothstep(0.15, 0.85, max(m, f / 8.0));
      }`;
    this.learn = kit.program(`
      precision highp float; varying vec2 vUv;
      uniform sampler2D uSrc; uniform sampler2D uPlate; uniform float uRate;
      ${MASK}
      void main() {
        float m = maskAt(vUv);
        vec4 plate = texture2D(uPlate, vUv);
        vec3 src = texture2D(uSrc, vUv).rgb;
        float k = uRate * (1.0 - m);
        // RGB learns the background; alpha learns how sure we are it IS background.
        float a = mix(plate.a, 1.0, k);
        // Under the mask, a plate that matches the subject exactly is not background -
        // it was learnt before the tracker found them (or they never moved). Distrust
        // it, and the inpaint takes over there.
        float same = 1.0 - smoothstep(0.04, 0.12, length(plate.rgb - src));
        a *= 1.0 - m * same * 0.25;
        gl_FragColor = vec4(mix(plate.rgb, src, k), a);
      }`);
    this.copy = kit.program(`
      precision highp float; varying vec2 vUv; uniform sampler2D uSrc; uniform float uSeed;
      ${MASK}
      // A fresh plate is only "known" where nothing is masked (or everywhere, when
      // captured on purpose with the frame empty).
      // A fresh plate trusts NOTHING unless captured on purpose with the frame empty:
      // taken before the first mask exists, it would record the person as background.
      void main() { gl_FragColor = vec4(texture2D(uSrc, vUv).rgb, uSeed); }`);
    // Push-pull inpainting. Each level stores the mean colour of VALID pixels and,
    // in alpha, the fraction of the area that was valid.
    this.seed = kit.program(`
      precision highp float; varying vec2 vUv; uniform sampler2D uSrc; uniform vec2 uIn;
      ${MASK}
      void main() {
        vec3 c = vec3(0.0); float w = 0.0;
        for (int i = 0; i < 4; i++) {
          vec2 o = vec2(float(i - (i / 2) * 2) - 0.5, float(i / 2) - 0.5) * uIn;
          float v = 1.0 - maskAt(vUv + o);
          c += texture2D(uSrc, vUv + o).rgb * v; w += v;
        }
        gl_FragColor = vec4(c / max(w, 1e-4), w / 4.0);
      }`);
    this.down = kit.program(`
      precision highp float; varying vec2 vUv; uniform sampler2D uIn; uniform vec2 uPxIn;
      void main() {
        vec3 c = vec3(0.0); float w = 0.0;
        for (int i = 0; i < 4; i++) {
          vec2 o = vec2(float(i - (i / 2) * 2) - 0.5, float(i / 2) - 0.5) * uPxIn;
          vec4 t = texture2D(uIn, vUv + o);
          c += t.rgb * t.a; w += t.a;
        }
        gl_FragColor = vec4(c / max(w, 1e-4), w / 4.0);
      }`);
    this.up = kit.program(`
      precision highp float; varying vec2 vUv; uniform sampler2D uCoarse; uniform sampler2D uFine;
      void main() {
        vec4 f = texture2D(uFine, vUv);
        vec3 c = texture2D(uCoarse, vUv).rgb;
        gl_FragColor = vec4(mix(c, f.rgb, smoothstep(0.0, 1.0, f.a)), 1.0);
      }`);
    // The cloak as a refracting body, not a background copy. The silhouette is a thin
    // lens: its surface normal comes from the mask gradient (strongest at the edges),
    // and the background is sampled through it - R, G and B at slightly different
    // offsets (dispersion, the rainbow fringe of real glass). Inside, a slow moving
    // ripple keeps it from reading as a still smear. A faint Fresnel rim catches light.
    // The cloak. Where the true background is known (the learnt plate), it shows
    // through, refracted a little by the moving body. Where it is NOT known - the
    // person has not moved, or just arrived - nothing is invented: light from the
    // surroundings is bent AROUND the body, like a glass lens or the Predator suit.
    // Each pixel marches outward along the silhouette normal to just past the edge
    // and takes the scene from there, warped by a slow ripple; deep inside a large
    // body it falls back to strongly refracting what is directly behind. Dispersion
    // splits R/G/B slightly; a faint rim catches light at glancing edges.
    this.comp = kit.program(`
      precision highp float; varying vec2 vUv;
      uniform sampler2D uSrc; uniform sampler2D uPlate;
      uniform float uStrength; uniform float uShimmer; uniform float uTime; uniform float uShowMask;
      uniform float uRefract; uniform float uDisperse; uniform float uRim;
      ${MASK}
      ${NOISE_GLSL}
      vec2 normalAt(vec2 uv) {
        vec2 e = uPx * 10.0;
        vec2 g = vec2(maskAt(uv + vec2(e.x, 0.0)) - maskAt(uv - vec2(e.x, 0.0)),
                      maskAt(uv + vec2(0.0, e.y)) - maskAt(uv - vec2(0.0, e.y)));
        return -g / (length(g) + 1e-3);
      }
      // Light bent around the body. From each hidden pixel, look in 8 directions for
      // the nearest way OUT of the silhouette and take the scene just beyond each exit,
      // weighting the nearest heavily (1/d^4). Real surrounding texture flows in from
      // all sides - a lens, not a smear. Raw single-tap mask reads keep it affordable.
      vec3 lensed(vec2 uv, vec2 rip) {
        vec3 acc = vec3(0.0); float wsum = 0.0;
        // Per-pixel random rotation and start offset: fixed directions and a fixed
        // step drew a star of seams and fine stripes; jittered, they dissolve.
        // Smooth (not per-pixel) variation: per-pixel hash turned seams into grain.
        float rot = noise(uv / uPx / 22.0) * 0.7854;
        float jit = noise(uv / uPx / 15.0 + 31.0);
        for (int k = 0; k < 8; k++) {
          float a = float(k) * 0.7854 + rot;
          vec2 dir = vec2(cos(a), sin(a)) * uPx * 9.0;
          vec2 q = uv + dir * jit;
          float d = jit;
          for (int i = 0; i < 40; i++) {
            if (texture2D(uMask, q).r < 0.25) break;
            q += dir; d += 1.0;
          }
          if (texture2D(uMask, q).r < 0.25) {
            vec2 at = q + dir * (1.0 + uDilate * 0.3) + rip * 0.015;
            float w = 1.0 / pow(d + 1.0, 4.0);
            acc += texture2D(uSrc, at).rgb * w; wsum += w;
          }
        }
        // Nowhere out (a body filling the frame): strongly refract what is behind.
        if (wsum < 1e-9) return texture2D(uSrc, uv + rip * 0.06).rgb * 0.9;
        return acc / wsum;
      }
      vec3 behind(vec2 uv, vec2 rip) {
        vec4 plate = texture2D(uPlate, uv);
        float known = smoothstep(0.3, 0.9, plate.a);
        if (known > 0.99) return plate.rgb;
        return mix(lensed(uv, rip), plate.rgb, known);
      }
      void main() {
        float m = maskAt(vUv);
        vec3 src = texture2D(uSrc, vUv).rgb;
        if (m < 0.002) { gl_FragColor = vec4(src, 1.0); return; }
        vec2 n = normalAt(vUv);
        float edge = clamp(m * (1.0 - m) * 4.0, 0.0, 1.0);
        vec2 rip = (vec2(noise(vUv * 14.0 + vec2(uTime * 0.5, uTime * 0.8)),
                         noise(vUv * 14.0 + vec2(-uTime * 0.6, uTime * 0.4) + 5.0)) - 0.5) * uShimmer;
        vec2 off = (n * edge * 0.012 * uRefract) + rip * 0.006;
        vec3 bg;
        bg.r = behind(vUv + off * (1.0 + uDisperse), rip).r;
        bg.g = behind(vUv + off, rip).g;
        bg.b = behind(vUv + off * (1.0 - uDisperse), rip).b;
        vec3 col = mix(src, bg, m * uStrength);
        col += edge * uRim * 0.25 * (0.3 + bg);
        col = mix(col, vec3(m, 0.2 * m, 0.0) + col * 0.5, uShowMask);
        gl_FragColor = vec4(col, 1.0);
      }`);
  }

  _ensure(W, H) {
    if (!this.plates || this.plates[0].w !== W || this.plates[0].h !== H) {
      this.plates = [this.kit.target(W, H), this.kit.target(W, H)];
      this.fresh = true;
      // Pyramid from half resolution down to a few pixels.
      this.lv = []; this.res = [];
      for (let w = W >> 1, h = H >> 1; w >= 4 && h >= 4; w >>= 1, h >>= 1) {
        this.lv.push(this.kit.target(w, h)); this.res.push(this.kit.target(w, h));
      }
    }
  }

  /** Fills the masked region from its surroundings; result in this.res[0]. */
  _inpaint(src, W, H, dilate) {
    const k = this.kit;
    k.bindTarget(this.lv[0]);
    this.seed.use({ uSrc: src, uIn: [1 / W, 1 / H], ...this.common(W, H, dilate) }).draw();
    for (let i = 1; i < this.lv.length; i++) {
      k.bindTarget(this.lv[i]);
      this.down.use({ uIn: this.lv[i - 1].tex, uPxIn: [1 / this.lv[i - 1].w, 1 / this.lv[i - 1].h] }).draw();
    }
    const last = this.lv.length - 1;
    k.bindTarget(this.res[last]);
    this.up.use({ uCoarse: this.lv[last].tex, uFine: this.lv[last].tex }).draw();
    for (let i = last - 1; i >= 0; i--) {
      k.bindTarget(this.res[i]);
      this.up.use({ uCoarse: this.res[i + 1].tex, uFine: this.lv[i].tex }).draw();
    }
  }

  maskFromBytes(bytes, w, h) { this.kit.uploadMask(this.maskTex, bytes, w, h); }
  maskFromCanvas(cv) { this.kit.upload(this.maskTex, cv); }
  /** Takes the current frame as the background, all of it trusted. Step out of frame first. */
  capturePlate() { this.fresh = true; this.seedAll = true; }

  common(W, H, dilate) { return { uMask: this.maskTex, uPx: [1 / W, 1 / H], uDilate: dilate }; }

  update(src, W, H, rate, dilate) {
    this._ensure(W, H);
    const k = this.kit;
    const from = this.plates[this.idx]; const to = this.plates[1 - this.idx];
    k.bindTarget(to);
    if (this.fresh) {
      this.copy.use({ uSrc: src, uSeed: this.seedAll ? 1 : 0, ...this.common(W, H, dilate) }).draw();
      this.fresh = false; this.seedAll = false;
    }
    else this.learn.use({ uSrc: src, uPlate: from.tex, uRate: rate, ...this.common(W, H, dilate) }).draw();
    this.idx = 1 - this.idx;
  }

  /**
   * Renders the cloaked frame into an offscreen target and returns its texture, to be
   * used as the camera image by the light pipeline (so a cloaked scene is still lit,
   * bloomed and recorded like any other).
   */
  composite(src, W, H, t, { strength = 1, shimmer = 0.5, dilate = 6, showMask = 0, refract = 1, disperse = 0.35, rim = 0.6 } = {}) {
    if (!this.plates) return src;   // no mask yet: nothing to hide
    if (!this.out || this.out.w !== W || this.out.h !== H) this.out = this.kit.target(W, H);
    this.kit.bindTarget(this.out);
    this.comp.use({
      uSrc: src, uPlate: this.plates[this.idx].tex,
      uStrength: strength, uShimmer: shimmer, uTime: t, uShowMask: showMask,
      uRefract: refract, uDisperse: disperse, uRim: rim, ...this.common(W, H, dilate),
    }).draw();
    return this.out.tex;
  }
}
