// Mirror of android/src/com/waydefu/obsidiancore/CoreModel.java for the browser preview.
// test/parity.mjs runs both on the same script; keep the two in step.
(function (root) {
  'use strict';
  const STATE = ['OFF', 'STARTING', 'ACTIVE', 'PAUSED', 'STOPPING', 'ERROR'];
  const TRACKS = ['camAz', 'camEl', 'camDist', 'wake', 'circuit', 'scanPos', 'scan', 'rotor', 'rotor2',
    'crysScale', 'crysSpin', 'crysTilt', 'crysGlow', 'iris', 'bolt', 'lock', 'release', 'bandSpread',
    'bandGain', 'bandSpeed', 'sweep', 'hud', 'aperture'];
  const STOP_SPEED = 1.7, ERROR_SPEED = 1.2, SETTLE_SECONDS = 1.5;
  const COL_OFF = [0.42, 0.43, 0.5], COL_ACTIVE = [0.58, 0.42, 1.0];
  const COL_PAUSED = [1.0, 0.62, 0.2], COL_ERROR = [1.0, 0.2, 0.24];

  const mix = (a, b, t) => a + (b - a) * t;
  const clamp01 = (x) => Math.max(0, Math.min(1, x));
  const smooth = (x) => { x = clamp01(x); return x * x * (3 - 2 * x); };
  const approach = (v, target, step) => (v < target ? Math.min(target, v + step) : Math.max(target, v - step));
  const notSettled = (v, target) => Math.abs(v - target) > 1e-3;

  function ease(e, x) {
    switch (e) {
      case 'inCubic': return x * x * x;
      case 'outCubic': { const y = 1 - x; return 1 - y * y * y; }
      case 'inOutCubic': return x < 0.5 ? 4 * x * x * x : 1 - Math.pow(-2 * x + 2, 3) / 2;
      case 'outExpo': return x >= 1 ? 1 : 1 - Math.pow(2, -10 * x);
      case 'outBack': { const c = 1.70158, y = x - 1; return 1 + (c + 1) * y * y * y + c * y * y; }
      case 'outElastic': {
        const d = 1 - Math.exp(-6.5 * x) * Math.cos(15 * x);
        return d + (1 - d) * x * x * x;
      }
      default: return x;
    }
  }

  class CoreModel {
    constructor(json) {
      const d = typeof json === 'string' ? JSON.parse(json) : json;
      this.duration = d.duration; this.hold = d.hold; this.stagger = d.bladeStagger;
      this.layerZ = d.layerZ.slice(); this.layerZExploded = d.layerZExploded.slice();
      if (this.layerZ.length !== 7 || this.layerZExploded.length !== 7) throw new Error('layerZ needs 7 entries');
      if (!(this.hold > 0 && this.hold < this.duration)) throw new Error('hold must lie inside duration');
      this.tracks = {};
      for (const name of TRACKS) {
        const keys = d.tracks[name];
        if (!keys || !keys.length) throw new Error('missing track ' + name);
        for (let k = 1; k < keys.length; k++) if (!(keys[k][0] > keys[k - 1][0])) throw new Error('keys not increasing in ' + name);
        this.tracks[name] = keys.map((k) => [k[0], k[1], k[2] || 'lin']);
      }
      if (!d.bands.length || d.bands.length > 12) throw new Error('1..12 bands');
      this.bandAxis = d.bands.map((b) => [b.axis[0], b.axis[1], b.axis[2], b.radius]);
      this.bandWeave = d.bands.map((b) => [b.lobes, b.amp, b.phase, b.width]);
      this.st = 'OFF'; this.request = 0; this.confirmed = false; this.tl = 0;
      this.pauseMix = 0; this.errMix = 0; this.explodeMix = 0; this.explode = false;
      this.idle = 0; this.flow = 0; this.pulse = 0; this.clock = 0; this.idleLoop = false; this.noMotion = false;
    }

    start() { this.request++; this.confirmed = false; this.st = 'STARTING'; return this.request; }
    confirmActive(id) {
      if (this.st !== 'STARTING' || id !== this.request) return false;
      this.confirmed = true; return true;
    }
    fail(id) {
      if (id !== this.request || !['STARTING', 'ACTIVE', 'PAUSED'].includes(this.st)) return false;
      this.request++; this.st = 'ERROR'; return true;
    }
    stop() { if (this.st === 'OFF') return; this.request++; this.confirmed = false; this.st = 'STOPPING'; }
    pause() { if (this.st === 'ACTIVE') this.st = 'PAUSED'; }
    resume() { if (this.st === 'PAUSED') this.st = 'ACTIVE'; }
    setExplode(on) { this.explode = !!on; }
    setIdleLoop(on) { this.idleLoop = !!on; this.idle = 0; }
    setNoMotion(on) { this.noMotion = !!on; }
    state() { return this.st; }
    position() { return this.tl; }

    update(dt) {
      dt = Math.min(dt, 0.1);
      this.clock += dt;
      if (this.noMotion) dt = 60;
      switch (this.st) {
        case 'STARTING': {
          if (!this.confirmed && this.tl > this.hold) this.tl = Math.max(this.hold, this.tl - dt * STOP_SPEED);
          else this.tl = Math.min(this.confirmed ? this.duration : this.hold, this.tl + dt);
          if (this.confirmed && this.tl >= this.duration) { this.st = 'ACTIVE'; this.idle = 0; }
          break;
        }
        case 'STOPPING':
          this.tl = Math.max(0, this.tl - dt * STOP_SPEED);
          if (this.tl <= 0) this.st = 'OFF';
          break;
        case 'ERROR':
          this.tl = Math.max(0, this.tl - dt * ERROR_SPEED);
          if (this.tl <= 0) this.st = 'OFF';
          break;
        case 'ACTIVE': case 'PAUSED':
          this.idle += dt; break;
        default: break;
      }
      this.pauseMix = approach(this.pauseMix, this.st === 'PAUSED' ? 1 : 0, dt * 4);
      this.errMix = approach(this.errMix, this.st === 'ERROR' ? 1 : 0, dt * (this.st === 'ERROR' ? 6 : 0.9));
      this.explodeMix = approach(this.explodeMix, this.explode ? 1 : 0, dt * 1.4);
      const speed = this.value('bandSpeed', this.tl) * (1 - 0.85 * this.pauseMix);
      this.flow += speed * dt;
      this.pulse += (0.6 + 2.0 * this.value('circuit', this.tl)) * dt;
      return this.animating();
    }

    animating() {
      if (this.noMotion) return this.st === 'STOPPING' || this.st === 'ERROR'
        || (this.st === 'STARTING' && this.confirmed) || notSettled(this.errMix, this.st === 'ERROR' ? 1 : 0);
      const tr = this.st === 'STARTING' || this.st === 'STOPPING' || this.st === 'ERROR';
      const mixing = notSettled(this.pauseMix, this.st === 'PAUSED' ? 1 : 0)
        || notSettled(this.errMix, 0) || notSettled(this.explodeMix, this.explode ? 1 : 0);
      const idling = (this.st === 'ACTIVE' || this.st === 'PAUSED') && (this.idleLoop || this.idle < SETTLE_SECONDS);
      return tr || mixing || idling;
    }

    frame() {
      const t = this.tl, v = (n, x) => this.value(n, x === undefined ? t : x);
      const settle = this.st === 'ACTIVE' || this.st === 'PAUSED' ? this.idle : 0;
      const waiting = this.st === 'STARTING' && !this.confirmed && this.tl >= this.hold && !this.noMotion ? 1 : 0;
      const e = smooth(this.explodeMix), pm = this.pauseMix;
      const u = { state: this.st, time: this.clock, explode: this.explodeMix };
      u.layerZ = this.layerZ.map((z, i) => mix(z, this.layerZExploded[i], e));
      u.camAz = mix(v('camAz'), 58, e);
      u.camEl = mix(v('camEl'), 17, e);
      u.camDist = mix(v('camDist'), 11.5, e);
      u.camTargetZ = mix(-0.2, -0.35, e);
      const act = smooth(clamp01(t / this.hold));
      u.accent = [0, 1, 2].map((c) => {
        let base = mix(COL_OFF[c], COL_ACTIVE[c], act);
        base = mix(base, COL_PAUSED[c], pm);
        return mix(base, COL_ERROR[c], this.errMix);
      });
      u.wake = v('wake') * (1 - 0.25 * pm);
      u.circuit = v('circuit') * (1 - 0.5 * pm) * (1 + 0.25 * waiting * Math.sin(this.clock * 7));
      u.pulse = this.pulse;
      u.scanZ = mix(u.layerZ[0] - 0.1, u.layerZ[6], v('scanPos'));
      u.scan = v('scan');
      u.rotor = v('rotor') + settle * 0.08;
      u.rotor2 = v('rotor2') - settle * 0.05;
      u.crystal = [v('crysScale') * (1 + 0.03 * waiting * Math.sin(this.clock * 9)),
        v('crysSpin') + settle * 0.15, v('crysTilt'), v('crysGlow') * (1 - 0.5 * pm)];
      u.blade = [0, 1, 2, 3, 4, 5].map((i) => v('iris', t - i * this.stagger) * (1 - 0.3 * pm));
      u.bolt = v('bolt') * (1 - 0.6 * pm);
      u.lock = v('lock') * (1 - 0.7 * pm);
      u.release = v('release');
      u.sweep = v('sweep');
      u.hud = v('hud');
      u.err = this.errMix;
      u.bandSpread = v('bandSpread');
      u.bandGain = v('bandGain') * (1 - 0.7 * pm);
      u.flow = this.flow;
      u.aperture = v('aperture') * (1 - 0.75 * e);
      return u;
    }

    value(name, t) {
      const k = this.tracks[name];
      if (t <= k[0][0]) return k[0][1];
      for (let i = 1; i < k.length; i++) {
        if (t < k[i][0]) {
          const x = (t - k[i - 1][0]) / (k[i][0] - k[i - 1][0]);
          return k[i - 1][1] + (k[i][1] - k[i - 1][1]) * ease(k[i][2], x);
        }
      }
      return k[k.length - 1][1];
    }
  }

  // Camera (mirrors CoreCamera.java): orbit around the core's +z face axis. az turns about screen-up, el tilts toward +y.
  // Exploding rolls the up vector from world y to the stack axis z so the seven layers stack vertically
  // on a portrait screen. The studio (uEnvRot) follows the camera by the same amount.
  const EXPLODED_CAM = { az: 37.6, el: 55, dist: 10.4 };
  function basis(az, el, d, tz, up) {
    az *= Math.PI / 180; el *= Math.PI / 180;
    const pos = [d * Math.sin(az) * Math.cos(el), d * Math.sin(el), tz + d * Math.cos(az) * Math.cos(el)];
    const f = norm([-pos[0], -pos[1], tz - pos[2]]);
    const r = norm(cross(f, up));
    return { pos, f, r, up: cross(r, f) };
  }
  function camera(u, aspect) {
    const e = smooth(u.explode);
    const az = mix(u.camAz, EXPLODED_CAM.az, e), el = mix(u.camEl, EXPLODED_CAM.el, e), d = mix(u.camDist, EXPLODED_CAM.dist, e);
    const cur = basis(az, el, d, u.camTargetZ, norm([0, 1 - e, e + 1e-4]));
    const ref = basis(u.camAz, u.camEl, u.camDist, u.camTargetZ, [0, 1, 0]);
    const { pos, f, r, up } = cur;
    // envRot = Rref * Rcur^T (column-major)
    const env = new Float32Array(9);
    const R = [ref.r, ref.up, ref.f], C = [r, up, f];
    for (let col = 0; col < 3; col++) for (let row = 0; row < 3; row++) {
      let v = 0; for (let k = 0; k < 3; k++) v += R[k][row] * C[k][col];
      env[col * 3 + row] = v;
    }
    const tanY = (2.6 / d) * Math.max(1, 1 / aspect), tanX = tanY * aspect;
    const n = 0.1, fa = 30;
    const A = (fa + n) / (fa - n), B = -2 * fa * n / (fa - n);
    const dot = (a, b) => a[0] * b[0] + a[1] * b[1] + a[2] * b[2];
    const vp = new Float32Array([
      r[0] / tanX, up[0] / tanY, A * f[0], f[0],
      r[1] / tanX, up[1] / tanY, A * f[1], f[1],
      r[2] / tanX, up[2] / tanY, A * f[2], f[2],
      -dot(r, pos) / tanX, -dot(up, pos) / tanY, -A * dot(f, pos) + B, -dot(f, pos)]);
    return { pos, rot: new Float32Array([...r, ...up, ...f]), env, tan: [tanX, tanY], nf: [n, fa], vp, focus: d };
  }
  function norm(v) { const l = Math.hypot(v[0], v[1], v[2]); return [v[0] / l, v[1] / l, v[2] / l]; }
  function cross(a, b) { return [a[1] * b[2] - a[2] * b[1], a[2] * b[0] - a[0] * b[2], a[0] * b[1] - a[1] * b[0]]; }

  CoreModel.camera = camera;
  CoreModel.STATES = STATE;
  CoreModel.ease = ease;
  if (typeof module !== 'undefined' && module.exports) module.exports = CoreModel;
  else root.CoreModel = CoreModel;
})(typeof globalThis !== 'undefined' ? globalThis : this);
