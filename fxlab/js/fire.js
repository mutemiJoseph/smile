import { NOISE_GLSL } from './gl.js';

// A real-time 2D fire simulation (Eulerian fluid on the GPU).
//
// Pipeline, after the standard GPU smoke/fire solvers (Stam's Stable Fluids, the NTNU
// GPU fire thesis, Unity's "Ignitement" breakdown):
//   1. advect the scalar field (temperature, fuel, soot) through the velocity field;
//      fuel BURNS when it is hot enough, turning into heat and soot; heat radiates away;
//   2. emitters inject fuel and a pilot flame (the palm);
//   3. advect velocity; add buoyancy (hot gas rises, soot weighs it down), a curl-noise
//      turbulence force, and vorticity confinement (re-injects the small eddies that a
//      coarse grid smears out - the licking, curling detail of real fire);
//   4. project: make the velocity divergence-free (pressure solve, Jacobi iterations).
//
// Units: the grid has square cells in screen space; velocity is in cells per second.
// Everything here is y-UP (uv 0..1), like GL.

const SCALAR_SCALE = 2;
/** px/s range of the emitter-texture velocity encoding (+/- VSCALE/2). */
export const VSCALE = 3000;   // scalar field resolution relative to the velocity grid

export class FireSim {
  constructor(kit, cells = 224) {
    this.kit = kit; this.cells = cells; this.W = 0; this.H = 0;
    const P = (src) => kit.program(`precision highp float; varying vec2 vUv; ${src}`);
    this.pClear = P(`void main() { gl_FragColor = vec4(0.0); }`);
    // The emitter is a TEXTURE painted each frame from the tracked hand (see
    // flame.js): R = fuel weight, G/B = the velocity that part of the hand wants the
    // gas to have (jet along the palm normal + the hand's own motion), encoded
    // (v / VSCALE + 0.5), y-up px/s. Painting the real hand shape - palm and every
    // finger segment - is what lets the fire sit ON the palm and ride the fingers.
    const EMIT = `
      uniform sampler2D uEmit; uniform float uVScale; uniform float uCellPerPx;
      float emitW(vec2 uv) { return texture2D(uEmit, uv).r; }
      vec2 emitV(vec2 uv) { return (texture2D(uEmit, uv).gb - 0.5) * uVScale * uCellPerPx; }`;
    this.pScalar = P(`
      uniform sampler2D uField; uniform sampler2D uVel; uniform vec2 uVelPx; uniform float uDt;
      uniform float uBurn; uniform float uHeat; uniform float uSoot; uniform float uCool; uniform float uSootDecay;
      uniform float uFuel; uniform float uPilot;
      ${EMIT}
      void main() {
        vec2 v = texture2D(uVel, vUv).xy;
        vec4 f = texture2D(uField, vUv - v * uDt * uVelPx);
        float T = f.r, F = f.g, S = f.b;
        // Combustion: fuel needs heat to burn; burning releases heat and soot.
        float burn = F * min(1.0, uBurn * uDt * smoothstep(0.05, 0.35, T));
        F -= burn; T += burn * uHeat; S += burn * uSoot;
        // Radiative cooling: the hotter, the faster (a softened T^4 law).
        T *= exp(-uCool * uDt * (0.4 + T * T));
        S *= exp(-uSootDecay * uDt);
        F *= exp(-1.2 * uDt);
        float w = emitW(vUv);
        F += w * uFuel * uDt;
        T = max(T, w * uPilot);     // the pilot keeps the root lit
        gl_FragColor = vec4(T, F, S, 1.0);
      }`);
    this.pVel = P(`
      uniform sampler2D uVel; uniform sampler2D uField; uniform vec2 uPx; uniform float uDt;
      uniform float uBuoy; uniform float uWeight; uniform float uTurb; uniform float uTime; uniform float uNoiseScale;
      ${NOISE_GLSL}
      ${EMIT}
      vec2 curlNoise(vec2 p) {
        float e = 0.1;
        float n1 = fbm(p + vec2(0.0, e)), n2 = fbm(p - vec2(0.0, e));
        float n3 = fbm(p + vec2(e, 0.0)), n4 = fbm(p - vec2(e, 0.0));
        return vec2(n1 - n2, -(n3 - n4)) / (2.0 * e);
      }
      void main() {
        vec2 v = texture2D(uVel, vUv).xy;
        v = texture2D(uVel, vUv - v * uDt * uPx).xy * exp(-0.6 * uDt);
        vec4 f = texture2D(uField, vUv);
        v.y += (uBuoy * f.r - uWeight * f.b) * uDt;
        // Turbulence where it is hot: the 5-7 Hz flicker of a palm-sized flame comes
        // from eddies shed off its sides, seeded here and grown by confinement.
        vec2 p = vUv / uPx / uNoiseScale + vec2(0.0, -uTime * 1.7);
        v += curlNoise(p + vec2(uTime * 0.3, 0.0)) * uTurb * min(f.r, 1.5) * uDt;
        float w = emitW(vUv);
        // Relax toward the hand's wanted velocity where the hand is.
        v = mix(v, emitV(vUv), clamp(w * 6.0 * uDt, 0.0, 1.0));
        gl_FragColor = vec4(v, 0.0, 1.0);
      }`);
    this.pCurl = P(`
      uniform sampler2D uVel; uniform vec2 uPx;
      void main() {
        float l = texture2D(uVel, vUv - vec2(uPx.x, 0.0)).y, r = texture2D(uVel, vUv + vec2(uPx.x, 0.0)).y;
        float b = texture2D(uVel, vUv - vec2(0.0, uPx.y)).x, t = texture2D(uVel, vUv + vec2(0.0, uPx.y)).x;
        gl_FragColor = vec4(0.5 * ((r - l) - (t - b)), 0.0, 0.0, 1.0);
      }`);
    this.pVort = P(`
      uniform sampler2D uVel; uniform sampler2D uCurl; uniform vec2 uPx; uniform float uEps; uniform float uDt;
      void main() {
        float l = abs(texture2D(uCurl, vUv - vec2(uPx.x, 0.0)).x), r = abs(texture2D(uCurl, vUv + vec2(uPx.x, 0.0)).x);
        float b = abs(texture2D(uCurl, vUv - vec2(0.0, uPx.y)).x), t = abs(texture2D(uCurl, vUv + vec2(0.0, uPx.y)).x);
        float c = texture2D(uCurl, vUv).x;
        vec2 g = vec2(r - l, t - b) * 0.5;
        g /= length(g) + 1e-4;
        vec2 v = texture2D(uVel, vUv).xy + uEps * vec2(g.y, -g.x) * c * uDt;
        gl_FragColor = vec4(v, 0.0, 1.0);
      }`);
    this.pDiv = P(`
      uniform sampler2D uVel; uniform vec2 uPx;
      void main() {
        float l = texture2D(uVel, vUv - vec2(uPx.x, 0.0)).x, r = texture2D(uVel, vUv + vec2(uPx.x, 0.0)).x;
        float b = texture2D(uVel, vUv - vec2(0.0, uPx.y)).y, t = texture2D(uVel, vUv + vec2(0.0, uPx.y)).y;
        gl_FragColor = vec4(0.5 * (r - l + t - b), 0.0, 0.0, 1.0);
      }`);
    this.pJacobi = P(`
      uniform sampler2D uP; uniform sampler2D uDiv; uniform vec2 uPx;
      void main() {
        float l = texture2D(uP, vUv - vec2(uPx.x, 0.0)).x, r = texture2D(uP, vUv + vec2(uPx.x, 0.0)).x;
        float b = texture2D(uP, vUv - vec2(0.0, uPx.y)).x, t = texture2D(uP, vUv + vec2(0.0, uPx.y)).x;
        gl_FragColor = vec4((l + r + b + t - texture2D(uDiv, vUv).x) * 0.25, 0.0, 0.0, 1.0);
      }`);
    this.pGrad = P(`
      uniform sampler2D uVel; uniform sampler2D uP; uniform vec2 uPx;
      void main() {
        float l = texture2D(uP, vUv - vec2(uPx.x, 0.0)).x, r = texture2D(uP, vUv + vec2(uPx.x, 0.0)).x;
        float b = texture2D(uP, vUv - vec2(0.0, uPx.y)).x, t = texture2D(uP, vUv + vec2(0.0, uPx.y)).x;
        gl_FragColor = vec4(texture2D(uVel, vUv).xy - 0.5 * vec2(r - l, t - b), 0.0, 1.0);
      }`);
    this.pScale = P(`uniform sampler2D uIn; uniform float uK; void main() { gl_FragColor = texture2D(uIn, vUv) * uK; }`);
  }

