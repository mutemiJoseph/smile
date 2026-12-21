// The light pipeline: what makes an effect read as LIGHT in the scene rather than a
// sticker on top of it.
//
//  emissive  HDR buffer effects add light into (values above 1 are real: a flame core
//            is many times brighter than the paper behind it).
//  distort   per-pixel offset (xy) for the camera image - heat haze, cloak refraction -
//            plus smoke/soot absorption (z) that darkens what is behind.
//  trail     afterglow: injected light decays over a few frames and can drift, so fast
//            light (lightning, glowing eyes on a moving head) leaves a streak as it does
//            on a real camera sensor.
//  bloom     a dual-filter (Kawase) blur pyramid of all of the above: the soft glow
//            around bright light, AND the light field used to relight the scene - skin
//            next to a flame turns warm, a hand holding lightning goes blue.
//
// Composite: camera (displaced, absorbed) * (1 + spill * light) + emissive + glow,
// then a soft shoulder so highlights roll off instead of clipping flat.

export class Post {
  constructor(kit) {
    this.kit = kit;
    this.W = 0; this.H = 0;
    this.tex = kit.texture();      // for uploading 2D canvases of light
    const P = (src) => kit.program(`precision highp float; varying vec2 vUv; ${src}`);
    this.pDownFirst = P(`
      uniform sampler2D uEmis; uniform sampler2D uTrail; uniform vec2 uPx;
      vec3 s(vec2 uv) { return texture2D(uEmis, uv).rgb + texture2D(uTrail, uv).rgb; }
      void main() {
        vec3 c = s(vUv) * 4.0 + s(vUv - uPx) + s(vUv + uPx) + s(vUv + vec2(uPx.x, -uPx.y)) + s(vUv - vec2(uPx.x, -uPx.y));
        gl_FragColor = vec4(c / 8.0, 1.0);
      }`);
    this.pDown = P(`
      uniform sampler2D uIn; uniform vec2 uPx;
      void main() {
        vec3 c = texture2D(uIn, vUv).rgb * 4.0;
        c += texture2D(uIn, vUv - uPx).rgb + texture2D(uIn, vUv + uPx).rgb;
        c += texture2D(uIn, vUv + vec2(uPx.x, -uPx.y)).rgb + texture2D(uIn, vUv - vec2(uPx.x, -uPx.y)).rgb;
        gl_FragColor = vec4(c / 8.0, 1.0);
      }`);
    this.pUp = P(`
      uniform sampler2D uIn; uniform sampler2D uSkip; uniform vec2 uPx; uniform float uMix;
      void main() {
        vec3 c = vec3(0.0);
        c += texture2D(uIn, vUv + vec2(-uPx.x * 2.0, 0.0)).rgb;
        c += texture2D(uIn, vUv + vec2(-uPx.x, uPx.y)).rgb * 2.0;
        c += texture2D(uIn, vUv + vec2(0.0, uPx.y * 2.0)).rgb;
        c += texture2D(uIn, vUv + vec2(uPx.x, uPx.y)).rgb * 2.0;
        c += texture2D(uIn, vUv + vec2(uPx.x * 2.0, 0.0)).rgb;
        c += texture2D(uIn, vUv + vec2(uPx.x, -uPx.y)).rgb * 2.0;
        c += texture2D(uIn, vUv + vec2(0.0, -uPx.y * 2.0)).rgb;
        c += texture2D(uIn, vUv + vec2(-uPx.x, -uPx.y)).rgb * 2.0;
        gl_FragColor = vec4(c / 12.0 + texture2D(uSkip, vUv).rgb * uMix, 1.0);
      }`);
    this.pTrail = P(`
      uniform sampler2D uPrev; uniform sampler2D uInject; uniform float uDecay; uniform vec2 uDrift;
      void main() {
        vec3 prev = texture2D(uPrev, vUv - uDrift).rgb * uDecay;
        gl_FragColor = vec4(prev + texture2D(uInject, vUv).rgb, 1.0);
      }`);
    this.pCanvas = P(`
      uniform sampler2D uTex; uniform vec3 uGain;
      void main() { vec4 c = texture2D(uTex, vUv); gl_FragColor = vec4(c.rgb * uGain, c.a); }`);
    this.pComp = P(`
      uniform sampler2D uCam; uniform sampler2D uEmis; uniform sampler2D uTrail; uniform sampler2D uBloom;
      uniform sampler2D uDist; uniform float uSpill; uniform float uGlow; uniform float uShoulder;
      void main() {
        vec4 d = texture2D(uDist, vUv);
        vec3 cam = texture2D(uCam, vUv + d.xy).rgb * exp(-d.z);
        vec3 light = texture2D(uBloom, vUv).rgb;
        vec3 e = texture2D(uEmis, vUv).rgb + texture2D(uTrail, vUv).rgb;
        vec3 x = cam * (1.0 + uSpill * light) + e + light * uGlow;
        // Soft shoulder: identity below the knee, then an exponential roll-off to 1.
        vec3 k = vec3(uShoulder);
        vec3 over = max(x - k, 0.0);
        vec3 col = min(x, k) + (1.0 - k) * (1.0 - exp(-over / (1.0 - k)));
        gl_FragColor = vec4(col, 1.0);
      }`);
  }

