// Headless FX Lab smoke test: loads the lab in Chrome (software WebGL), feeds it the
// sample image, runs each effect, screenshots the stage and reports status + errors.
//
//   node tools/fxlab-test.mjs <outdir> <effect,effect,...> [setupJS]
//   WAIT=15000 node tools/fxlab-test.mjs out skeleton "...set a param..."
//
// Needs the lab served on :8765 (see FX_LAB.md) and google-chrome on PATH.
// Software rendering runs at ~1 fps: this checks correctness, not speed.
import { spawn } from 'node:child_process';
import { writeFileSync, mkdtempSync, mkdirSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
const [out = 'fxlab-test-out', fxList = 'flame,lightning,skeleton,reveal,cyberface,invisible', setup = ''] = process.argv.slice(2);
mkdirSync(out, { recursive: true });
const prof = mkdtempSync(join(tmpdir(), 'fxlab-chrome-'));
const chrome = spawn(process.env.CHROME || 'google-chrome', ['--headless=new', '--remote-debugging-port=9333', `--user-data-dir=${prof}`,
  '--use-angle=swiftshader', '--enable-unsafe-swiftshader', '--ignore-gpu-blocklist', '--window-size=1400,900',
  '--autoplay-policy=no-user-gesture-required', 'about:blank'], { stdio: 'ignore' });
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
let tabs;
for (let i = 0; i < 40; i++) { try { tabs = await (await fetch('http://127.0.0.1:9333/json')).json(); break; } catch { await sleep(250); } }
const ws = new WebSocket(tabs.find((t) => t.type === 'page').webSocketDebuggerUrl);
await new Promise((r) => ws.onopen = r);
let id = 0; const pending = {}; const logs = [];
ws.onmessage = (m) => {
  const d = JSON.parse(m.data);
  if (d.id && pending[d.id]) { pending[d.id](d); delete pending[d.id]; }
  if (d.method === 'Runtime.exceptionThrown') logs.push('EXC ' + JSON.stringify(d.params.exceptionDetails).slice(0, 400));
  if (d.method === 'Runtime.consoleAPICalled' && ['error', 'warning'].includes(d.params.type))
    logs.push(d.params.type + ' ' + d.params.args.map((a) => a.value ?? a.description ?? '').join(' ').slice(0, 300));
};
const send = (method, params = {}) => new Promise((r) => { const i = ++id; pending[i] = r; ws.send(JSON.stringify({ id: i, method, params })); });
const ev = async (expr) => (await send('Runtime.evaluate', { expression: expr, awaitPromise: true, returnByValue: true })).result?.result?.value;
await send('Runtime.enable'); await send('Page.enable');
await send('Page.navigate', { url: 'http://127.0.0.1:8765/' });
await sleep(3000);
await ev(`document.querySelector('#sample').click()`);
for (const fx of fxList.split(',')) {
  await ev(`document.querySelector('.effect[data-id="${fx}"]').click()`);
  if (setup) await ev(setup);
  for (let i = 0; i < 60; i++) {
    const md = await ev(`document.querySelector('#model').textContent`);
    if (!/loading/.test(md)) break; await sleep(1000);
  }
  await sleep(+process.env.WAIT || 5000);
  const rect = await ev(`JSON.stringify(document.querySelector('#stage').getBoundingClientRect())`);
  const r = JSON.parse(rect);
  const shot = await send('Page.captureScreenshot', { format: 'png', clip: { x: r.x, y: r.y, width: r.width, height: r.height, scale: 1 } });
  writeFileSync(`${out}/${fx}.png`, Buffer.from(shot.result.data, 'base64'));
  const info = await ev(`[...['#status','#model','#fps','#ms']].map(s=>document.querySelector(s).textContent).join(' | ')`);
  console.log(fx, '|', info);
}
logs.slice(0, 20).forEach((l) => console.log('  LOG', l));
ws.close(); chrome.kill();
process.exit(0);
