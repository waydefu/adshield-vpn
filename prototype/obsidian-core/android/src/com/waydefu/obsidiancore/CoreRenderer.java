package com.waydefu.obsidiancore;

import android.content.res.AssetManager;
import android.opengl.GLES30;
import android.opengl.GLSurfaceView;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

import javax.microedition.khronos.egl.EGLConfig;
import javax.microedition.khronos.opengles.GL10;

/**
 * GLES 3.0 host for the shared shaders. Pass order (same as web/index.html):
 * scene raymarch (writes depth) -> instanced woven bands (depth-tested, additive) -> bloom -> composite.
 * All GL objects are rebuilt in onSurfaceCreated, so a lost EGL context recovers by itself.
 * Runs only on the GL thread; the UI talks to it through GLSurfaceView.queueEvent.
 */
final class CoreRenderer implements GLSurfaceView.Renderer {

    interface Listener {
        void onStats(String text);
        void onSettled(boolean settled);
        void onFatal(String message);
    }

    static final float[] SCALE = {0.55f, 0.75f, 1.0f};
    static final String[] QUALITY_NAME = {"省電", "標準", "極致"};
    private static final int SEGMENTS = 160;
    private static final int STAT_WINDOW = 240;

    private final AssetManager assets;
    private final CoreModel model;
    private final Listener listener;
    private final CoreModel.Frame frame = new CoreModel.Frame();
    private final CoreCamera cam = new CoreCamera();
    private final float[] bandAxis, bandWeave;

    private int quality;
    private float timeScale = 1f;
    private int width = 1, height = 1;
    private boolean hdr;
    private String hdrNote = "";

    private Prog scene, band, bright, blur, comp;
    private Target sceneT, h0, h1, q0, q1;
    private int quadVao, bandVao;
    private int[] buffers;

    private long lastNs;
    private final float[] cpuMs = new float[STAT_WINDOW];
    private final float[] intervalMs = new float[STAT_WINDOW];
    private int statCount, statPos;
    private long statPublishedNs;

    CoreRenderer(AssetManager assets, CoreModel model, Listener listener, int quality) {
        this.assets = assets;
        this.model = model;
        this.listener = listener;
        this.quality = quality;
        bandAxis = flatten(model.bandAxis);
        bandWeave = flatten(model.bandWeave);
    }

    CoreModel model() { return model; }

    /** System animator duration scale: 0.5 plays twice as fast, 2 half as fast (0 is handled as no-motion). */
    void setTimeScale(float s) { timeScale = s > 0f ? 1f / s : 1f; }

    /** GL thread. Rebuilds programs and targets for the new tier. */
    void setQuality(int q) {
        if (q == quality) return;
        quality = q;
        buildPrograms();
        buildTargets();
        resetStats();
    }

    int quality() { return quality; }

    // ------------------------------------------------------------------ lifecycle

