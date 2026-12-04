package com.waydefu.obsidiancore;

import android.app.Activity;
import android.app.ActivityManager;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.opengl.GLSurfaceView;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.view.Gravity;
import android.view.SurfaceHolder;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * OBSIDIAN CORE IV standalone prototype (separate package, no AdShield code, no network, no permissions).
 * Buttons stand in for VPN service events: "系統確認" is the ACTIVE confirmation the lock waits for.
 */
public final class ProtoActivity extends Activity implements CoreRenderer.Listener {

    private static final long[][] DEMO = {
            {0, 0}, {2300, 1}, {5600, 3}, {6900, 4}, {8200, 6}, {11000, 6}, {13200, 5}, {15500, 0}, {16500, 2}};

    private final Handler main = new Handler(Looper.getMainLooper());
    private GLSurfaceView gl;
    private CoreRenderer renderer;
    private TextView stats;
    private Button qualityBtn, motionBtn;
    private int requestId;
    private boolean exploded;
    private volatile boolean continuous = true;
    private boolean failed;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        getWindow().getDecorView().setBackgroundColor(Color.BLACK);
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);
        setContentView(root);

        CoreModel model;
        try {
            model = new CoreModel(CoreRenderer.readAsset(getAssets(), "timeline.json"));
        } catch (Exception e) {
            showFallback(root, "timeline.json: " + e.getMessage());
            return;
        }
        ActivityManager am = (ActivityManager) getSystemService(Context.ACTIVITY_SERVICE);
        if (am == null || am.getDeviceConfigurationInfo().reqGlEsVersion < 0x30000) {
            showFallback(root, "此裝置未提供 OpenGL ES 3.0");
            return;
        }
        renderer = new CoreRenderer(getAssets(), model, this, 1);
        float scale = animatorScale();
        renderer.setTimeScale(scale);
        if (scale == 0f) model.setNoMotion(true);   // system "remove animations": no transitions
        gl = new GLSurfaceView(this);
        gl.setEGLContextClientVersion(3);
        gl.setEGLConfigChooser(8, 8, 8, 8, 24, 0);
        gl.setPreserveEGLContextOnPause(true);
        gl.setRenderer(renderer);
        gl.setRenderMode(GLSurfaceView.RENDERMODE_CONTINUOUSLY);
        gl.getHolder().addCallback(new SurfaceHolder.Callback() {
            @Override public void surfaceCreated(SurfaceHolder h) {
                if (Build.VERSION.SDK_INT >= 30) {
                    // Ask for the panel's top rate (120 Hz on the F8) while animating.
                    h.getSurface().setFrameRate(120f, android.view.Surface.FRAME_RATE_COMPATIBILITY_DEFAULT);
                }
            }
            @Override public void surfaceChanged(SurfaceHolder h, int f, int w, int hh) { }
            @Override public void surfaceDestroyed(SurfaceHolder h) { }
        });
        root.addView(gl, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        stats = new TextView(this);
        stats.setTextColor(0xFF8A8CA8);
        stats.setTextSize(10f);
        stats.setTypeface(Typeface.MONOSPACE);
        stats.setPadding(dp(10), dp(28), dp(10), 0);
        root.addView(stats, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP));

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setPadding(dp(6), dp(6), dp(6), dp(24));
        addButton(row, "啟動", 0);
        addButton(row, "系統確認", 1);
        addButton(row, "錯誤", 2);
        addButton(row, "暫停", 3);
        addButton(row, "恢復", 4);
        addButton(row, "停止", 5);
        addButton(row, "爆炸剖視", 6);
        addButton(row, "自動示範", 7);
        qualityBtn = addButton(row, "畫質：" + CoreRenderer.QUALITY_NAME[1], 8);
        motionBtn = addButton(row, model.noMotion() ? "動畫：關" : "動畫：開", 9);
        HorizontalScrollView scroll = new HorizontalScrollView(this);
        scroll.setBackgroundColor(0xCC000000);
        scroll.addView(row);
        root.addView(scroll, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM));
    }

    private Button addButton(LinearLayout row, String label, final int action) {
        Button b = new Button(this);
        b.setText(label);
        b.setAllCaps(false);
        b.setTextColor(0xFFD8DAF0);
        b.setBackgroundColor(0xFF14141C);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(dp(3), 0, dp(3), 0);
        b.setOnClickListener(v -> act(action));
        row.addView(b, lp);
        return b;
    }

    /** UI thread. Model mutations run on the GL thread so frames never see half-applied requests. */
    private void act(final int action) {
        if (renderer == null || failed) return;
        if (action == 7) { runDemo(); return; }
        if (action == 9) {
            final boolean off = !motionBtn.getText().toString().endsWith("關");
            motionBtn.setText(off ? "動畫：關" : "動畫：開");
            gl.queueEvent(() -> renderer.model().setNoMotion(off));
            wake();
            return;
        }
        if (action == 8) {
            final int q = (renderer.quality() + 1) % 3;
            qualityBtn.setText("畫質：" + CoreRenderer.QUALITY_NAME[q]);
            gl.queueEvent(() -> {
                try {
                    renderer.setQuality(q);
                } catch (RuntimeException e) {
                    onFatal(e.getMessage());
                }
            });
            wake();
            return;
        }
        gl.queueEvent(() -> {
            CoreModel m = renderer.model();
            switch (action) {
                case 0: requestId = m.start(); break;
                case 1: m.confirmActive(requestId); break;
                case 2: m.fail(requestId); break;
                case 3: m.pause(); break;
                case 4: m.resume(); break;
                case 5: m.stop(); break;
                case 6: exploded = !exploded; m.setExplode(exploded); break;
                default: break;
            }
        });
        wake();
    }

    private void runDemo() {
        main.removeCallbacksAndMessages(null);
        for (long[] step : DEMO) {
            final int a = (int) step[1];
            main.postDelayed(() -> act(a), step[0]);
        }
    }

    private void wake() {
        if (!continuous) {
            continuous = true;
            gl.setRenderMode(GLSurfaceView.RENDERMODE_CONTINUOUSLY);
        }
    }

    // ------------------------------------------------------------------ renderer callbacks (GL thread)

    @Override
    public void onStats(final String text) {
        main.post(() -> { if (stats != null) stats.setText(text); });
    }

    @Override
    public void onSettled(boolean settled) {
        if (settled && continuous) {
            continuous = false;
            main.post(() -> { if (!continuous && gl != null) gl.setRenderMode(GLSurfaceView.RENDERMODE_WHEN_DIRTY); });
        }
    }

    @Override
    public void onFatal(final String message) {
        main.post(() -> {
            if (failed) return;
            failed = true;
            ViewGroup root = (ViewGroup) gl.getParent();
            root.removeAllViews();
            showFallback((FrameLayout) root, message);
        });
    }

    // ------------------------------------------------------------------ lifecycle

    @Override
    protected void onResume() {
        super.onResume();
        if (gl != null && !failed) {
            gl.onResume();
            continuous = true;
            gl.setRenderMode(GLSurfaceView.RENDERMODE_CONTINUOUSLY);
        }
    }

    @Override
    protected void onPause() {
        main.removeCallbacksAndMessages(null);
        if (gl != null && !failed) gl.onPause();
        super.onPause();
    }

    // ------------------------------------------------------------------ fallback

    private void showFallback(FrameLayout root, String reason) {
        root.addView(new FallbackView(this, reason), new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
    }

    private float animatorScale() {
        try {
            return Settings.Global.getFloat(getContentResolver(), Settings.Global.ANIMATOR_DURATION_SCALE, 1f);
        } catch (RuntimeException e) {
            return 1f;
        }
    }

    private int dp(int v) { return Math.round(v * getResources().getDisplayMetrics().density); }

    /** Static 2D stand-in when GLES 3.0 or a shader is unavailable: no animation, reason printed. */
    static final class FallbackView extends View {
        private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final String reason;

        FallbackView(Context c, String reason) {
            super(c);
            this.reason = reason == null ? "unknown" : reason;
            setBackgroundColor(Color.BLACK);
        }

        @Override
        protected void onDraw(Canvas c) {
            float cx = getWidth() / 2f, cy = getHeight() / 2f, r = Math.min(cx, cy) * 0.7f;
            p.setStyle(Paint.Style.STROKE);
            float[] radii = {1f, 0.86f, 0.66f, 0.44f};
            int[] alpha = {120, 90, 150, 70};
            for (int i = 0; i < radii.length; i++) {
                p.setStrokeWidth(r * (i == 2 ? 0.06f : 0.02f));
                p.setColor(Color.argb(alpha[i], 150, 140, 220));
                c.drawCircle(cx, cy, r * radii[i], p);
            }
            p.setStyle(Paint.Style.FILL);
            p.setColor(Color.argb(200, 150, 110, 255));
            android.graphics.Path gem = new android.graphics.Path();
            float g = r * 0.16f;
            gem.moveTo(cx, cy - g); gem.lineTo(cx + g * 0.7f, cy); gem.lineTo(cx, cy + g); gem.lineTo(cx - g * 0.7f, cy); gem.close();
            c.drawPath(gem, p);
            p.setColor(0xFF8A8CA8);
            p.setTextSize(getResources().getDisplayMetrics().density * 12f);
            p.setTextAlign(Paint.Align.CENTER);
            c.drawText("靜態後備畫面（GL 不可用）", cx, cy + r + p.getTextSize() * 2f, p);
            String msg = reason.length() > 80 ? reason.substring(0, 80) + "…" : reason;
            c.drawText(msg, cx, cy + r + p.getTextSize() * 3.6f, p);
        }
    }
}
