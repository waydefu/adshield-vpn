// Port of Core3dMotion.java for the browser preview. test/parity.mjs keeps the two in step.
export const LIT = 0, RISE = 12, LIFT = 24, SPIN = 25, GLOW = 26, POWER = 27, SHIELD = 28, BARS = 29, TONE = 30, PITCH = 33, YAW = 34, GIMBAL = 35, IRIS = 38, CLICK = 39, ALERT = 40, N = 41;
const H = 1 / 240, MAX_DT = 0.1, REST_PITCH = 0.40, TURN = 2 * Math.PI, TOOTH = TURN / 36;
const SPEED = [4.6, 5.8, 7.2], HOLD = [1.05, 0.75, 2.60], TUMBLE_SECONDS = 3, GIMBAL_W = 7, BLINK = 72, ALARM = 7 * BLINK;
const TONES = { ACTIVE: 0x34D399, PAUSED: 0xFBBF24, ERROR: 0xFF3B3B, STARTING: 0xC9CDD6 };
export class Motion {
  constructor() {
    for (const k of ['x', 'v', 'target', 'next', 'wait']) this[k] = new Float64Array(N);
    this.carry = this.tumble = this.alarm = 0;
    this.setState('OFF');
    this.snap();
  }
  setState(s) {
    this.state = s;
    const { x } = this, closed = s === 'ACTIVE' || s === 'PAUSED';
    let charged = 0;
    for (let i = 1; i < 11; i++) charged += Math.min(x[LIT + i] / 0.6, 1) / 10;
    const lock = s === 'ACTIVE' ? 0.30 * Math.max(0, 1 - charged) : 0;
    for (let i = 0; i < 12; i++) {
      const up = i < 6 ? 5 - i : i - 6, top = up === 5;
      const lit = s === 'ACTIVE' || (s === 'STARTING' && !top) || (s === 'PAUSED' && i % 2 === 0) || (s === 'ERROR' && !top);
      const charging = s === 'ACTIVE' || s === 'STARTING';
      this.to(LIT + i, !lit ? 0 : s === 'STARTING' ? 0.6 : 1, top ? lock : charging ? 0.055 * up : 0.02 * (5 - up));
      this.to(RISE + i, top && !closed ? 0 : s === 'PAUSED' && !lit ? 0.62 : 1, top ? lock : 0);
    }
    this.to(LIFT, s === 'ACTIVE' ? 1 : s === 'STARTING' ? 0.45 : s === 'PAUSED' ? 0.5 : 0, lock);
    this.to(SPIN, closed ? Math.PI / 3 : 0, lock);
    this.to(GLOW, s === 'ACTIVE' ? 1 : s === 'PAUSED' || s === 'ERROR' ? 0.75 : 0, lock);
    this.to(POWER, closed || s === 'ERROR' ? 0 : 1, lock);
    this.to(ALERT, s === 'ERROR' ? 1 : 0, 0);
    this.to(SHIELD, s === 'ACTIVE' ? 1 : 0, lock);
    this.to(BARS, s === 'PAUSED' ? 1 : 0, lock);
    this.to(PITCH, s === 'STARTING' ? REST_PITCH + 0.16 : REST_PITCH, lock);
    this.to(YAW, s === 'STARTING' ? -0.20 : 0, lock);
    this.next[CLICK] = closed ? TOOTH : 0;
    this.next[IRIS] = s === 'STARTING' ? 1 : 0;
    this.tumble = s === 'STARTING' ? TUMBLE_SECONDS : 0;
    this.alarm = s === 'ERROR' ? ALARM : 0;
    for (let g = 0; g < 3; g++) {
      this.next[GIMBAL + g] = s === 'STARTING' ? HOLD[g] : 0;
      if (s !== 'STARTING') this.target[GIMBAL + g] = this.flat(GIMBAL + g, s === 'ACTIVE');
    }
    const tone = TONES[s];
    for (let c = 0; c < 3 && tone; c++) this.to(TONE + c, (((tone >> (16 - 8 * c)) & 255) / 255) ** 2.2, s === 'ACTIVE' ? lock : 0);
    if (s === 'ERROR') this.v[YAW] += 2.2;
  }
  flat(i, ahead) {
    const turns = (this.x[i] + this.v[i] / GIMBAL_W) / TURN;
    return TURN * (ahead ? Math.ceil(turns - 0.02) : Math.round(turns));
  }
  ringsWithin(angle) {
    for (let i = GIMBAL; i < IRIS; i++) if (this.state === 'STARTING' || Math.abs(this.target[i] - this.x[i]) > angle) return false;
    return true;
  }
  to(i, value, delay) { this.next[i] = value; this.wait[i] = delay; if (delay <= 0) this.target[i] = value; }
  update(dt) {
    this.carry += Math.min(Math.max(dt, 0), MAX_DT);
    let moving = true;
    while (this.carry >= H - 1e-5 && moving) { this.carry -= H; moving = this.step(); }
    if (!moving) this.carry = 0;
    return moving;
  }
  step() {
    const { x, v, target, next, wait } = this;
    let moving = this.tumble > 0;
    if (moving && (this.tumble -= H) <= 1e-5) {
      this.tumble = 0;
      for (let g = 0; g < 3; g++) target[GIMBAL + g] = this.flat(GIMBAL + g, true) + HOLD[g];
    }
    target[CLICK] = this.ringsWithin(0.06) ? next[CLICK] : 0;
    target[IRIS] = this.ringsWithin(0.25) ? 0 : 1;
    if (this.alarm > 0) {
      moving = true;
      const level = Math.floor(--this.alarm / BLINK) % 2 === 0 ? 1 : 0.25;
      for (let i = LIT; i < RISE; i++) if (wait[i] <= 0) target[i] = next[i] * level;
    }
    for (let i = 0; i < N; i++) {
      if (wait[i] > 0) { moving = true; if ((wait[i] -= H) <= 1e-5) target[i] = next[i]; }
      if (this.tumble > 0 && i >= GIMBAL && i < IRIS) { v[i] += (SPEED[i - GIMBAL] - v[i]) * 7 * H; x[i] += v[i] * H; continue; }
      const w = i < RISE ? 22 : i < LIFT ? 26 : i < GLOW ? 13 : i < PITCH ? 17 : i < GIMBAL ? 9 : i < IRIS ? GIMBAL_W : i === IRIS ? 12 : i === CLICK ? 40 : 17;
      const damp = i >= RISE && i < LIFT ? 0.55 : i === SPIN || i === LIFT ? 0.6 : i === YAW ? 0.5 : i === CLICK ? 0.32 : 1;
      v[i] += (w * w * (target[i] - x[i]) - 2 * damp * w * v[i]) * H;
      x[i] += v[i] * H;
      if (Math.abs(target[i] - x[i]) > 5e-4 || Math.abs(v[i]) > 5e-3) moving = true;
    }
    if (!moving) this.snap();
    return moving;
  }
  snap() { for (let i = 0; i < N; i++) { this.x[i] = this.target[i] = this.next[i]; this.v[i] = this.wait[i] = 0; } this.carry = this.tumble = this.alarm = 0; }
  flash() { return Math.min(1, Math.max(0, this.v[GLOW] * 0.14)); }
}
