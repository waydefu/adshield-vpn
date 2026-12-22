// Replays Core3dMotionTest's dump (stdin) on web/motion.js, so the browser preview shows what the app does.
import fs from 'node:fs';
import { Motion } from '../web/motion.js';
const m = new Motion();
let worst = 0, late = 0, prev = 'OFF', n = 0;
for (const line of fs.readFileSync(0, 'utf8').trim().split('\n')) {
  const [state, moving, ...num] = line.split(' ');
  if (state !== prev) m.setState(prev = state);
  if (String(m.update(1 / 120)) !== moving) late++;   // float vs double may settle a step apart
  [m.flash(), ...m.x].forEach((x, i) => { worst = Math.max(worst, Math.abs(x - +num[i])); });
  n++;
}
if (n !== 700 || worst > 2e-3 || late > 6) { console.error(`parity FAIL: frames ${n}, worst ${worst}, settle mismatches ${late}`); process.exit(1); }
console.log(`CORE3D_PARITY_PASS (${n} frames, worst ${worst.toExponential(1)}, settle mismatches ${late})`);
