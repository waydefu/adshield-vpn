package com.waydefu.adshield;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.view.View;

/**
 * Static (no animation) hero graphic. State is readable from shape alone:
 * closed ring = active, alternating segments = paused, open gap = off/error.
 */
public final class CoreStaticView extends View {

    public enum State { OFF, ACTIVE, PAUSED, ERROR }

    private static final int TICKS = 72;
    private static final int SEGMENTS = 12;

    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF oval = new RectF();
    private final Path hex = new Path();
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

        // 1. tick ring
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeCap(Paint.Cap.BUTT);
        paint.setStrokeWidth(1.5f * d);
        paint.setColor(off ? ((UiPalette.SILVER & 0x00FFFFFF) | 0x66000000) : UiPalette.SILVER);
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
        paint.setStrokeCap(Paint.Cap.ROUND);
        for (int i = 0; i < SEGMENTS; i++) {
            int color;
            switch (state) {
                case ACTIVE: color = UiPalette.PROTECTED; break;
                case PAUSED: color = (i % 2 == 0) ? UiPalette.PAUSED : UiPalette.HAIRLINE; break;
                default:
                    // segments 0 and 11 sit either side of the top; 5 and 6 are bottom
                    if (i == 0 || i == SEGMENTS - 1) {
                        if (state == State.ERROR) { color = UiPalette.BLOCKED; break; }
                        continue; // gap at the top
                    }
                    color = UiPalette.HAIRLINE;
            }
            paint.setColor(color);
            canvas.drawArc(oval, -90f + i * 30f + 3f, 24f, false, paint);
        }
        paint.setStrokeCap(Paint.Cap.BUTT);

        // 3. crystal
        float hr = 0.42f * r;
        hexPath(hr);
        paint.setStrokeWidth(2f * d);
        if (state == State.ACTIVE) {
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(UiPalette.BRAND_DIM);
            canvas.drawPath(hex, paint);
        }
        paint.setStyle(Paint.Style.STROKE);
        paint.setColor(off ? ((UiPalette.SILVER & 0x00FFFFFF) | 0x99000000) : UiPalette.SILVER);
        canvas.drawPath(hex, paint);
        if (state == State.ACTIVE) {
            hexPath(hr * 0.55f);
            paint.setColor(UiPalette.BRAND);
            canvas.drawPath(hex, paint);
        }

        // 4. symbol
        paint.setColor(UiPalette.TEXT_PRIMARY);
        paint.setStrokeWidth(2.5f * d);
        paint.setStrokeCap(Paint.Cap.ROUND);
        if (off) {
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
