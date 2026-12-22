package com.waydefu.adshield;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.SurfaceTexture;
import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLSurface;
import android.opengl.GLES30;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;
import android.view.Choreographer;
import android.view.TextureView;
import android.widget.FrameLayout;

import java.io.InputStream;
import java.util.Scanner;

/**
 * 3D home core. A TextureView (it scrolls, clips and blends with the page) over the static core, which
 * shows until the first GL frame, while GL is torn down, when animations are off, and after any failure.
 *
 * GL objects and the motion live on one thread, and frames are scheduled only from it, so a state change
 * can never race the stop of rendering. At rest nothing is scheduled; hidden, the GL context is gone.
 *
 * The system often confirms a start within a few frames. The picture then waits until STARTING has been on
 * screen for CEREMONY_MS, so green can come late but never before the confirmation. Text is not delayed.
 */
class Core3dView extends FrameLayout implements TextureView.SurfaceTextureListener {

    private static final int EGL_OPENGL_ES3_BIT = 0x40;
    /** Uniform names in core3d.frag; draw() sets them by this order. */
    private static final String[] UNIFORMS =
            {"uRes", "uAA", "uLit", "uRise", "uGem", "uGlyph", "uTone", "uCam", "uGimbal", "uLock"};
    private static final long CEREMONY_MS = 700;
    private static final String HEAD = "#version 300 es\nprecision highp float;\nprecision highp int;\n";
    private static final String VERTEX =
            "void main(){gl_Position=vec4(vec2(gl_VertexID==1?3:-1,gl_VertexID==2?3:-1),0,1);}";

    private final CoreStaticView fallback;
    private final TextureView texture;
    private final String fragment;
    private Core3dMotion.State state = Core3dMotion.State.OFF;
    private HandlerThread thread;
    private Handler gl;
    private Renderer renderer;
    private SurfaceTexture surface;
    private boolean shown, failed;
    private int retries;
    private long startedAt;
    private final Runnable confirm = () -> apply(Core3dMotion.State.ACTIVE);