  resize(W, H) {
    if (W === this.W && H === this.H) return;
    const k = this.kit;
    this.W = W; this.H = H;
    this.vw = this.cells; this.vh = Math.max(8, Math.round(this.cells * H / W));
    const vopt = { hdr: true };
    this.vel = k.pingpong(this.vw, this.vh, vopt);
    this.pre = k.pingpong(this.vw, this.vh, vopt);
    this.div = k.target(this.vw, this.vh, vopt);
    this.curl = k.target(this.vw, this.vh, vopt);
    this.field = k.pingpong(this.vw * SCALAR_SCALE, this.vh * SCALAR_SCALE, vopt);
    this.reset();
  }

  reset() {
    if (!this.vel) return;
    for (const t of [this.vel.read, this.vel.write, this.pre.read, this.pre.write, this.field.read, this.field.write]) this.kit.clear(t);
  }

  /** One simulation step. emitTex: see EMIT above. */
  step(dt, t, emitTex, p) {
    const k = this.kit;
    k.blendAdd(false);
    const vPx = [1 / this.vw, 1 / this.vh];
    const emitU = { uEmit: emitTex, uVScale: VSCALE, uCellPerPx: this.vw / this.W };
    // 1-2. scalars: advect, burn, cool, emit
    k.bindTarget(this.field.write);
    this.pScalar.use({
      uField: this.field.read.tex, uVel: this.vel.read.tex, uVelPx: vPx, uDt: dt,
      uBurn: p.burn, uHeat: p.heat, uSoot: p.soot, uCool: p.cool, uSootDecay: 1.4,
      uFuel: p.fuel, uPilot: 0.55, ...emitU,
    }); this.pScalar.draw();
    this.field.swap();

    // 3. velocity: advect, buoyancy, turbulence, jet
    k.bindTarget(this.vel.write);
    this.pVel.use({
      uVel: this.vel.read.tex, uField: this.field.read.tex, uPx: vPx, uDt: dt,
      uBuoy: p.buoyancy, uWeight: 18, uTurb: p.turbulence, uTime: t * p.speed, uNoiseScale: 9, ...emitU,
    }); this.pVel.draw();
    this.vel.swap();
    // vorticity confinement
    k.bindTarget(this.curl); this.pCurl.use({ uVel: this.vel.read.tex, uPx: vPx }).draw();
    k.bindTarget(this.vel.write);
    this.pVort.use({ uVel: this.vel.read.tex, uCurl: this.curl.tex, uPx: vPx, uEps: p.vorticity, uDt: dt }).draw();
    this.vel.swap();

    // 4. projection
    k.bindTarget(this.div); this.pDiv.use({ uVel: this.vel.read.tex, uPx: vPx }).draw();
    k.bindTarget(this.pre.write); this.pScale.use({ uIn: this.pre.read.tex, uK: 0.8 }).draw(); this.pre.swap();
    for (let i = 0; i < 24; i++) {
      k.bindTarget(this.pre.write);
      this.pJacobi.use({ uP: this.pre.read.tex, uDiv: this.div.tex, uPx: vPx }).draw();
      this.pre.swap();
    }
    k.bindTarget(this.vel.write);
    this.pGrad.use({ uVel: this.vel.read.tex, uP: this.pre.read.tex, uPx: vPx }).draw();
    this.vel.swap();
  }
}

