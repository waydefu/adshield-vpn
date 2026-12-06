package com.waydefu.adshield;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RadialGradient;
import android.graphics.RectF;
import android.graphics.Shader;
import android.view.View;

/**
 * Static (no animation) hero graphic. State is readable from shape alone:
 * closed ring + shield = active, alternating segments + bars = paused, open gap + power = off/error.
 */
public final class CoreStaticView extends View {

    public enum State { OFF, ACTIVE, PAUSED, ERROR }

    private static final int TICKS = 72;
    private static final int SEGMENTS = 12;

    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF oval = new RectF();
    private final Path hex = new Path();
    private final Path glyph = new Path();
    private Shader glow;
    private int glowKey;
    private final float d;
    private State state = State.OFF;

    public CoreStaticView(Context context) {
        super(context);
        d = getResources().getDisplayMetrics().density;
        setClickable(true);
        setFocusable(true);
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_YES);
        applyDescription();
    }

    public void setState(State s) {
        if (s == null || s == state) return;
        state = s;
        applyDescription();
        invalidate();
    }

    private void applyDescription() {
        switch (state) {
            case ACTIVE: setContentDescription("DNS 防護中，點兩下關閉"); break;
            case PAUSED: setContentDescription("DNS 防護暫停中，點兩下關閉"); break;
            case ERROR: setContentDescription("DNS 防護已關閉，發生錯誤，點兩下重試"); break;
            default: setContentDescription("DNS 防護已關閉，點兩下開啟"); break;
        }
    }

    @Override
    protected void onMeasure(int w, int h) {
        int side = Math.round(180f * d);
        setMeasuredDimension(side, side);
    }

    private void hexPath(float r) {
        hex.reset();
        for (int i = 0; i < 6; i++) {
            double a = Math.toRadians(-90 + 60 * i);
            float x = (float) (r * Math.cos(a));
            float y = (float) (r * Math.sin(a));
            if (i == 0) hex.moveTo(x, y); else hex.lineTo(x, y);
        }
        hex.close();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        float w = getWidth();
        float r = w / 2f - 4f * d;
        canvas.save();
        canvas.translate(w / 2f, getHeight() / 2f);
        boolean off = state == State.OFF || state == State.ERROR;

        // 0. soft status glow, static and cached; none when off so "off" reads as dark
        int tone = state == State.ACTIVE ? UiPalette.PROTECTED
                : state == State.PAUSED ? UiPalette.PAUSED
                : state == State.ERROR ? UiPalette.BLOCKED : 0;
        if (tone != 0) {
            int key = tone ^ (int) w;
            if (glow == null || glowKey != key) {
                glow = new RadialGradient(0f, 0f, w / 2f,
                        new int[]{(UiPalette.CORE_GLOW_ALPHA << 24) | (tone & 0xFFFFFF), tone & 0xFFFFFF},
                        null, Shader.TileMode.CLAMP);
                glowKey = key;
            }
            paint.setStyle(Paint.Style.FILL);
            paint.setShader(glow);
            canvas.drawCircle(0f, 0f, w / 2f, paint);
            paint.setShader(null);
        }

        // 1. tick ring
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeCap(Paint.Cap.BUTT);
        paint.setStrokeWidth(1.5f * d);
        paint.setColor(off ? UiPalette.IDLE : UiPalette.SILVER);
        for (int i = 0; i < TICKS; i++) {
            double a = Math.toRadians(i * 360.0 / TICKS);
            float len = (i % 6 == 0 ? 10f : 6f) * d;
            float c = (float) Math.cos(a);
            float s = (float) Math.sin(a);
            canvas.drawLine(c * (r - len), s * (r - len), c * r, s * r, paint);
        }

        // 2. segmented ring; segment i spans [i*30+3, i*30+27] deg from the top (-90)
        float rr = 0.78f * r;
        oval.set(-rr, -rr, rr, rr);
        paint.setStrokeWidth(6f * d);
        // butt caps: round 6dp caps would close the 6-degree gaps between segments
        for (int i = 0; i < SEGMENTS; i++) {
            int color;
            switch (state) {
                case ACTIVE: color = UiPalette.PROTECTED; break;
                case PAUSED: color = (i % 2 == 0) ? UiPalette.PAUSED : UiPalette.IDLE; break;
                default:
                    // segments 0 and 11 sit either side of the top: always the open gap when off
                    if (i == 0 || i == SEGMENTS - 1) continue;
                    color = (state == State.ERROR && (i == 1 || i == SEGMENTS - 2)) ? UiPalette.BLOCKED : UiPalette.IDLE;
            }
            paint.setColor(color);
            canvas.drawArc(oval, -90f + i * 30f + 3f, 24f, false, paint);
        }

        // 3. crystal
        float hr = 0.42f * r;
        hexPath(hr);
        paint.setStrokeWidth(2f * d);
        if (state == State.ACTIVE) {
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(0x1F000000 | (UiPalette.PROTECTED & 0xFFFFFF));
            canvas.drawPath(hex, paint);
        }
        paint.setStyle(Paint.Style.STROKE);
        paint.setColor(off ? UiPalette.IDLE : UiPalette.SILVER);
        canvas.drawPath(hex, paint);

        // 4. symbol
        paint.setColor(UiPalette.TEXT_PRIMARY);
        paint.setStrokeWidth(2.5f * d);
        paint.setStrokeCap(Paint.Cap.ROUND);
        paint.setStrokeJoin(Paint.Join.ROUND);
        if (state == State.ACTIVE) {
            float s = hr * 0.42f;
            glyph.reset();
            glyph.moveTo(0f, -1.12f * s);
            glyph.lineTo(s, -0.78f * s);
            glyph.lineTo(s, 0.05f * s);
            glyph.quadTo(0.95f * s, 0.78f * s, 0f, 1.18f * s);
            glyph.quadTo(-0.95f * s, 0.78f * s, -s, 0.05f * s);
            glyph.lineTo(-s, -0.78f * s);
            glyph.close();
            canvas.drawPath(glyph, paint);
            glyph.reset();
            glyph.moveTo(-0.42f * s, 0.02f * s);
            glyph.lineTo(-0.08f * s, 0.38f * s);
            glyph.lineTo(0.48f * s, -0.32f * s);
            paint.setColor(UiPalette.PROTECTED);
            canvas.drawPath(glyph, paint);
        } else if (off) {
            float pr = hr * 0.42f;
            oval.set(-pr, -pr, pr, pr);
            canvas.drawArc(oval, -60f, 300f, false, paint);
            canvas.drawLine(0f, -pr * 1.15f, 0f, -pr * 0.1f, paint);
        } else if (state == State.PAUSED) {
            float bx = hr * 0.22f;
            float bh = hr * 0.38f;
            canvas.drawLine(-bx, -bh, -bx, bh, paint);
            canvas.drawLine(bx, -bh, bx, bh, paint);
        }
        canvas.restore();
    }
}