    @Override
    public void onSurfaceCreated(GL10 unused, EGLConfig config) {
        // New or recreated context: every handle from an earlier context is gone.
        scene = band = bright = blur = comp = null;
        sceneT = h0 = h1 = q0 = q1 = null;
        String ext = GLES30.glGetString(GLES30.GL_EXTENSIONS);
        boolean floatExt = ext != null && (ext.contains("GL_EXT_color_buffer_half_float") || ext.contains("GL_EXT_color_buffer_float"));
        hdr = floatExt;
        try {
            buildPrograms();
        } catch (RuntimeException e) {
            listener.onFatal(e.getMessage());
            return;
        }
        int[] vao = new int[2];
        GLES30.glGenVertexArrays(2, vao, 0);
        quadVao = vao[0];
        bandVao = vao[1];
        buffers = new int[2];
        GLES30.glGenBuffers(2, buffers, 0);
        GLES30.glBindVertexArray(quadVao);
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, buffers[0]);
        FloatBuffer quad = floats(new float[]{-1f, -1f, 3f, -1f, -1f, 3f});
        GLES30.glBufferData(GLES30.GL_ARRAY_BUFFER, 6 * 4, quad, GLES30.GL_STATIC_DRAW);
        GLES30.glEnableVertexAttribArray(0);
        GLES30.glVertexAttribPointer(0, 2, GLES30.GL_FLOAT, false, 0, 0);
        float[] seg = new float[(SEGMENTS + 1) * 4];
        for (int i = 0; i <= SEGMENTS; i++) {
            seg[i * 4] = i; seg[i * 4 + 1] = -1f; seg[i * 4 + 2] = i; seg[i * 4 + 3] = 1f;
        }
        GLES30.glBindVertexArray(bandVao);
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, buffers[1]);
        GLES30.glBufferData(GLES30.GL_ARRAY_BUFFER, seg.length * 4, floats(seg), GLES30.GL_STATIC_DRAW);
        GLES30.glEnableVertexAttribArray(0);
        GLES30.glVertexAttribPointer(0, 2, GLES30.GL_FLOAT, false, 0, 0);
        GLES30.glBindVertexArray(0);
        lastNs = 0;
        resetStats();
    }

    @Override
    public void onSurfaceChanged(GL10 unused, int w, int h) {
        width = Math.max(1, w);
        height = Math.max(1, h);
        if (scene != null) buildTargets();
    }

    @Override
    public void onDrawFrame(GL10 unused) {
        if (scene == null || sceneT == null) {
            GLES30.glClearColor(0f, 0f, 0f, 1f);
            GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT);
            return;
        }
        long now = System.nanoTime();
        float dt = lastNs == 0 ? 1f / 60f : (now - lastNs) / 1e9f;
        if (lastNs != 0) record(intervalMs, (now - lastNs) / 1e6f);
        lastNs = now;
        dt *= timeScale;
        boolean more = model.update(dt);
        model.frame(frame);
        render();
        record(cpuMs, (System.nanoTime() - now) / 1e6f);
        statCount = Math.min(STAT_WINDOW, statCount + 1);
        statPos = (statPos + 1) % STAT_WINDOW;
        if (now - statPublishedNs > 250_000_000L || !more) {
            statPublishedNs = now;
            listener.onStats(statsText(more));
        }
        if (!more) lastNs = 0;   // next frame after a pause in rendering starts with a nominal dt
        listener.onSettled(!more);
    }

    // ------------------------------------------------------------------ passes

    private void render() {
        Target S = sceneT;
        cam.update(frame, S.w / (float) S.h);
        // 1. solid layers
        bind(S);
        GLES30.glEnable(GLES30.GL_DEPTH_TEST);
        GLES30.glDepthFunc(GLES30.GL_ALWAYS);
        GLES30.glDepthMask(true);
        GLES30.glDisable(GLES30.GL_BLEND);
        Prog p = scene;
        GLES30.glUseProgram(p.id);
        GLES30.glUniform2f(p.u("uRes"), S.w, S.h);
        GLES30.glUniform1f(p.u("uTime"), frame.time);
        GLES30.glUniform3fv(p.u("uCamPos"), 1, cam.pos, 0);
        GLES30.glUniformMatrix3fv(p.u("uCamRot"), 1, false, cam.rot, 0);
        GLES30.glUniformMatrix3fv(p.u("uEnvRot"), 1, false, cam.envRot, 0);
        GLES30.glUniform2fv(p.u("uTan"), 1, cam.tan, 0);
        GLES30.glUniform2f(p.u("uNearFar"), CoreCamera.NEAR, CoreCamera.FAR);
        GLES30.glUniform1fv(p.u("uLayerZ"), 7, frame.layerZ, 0);
        GLES30.glUniform1f(p.u("uExplode"), frame.explode);
        GLES30.glUniform3fv(p.u("uAccent"), 1, frame.accent, 0);
        GLES30.glUniform1f(p.u("uWake"), frame.wake);
        GLES30.glUniform1f(p.u("uCircuit"), frame.circuit);
        GLES30.glUniform1f(p.u("uPulse"), frame.pulse);
        GLES30.glUniform1f(p.u("uScanZ"), frame.scanZ);
        GLES30.glUniform1f(p.u("uScan"), frame.scan);
        GLES30.glUniform1f(p.u("uRotor"), frame.rotor);
        GLES30.glUniform1f(p.u("uRotor2"), frame.rotor2);
        GLES30.glUniform4fv(p.u("uCrystal"), 1, frame.crystal, 0);
        GLES30.glUniform1fv(p.u("uBlade"), 6, frame.blade, 0);
        GLES30.glUniform1f(p.u("uBolt"), frame.bolt);
        GLES30.glUniform1f(p.u("uLock"), frame.lock);
        GLES30.glUniform1f(p.u("uRelease"), frame.release);
        GLES30.glUniform1f(p.u("uSweep"), frame.sweep);
        GLES30.glUniform1f(p.u("uHud"), frame.hud);
        GLES30.glUniform1f(p.u("uErr"), frame.err);
        quad();
        // 2. woven bands
        if (frame.bandGain > 0.001f) {
            GLES30.glDepthFunc(GLES30.GL_LEQUAL);
            GLES30.glDepthMask(false);
            GLES30.glEnable(GLES30.GL_BLEND);
            GLES30.glBlendFunc(GLES30.GL_ONE, GLES30.GL_ONE);
            p = band;
            GLES30.glUseProgram(p.id);
            GLES30.glUniformMatrix4fv(p.u("uViewProj"), 1, false, cam.viewProj, 0);
            GLES30.glUniform1f(p.u("uTime"), frame.time);
            GLES30.glUniform1f(p.u("uFlow"), frame.flow);
            GLES30.glUniform1f(p.u("uZ5"), frame.layerZ[4]);
            GLES30.glUniform1f(p.u("uSpread"), frame.bandSpread);
            GLES30.glUniform1f(p.u("uSegments"), SEGMENTS);
            GLES30.glUniform4fv(p.u("uAxis"), model.bandAxis.length, bandAxis, 0);
            GLES30.glUniform4fv(p.u("uWeave"), model.bandWeave.length, bandWeave, 0);
            GLES30.glUniform3fv(p.u("uAccent"), 1, frame.accent, 0);
            GLES30.glUniform1f(p.u("uBandGain"), frame.bandGain);
            GLES30.glBindVertexArray(bandVao);
            GLES30.glDrawArraysInstanced(GLES30.GL_TRIANGLE_STRIP, 0, (SEGMENTS + 1) * 2, model.bandAxis.length);
        }
        GLES30.glDisable(GLES30.GL_DEPTH_TEST);
        GLES30.glDisable(GLES30.GL_BLEND);
        GLES30.glDepthMask(true);
        // 3. bloom
        p = bright;
        GLES30.glUseProgram(p.id);
        bind(h0);
        tex(p, "uTex", 0, S.tex);
        GLES30.glUniform2f(p.u("uTexel"), 1f / S.w, 1f / S.h);
        quad();
        p = blur;
        GLES30.glUseProgram(p.id);
        blurPass(p, h0, h1, 1f / h0.w, 0f);
        blurPass(p, h1, h0, 0f, 1f / h0.h);
        blurPass(p, h0, q0, 1f / h0.w, 0f);
        blurPass(p, q0, q1, 2f / q0.w, 0f);
        blurPass(p, q1, q0, 0f, 2f / q0.h);
        // 4. composite to the screen
        p = comp;
        GLES30.glUseProgram(p.id);
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0);
        GLES30.glViewport(0, 0, width, height);
        tex(p, "uScene", 0, S.tex);
        tex(p, "uBloomA", 1, h0.tex);
        tex(p, "uBloomB", 2, q0.tex);
        GLES30.glUniform2f(p.u("uTexel"), 1f / S.w, 1f / S.h);
        GLES30.glUniform1f(p.u("uFocus"), cam.focus);
        GLES30.glUniform1f(p.u("uAperture"), hdr ? frame.aperture * (S.h / 1000f) : 0f);
        GLES30.glUniform1f(p.u("uBloom"), 1f);
        GLES30.glUniform1f(p.u("uExposure"), 1.3f);
        GLES30.glUniform1f(p.u("uTime"), frame.time);
        quad();
    }

    private void blurPass(Prog p, Target src, Target dst, float dx, float dy) {
        bind(dst);
        tex(p, "uTex", 0, src.tex);
        GLES30.glUniform2f(p.u("uDir"), dx, dy);
        quad();
    }

    private void quad() {
        GLES30.glBindVertexArray(quadVao);
        GLES30.glDrawArrays(GLES30.GL_TRIANGLES, 0, 3);
    }

    private static void bind(Target t) {
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, t.fb);
        GLES30.glViewport(0, 0, t.w, t.h);
    }

    private static void tex(Prog p, String name, int unit, int tex) {
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0 + unit);
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, tex);
        GLES30.glUniform1i(p.u(name), unit);
    }

    // ------------------------------------------------------------------ resources

    private void buildPrograms() {
        deletePrograms();
        String quadV = asset("shaders/quad.vert");
        scene = new Prog(quadV, asset("shaders/scene.frag"), quality);
        band = new Prog(asset("shaders/band.vert"), asset("shaders/band.frag"), quality);
        bright = new Prog(quadV, asset("shaders/bright.frag"), quality);
        blur = new Prog(quadV, asset("shaders/blur.frag"), quality);
        comp = new Prog(quadV, asset("shaders/composite.frag"), quality);
    }

    private void deletePrograms() {
        for (Prog p : new Prog[]{scene, band, bright, blur, comp}) if (p != null) GLES30.glDeleteProgram(p.id);
    }

    private void buildTargets() {
        for (Target t : new Target[]{sceneT, h0, h1, q0, q1}) if (t != null) t.delete();
        int sw = Math.max(1, Math.round(width * SCALE[quality]));
        int sh = Math.max(1, Math.round(height * SCALE[quality]));
        sceneT = new Target(sw, sh, true, hdr);
        if (!sceneT.complete && hdr) {
            // Advertised float render support but this size/format is not renderable: fall back to 8-bit.
            sceneT.delete();
            hdr = false;
            hdrNote = " (16F 不完整，改 8-bit)";
            sceneT = new Target(sw, sh, true, false);
        }
        int hw = Math.max(1, sw / 2), hh = Math.max(1, sh / 2);
        h0 = new Target(hw, hh, false, hdr);
        h1 = new Target(hw, hh, false, hdr);
        q0 = new Target(Math.max(1, sw / 4), Math.max(1, sh / 4), false, hdr);
        q1 = new Target(Math.max(1, sw / 4), Math.max(1, sh / 4), false, hdr);
        if (!sceneT.complete) listener.onFatal("Framebuffer incomplete");
    }

    private String asset(String path) {
        try {
            return readAsset(assets, path);
        } catch (IOException e) {
            throw new IllegalStateException("asset " + path + ": " + e.getMessage());
        }
    }

    static String readAsset(AssetManager am, String path) throws IOException {
        try (InputStream in = am.open(path)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            return new String(out.toByteArray(), StandardCharsets.UTF_8);
        }
    }

    private static FloatBuffer floats(float[] a) {
        FloatBuffer b = ByteBuffer.allocateDirect(a.length * 4).order(ByteOrder.nativeOrder()).asFloatBuffer();
        b.put(a).position(0);
        return b;
    }

    private static float[] flatten(float[][] rows) {
        float[] out = new float[rows.length * 4];
        for (int i = 0; i < rows.length; i++) System.arraycopy(rows[i], 0, out, i * 4, 4);
        return out;
    }

    // ------------------------------------------------------------------ stats

    private void record(float[] ring, float v) { ring[statPos] = v; }

    private void resetStats() {
        statCount = 0;
        statPos = 0;
        Arrays.fill(cpuMs, 0f);
        Arrays.fill(intervalMs, 0f);
    }

    private String statsText(boolean animating) {
        int n = statCount;
        float[] c = Arrays.copyOf(cpuMs, n), iv = Arrays.copyOf(intervalMs, n);
        Arrays.sort(c);
        Arrays.sort(iv);
        int late = 0;
        for (float v : iv) if (v > 8.9f) late++;
        return String.format(java.util.Locale.ROOT,
                "%s  t=%.2fs  %s%s  %dx%d (%s ×%.2f)\n"
                        + "frame interval ms P50 %.2f P95 %.2f P99 %.2f  >8.9ms %d/%d\n"
                        + "CPU submit ms P50 %.2f P95 %.2f P99 %.2f%s",
                model.state() + (model.noMotion() ? " 無動畫" : ""), model.position(), hdr ? "RGBA16F" : "RGBA8", hdrNote,
                sceneT.w, sceneT.h, QUALITY_NAME[quality], SCALE[quality],
                pct(iv, 0.5f), pct(iv, 0.95f), pct(iv, 0.99f), late, iv.length,
                pct(c, 0.5f), pct(c, 0.95f), pct(c, 0.99f),
                animating ? "" : "\n已穩定：停止連續渲染");
    }

    private static float pct(float[] sorted, float q) {
        if (sorted.length == 0) return 0f;
        return sorted[Math.min(sorted.length - 1, (int) (q * sorted.length))];
    }

    // ------------------------------------------------------------------ GL wrappers

    private static final class Prog {
        final int id;
        private final java.util.HashMap<String, Integer> loc = new java.util.HashMap<>();

        Prog(String vs, String fs, int quality) {
            String head = "#version 300 es\nprecision highp float;\nprecision highp int;\n#define QUALITY " + quality + "\n";
            int v = compile(GLES30.GL_VERTEX_SHADER, head + vs);
            int f = compile(GLES30.GL_FRAGMENT_SHADER, head + fs);
            id = GLES30.glCreateProgram();
            GLES30.glAttachShader(id, v);
            GLES30.glAttachShader(id, f);
            GLES30.glLinkProgram(id);
            GLES30.glDeleteShader(v);
            GLES30.glDeleteShader(f);
            int[] ok = new int[1];
            GLES30.glGetProgramiv(id, GLES30.GL_LINK_STATUS, ok, 0);
            if (ok[0] == 0) {
                String log = GLES30.glGetProgramInfoLog(id);
                GLES30.glDeleteProgram(id);
                throw new IllegalStateException("link: " + log);
            }
        }

        int u(String name) {
            Integer l = loc.get(name);
            if (l == null) {
                l = GLES30.glGetUniformLocation(id, name);
                loc.put(name, l);
            }
            return l;
        }

        private static int compile(int type, String src) {
            int s = GLES30.glCreateShader(type);
            GLES30.glShaderSource(s, src);
            GLES30.glCompileShader(s);
            int[] ok = new int[1];
            GLES30.glGetShaderiv(s, GLES30.GL_COMPILE_STATUS, ok, 0);
            if (ok[0] == 0) {
                String log = GLES30.glGetShaderInfoLog(s);
                GLES30.glDeleteShader(s);
                throw new IllegalStateException("compile: " + log);
            }
            return s;
        }
    }

    private static final class Target {
        final int fb, tex, depth, w, h;
        final boolean complete;

        Target(int w, int h, boolean withDepth, boolean hdr) {
            this.w = w;
            this.h = h;
            int[] id = new int[1];
            GLES30.glGenTextures(1, id, 0);
            tex = id[0];
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, tex);
            if (hdr) {
                GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA16F, w, h, 0, GLES30.GL_RGBA, GLES30.GL_HALF_FLOAT, null);
            } else {
                GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA8, w, h, 0, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, null);
            }
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR);
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR);
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE);
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE);
            GLES30.glGenFramebuffers(1, id, 0);
            fb = id[0];
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fb);
            GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_TEXTURE_2D, tex, 0);
            if (withDepth) {
                GLES30.glGenRenderbuffers(1, id, 0);
                depth = id[0];
                GLES30.glBindRenderbuffer(GLES30.GL_RENDERBUFFER, depth);
                GLES30.glRenderbufferStorage(GLES30.GL_RENDERBUFFER, GLES30.GL_DEPTH_COMPONENT24, w, h);
                GLES30.glFramebufferRenderbuffer(GLES30.GL_FRAMEBUFFER, GLES30.GL_DEPTH_ATTACHMENT, GLES30.GL_RENDERBUFFER, depth);
            } else {
                depth = 0;
            }
            complete = GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER) == GLES30.GL_FRAMEBUFFER_COMPLETE;
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0);
        }

        void delete() {
            GLES30.glDeleteFramebuffers(1, new int[]{fb}, 0);
            GLES30.glDeleteTextures(1, new int[]{tex}, 0);
            if (depth != 0) GLES30.glDeleteRenderbuffers(1, new int[]{depth}, 0);
        }
    }
}