    Core3dView(Context context) {
        super(context);
        fragment = shader(context);
        fallback = new CoreStaticView(context);
        fallback.setClickable(false);
        fallback.setFocusable(false);
        fallback.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        addView(fallback, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));
        texture = new TextureView(context);
        texture.setOpaque(false);
        texture.setAlpha(0f);
        texture.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        texture.setSurfaceTextureListener(this);
        addView(texture, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));
        setClickable(true);
        setFocusable(true);
        setContentDescription(fallback.getContentDescription());
    }

    /** An unreadable shader compiles to nothing, which leaves the static core in place. */
    private static String shader(Context context) {
        try (InputStream in = context.getAssets().open("core3d.frag"); Scanner all = new Scanner(in, "UTF-8")) {
            return all.useDelimiter("\\A").next();
        } catch (Exception e) {
            return "";
        }
    }

    final void setState(Core3dMotion.State s) {
        removeCallbacks(confirm);
        if (s == null || s == state) return;
        if (s == Core3dMotion.State.STARTING) startedAt = SystemClock.uptimeMillis();
        long left = startedAt + CEREMONY_MS - SystemClock.uptimeMillis();
        if (s == Core3dMotion.State.ACTIVE && state == Core3dMotion.State.STARTING && renderer != null && left > 0) {
            postDelayed(confirm, left);
            return;
        }
        apply(s);
    }

    private void apply(Core3dMotion.State s) {
        state = s;
        // the static core has no "starting" picture: it stays off until the system confirms
        fallback.setState(s == Core3dMotion.State.ACTIVE ? CoreStaticView.State.ACTIVE
                : s == Core3dMotion.State.PAUSED ? CoreStaticView.State.PAUSED
                : s == Core3dMotion.State.ERROR ? CoreStaticView.State.ERROR : CoreStaticView.State.OFF);
        setContentDescription(s == Core3dMotion.State.STARTING ? "DNS 防護啟動中" : fallback.getContentDescription());
        refresh(); // animations may have been switched off since the last change
        if (renderer != null) renderer.post(s);
    }

    final boolean usesGl() { return renderer != null; }

    /** GL thread, after every drawn frame. For the prototype's frame statistics. */
    void onFrame(long frameTimeNanos, long cpuNanos, boolean moving) { }

    /** Main thread. The static core has taken over for good. */
    void onFallback(String reason) { }

    // ------------------------------------------------------------------ main thread: when GL may exist

    private void refresh() {
        boolean want = shown && !failed && surface != null && thread != null && ValueAnimator.areAnimatorsEnabled();
        if (want == (renderer != null)) return;
        if (want) {
            renderer = new Renderer(surface, texture.getWidth(), texture.getHeight(), state);
        } else {
            stop();
        }
    }

    /** Every way out of GL ends here: a stale frame could show an outdated protection state. */
    private void stop() {
        renderer.close();
        renderer = null;
        texture.animate().cancel();
        texture.setAlpha(0f);
        fallback.setVisibility(VISIBLE);
    }

    private void restart() {
        if (renderer == null) return;
        stop();
        refresh();
    }

    private void firstFrame(Renderer from) {
        if (from != renderer) return;
        texture.animate().alpha(1f).setDuration(120).withEndAction(() -> {
            if (renderer != null) fallback.setVisibility(INVISIBLE);
        });
    }

    private void broken(Renderer from, String reason, boolean permanent) {
        if (from != renderer) return; // already replaced or hidden
        if (!permanent && retries++ < 2) {
            restart();
            return;
        }
        failed = true;
        refresh();
        onFallback(reason);
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        thread = new HandlerThread("AdShield-Core3d");
        thread.start();
        gl = new Handler(thread.getLooper());
        refresh();
    }

    @Override
    protected void onDetachedFromWindow() {
        shown = false;
        refresh();
        thread.quitSafely();
        thread = null;
        super.onDetachedFromWindow();
    }

    @Override
    public void onVisibilityAggregated(boolean isVisible) {
        super.onVisibilityAggregated(isVisible);
        shown = isVisible;
        refresh();
    }

    @Override
    public void onSurfaceTextureAvailable(SurfaceTexture st, int w, int h) {
        surface = st;
        refresh();
    }

    @Override
    public void onSurfaceTextureSizeChanged(SurfaceTexture st, int w, int h) { restart(); }

    @Override
    public boolean onSurfaceTextureDestroyed(SurfaceTexture st) {
        surface = null;
        refresh();
        if (thread == null) return true;
        gl.post(st::release); // after the queued close(), so EGL never outlives its window
        return false;
    }

    @Override
    public void onSurfaceTextureUpdated(SurfaceTexture st) { }

    // ------------------------------------------------------------------ GL thread

    private final class Renderer implements Choreographer.FrameCallback {
        private final Handler queue = gl;
        private final int width, height;
        private final Core3dMotion motion = new Core3dMotion();
        private final int[] at = new int[UNIFORMS.length];
        private EGLDisplay display = EGL14.EGL_NO_DISPLAY;
        private EGLContext context = EGL14.EGL_NO_CONTEXT;
        private EGLSurface window = EGL14.EGL_NO_SURFACE;
        private boolean scheduled, closed, announced;
        private long last;

        Renderer(SurfaceTexture st, int w, int h, Core3dMotion.State initial) {
            width = Math.max(1, w);
            height = Math.max(1, h);
            motion.setState(initial);
            motion.snap(); // coming back shows the current state, it does not replay how it got there
            queue.post(() -> {
                try {
                    open(st);
                    schedule();
                } catch (RuntimeException e) {
                    release();
                    report(String.valueOf(e.getMessage()), true);
                }
            });
        }

        void post(Core3dMotion.State s) {
            queue.post(() -> {
                motion.setState(s);
                schedule();
            });
        }

        void close() { queue.post(this::release); }

        private void report(String reason, boolean permanent) {
            Core3dView.this.post(() -> broken(this, reason, permanent));
        }

        private void schedule() {
            if (scheduled || closed) return;
            scheduled = true;
            Choreographer.getInstance().postFrameCallback(this);
        }

        @Override
        public void doFrame(long now) {
            scheduled = false;
            if (closed) return;
            long begin = System.nanoTime();
            boolean moving = motion.update(last == 0 ? 1f / 120f : (now - last) / 1e9f);
            last = moving ? now : 0;
            draw(moving ? 1 : 2);
            if (!EGL14.eglSwapBuffers(display, window)) {
                int error = EGL14.eglGetError();
                release();
                report("eglSwapBuffers 0x" + Integer.toHexString(error), false);
                return;
            }
            onFrame(now, System.nanoTime() - begin, moving);
            if (!announced) {
                announced = true;
                Core3dView.this.post(() -> firstFrame(this));
            }
            if (moving) schedule();
        }

        private void draw(int samples) {
            float[] x = motion.x;
            GLES30.glUniform2f(at[0], width, height);
            GLES30.glUniform1i(at[1], samples);
            GLES30.glUniform1fv(at[2], 12, x, Core3dMotion.LIT);
            GLES30.glUniform1fv(at[3], 12, x, Core3dMotion.RISE);
            GLES30.glUniform4f(at[4], x[Core3dMotion.LIFT], x[Core3dMotion.SPIN], x[Core3dMotion.GLOW], motion.flash());
            GLES30.glUniform4f(at[5], x[Core3dMotion.POWER], x[Core3dMotion.SHIELD], x[Core3dMotion.BARS], x[Core3dMotion.ALERT]);
            GLES30.glUniform3fv(at[6], 1, x, Core3dMotion.TONE);
            GLES30.glUniform2fv(at[7], 1, x, Core3dMotion.PITCH);
            GLES30.glUniform3fv(at[8], 1, x, Core3dMotion.GIMBAL);
            GLES30.glUniform2fv(at[9], 1, x, Core3dMotion.IRIS);
            GLES30.glDrawArrays(GLES30.GL_TRIANGLES, 0, 3);
        }

        private void open(SurfaceTexture st) {
            if (closed) return;
            display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
            int[] version = new int[2];
            check(EGL14.eglInitialize(display, version, 0, version, 1), "eglInitialize");
            int[] want = {EGL14.EGL_RENDERABLE_TYPE, EGL_OPENGL_ES3_BIT, EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT,
                    EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
                    EGL14.EGL_NONE};
            EGLConfig[] config = new EGLConfig[1];
            int[] count = new int[1];
            check(EGL14.eglChooseConfig(display, want, 0, config, 0, 1, count, 0) && count[0] > 0, "OpenGL ES 3.0");
            context = EGL14.eglCreateContext(display, config[0], EGL14.EGL_NO_CONTEXT,
                    new int[]{EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE}, 0);
            check(context != EGL14.EGL_NO_CONTEXT, "eglCreateContext");
            window = EGL14.eglCreateWindowSurface(display, config[0], st, new int[]{EGL14.EGL_NONE}, 0);
            check(window != EGL14.EGL_NO_SURFACE, "eglCreateWindowSurface");
            check(EGL14.eglMakeCurrent(display, window, window, context), "eglMakeCurrent");

            int program = GLES30.glCreateProgram();
            GLES30.glAttachShader(program, compile(GLES30.GL_VERTEX_SHADER, VERTEX));
            GLES30.glAttachShader(program, compile(GLES30.GL_FRAGMENT_SHADER, fragment));
            GLES30.glLinkProgram(program);
            int[] ok = new int[1];
            GLES30.glGetProgramiv(program, GLES30.GL_LINK_STATUS, ok, 0);
            check(ok[0] != 0, "link: " + GLES30.glGetProgramInfoLog(program));
            GLES30.glUseProgram(program);
            GLES30.glViewport(0, 0, width, height);
            for (int i = 0; i < at.length; i++) at[i] = GLES30.glGetUniformLocation(program, UNIFORMS[i]);
        }

        private int compile(int type, String source) {
            int shader = GLES30.glCreateShader(type);
            GLES30.glShaderSource(shader, HEAD + source);
            GLES30.glCompileShader(shader);
            int[] ok = new int[1];
            GLES30.glGetShaderiv(shader, GLES30.GL_COMPILE_STATUS, ok, 0);
            check(ok[0] != 0, "compile: " + GLES30.glGetShaderInfoLog(shader));
            return shader;
        }

        private void check(boolean ok, String what) {
            if (!ok) throw new IllegalStateException(what + " (EGL 0x" + Integer.toHexString(EGL14.eglGetError()) + ")");
        }

        /** Destroying the context frees the program and shaders with it. Safe after a partial open(). */
        private void release() {
            if (closed) return;
            closed = true;
            Choreographer.getInstance().removeFrameCallback(this);
            if (display == EGL14.EGL_NO_DISPLAY) return;
            EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT);
            if (window != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, window);
            if (context != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(display, context);
            EGL14.eglReleaseThread(); // the display is shared with the UI renderer: never terminate it
        }
    }
}
