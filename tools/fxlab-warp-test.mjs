// Mask-mapping accuracy, independent of speed: for a set of known motions (slide,
// tilt, zoom, combined), cut the cloak mask on the ORIGINAL photo, warp it with the
// effect's method to the hand landmarks detected on the MOVED photo, and score it
// against a fresh mask of the moved photo (IoU). "stale" = the unwarped mask, i.e.
// what a lagging mask shows. node tools/fxlab-warp-test.mjs  (lab on :8765)
import { spawn } from 'node:child_process';
import { mkdtempSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
const prof = mkdtempSync(join(tmpdir(), 'fxlab-chrome-'));
const chrome = spawn(process.env.CHROME || 'google-chrome', ['--headless=new', '--remote-debugging-port=9336', `--user-data-dir=${prof}`,
  '--use-angle=swiftshader', '--enable-unsafe-swiftshader', 'about:blank'], { stdio: 'ignore' });
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
let tabs;
for (let i = 0; i < 40; i++) { try { tabs = await (await fetch('http://127.0.0.1:9336/json')).json(); break; } catch { await sleep(250); } }
const ws = new WebSocket(tabs.find((t) => t.type === 'page').webSocketDebuggerUrl);
await new Promise((r) => (ws.onopen = r));
let id = 0; const pend = {};
ws.onmessage = (m) => { const d = JSON.parse(m.data); if (d.id && pend[d.id]) { pend[d.id](d); delete pend[d.id]; } };
const send = (method, params = {}) => new Promise((r) => { const i = ++id; pend[i] = r; ws.send(JSON.stringify({ id: i, method, params })); });
const ev = async (e) => { const r = await send('Runtime.evaluate', { expression: e, awaitPromise: true, returnByValue: true }); return r.result?.result?.value ?? r.result?.exceptionDetails?.exception?.description; };
await send('Runtime.enable');
await send('Page.navigate', { url: 'http://127.0.0.1:8765/#invisible' });
await sleep(3000);
await ev(`__fx.select('invisible'); __fx.setParam('part','Hands')`);
for (let i = 0; i < 90; i++) { if (await ev(`!!(__fx.vision.models.hand && __fx.vision.models.segment)`)) break; await sleep(1000); }
const res = await ev(`(async () => {
  // The effect's own code: what is tested is what runs.
  const { buildHandPieces, drawWarped } = await import('/js/effects/invisible.js');
  const { grayOf } = await import('/js/vision.js');
  const v = __fx.vision;
  const process_reg = ${process.env.NOREG ? 'false' : 'true'};
  const img = await new Promise((ok) => { const i = new Image(); i.onload = () => ok(i); i.src = 'samples/hand.jpg'; });
  const W = 960, H = 640;
  const frame = (dx, dy, ang, sc) => {
    const c = document.createElement('canvas'); c.width = W; c.height = H; const g = c.getContext('2d');
    g.fillStyle = '#222'; g.fillRect(0, 0, W, H);
    g.translate(W / 2 + dx, H / 2 + dy); g.rotate(ang * Math.PI / 180); g.scale(sc * 0.8, sc * 0.8);
    g.drawImage(img, -W / 2, -H / 2, W, H); return c;
  };
  const analyse = (c) => {
    const s = v.models.segment.segmentForVideo(c, v._ts()); const m = s.confidenceMasks[2]; const sw = m.width, sh = m.height;
    const skin = m.getAsFloat32Array().slice(); s.close();
    const hands = v.models.hand.detectForVideo(c, v._ts()).landmarks || [];
    return { sw, sh, skin, hands, gray: grayOf(c, sw, sh, document.createElement('canvas')) };
  };
  const region = (lm, sw, sh, grow) => {
    const r = document.createElement('canvas'); r.width = sw; r.height = sh; const g = r.getContext('2d');
    g.fillStyle = '#000'; g.fillRect(0, 0, sw, sh); g.fillStyle = '#fff'; g.strokeStyle = '#fff'; g.lineCap = 'round'; g.lineJoin = 'round';
    const P = (i) => [lm[i].x * sw, lm[i].y * sh]; const size = Math.hypot(P(0)[0] - P(9)[0], P(0)[1] - P(9)[1]);
    g.beginPath(); [0,1,2,5,9,13,17].forEach((i,k)=>k?g.lineTo(...P(i)):g.moveTo(...P(i))); g.closePath(); g.fill(); g.lineWidth = size*0.7*grow; g.stroke();
    [[1,2,3,4],[5,6,7,8],[9,10,11,12],[13,14,15,16],[17,18,19,20]].forEach(f=>{ for(let k=0;k<3;k++){ g.lineWidth=size*0.4*grow; g.beginPath(); g.moveTo(...P(f[k])); g.lineTo(...P(f[k+1])); g.stroke(); } });
    return g.getImageData(0, 0, sw, sh).data;
  };
  const maskOf = (a) => { const out = new Float32Array(a.sw * a.sh); a.hands.forEach((lm) => { const R = region(lm, a.sw, a.sh, 2.4); for (let i = 0; i < out.length; i++) out[i] = Math.max(out[i], a.skin[i] * R[i * 4] / 255); }); return out; };
  const toCanvas = (m, sw, sh) => { const c = document.createElement('canvas'); c.width = sw; c.height = sh; const g = c.getContext('2d'); const d = g.createImageData(sw, sh); for (let i = 0; i < m.length; i++) { const b = m[i] * 255; d.data[i*4]=b; d.data[i*4+1]=b; d.data[i*4+2]=b; d.data[i*4+3]=255; } g.putImageData(d, 0, 0); return c; };
  const iou = (a, b) => { let i = 0, u = 0; for (let k = 0; k < a.length; k++) { const x = a[k] > 0.5, y = b[k] > 0.5; if (x && y) i++; if (x || y) u++; } return u ? i / u : 1; };
  const A = analyse(frame(0, 0, 0, 1));
  const mA = maskOf(A); const sw = A.sw, sh = A.sh;
  const rows = [];
  for (const [name, dx, dy, ang, sc] of [['no motion', 0, 0, 0, 1], ['slide 80px', 80, 0, 0, 1], ['slide 160px', 160, 40, 0, 1], ['tilt 12deg', 0, 0, 12, 1], ['zoom 1.15', 0, 0, 0, 1.15], ['combined', 120, -30, -10, 1.1]]) {
    const B = analyse(frame(dx, dy, ang, sc));
    const truth = maskOf(B);
    // Warp A's pieces (effect code) to B's landmarks, matched by nearest wrist.
    const out = document.createElement('canvas'); out.width = sw; out.height = sh; const og = out.getContext('2d');
    og.fillStyle = '#000'; og.fillRect(0, 0, sw, sh); og.globalCompositeOperation = 'lighter';
    const pieces = []; const now = {};
    A.hands.forEach((lmA, k) => {
      pieces.push(...buildHandPieces(A.skin, sw, sh, lmA, 'h' + k));
      const lmB = B.hands.map((h) => [h, Math.hypot(h[0].x - lmA[0].x - dx / W, h[0].y - lmA[0].y - dy / H)]).sort((p, q) => p[1] - q[1])[0]?.[0];
      if (lmB) now['h' + k] = lmB.map((q) => [q.x * sw, q.y * sh]);
    });
    drawWarped(og, pieces, now, process_reg ? { grayA: A.gray, grayC: B.gray, sw, sh } : null);
    const wd = og.getImageData(0, 0, sw, sh).data; const warped = new Float32Array(sw * sh); for (let i = 0; i < warped.length; i++) warped[i] = wd[i * 4] / 255;
    // Oracle: A's mask moved by the EXACT known motion - the best any warp can do,
    // limited only by how consistently the segmenter outlines a moved hand.
    const oc = document.createElement('canvas'); oc.width = sw; oc.height = sh; const ogx = oc.getContext('2d');
    ogx.fillStyle = '#000'; ogx.fillRect(0, 0, sw, sh);
    const kx = sw / W, ky = sh / H;
    ogx.setTransform(kx, 0, 0, ky, 0, 0); ogx.translate(W / 2 + dx, H / 2 + dy); ogx.rotate(ang * Math.PI / 180); ogx.scale(sc, sc); ogx.translate(-W / 2, -H / 2);
    ogx.setTransform(ogx.getTransform().multiply(new DOMMatrix([1 / kx, 0, 0, 1 / ky, 0, 0])));
    ogx.drawImage(toCanvas(mA, sw, sh), 0, 0);
    const od = ogx.getImageData(0, 0, sw, sh).data; const oracle = new Float32Array(sw * sh); for (let i = 0; i < oracle.length; i++) oracle[i] = od[i * 4] / 255;
    let jit = 0, jn = 0;
    if (name === 'no motion') A.hands.forEach((lmA) => { const lmB = B.hands.map((h) => [h, Math.hypot(h[0].x - lmA[0].x, h[0].y - lmA[0].y)]).sort((p, q) => p[1] - q[1])[0]?.[0];
      if (lmB) for (let i = 0; i < 21; i++) { jit += Math.hypot((lmA[i].x - lmB[i].x) * sw, (lmA[i].y - lmB[i].y) * sh); jn++; } });
    rows.push({ lm_jitter_segpx: jn ? +(jit / jn).toFixed(2) : null, motion: name, iou_warped: +iou(warped, truth).toFixed(3), iou_stale: +iou(mA, truth).toFixed(3), iou_oracle: +iou(oracle, truth).toFixed(3), handsA: A.hands.length, handsB: B.hands.length });
  }
  return rows;
})()`);
console.log(JSON.stringify(res, null, 1));
ws.close(); chrome.kill(); process.exit(0);
