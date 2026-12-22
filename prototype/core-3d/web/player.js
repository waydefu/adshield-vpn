// WebGL2 host for the shared shader. Same uniforms and frame policy as Core3dView.java.
import { Motion, LIT, RISE, LIFT, SPIN, GLOW, POWER, TONE, PITCH, GIMBAL, IRIS, ALERT } from './motion.js';
export class Player {
  constructor(canvas, frag) {
    const gl = this.gl = canvas.getContext('webgl2', { alpha: true, premultipliedAlpha: true, antialias: false, preserveDrawingBuffer: true });
    if (!gl) throw new Error('WebGL2 unavailable');
    const head = '#version 300 es\nprecision highp float;\nprecision highp int;\n';
    const prog = this.prog = gl.createProgram();
    for (const [type, src] of [[gl.VERTEX_SHADER, 'void main(){gl_Position=vec4(vec2(gl_VertexID==1?3:-1,gl_VertexID==2?3:-1),0,1);}'], [gl.FRAGMENT_SHADER, frag]]) {
      const s = gl.createShader(type);
      gl.shaderSource(s, head + src); gl.compileShader(s);
      if (!gl.getShaderParameter(s, gl.COMPILE_STATUS)) throw new Error(gl.getShaderInfoLog(s));
      gl.attachShader(prog, s);
    }
    gl.linkProgram(prog);
    if (!gl.getProgramParameter(prog, gl.LINK_STATUS)) throw new Error(gl.getProgramInfoLog(prog));
    gl.useProgram(prog);
    this.u = {};
    for (const n of ['uRes', 'uAA', 'uLit', 'uRise', 'uGem', 'uGlyph', 'uTone', 'uCam', 'uGimbal', 'uLock']) this.u[n] = gl.getUniformLocation(prog, n);
    this.canvas = canvas; this.motion = new Motion(); this.frames = 0; this.raf = 0;
  }
  draw(aa) {
    const { gl, u, canvas } = this, { x } = this.motion;
    gl.viewport(0, 0, canvas.width, canvas.height);
    gl.uniform2f(u.uRes, canvas.width, canvas.height);
    gl.uniform1i(u.uAA, aa);
    gl.uniform1fv(u.uLit, new Float32Array(x.slice(LIT, LIT + 12)));
    gl.uniform1fv(u.uRise, new Float32Array(x.slice(RISE, RISE + 12)));
    gl.uniform4f(u.uGem, x[LIFT], x[SPIN], x[GLOW], this.motion.flash());
    gl.uniform4f(u.uGlyph, x[POWER], x[POWER + 1], x[POWER + 2], x[ALERT]);
    gl.uniform3f(u.uTone, x[TONE], x[TONE + 1], x[TONE + 2]);
    gl.uniform2f(u.uCam, x[PITCH], x[PITCH + 1]);
    gl.uniform3f(u.uGimbal, x[GIMBAL], x[GIMBAL + 1], x[GIMBAL + 2]);
    gl.uniform2f(u.uLock, x[IRIS], x[IRIS + 1]);
    gl.drawArrays(gl.TRIANGLES, 0, 3);
    this.frames++;
  }
  setState(s) {
    this.motion.setState(s);
    if (matchMedia('(prefers-reduced-motion: reduce)').matches) { this.motion.snap(); this.draw(2); return; }
    if (!this.raf) { this.last = 0; this.raf = requestAnimationFrame((t) => this.tick(t)); }
  }
  tick(t) {
    const more = this.motion.update(this.last ? (t - this.last) / 1000 : 1 / 60);
    this.last = t;
    this.draw(more ? 1 : 2);
    this.raf = more ? requestAnimationFrame((n) => this.tick(n)) : 0;
    this.onframe?.(more);
  }
}
