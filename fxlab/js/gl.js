// Minimal WebGL2 toolkit. Shaders are written in GLSL ES 1.00 style (attribute /
// varying / texture2D / gl_FragColor) on purpose: that is the dialect smile's
// Android pipeline compiles, so an effect designed here ports by copy-paste.

export function createGL(canvas, opts = {}) {
  // alpha: true only for sprite rendering, where frames go onto a transparent sheet.
  const gl = canvas.getContext('webgl2', { premultipliedAlpha: true, alpha: !!opts.alpha, preserveDrawingBuffer: true });
  if (!gl) throw new Error('WebGL2 not available');
  // Float render targets let light add up past 1.0 (HDR) before bloom and tone mapping;
  // without them emissive effects clip flat. Falls back to 8-bit where unsupported.
  const hdrOK = !!gl.getExtension('EXT_color_buffer_float');
  gl.getExtension('OES_texture_float_linear');

  const quad = gl.createBuffer();
  gl.bindBuffer(gl.ARRAY_BUFFER, quad);
  gl.bufferData(gl.ARRAY_BUFFER, new Float32Array([-1, -1, 1, -1, -1, 1, 1, 1]), gl.STATIC_DRAW);

  const VERT = `
    attribute vec2 aPos;
    varying vec2 vUv;
    void main() { vUv = aPos * 0.5 + 0.5; gl_Position = vec4(aPos, 0.0, 1.0); }`;

  function compile(type, src) {
    const s = gl.createShader(type);
    gl.shaderSource(s, src);
    gl.compileShader(s);
    if (!gl.getShaderParameter(s, gl.COMPILE_STATUS)) {
      const log = gl.getShaderInfoLog(s);
      throw new Error('shader: ' + log + '\n' + src.split('\n').map((l, i) => `${i + 1}: ${l}`).join('\n'));
    }
    return s;
  }

  /** Builds a full-screen program; returns { use(uniforms), draw() }. */
  function program(frag) {
    const p = gl.createProgram();
    gl.attachShader(p, compile(gl.VERTEX_SHADER, VERT));
    gl.attachShader(p, compile(gl.FRAGMENT_SHADER, frag));
    gl.bindAttribLocation(p, 0, 'aPos');
    gl.linkProgram(p);
    if (!gl.getProgramParameter(p, gl.LINK_STATUS)) throw new Error(gl.getProgramInfoLog(p));
    const loc = {};
    const L = (n) => (n in loc ? loc[n] : (loc[n] = gl.getUniformLocation(p, n)));
    return {
      use(u = {}) {
        gl.useProgram(p);
        let unit = 0;
        for (const [k, v] of Object.entries(u)) {
          const l = L(k);
          if (l === null) continue;
          if (v instanceof WebGLTexture) {
            gl.activeTexture(gl.TEXTURE0 + unit);
            gl.bindTexture(gl.TEXTURE_2D, v);
            gl.uniform1i(l, unit++);
          } else if (typeof v === 'number') gl.uniform1f(l, v);
          else if (v.length === 2) gl.uniform2fv(l, v);
          else if (v.length === 3) gl.uniform3fv(l, v);
          else if (v.length === 4) gl.uniform4fv(l, v);
          else if (v.length === 9) gl.uniformMatrix3fv(l, false, v);
        }
        return this;
      },
      draw() {
        gl.bindBuffer(gl.ARRAY_BUFFER, quad);
        gl.enableVertexAttribArray(0);
        gl.vertexAttribPointer(0, 2, gl.FLOAT, false, 0, 0);
        gl.drawArrays(gl.TRIANGLE_STRIP, 0, 4);
      },
    };
  }

  function texture(filter = gl.LINEAR) {
    const t = gl.createTexture();
    gl.bindTexture(gl.TEXTURE_2D, t);
    gl.texParameteri(gl.TEXTURE_2D, gl.TEXTURE_MIN_FILTER, filter);
    gl.texParameteri(gl.TEXTURE_2D, gl.TEXTURE_MAG_FILTER, filter);
    gl.texParameteri(gl.TEXTURE_2D, gl.TEXTURE_WRAP_S, gl.CLAMP_TO_EDGE);
    gl.texParameteri(gl.TEXTURE_2D, gl.TEXTURE_WRAP_T, gl.CLAMP_TO_EDGE);
    return t;
  }

  /** Uploads a video/image/canvas, flipped so texture y runs UP like the app's GL. */
  function upload(tex, source) {
    gl.bindTexture(gl.TEXTURE_2D, tex);
    gl.pixelStorei(gl.UNPACK_FLIP_Y_WEBGL, true);
    gl.texImage2D(gl.TEXTURE_2D, 0, gl.RGBA, gl.RGBA, gl.UNSIGNED_BYTE, source);
    gl.pixelStorei(gl.UNPACK_FLIP_Y_WEBGL, false);
  }

  /** Single-channel mask upload (w x h bytes), flipped to y-up. */
  function uploadMask(tex, bytes, w, h) {
    gl.bindTexture(gl.TEXTURE_2D, tex);
    gl.pixelStorei(gl.UNPACK_ALIGNMENT, 1);
    const flipped = new Uint8Array(w * h);
    for (let y = 0; y < h; y++) flipped.set(bytes.subarray((h - 1 - y) * w, (h - y) * w), y * w);
    gl.texImage2D(gl.TEXTURE_2D, 0, gl.R8, w, h, 0, gl.RED, gl.UNSIGNED_BYTE, flipped);
    gl.pixelStorei(gl.UNPACK_ALIGNMENT, 4);
  }

  /** An offscreen colour target; { hdr: true } for half-float light buffers. */
  function target(w, h, opts = {}) {
    const tex = texture();
    if (opts.hdr && hdrOK) gl.texImage2D(gl.TEXTURE_2D, 0, gl.RGBA16F, w, h, 0, gl.RGBA, gl.HALF_FLOAT, null);
    else gl.texImage2D(gl.TEXTURE_2D, 0, gl.RGBA, w, h, 0, gl.RGBA, gl.UNSIGNED_BYTE, null);
    const fbo = gl.createFramebuffer();
    gl.bindFramebuffer(gl.FRAMEBUFFER, fbo);
    gl.framebufferTexture2D(gl.FRAMEBUFFER, gl.COLOR_ATTACHMENT0, gl.TEXTURE_2D, tex, 0);
    gl.bindFramebuffer(gl.FRAMEBUFFER, null);
    return { tex, fbo, w, h, hdr: !!(opts.hdr && hdrOK) };
  }

  /** A pair of targets that swap roles each step (read one, write the other). */
  function pingpong(w, h, opts) {
    const a = target(w, h, opts), b = target(w, h, opts);
    return {
      read: a, write: b, w, h,
      swap() { const t = this.read; this.read = this.write; this.write = t; },
    };
  }

  function clear(t, r = 0, g = 0, b = 0, a = 0) {
    gl.bindFramebuffer(gl.FRAMEBUFFER, t.fbo);
    gl.viewport(0, 0, t.w, t.h);
    gl.clearColor(r, g, b, a);
    gl.clear(gl.COLOR_BUFFER_BIT);
  }

  /** Pure additive blending, for light accumulating in an HDR buffer. */
  function blendAdd(on) {
    if (on) { gl.enable(gl.BLEND); gl.blendFunc(gl.ONE, gl.ONE); }
    else gl.disable(gl.BLEND);
  }

  function bindScreen(w, h) {
    gl.bindFramebuffer(gl.FRAMEBUFFER, null);
    gl.viewport(0, 0, w, h);
  }

  function bindTarget(t) {
    gl.bindFramebuffer(gl.FRAMEBUFFER, t.fbo);
    gl.viewport(0, 0, t.w, t.h);
  }

  /** Premultiplied "light over": glowing effects add light, dense cores occlude a little. */
  function blendLight(on) {
    if (on) { gl.enable(gl.BLEND); gl.blendFunc(gl.ONE, gl.ONE_MINUS_SRC_ALPHA); }
    else gl.disable(gl.BLEND);
  }

  return { gl, program, texture, upload, uploadMask, target, pingpong, clear, bindScreen, bindTarget, blendLight, blendAdd, hdrOK };
}

/** Shared GLSL: hashing, value noise and fbm, identical to the Android shaders. */
export const NOISE_GLSL = `
  float hash(vec2 p) { p = fract(p * vec2(123.34, 456.21)); p += dot(p, p + 45.32); return fract(p.x * p.y); }
  float noise(vec2 p) {
    vec2 i = floor(p); vec2 f = fract(p); vec2 u = f * f * (3.0 - 2.0 * f);
    return mix(mix(hash(i), hash(i + vec2(1.0, 0.0)), u.x), mix(hash(i + vec2(0.0, 1.0)), hash(i + vec2(1.0, 1.0)), u.x), u.y);
  }
  float fbm(vec2 p) {
    float v = 0.0; float a = 0.5;
    for (int i = 0; i < 5; i++) { v += a * noise(p); p = p * 2.03 + vec2(1.7, 9.2); a *= 0.5; }
    return v;
  }`;