  resize(W, H) {
    if (W === this.W && H === this.H) return;
    const k = this.kit;
    this.W = W; this.H = H;
    this.emis = k.target(W, H, { hdr: true });
    const hw = Math.max(1, W >> 1), hh = Math.max(1, H >> 1);
    this.dist = k.target(hw, hh, { hdr: true });
    this.inject = k.target(hw, hh, { hdr: true });
    this.trail = k.pingpong(hw, hh, { hdr: true });
    this.down = []; this.up = [];
    for (let w = hw, h = hh, i = 0; i < 6 && w >= 8 && h >= 8; i++, w >>= 1, h >>= 1) {
      this.down.push(k.target(w, h, { hdr: true }));
      this.up.push(k.target(w, h, { hdr: true }));
    }
    [this.trail.read, this.trail.write].forEach((t) => k.clear(t));
  }

  begin(W, H) {
    this.resize(W, H);
    const k = this.kit;
    k.clear(this.emis); k.clear(this.dist); k.clear(this.inject);
  }

  /** Bind a buffer for an effect to draw into, with additive blending on. */
  emissive() { this.kit.bindTarget(this.emis); this.kit.blendAdd(true); return this.emis; }
  distortion() { this.kit.bindTarget(this.dist); this.kit.blendAdd(true); return this.dist; }
  afterglow() { this.kit.bindTarget(this.inject); this.kit.blendAdd(true); return this.inject; }
  done() { this.kit.blendAdd(false); }

  /**
   * Adds a 2D canvas as light. gain > 1 makes it HDR: a bolt's white core drawn at
   * gain 6 is six times brighter than paper, which is what makes the bloom real.
   */
  addCanvas(canvas, target, gain = [1, 1, 1]) {
    const k = this.kit;
    k.upload(this.tex, canvas);
    k.bindTarget(target); k.blendAdd(true);
    this.pCanvas.use({ uTex: this.tex, uGain: gain }).draw();
    k.blendAdd(false);
  }

  finish(camTex, look = {}) {
    const k = this.kit;
    const { spill = 0.6, glow = 0.35, decay = 0, drift = [0, 0], shoulder = 0.8 } = look;
    k.blendAdd(false);
    // Afterglow
    k.bindTarget(this.trail.write);
    this.pTrail.use({ uPrev: this.trail.read.tex, uInject: this.inject.tex, uDecay: decay, uDrift: drift }).draw();
    this.trail.swap();
    // Bloom pyramid
    const d0 = this.down[0];
    k.bindTarget(d0);
    this.pDownFirst.use({ uEmis: this.emis.tex, uTrail: this.trail.read.tex, uPx: [1 / this.W, 1 / this.H] }).draw();
    for (let i = 1; i < this.down.length; i++) {
      k.bindTarget(this.down[i]);
      this.pDown.use({ uIn: this.down[i - 1].tex, uPx: [0.5 / this.down[i - 1].w, 0.5 / this.down[i - 1].h] }).draw();
    }
    const last = this.down.length - 1;
    let src = this.down[last];
    for (let i = last - 1; i >= 0; i--) {
      k.bindTarget(this.up[i]);
      this.pUp.use({ uIn: src.tex, uSkip: this.down[i].tex, uPx: [0.5 / src.w, 0.5 / src.h], uMix: 1.0 }).draw();
      src = this.up[i];
    }
    // Composite to screen
    k.bindScreen(this.W, this.H);
    this.pComp.use({
      uCam: camTex, uEmis: this.emis.tex, uTrail: this.trail.read.tex, uBloom: src.tex, uDist: this.dist.tex,
      // The up-chain sums every level; divide so settings do not depend on resolution.
      uSpill: spill / this.down.length, uGlow: glow / this.down.length, uShoulder: shoulder,
    }).draw();
  }
}
