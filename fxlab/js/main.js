import { createGL } from './gl.js';
import { Vision, gpuWanted } from './vision.js';
import { Sfx, SOUNDS, renderWav } from './audio.js';
import { Cloak } from './effects/shared.js';
import { Post } from './post.js';
import flame from './effects/flame.js';
import lightning from './effects/lightning.js';
import skeleton from './effects/skeleton.js';
import reveal from './effects/reveal.js';
import cyberface from './effects/cyberface.js';
import invisible from './effects/invisible.js';

const EFFECTS = [flame, lightning, skeleton, reveal, cyberface, invisible];
const $ = (s) => document.querySelector(s);

// One message on the stage for anything that blocks the picture: no input yet, a
// model still downloading, the camera refused, nothing to track, an error. The first
// version only had a small status line under the stage, and a blank stage looked broken.
let noticeKey = '';
function notice(msg, sub = '', err = false) {
  const el = document.querySelector('#notice');
  const key = msg + sub + err;
  if (key === noticeKey) return;
  noticeKey = key;
  el.classList.toggle('show', !!msg);
  el.classList.toggle('err', err);
  el.innerHTML = msg ? `${msg}${sub ? `<small>${sub}</small>` : ''}` : '';
}
window.addEventListener('error', (e) => notice('Something failed', e.message, true));
window.addEventListener('unhandledrejection', (e) => notice('Something failed', String(e.reason?.message || e.reason), true));

// ------------------------------------------------------------------ setup
const glCanvas = $('#gl'), fxCanvas = $('#fx'), stage = $('#stage');
const g2 = fxCanvas.getContext('2d');
const kit = createGL(glCanvas);
const srcTex = kit.texture();
const cloak = new Cloak(kit);
window.__fxCloak = cloak;
const post = new Post(kit);
const sfx = new Sfx();
let modelMsg = '';
const vision = new Vision((m) => { $('#model').textContent = m; modelMsg = m; });
window.__fx = {   // for debugging and the headless test
  vision,
  setParam(id, v) { params[id] = v; renderParams(); },
  get params() { return params; },
  get state() { return state; },
  get W() { return W; }, get H() { return H; },
  get source() { return source; },
  cloak: null,
  /** Load a sample by URL: images and videos (for the motion test). */
  load(url) {
    if (/\.(webm|mp4)$/.test(url)) {
      video.srcObject = null; video.src = url; video.play();
      source = video; sourceReady = () => video.readyState >= 2;
    } else useImage(url);
  },
  select(id) { const e = EFFECTS.find((x) => x.id === id); if (e) selectEffect(e); },
};
const video = document.createElement('video');
video.playsInline = true; video.muted = true; video.loop = true;
let source = null, sourceReady = () => false, mirror = false;
let effect = null, params = {}, state = {}, statusText = '';
let W = 0, H = 0, lastT = performance.now();
const fpsWin = [];

function store(k, v) { try { localStorage.setItem(k, JSON.stringify(v)); } catch { /* private mode */ } }
function load(k) { try { return JSON.parse(localStorage.getItem(k)); } catch { return null; } }

// ------------------------------------------------------------------ input
async function useWebcam() {
  sfx.unlock();
  try {
    const stream = await navigator.mediaDevices.getUserMedia({ video: { width: 1280, height: 720, facingMode: 'user' } });
    video.srcObject = stream; video.src = ''; await video.play();
    source = video; sourceReady = () => video.readyState >= 2; setMirror(true);
    $('#src-label').textContent = 'Webcam';
  } catch (e) {
    $('#src-label').textContent = 'Camera blocked: ' + e.name + ' (use a file or the sample)';
    notice('Camera unavailable', `${e.name}: allow camera access for localhost in Chrome's address bar, or use Sample / Open image`, true);
  }
}

function useFile(file) {
  sfx.unlock();
  const url = URL.createObjectURL(file);
  if (file.type.startsWith('video')) {
    video.srcObject = null; video.src = url; video.play();
    source = video; sourceReady = () => video.readyState >= 2;
  } else useImage(url);
  setMirror(false);
  $('#src-label').textContent = file.name;
}

function useImage(url) {
  const img = new Image();
  img.onload = () => { source = img; sourceReady = () => img.complete && img.naturalWidth > 0; };
  img.src = url;
}

