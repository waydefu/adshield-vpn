// Deterministic frame capture of the web preview (Playwright + Chromium, software GL is fine).
// usage: node tools/capture.mjs <outDir> <job> [width height quality]
//   jobs: stills | start | stop | exploded | poster | states
import { createRequire } from 'node:module';
import http from 'node:http';
import fs from 'node:fs';
import path from 'node:path';
const require = createRequire(import.meta.url);
const { chromium } = require('playwright');

const root = path.resolve(path.dirname(new URL(import.meta.url).pathname), '..');
const [outDir, job = 'stills', W = '540', H = '960', Q = '2'] = process.argv.slice(2);
fs.mkdirSync(outDir, { recursive: true });
const types = { '.html': 'text/html', '.js': 'text/javascript', '.json': 'application/json' };
const server = http.createServer((req, res) => {
  const p = path.join(root, decodeURIComponent(new URL(req.url, 'http://x').pathname));
  if (!p.startsWith(root) || !fs.existsSync(p) || fs.statSync(p).isDirectory()) { res.writeHead(404); return res.end(); }
  res.writeHead(200, { 'content-type': types[path.extname(p)] || 'text/plain' });
  fs.createReadStream(p).pipe(res);
}).listen(0);
const port = server.address().port;

const browser = await chromium.launch({ args: ['--use-angle=swiftshader', '--enable-unsafe-swiftshader', '--ignore-gpu-blocklist'] });
const page = await browser.newPage({ viewport: { width: +W, height: +H }, deviceScaleFactor: 1 });
page.on('console', (m) => { if (m.type() === 'error') console.error('console:', m.text()); });
await page.goto(`http://127.0.0.1:${port}/web/index.html?capture&q=${Q}`);
await page.waitForFunction(() => window.ready || window.loadError, null, { timeout: 60000 });
const err = await page.evaluate(() => window.loadError);
if (err) { console.error('load error:', err); process.exit(1); }

const START = [[0, 'start'], [1.9, 'confirm']];
async function shot(name, script, at, opts = {}) {
  const info = await page.evaluate(([s, a, o]) => window.renderAt(s, a, 60, o), [script, at, opts]);
  await page.locator('canvas').screenshot({ path: path.join(outDir, name + '.png') });
  console.log(name, JSON.stringify(info));
}
const fps = 30;
if (job === 'stills') {
  for (const t of [0, 0.3, 0.7, 1.0, 1.4, 1.75, 2.1, 2.6, 3.2, 4.0]) await shot('start_' + t.toFixed(2), START, t);
} else if (job === 'start') {
  for (let i = 0; i <= Math.round(4.6 * fps); i++) await shot('f' + String(i).padStart(4, '0'), START, i / fps);
} else if (job === 'stop') {
  const s = [...START, [5.0, 'stop']];
  for (let i = 0; i <= Math.round(2.4 * fps); i++) await shot('f' + String(i).padStart(4, '0'), s, 5.0 + i / fps);
} else if (job === 'exploded') {
  await shot('exploded_active', [...START, [4.0, 'explode']], 6.0);
  await shot('exploded_off', [[0, 'explode']], 2.0);
  for (let i = 0; i <= Math.round(2.0 * fps); i++) await shot('x' + String(i).padStart(4, '0'), [...START, [4.0, 'explode']], 4.0 + i / fps);
} else if (job === 'poster') {
  await shot('poster_exploded', [...START, [4.0, 'explode']], 6.5);
  await shot('poster_assembled', START, 5.0);
} else if (job === 'states') {
  await shot('state_off', [], 0.5);
  await shot('state_waiting', [[0, 'start']], 2.4);
  await shot('state_active', START, 4.5);
  await shot('state_paused', [...START, [4.0, 'pause']], 5.0);
  await shot('state_error', [[0, 'start'], [1.0, 'fail']], 1.25);
  await shot('state_stopping', [...START, [4.0, 'stop']], 4.6);
}
await browser.close();
server.close();