/**
 * Light from the simulated fire. Colour follows temperature like a real flame
 * (incandescent soot: deep red -> orange -> yellow -> near white), brightness rises
 * steeply with temperature (radiation ~ T^4, softened), and where unburnt fuel is
 * reacting at the root there is a faint, see-through blue - the blue base of a
 * real flame, before soot forms.
 */
export const FIRE_LIGHT = `
  uniform sampler2D uField; uniform float uGain; uniform float uBlue; uniform float uHue; uniform float uFieldPx;
  vec3 blackbody(float kelvin) {
    float t = kelvin / 100.0;
    float r = 1.0;
    float g = clamp((99.4708 * log(t) - 161.1196) / 255.0, 0.0, 1.0);
    float b = t <= 19.0 ? 0.0 : clamp((138.5177 * log(t - 10.0) - 305.0448) / 255.0, 0.0, 1.0);
    return vec3(r, g, b);
  }
  vec3 hueShift(vec3 c, float h) {
    float a = h * 6.2832; vec3 k = vec3(0.57735);
    return c * cos(a) + cross(k, c) * sin(a) + k * dot(k, c) * (1.0 - cos(a));
  }
  vec3 fireLight(vec2 uv) {
    vec4 f = texture2D(uField, uv);
    float T = f.r, F = f.g, S = f.b;
    float kel = 900.0 + 1400.0 * clamp(T, 0.0, 1.6);
    float rad = pow(clamp(T, 0.0, 2.0), 2.6);
    // Soot is what makes a flame luminous and yellow; very clean gas stays dim.
    float lum = rad * (0.35 + 0.65 * clamp(S * 3.0, 0.0, 1.0));
    vec3 c = blackbody(kel) * lum * uGain;
    // Blue reaction zone: fuel actively burning, low soot.
    float react = clamp(F * 2.0, 0.0, 1.0) * smoothstep(0.08, 0.5, T) * (1.0 - clamp(S * 4.0, 0.0, 1.0));
    c += vec3(0.10, 0.28, 1.0) * react * uBlue;
    return max(hueShift(c, uHue), 0.0);
  }`;