function setMirror(on) { mirror = on; $('#mirror').checked = on; stage.classList.toggle('mirror', on); }

// ------------------------------------------------------------------ effects UI
function selectEffect(e) {
  effect?.stop?.(ctx());
  effect = e; state = {};
  // Fresh start for the new effect: no learnt background or leftover drawing.
  if (W) g2.clearRect(0, 0, W, H);
  cloak.capturePlate(); cloak.seedAll = false;
  const saved = load('fx.' + e.id) || {};
  params = Object.fromEntries(e.params.map((p) => [p.id, saved[p.id] ?? p.value]));
  document.querySelectorAll('.effect').forEach((el) => el.classList.toggle('on', el.dataset.id === e.id));
  renderParams();
  $('#sprite').disabled = !e.sprite;
  location.hash = e.id;
}

function renderParams() {
  const box = $('#params'); box.innerHTML = '';
  for (const p of effect.params) {
    const row = document.createElement('label'); row.className = 'param';
    const val = document.createElement('span'); val.className = 'val';
    const show = () => { val.textContent = typeof params[p.id] === 'number' ? (+params[p.id]).toFixed(p.step < 1 ? 2 : 0) : ''; };
    let input;
    if (p.type === 'select') {
      input = document.createElement('select');
      p.options.forEach((o) => { const op = new Option(o, o); op.selected = params[p.id] === o; input.add(op); });
      input.onchange = () => { params[p.id] = input.value; store('fx.' + effect.id, params); };
    } else {
      input = Object.assign(document.createElement('input'), { type: 'range', min: p.min, max: p.max, step: p.step, value: params[p.id] });
      input.oninput = () => { params[p.id] = +input.value; show(); store('fx.' + effect.id, params); };
    }
    row.append(Object.assign(document.createElement('span'), { className: 'name', textContent: p.label }), input, val);
    show(); box.append(row);
  }
  const acts = $('#actions'); acts.innerHTML = '';
  for (const a of [...(effect.actions || []), { id: '__reset', label: 'Reset to defaults' }]) {
    const b = Object.assign(document.createElement('button'), { textContent: a.label, className: 'ghost' });
    b.onclick = () => {
      if (a.id === '__reset') { params = Object.fromEntries(effect.params.map((p) => [p.id, p.value])); store('fx.' + effect.id, params); renderParams(); }
      else effect.action(a.id, ctx());
    };
    acts.append(b);
  }
}

function buildEffectList() {
  const list = $('#effects');
  for (const e of EFFECTS) {
    const el = document.createElement('button');
    el.className = 'effect'; el.dataset.id = e.id;
    el.innerHTML = `<strong>${e.name}</strong><span>${e.blurb}</span><em>${[].concat(typeof e.needs === 'function' ? 'segment / hand' : e.needs).join(' + ')}</em>`;
    el.onclick = () => { sfx.unlock(); selectEffect(e); };
    list.append(el);
  }
}

function buildSoundList() {
  const list = $('#sounds');
  for (const [id, s] of Object.entries(SOUNDS)) {
    const row = document.createElement('div'); row.className = 'sound';
    row.innerHTML = `<div><strong>${s.name}</strong><span>${s.note}</span></div>`;
    const play = Object.assign(document.createElement('button'), { textContent: '▶', title: 'Play', className: 'icon' });
    play.onclick = () => {
      sfx.unlock();
      if (s.kind === 'oneshot') sfx.play(id);
      else { sfx.loop(id, 1); setTimeout(() => sfx.loop(id, 0), 2500); }
    };
    const dl = Object.assign(document.createElement('button'), { textContent: 'WAV', title: 'Download', className: 'icon' });
    dl.onclick = async () => download(await renderWav(id), `smile-${id}.wav`);
    row.append(play, dl); list.append(row);
  }
  $('#sounds-all').onclick = async () => {
    for (const id of Object.keys(SOUNDS)) { download(await renderWav(id), `smile-${id}.wav`); await new Promise((r) => setTimeout(r, 300)); }
  };
}

// ------------------------------------------------------------------ export
function download(blob, name) {
  const a = document.createElement('a'); a.href = URL.createObjectURL(blob); a.download = name; a.click();
  setTimeout(() => URL.revokeObjectURL(a.href), 4000);
}

