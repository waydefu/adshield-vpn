// Runs web/core-model.js on the same script as ParityDump.java and compares every frame.
// usage: java ... ParityDump assets/timeline.json | node test/parity.mjs assets/timeline.json
import { createRequire } from 'node:module';
import fs from 'node:fs';
const require = createRequire(import.meta.url);
const CoreModel = require('../web/core-model.js');

const SCRIPT = [[0, 0], [0.8, 5], [1.1, 0], [2.2, 1], [4.6, 3], [5.2, 4], [5.5, 6], [6.9, 6], [7.4, 5], [7.9, 0], [8.3, 2]];
const javaLines = fs.readFileSync(0, 'utf8').trim().split('\n').map((l) => JSON.parse(l));
const m = new CoreModel(fs.readFileSync(process.argv[2], 'utf8'));
// Java advances with float32 steps: replay its exact dt and event times.
const f32 = Math.fround, dt = f32(1 / 90);
let id = 0, next = 0, worst = 0, worstKey = '', stateMismatch = 0;
const tol = { tl: 2e-3, rotor: 5e-3, rotor2: 5e-3, bolt: 5e-3, lock: 5e-3, iris0: 5e-3, iris5: 5e-3, camAz: 0.05,
  camEl: 0.05, camDist: 5e-3, crys: 5e-3, z6: 2e-3, flow: 1e-2, err: 3e-3 };
for (let i = 0; i < javaLines.length; i++) {
  const t = f32(i * dt);
  while (next < SCRIPT.length && f32(SCRIPT[next][0]) <= t + 1e-6) {
    switch (SCRIPT[next][1]) {
      case 0: id = m.start(); break;
      case 1: m.confirmActive(id); break;
      case 2: m.fail(id); break;
      case 3: m.pause(); break;
      case 4: m.resume(); break;
      case 5: m.stop(); break;
      default: m.setExplode(!m.explode);
    }
    next++;
  }
  m.update(dt);
  const u = m.frame(), cam = CoreModel.camera(u, 0.45), j = javaLines[i];
  const js = { tl: m.position(), rotor: u.rotor, rotor2: u.rotor2, bolt: u.bolt, lock: u.lock, iris0: u.blade[0],
    iris5: u.blade[5], camAz: u.camAz, camEl: u.camEl, camDist: u.camDist, crys: u.crystal[0], z6: u.layerZ[6],
    flow: u.flow, err: u.err };
  if (j.state !== u.state) stateMismatch++;
  for (const k of Object.keys(tol)) {
    const d = Math.abs(js[k] - j[k]) / tol[k];
    if (d > worst) { worst = d; worstKey = `${k} @${i} js=${js[k]} java=${j[k]}`; }
  }
  const vp = [cam.vp[0], cam.vp[5], cam.vp[10], cam.vp[14]], env = [cam.env[0], cam.env[4], cam.env[8]];
  vp.forEach((v, k) => { const d = Math.abs(v - j.vp[k]) / 5e-3; if (d > worst) { worst = d; worstKey = `vp${k} @${i}`; } });
  env.forEach((v, k) => { const d = Math.abs(v - j.env[k]) / 5e-3; if (d > worst) { worst = d; worstKey = `env${k} @${i}`; } });
  const a = u.accent.map((c, k) => Math.abs(c - j.accent[k]) / 3e-3);
  for (const d of a) if (d > worst) { worst = d; worstKey = `accent @${i}`; }
  if (m.animating() !== j.anim) stateMismatch++;
}
const ok = stateMismatch === 0 && worst <= 1;
console.log(`parity: ${javaLines.length} frames, state/animating mismatches ${stateMismatch}, worst ${worst.toFixed(3)}x tolerance (${worstKey})`);
process.exit(ok ? 0 : 1);
