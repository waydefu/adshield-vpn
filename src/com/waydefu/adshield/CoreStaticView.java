package com.waydefu.adshield;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RadialGradient;
import android.graphics.RectF;
import android.graphics.Shader;
import android.view.View;

/**
 * Static (no animation) hero graphic, lit by one fixed light from the top-left.
 * State is readable from shape alone:
 * closed ring + shield = active, alternating segments + bars = paused, open gap + power = off/error.
 * Shaders are rebuilt only when state or size changes; nothing redraws continuously.
 */
public final class CoreStaticView extends View {

    public enum State { OFF, ACTIVE, PAUSED, ERROR }

    private static final int TICKS = 72;
    private static final int SEGMENTS = 12;
    private static final float INV_SQRT2 = 0.70710677f;

    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF oval = new RectF();
    private final Path hex = new Path();
    private final Path glyph = new Path();
    private final float d;
    private State state = State.OFF;

    private Shader glow, innerGlow, segLit, hexEdge;
    private int shaderKey;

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

    /** 0..1: how much a surface facing angle {@code deg} (screen coords) faces the top-left light. */
    private static float lit(double deg) {
        double a = Math.toRadians(deg);
        return Math.max(0f, (float) (-(Math.cos(a) + Math.sin(a))) * INV_SQRT2);
    }

    private static int alpha(int color, int a) {
        return (a << 24) | (color & 0xFFFFFF);
    }

    private static float vx(float r, int i) { return (float) (r * Math.cos(Math.toRadians(-90 + 60 * i))); }
    private static float vy(float r, int i) { return (float) (r * Math.sin(Math.toRadians(-90 + 60 * i))); }

    private void hexPath(float r) {
        hex.reset();
        for (int i = 0; i < 6; i++) {
            if (i == 0) hex.moveTo(vx(r, i), vy(r, i)); else hex.lineTo(vx(r, i), vy(r, i));
        }
        hex.close();
    }

    private int tone() {
        switch (state) {
            case ACTIVE: return UiPalette.PROTECTED;
            case PAUSED: return UiPalette.PAUSED;
            case ERROR: return UiPalette.BLOCKED;
            default: return 0;
        }
    }

    private void buildShaders(float w, float r, float hr, int tone) {
        int key = (tone * 31 + (int) w) * 31 + state.ordinal();
        if (key == shaderKey && hexEdge != null) return;
        shaderKey = key;
        boolean off = state == State.OFF || state == State.ERROR;
        if (tone != 0) {
            glow = new RadialGradient(0f, 0f, w / 2f,
                    new int[]{alpha(tone, UiPalette.CORE_GLOW_ALPHA), alpha(tone, 0)}, null, Shader.TileMode.CLAMP);
            innerGlow = new RadialGradient(0f, 0f, hr,
                    new int[]{alpha(tone, 0x38), alpha(tone, 0)}, null, Shader.TileMode.CLAMP);
            // lit edge of the ring toward the light, deeper tone away from it
            segLit = new LinearGradient(-r, -r, r, r,
                    new int[]{UiPalette.mix(tone, 0xFFFFFFFF, 0.35f), tone, UiPalette.mix(tone, UiPalette.BG, UiPalette.SHADE)},
                    new float[]{0f, 0.45f, 1f}, Shader.TileMode.CLAMP);
        }
        int base = off ? UiPalette.IDLE : UiPalette.SILVER;
        hexEdge = new LinearGradient(-hr, -hr, hr, hr,
                new int[]{UiPalette.mix(base, 0xFFFFFFFF, 0.45f), base, UiPalette.mix(base, UiPalette.BG, 0.45f)},
                new float[]{0f, 0.5f, 1f}, Shader.TileMode.CLAMP);
    }