/** The stage as one image: camera + GL effects + 2D effects, mirrored like the screen. */
function composite(target) {
  const c = target.getContext('2d');
  c.save();
  if (mirror) { c.translate(W, 0); c.scale(-1, 1); }
  c.drawImage(glCanvas, 0, 0); c.drawImage(fxCanvas, 0, 0);
  c.restore();
}

$('#snap').onclick = () => {
  const c = Object.assign(document.createElement('canvas'), { width: W, height: H });
  composite(c); c.toBlob((b) => download(b, `smile-${effect.id}.png`));
};

let recorder = null, recCanvas = null;
$('#record').onclick = () => {
  if (recorder) { recorder.stop(); return; }
  recCanvas = Object.assign(document.createElement('canvas'), { width: W, height: H });
  const stream = recCanvas.captureStream(30);
  sfx.stream?.stream.getAudioTracks().forEach((t) => stream.addTrack(t));
  const chunks = [];
  recorder = new MediaRecorder(stream, { mimeType: MediaRecorder.isTypeSupported('video/webm;codecs=vp9') ? 'video/webm;codecs=vp9' : 'video/webm' });
  recorder.ondataavailable = (e) => chunks.push(e.data);
  recorder.onstop = () => { download(new Blob(chunks, { type: 'video/webm' }), `smile-${effect.id}.webm`); recorder = null; $('#record').textContent = 'Record'; $('#record').classList.remove('rec'); };
  recorder.start(); $('#record').textContent = 'Stop'; $('#record').classList.add('rec');
};

$('#sprite').onclick = () => {
  const sp = effect.sprite; if (!sp) return;
  const cols = Math.min(8, sp.frames), rows = Math.ceil(sp.frames / cols);
  const sheet = Object.assign(document.createElement('canvas'), { width: sp.w * cols, height: sp.h * rows });
  const sg = sheet.getContext('2d');
  const frame = Object.assign(document.createElement('canvas'), { width: sp.w, height: sp.h });
  let k2 = null;
  if (!sp.canvas2d) k2 = createGL(frame, { alpha: true });
  for (let i = 0; i < sp.frames; i++) {
    const t = i / sp.fps;
    if (sp.canvas2d) { const fg = frame.getContext('2d'); fg.clearRect(0, 0, sp.w, sp.h); sp.draw(fg, t, params); }
    else {
      k2.bindScreen(sp.w, sp.h); k2.gl.clearColor(0, 0, 0, 0); k2.gl.clear(k2.gl.COLOR_BUFFER_BIT);
      sp.draw(k2, t, params);
    }
    sg.drawImage(frame, (i % cols) * sp.w, Math.floor(i / cols) * sp.h);
  }
  sheet.toBlob((b) => download(b, `smile-${effect.id}-sprite.png`));
  download(new Blob([JSON.stringify({ effect: effect.id, frames: sp.frames, fps: sp.fps, frameWidth: sp.w, frameHeight: sp.h, columns: cols, params }, null, 2)], { type: 'application/json' }), `smile-${effect.id}-sprite.json`);
};

// ------------------------------------------------------------------ loop
function ctx() {
  return {
    kit, gl: kit.gl, W, H, t: performance.now() / 1000, dt: 1 / 30, p: params, state, vision, sfx, cloak, post,
    src: srcTex, cam: srcTex, source, g2, status: (m) => { statusText = m; },
  };
}

function drawPoints() {
  g2.save(); g2.fillStyle = 'rgba(255,214,10,0.9)';
  const dots = [...vision.hands().flat(), ...(vision.pose() || []), ...(vision.face() || []).filter((_, i) => i % 6 === 0)];
  dots.forEach((l) => { g2.beginPath(); g2.arc(l.x * W, l.y * H, 2.2, 0, 7); g2.fill(); });
  g2.restore();
}

