package com.waydefu.adshield;

import android.app.Activity;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.Arrays;
import java.util.Locale;

/** Stand-alone review app for the 3D core. Buttons stand in for VPN service events; there is no VPN here. */
public final class Core3dProtoActivity extends Activity {
    private static final int WINDOW = 480;

    private final Handler main = new Handler(Looper.getMainLooper());
    private final float[] interval = new float[WINDOW];
    private Core3dView core;
    private CoreStaticView still;
    private TextView stats;
    private Core3dMotion.State state = Core3dMotion.State.OFF;
    private boolean large;
    // GL thread only
    private long lastFrame, published;
    private int count, frames;

    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setGravity(Gravity.CENTER_HORIZONTAL);
        root.setBackgroundColor(UiPalette.BG);
        root.setPadding(dp(12), dp(40), dp(12), dp(24));

        stats = new TextView(this);
        stats.setTextColor(UiPalette.TEXT_MUTED);
        stats.setTextSize(12f);
        stats.setMinLines(4);
        root.addView(stats, new LinearLayout.LayoutParams(-1, -2));

        FrameLayout stage = new FrameLayout(this);
        root.addView(stage, new LinearLayout.LayoutParams(-1, 0, 1f));
        core = new Core3dView(this, shader()) {
            @Override
            void onFrame(long now, long cpu, boolean moving) { record(now, cpu, moving); }

            @Override
            void onFallback(String reason) { stats.setText("已改用靜態核心：" + reason); }
        };
        core.setOnClickListener(v -> toggle());
        stage.addView(core, square(180));
        still = new CoreStaticView(this);
        still.setVisibility(View.INVISIBLE);
        still.setOnClickListener(v -> toggle());
        stage.addView(still, square(180));

        LinearLayout row = row(root);
        button(row, "開啟／關閉", v -> toggle());
        button(row, "暫停／恢復", v -> {
            if (state == Core3dMotion.State.ACTIVE) go(Core3dMotion.State.PAUSED);
            else if (state == Core3dMotion.State.PAUSED) go(Core3dMotion.State.ACTIVE);
        });
        button(row, "錯誤", v -> go(Core3dMotion.State.ERROR));
        row = row(root);
        button(row, "卡在啟動中", v -> go(Core3dMotion.State.STARTING));
        button(row, "放大", v -> {
            large = !large;
            core.setLayoutParams(square(large ? 340 : 180));
        });
        button(row, "對照靜態版", v -> {
            boolean flat = still.getVisibility() != View.VISIBLE;
            still.setVisibility(flat ? View.VISIBLE : View.INVISIBLE);
            core.setVisibility(flat ? View.INVISIBLE : View.VISIBLE);
        });
        setContentView(root);
    }

    private void toggle() {
        if (state == Core3dMotion.State.OFF || state == Core3dMotion.State.ERROR) {
            go(Core3dMotion.State.STARTING);
            main.postDelayed(() -> go(Core3dMotion.State.ACTIVE), 700); // pretend system confirmation
        } else {
            go(Core3dMotion.State.OFF);
        }
    }

    private void go(Core3dMotion.State s) {
        main.removeCallbacksAndMessages(null);
        state = s;
        core.setState(s);
        still.setState(s == Core3dMotion.State.STARTING ? CoreStaticView.State.OFF : CoreStaticView.State.valueOf(s.name()));
    }

    /** GL thread. */
    private void record(long now, long cpu, boolean moving) {
        frames++;
        if (lastFrame != 0) interval[count++ % WINDOW] = (now - lastFrame) / 1e6f;
        lastFrame = moving ? now : 0;
        if (moving && now - published < 250_000_000L) return;
        published = now;
        int n = Math.min(count, WINDOW);
        float[] s = Arrays.copyOf(interval, n);
        Arrays.sort(s);
        String text = n == 0 ? "點核心開始" : String.format(Locale.ROOT,
                "幀間隔 P50 %.1f｜P95 %.1f｜P99 %.1f ms（最近 %d 幀）\n本幀送出 %.2f ms｜累計 %d 幀\n%s",
                s[n / 2], s[(int) (n * 0.95f)], s[(int) (n * 0.99f)], n, cpu / 1e6f, frames,
                moving ? "動畫中" : "已停止渲染");
        runOnUiThread(() -> stats.setText(text));
    }

    private String shader() {
        try (InputStream in = getAssets().open("core3d.frag")) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            for (int n; (n = in.read(buffer)) > 0; ) out.write(buffer, 0, n);
            return out.toString("UTF-8");
        } catch (IOException e) {
            return ""; // compiles to nothing, which exercises the fallback
        }
    }

    private LinearLayout row(LinearLayout root) {
        LinearLayout row = new LinearLayout(this);
        root.addView(row, new LinearLayout.LayoutParams(-1, -2));
        return row;
    }

    private void button(LinearLayout row, String label, View.OnClickListener action) {
        Button b = new Button(this);
        b.setText(label);
        b.setAllCaps(false);
        b.setOnClickListener(action);
        row.addView(b, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
    }

    private FrameLayout.LayoutParams square(int side) { return new FrameLayout.LayoutParams(dp(side), dp(side), Gravity.CENTER); }

    private int dp(int v) { return Math.round(v * getResources().getDisplayMetrics().density); }
}