    @Override
    protected void onDraw(Canvas canvas) {
        float w = getWidth();
        float r = w / 2f - 4f * d;
        float rr = 0.78f * r;
        float hr = 0.42f * r;
        boolean off = state == State.OFF || state == State.ERROR;
        int tone = tone();
        buildShaders(w, r, hr, tone);

        canvas.save();
        canvas.translate(w / 2f, getHeight() / 2f);

        // 0. soft status glow; none when off so "off" reads as dark
        paint.setStyle(Paint.Style.FILL);
        if (tone != 0) {
            paint.setShader(glow);
            canvas.drawCircle(0f, 0f, w / 2f, paint);
            paint.setShader(null);
        }

        // 1. tick ring, shaded by how much each tick faces the light
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeCap(Paint.Cap.BUTT);
        paint.setStrokeWidth(1.5f * d);
        int tickBase = off ? UiPalette.IDLE : UiPalette.SILVER;
        for (int i = 0; i < TICKS; i++) {
            double deg = i * 360.0 / TICKS;
            float len = (i % 6 == 0 ? 10f : 6f) * d;
            float c = (float) Math.cos(Math.toRadians(deg));
            float s = (float) Math.sin(Math.toRadians(deg));
            paint.setColor(UiPalette.mix(UiPalette.BG, tickBase, 0.4f + 0.6f * lit(deg)));
            canvas.drawLine(c * (r - len), s * (r - len), c * r, s * r, paint);
        }

        // 2. segmented ring; segment i spans [i*30+3, i*30+27] deg from the top (-90).
        // butt caps: round 6dp caps would close the 6-degree gaps between segments
        oval.set(-rr, -rr, rr, rr);
        paint.setStrokeWidth(6f * d);
        for (int i = 0; i < SEGMENTS; i++) {
            boolean lit;
            switch (state) {
                case ACTIVE: lit = true; break;
                case PAUSED: lit = i % 2 == 0; break;
                default:
                    // segments 0 and 11 sit either side of the top: always the open gap when off
                    if (i == 0 || i == SEGMENTS - 1) continue;
                    lit = state == State.ERROR && (i == 1 || i == SEGMENTS - 2);
            }
            if (lit) {
                paint.setShader(segLit);
                paint.setColor(0xFF000000);
                paint.setShadowLayer(7f * d, 0f, 0f, alpha(tone, 0x99)); // neon bloom (API 28+ on HW)
            } else {
                paint.setColor(UiPalette.IDLE);
            }
            canvas.drawArc(oval, -90f + i * 30f + 3f, 24f, false, paint);
            paint.setShader(null);
            paint.clearShadowLayer();
        }

        // 2b. specular rim: a thin reflection just outside the ring, facing the light
        oval.set(-rr - 5f * d, -rr - 5f * d, rr + 5f * d, rr + 5f * d);
        paint.setStrokeWidth(1f * d);
        paint.setStrokeCap(Paint.Cap.ROUND);
        paint.setColor(alpha(0xFFFFFF, off ? 0x26 : 0x59));
        canvas.drawArc(oval, -172f, 70f, false, paint);

        // 3. faceted crystal: six facets, each shaded by its normal against the light
        if (tone != 0) {
            paint.setStyle(Paint.Style.FILL);
            paint.setShader(innerGlow);
            canvas.drawCircle(0f, 0f, hr, paint);
            paint.setShader(null);
        }
        paint.setStyle(Paint.Style.FILL);
        int facetTint = tone != 0 ? UiPalette.mix(tone, 0xFFFFFFFF, 0.5f) : 0xFFFFFFFF;
        for (int i = 0; i < 6; i++) {
            float b = lit(-90 + 60 * i + 30);
            int a = Math.round(255 * (off ? 0.02f + 0.07f * b : 0.03f + 0.15f * b));
            paint.setColor(alpha(facetTint, a));
            glyph.reset();
            glyph.moveTo(0f, 0f);
            glyph.lineTo(vx(hr, i), vy(hr, i));
            glyph.lineTo(vx(hr, (i + 1) % 6), vy(hr, (i + 1) % 6));
            glyph.close();
            canvas.drawPath(glyph, paint);
        }
        // facet ridges
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(1f * d);
        paint.setColor(alpha(0xFFFFFF, off ? 0x0F : 0x1A));
        for (int i = 0; i < 6; i++) canvas.drawLine(0f, 0f, vx(hr, i), vy(hr, i), paint);
        // outline: metal edge lit top-left, falling into shadow bottom-right
        hexPath(hr);
        paint.setStrokeWidth(2f * d);
        paint.setStrokeJoin(Paint.Join.ROUND);
        paint.setShader(hexEdge);
        paint.setColor(0xFF000000);
        canvas.drawPath(hex, paint);
        paint.setShader(null);
        // specular highlight on the edge that faces the light (vertex 5 -> 0)
        paint.setColor(alpha(0xFFFFFF, off ? 0x80 : 0xE6));
        float inset = 0.94f;
        canvas.drawLine(vx(hr * inset, 5) * 0.92f + vx(hr * inset, 0) * 0.08f,
                vy(hr * inset, 5) * 0.92f + vy(hr * inset, 0) * 0.08f,
                vx(hr * inset, 5) * 0.25f + vx(hr * inset, 0) * 0.75f,
                vy(hr * inset, 5) * 0.25f + vy(hr * inset, 0) * 0.75f, paint);

        // 4. symbol, with a soft halo in the state colour
        paint.setColor(UiPalette.TEXT_PRIMARY);
        paint.setStrokeWidth(2.5f * d);
        if (tone != 0 && !off) paint.setShadowLayer(6f * d, 0f, 0f, alpha(tone, 0xB3));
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
        paint.clearShadowLayer();
        canvas.restore();
    }
}