function frame(nowMs) {
  requestAnimationFrame(frame);
  const dt = Math.min(0.1, (nowMs - lastT) / 1000); lastT = nowMs;
  if (!source) { notice('Choose an input', 'Webcam, Open image / video, or Sample - top right'); return; }
  if (!sourceReady() || !effect) { notice('Starting input…'); return; }
  const sw = source.videoWidth || source.naturalWidth, sh = source.videoHeight || source.naturalHeight;
  // Cap the working size: effects are judged at phone-preview resolution anyway.
  const s = Math.min(1, 1280 / Math.max(sw, sh));
  const w = Math.round(sw * s), h = Math.round(sh * s);
  if (w !== W || h !== H) { W = glCanvas.width = fxCanvas.width = w; H = glCanvas.height = fxCanvas.height = h; }

  kit.upload(srcTex, source);
  const needs = typeof effect.needs === 'function' ? effect.needs(params) : effect.needs;
  vision.run(source, needs);

  // Light buffers for this frame; the camera is composited once, after the effect.
  post.begin(W, H);
  // The 2D layer belongs to whichever effect is current. GL-only effects never touch
  // it, so without this the previous effect's drawing stayed frozen on screen.
  g2.setTransform(1, 0, 0, 1, 0, 0);
  g2.globalCompositeOperation = 'source-over';
  g2.clearRect(0, 0, W, H);
  const c = ctx(); c.dt = dt;
  try { effect.render(c); } catch (e) { console.error(e); statusText = 'error: ' + e.message; }
  // Test hook: measure on exactly the frame just rendered (see tools/fxlab-cloak-test.mjs).
  if (window.__fxProbe) { const f = window.__fxProbe; window.__fxProbe = null; try { window.__fxProbeOut = f(source, c); } catch (e) { window.__fxProbeOut = { error: String(e) }; } }
  // Composite: camera (or the effect's replacement, e.g. the cloak) lit by the
  // effect's light, plus the light itself, glow and afterglow.
  post.finish(c.cam, { ...(effect.look || {}), ...(c.look || {}) });
  // Stage message: model downloads first, then "nothing to track" hints from the effect.
  const loadingNeeded = needs.find((k) => !vision.tasks[k]);
  if (loadingNeeded) {
    notice(/failed/.test(modelMsg) ? `The ${loadingNeeded} model failed to load` : `Loading the ${loadingNeeded} model…`,
      /failed/.test(modelMsg) ? 'Check the network, then reload the page' : 'First time only - about 10-25 MB from Google\'s CDN', /failed/.test(modelMsg));
  } else if (/^(show|waiting|open your|nobody)/.test(statusText)) {
    notice(statusText[0].toUpperCase() + statusText.slice(1), source === video ? '' : 'The sample photo has only hands - use Webcam for face and body effects');
  } else notice('');
  if ($('#points').checked) drawPoints();
  if (recorder && recCanvas) composite(recCanvas);

  fpsWin.push(nowMs); while (fpsWin.length && nowMs - fpsWin[0] > 1000) fpsWin.shift();
  $('#fps').textContent = `${fpsWin.length} fps`;
  $('#ms').textContent = (Object.entries(vision.ms).filter(([k]) => needs.includes(k)).map(([k, v]) => `${k} ${v.toFixed(0)} ms`).join(' · ') || '—') + ` · track ${vision.hz} Hz`;
  $('#status').textContent = statusText;
}

// ------------------------------------------------------------------ wire up
$('#webcam').onclick = useWebcam;
$('#file').onchange = (e) => e.target.files[0] && useFile(e.target.files[0]);
$('#sample').onclick = () => { sfx.unlock(); useImage('samples/hand.jpg'); setMirror(false); $('#src-label').textContent = 'Sample: hand photo'; };
$('#mirror').onchange = (e) => setMirror(e.target.checked);
$('#sound-on').onchange = (e) => { sfx.unlock(); sfx.setEnabled(e.target.checked); };
// GPU tracking is opt-in; changing it reloads so every model is rebuilt on the new delegate.
$('#gpu').checked = gpuWanted();
$('#gpu').onchange = (e) => { try { localStorage.setItem('fx.gpu', e.target.checked ? '1' : '0'); } catch { /* ignore */ } location.reload(); };
buildEffectList();
buildSoundList();
selectEffect(EFFECTS.find((e) => e.id === location.hash.slice(1)) || EFFECTS[0]);
// Start on the sample so the lab shows something immediately; Webcam is one click.
useImage('samples/hand.jpg'); $('#src-label').textContent = 'Sample photo - press Webcam for live';
requestAnimationFrame(frame);
