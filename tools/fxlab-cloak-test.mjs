// Invisibility test: every "Hide" mode on a person photo, hands on the palms photo,
// and MOTION ACCURACY on samples/motion.webm (fast pan/tilt/zoom).
//
// Motion metric: on the very frame being shown, the segmenter and hand tracker are run
// fresh (ground truth) and compared with the mask the cloak actually used:
//   iou_warped  - the mask after warping to the live landmarks (what users see)
//   iou_stale   - the same mask pieces NOT warped (what a lagging mask would be)
//   lm_err_px   - predicted hand landmarks vs fresh detection, mean px at 960 wide
//
//   node tools/fxlab-cloak-test.mjs <outdir>     (lab served on :8765)
import { spawn } from 'node:child_process';
import { writeFileSync, mkdtempSync, mkdirSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
const out = process.argv[2] || 'cloak-test-out';
mkdirSync(out, { recursive: true });
const prof = mkdtempSync(join(tmpdir(), 'fxlab-chrome-'));
const chrome = spawn(process.env.CHROME || 'google-chrome', ['--headless=new', '--remote-debugging-port=9335', `--user-data-dir=${prof}`,
  '--use-angle=swiftshader', '--enable-unsafe-swiftshader', '--window-size=1400,900', '--autoplay-policy=no-user-gesture-required', 'about:blank'], { stdio: 'ignore' });
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
let tabs;
for (let i = 0; i < 40; i++) { try { tabs = await (await fetch('http://127.0.0.1:9335/json')).json(); break; } catch { await sleep(250); } }
const ws = new WebSocket(tabs.find((t) => t.type === 'page').webSocketDebuggerUrl);
await new Promise((r) => (ws.onopen = r));
let id = 0; const pend = {}; const errs = [];
ws.onmessage = (m) => {
  const d = JSON.parse(m.data);
  if (d.id && pend[d.id]) { pend[d.id](d); delete pend[d.id]; }
  if (d.method === 'Runtime.exceptionThrown') errs.push(JSON.stringify(d.params.exceptionDetails.exception?.description || d.params.exceptionDetails.text).slice(0, 300));
  if (d.method === 'Runtime.consoleAPICalled' && d.params.type === 'error') {
    const t = d.params.args.map((a) => a.value ?? a.description ?? '').join(' ');
    if (!/XNNPACK/.test(t)) errs.push(t.slice(0, 300));
  }
};
const send = (method, params = {}) => new Promise((r) => { const i = ++id; pend[i] = r; ws.send(JSON.stringify({ id: i, method, params })); });
const ev = async (e) => (await send('Runtime.evaluate', { expression: e, awaitPromise: true, returnByValue: true })).result?.result?.value;
const shot = async (name) => {
  const r = JSON.parse(await ev(`JSON.stringify(document.querySelector('#stage').getBoundingClientRect())`));
  const s = await send('Page.captureScreenshot', { format: 'png', clip: { x: r.x, y: r.y, width: r.width, height: r.height, scale: 1 } });
  writeFileSync(`${out}/${name}.png`, Buffer.from(s.result.data, 'base64'));
};
const waitReady = async (kinds, ms = 90000) => {
  const t0 = Date.now();
  while (Date.now() - t0 < ms) {
    const ok = await ev(`${JSON.stringify(kinds)}.every((k) => __fx.vision.tasks[k])`);
    if (ok) return true; await sleep(1000);
  }
  return false;
};
await send('Runtime.enable'); await send('Page.enable');
await send('Page.navigate', { url: 'http://127.0.0.1:8765/#invisible' });
await sleep(3000);

// ---------------------------------------------------------------- static modes
const modes = process.env.MOTION_ONLY ? [] : [['person.jpg', 'Whole body'], ['person.jpg', 'Clothes only'], ['person.jpg', 'Skin only'], ['person.jpg', 'Face & hair'], ['hand.jpg', 'Hands']];
for (const [img, part] of modes) {
  await ev(`__fx.select('invisible'); __fx.load('samples/${img}'); __fx.setParam('part', ${JSON.stringify(part)}); __fx.setParam('showMask','On')`);
  await waitReady(part === 'Hands' ? ['hand', 'segment'] : ['segment', 'pose']);
  await sleep(12000);
  const tag = part.replace(/[^a-z]+/gi, '_').toLowerCase();
  await shot(`${tag}_mask`);
  await ev(`__fx.setParam('showMask','Off')`); await sleep(5000);
  await shot(`${tag}`);
  console.log(`${part.padEnd(13)} | ${await ev(`document.querySelector('#status').textContent`)}`);
}

// ---------------------------------------------------------------- motion accuracy
await ev(`__fx.select('invisible'); __fx.setParam('part','Hands'); __fx.setParam('showMask','Off'); __fx.load('samples/motion.webm')`);
await waitReady(['hand', 'segment']);
// Software rendering makes inference ~100x slower than a real GPU/CPU path; slowing
// the clip restores a realistic ratio of hand motion per model update.
await ev(`__fx.source.playbackRate = +(${JSON.stringify(process.env.RATE || '0.15')})`);
await sleep(8000);
const PROBE = `(() => {
  window.__fxProbeOut = undefined;
  window.__fxProbe = (src, c) => {
    const v = __fx.vision, st = c.state;
    if (!st.pieces || !st.pieces.length) return { skip: 'no pieces' };
    const seg = v.results.segment; const sw = seg.w, sh = seg.h;
    const cv = document.createElement('canvas'); cv.width = src.videoWidth; cv.height = src.videoHeight;
    cv.getContext('2d').drawImage(src, 0, 0);
    const ts = v._ts();
    const sr = v.models.segment.segmentForVideo(cv, ts);
    const skin = sr.confidenceMasks[2].getAsFloat32Array().slice(); sr.close();
    const hr = v.models.hand.detectForVideo(cv, v._ts());
    // Truth mask = fresh skin inside fresh hand regions (same rule as the effect).
    const reg = document.createElement('canvas'); reg.width = sw; reg.height = sh; const rg = reg.getContext('2d');
    rg.fillStyle = '#000'; rg.fillRect(0, 0, sw, sh);
    const lms = hr.landmarks || [];
    const fat = (lm) => { rg.strokeStyle = '#fff'; rg.fillStyle = '#fff'; rg.lineCap = 'round';
      const P = (i) => [lm[i].x * sw, lm[i].y * sh]; const size = Math.hypot(P(0)[0] - P(9)[0], P(0)[1] - P(9)[1]);
      rg.lineWidth = size * 0.9; rg.beginPath(); [0,1,2,5,9,13,17].forEach((i,k)=>k?rg.lineTo(...P(i)):rg.moveTo(...P(i))); rg.closePath(); rg.fill(); rg.stroke();
      [[1,2,3,4],[5,6,7,8],[9,10,11,12],[13,14,15,16],[17,18,19,20]].forEach(f=>{ for(let k=0;k<3;k++){ rg.lineWidth=size*0.85; rg.beginPath(); rg.moveTo(...P(f[k])); rg.lineTo(...P(f[k+1])); rg.stroke(); } }); };
    lms.forEach(fat);
    const R = rg.getImageData(0, 0, sw, sh).data;
    const truth = new Uint8Array(sw * sh); for (let i = 0; i < sw * sh; i++) truth[i] = skin[i] * (R[i * 4] / 255) > 0.5;
    const iou = (d) => { let a = 0, u = 0; for (let i = 0; i < sw * sh; i++) { const m = d[i * 4] > 127; if (m && truth[i]) a++; if (m || truth[i]) u++; } return u ? a / u : 1; };
    const warped = st.warped.getContext('2d').getImageData(0, 0, sw, sh).data;
    const stale = document.createElement('canvas'); stale.width = sw; stale.height = sh; const sg = stale.getContext('2d');
    sg.fillStyle = '#000'; sg.fillRect(0, 0, sw, sh); sg.globalCompositeOperation = 'lighter';
    st.pieces.forEach((p) => sg.drawImage(p.cv, 0, 0));
    const staleD = sg.getImageData(0, 0, sw, sh).data;
    // Landmark error: predicted vs fresh, matched by nearest wrist, px at 960 wide.
    const pred = v.handFrames(960, 960 * sh / sw);
    let err = 0, n = 0;
    for (const lm of lms) {
      const best = pred.map((h) => [h, Math.hypot(h.lm[0].x - lm[0].x, h.lm[0].y - lm[0].y)]).sort((a, b) => a[1] - b[1])[0];
      if (!best) continue;
      for (let i = 0; i < 21; i++) { err += Math.hypot((best[0].lm[i].x - lm[i].x) * 960, (best[0].lm[i].y - lm[i].y) * 960 * sh / sw); n++; }
    }
    return { iou_warped: +iou(warped).toFixed(3), iou_stale: +iou(staleD).toFixed(3), lm_err_px: n ? +(err / n).toFixed(1) : null,
             hands_fresh: lms.length, hands_pred: pred.length, t: +src.currentTime.toFixed(2) };
  };
})()`;
const rows = [];
for (let k = 0; k < 8; k++) {
  await ev(PROBE);
  for (let i = 0; i < 60; i++) { const r = await ev('window.__fxProbeOut'); if (r) { rows.push(r); console.log('motion', JSON.stringify(r)); break; } await sleep(500); }
  if (k === 3) await shot('motion');
  await sleep(1500);
}
const ok = rows.filter((r) => r.iou_warped !== undefined);
if (ok.length) {
  const avg = (k) => (ok.reduce((a, r) => a + (r[k] || 0), 0) / ok.length).toFixed(3);
  console.log(`MOTION mean: iou_warped ${avg('iou_warped')}  iou_stale ${avg('iou_stale')}  lm_err_px ${avg('lm_err_px')}`);
}
errs.slice(0, 8).forEach((e) => console.log('ERR', e));
ws.close(); chrome.kill(); process.exit(0);
