// Deterministic frames of the web preview. usage: node tools/capture.mjs <outDir> states|start|stop|pause|error [size]
import { createRequire } from 'node:module';
import fs from 'node:fs';
import path from 'node:path';
const { chromium } = createRequire(import.meta.url)('playwright');
const root = path.resolve(import.meta.dirname, '../../..');
const [out, job = 'states', size = '540'] = process.argv.slice(2);
fs.mkdirSync(out, { recursive: true });
const browser = await chromium.launch({ args: ['--use-angle=swiftshader', '--enable-unsafe-swiftshader', '--ignore-gpu-blocklist'] });
const page = await browser.newPage({ viewport: { width: +size, height: +size } });
page.on('console', (m) => { if (m.type() === 'error') console.error('console:', m.text()); });
await page.route('http://core.test/**', (r) => {
  const f = path.join(root, new URL(r.request().url()).pathname);
  if (f.endsWith('/blank')) return r.fulfill({ contentType: 'text/html', body: '<body style="margin:0;background:#000"><canvas></canvas>' });
  return fs.existsSync(f) ? r.fulfill({ path: f, contentType: f.endsWith('.js') ? 'text/javascript' : 'text/plain' }) : r.fulfill({ status: 404 });
});
await page.goto('http://core.test/blank');
await page.evaluate(async (n) => {
  const { Player } = await import('/prototype/core-3d/web/player.js');
  const c = document.querySelector('canvas');
  c.width = c.height = n; c.style.display = 'block';
  window.player = new Player(c, await (await fetch('/shader/core3d.frag')).text());
}, +size);
// script: [[seconds, state], ...]; draws the pose at time `at`
async function shot(name, script, at) {
  await page.evaluate(async ([s, a]) => {
    const { Motion } = await import('/prototype/core-3d/web/motion.js');
    const m = player.motion = new Motion();
    let more = false, i = 0;
    for (let f = 0; f <= Math.round(a * 120); f++) {
      while (i < s.length && s[i][0] <= f / 120 + 1e-9) m.setState(s[i++][1]);
      more = m.update(1 / 120);
    }
    player.draw(2);
  }, [script, at]);
  await page.locator('canvas').screenshot({ path: path.join(out, name + '.png') });
}
const ON = [[0, 'STARTING'], [0.9, 'ACTIVE']];
const clips = { start: [ON, 0, 2.6], stop: [[...ON, [3, 'OFF']], 2.9, 4.4], pause: [[...ON, [3, 'PAUSED'], [4.4, 'ACTIVE']], 2.9, 5.8], error: [[[0, 'STARTING'], [0.9, 'ERROR']], 0, 2.6] };
if (job === 'states') {
  await shot('off', [], 0.1);
  await shot('starting', [[0, 'STARTING']], 0.72);
  await shot('waiting', [[0, 'STARTING']], 7);
  await shot('active', ON, 5);
  await shot('paused', [...ON, [3, 'PAUSED']], 7);
  await shot('error', [[0, 'STARTING'], [0.9, 'ERROR']], 5);
} else {
  const [script, a, b] = clips[job], fps = 30;
  for (let i = 0; i <= Math.round((b - a) * fps); i++) await shot('f' + String(i).padStart(4, '0'), script, a + i / fps);
}
await browser.close();
