package com.waydefu.adshield;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.ComposeShader;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PorterDuff;
import android.graphics.RadialGradient;
import android.graphics.RectF;
import android.graphics.Shader;
import android.os.Build;
import android.view.View;

/**
 * Static (no animation) hero graphic built as lit volumes under one fixed top-left light:
 * a recessed well, a tubular status ring with bloom, and a smoked-glass hex gem that casts a
 * shadow into the well. State is readable from shape alone:
 * closed ring + shield = active, alternating segments + bars = paused, open gap + power = off/error.
 * Shaders are rebuilt only when state or size changes; nothing redraws continuously.
 */
public final class CoreStaticView extends View {

    public enum State { OFF, ACTIVE, PAUSED, ERROR }

    private static final int TICKS = 72;
    private static final int SEGMENTS = 12;
    private static final float INV_SQRT2 = 0.70710677f;
    /** Gem table (flat top face) radius as a fraction of the gem radius; the rest is bevel. */
    private static final float TABLE = 0.68f;

    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF oval = new RectF();
    private final Path hex = new Path();
    private final Path glyph = new Path();
    /** One 180th of the side, so every stroke scales with the view. */
    private float d;
    private State state = State.OFF;

    private Shader glow, well, wellShade, wellLight, innerGlow, ringLit, ringIdle, gemBody, spec, gemEdge;
    private int shaderKey;

    public CoreStaticView(Context context) {
        super(context);
        setClickable(true);
        setFocusable(true);
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_YES);
        // API 26-27 HWUI drops a ComposeShader of two gradients (paint colour shows instead: a black
        // ring) and ignores shadow layers on shapes; software draws both. Static view, so the cost is small.
        if (Build.VERSION.SDK_INT < 28) setLayerType(LAYER_TYPE_SOFTWARE, null);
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
        int side = Math.round(180f * getResources().getDisplayMetrics().density);
        setMeasuredDimension(resolveSize(side, w), resolveSize(side, h));
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldW, int oldH) { d = w / 180f; }

    /** -1..1: how squarely a surface facing {@code deg} (screen coords) faces the top-left light. */
    private static float facing(double deg) {
        double a = Math.toRadians(deg);
        return (float) (-(Math.cos(a) + Math.sin(a))) * INV_SQRT2;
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

    /** Light-across-width profile of a round tube (dark rims, hot core), a multiplier on the ring colour. */
    private static Shader tube(float rr, float sw) {
        float ro = rr + sw / 2f;
        return new RadialGradient(0f, 0f, ro,
                new int[]{0xFF262626, 0xFF262626, 0xFF9A9A9A, 0xFFFFFFFF, 0xFFC8C8C8, 0xFF6A6A6A, 0xFF1E1E1E},
                new float[]{0f, (rr - sw / 2f) / ro, (rr - sw * 0.3f) / ro, (rr - sw * 0.05f) / ro,
                        (rr + sw * 0.15f) / ro, (rr + sw * 0.36f) / ro, 1f},
                Shader.TileMode.CLAMP);
    }

    /** A soft band along the inside of the well wall, kept only where {@code side} is opaque. */
    private static Shader wallBand(float wr, int color, Shader side) {
        return new ComposeShader(new RadialGradient(0f, 0f, wr, new int[]{color & 0xFFFFFF, color & 0xFFFFFF, color},
                new float[]{0f, 0.72f, 1f}, Shader.TileMode.CLAMP), side, PorterDuff.Mode.DST_IN);
    }

    private void buildShaders(float w, float r, float rr, float sw, float wr, float hr, int tone) {
        int key = (tone * 31 + (int) w) * 31 + state.ordinal();
        if (key == shaderKey && gemBody != null) return;
        shaderKey = key;
        int body = tone != 0 && state != State.ERROR ? tone : UiPalette.GEM_NEUTRAL;

        if (tone != 0) {
            glow = new RadialGradient(0f, 0f, w / 2f,
                    new int[]{alpha(tone, UiPalette.CORE_GLOW_ALPHA), alpha(tone, 0)}, null, Shader.TileMode.CLAMP);
            innerGlow = new RadialGradient(0f, 0f, wr,
                    new int[]{alpha(tone, 0x52), alpha(tone, 0x1A), alpha(tone, 0)},
                    new float[]{0f, 0.6f, 1f}, Shader.TileMode.CLAMP);
            ringLit = new ComposeShader(tube(rr, sw), new LinearGradient(-rr, -rr, rr, rr,
                    new int[]{UiPalette.mix(tone, 0xFFFFFFFF, 0.5f), tone, UiPalette.mix(tone, UiPalette.BG, UiPalette.SHADE)},
                    new float[]{0f, 0.4f, 1f}, Shader.TileMode.CLAMP), PorterDuff.Mode.MULTIPLY);
        }
        ringIdle = new ComposeShader(tube(rr, sw), new LinearGradient(-rr, -rr, rr, rr,
                new int[]{UiPalette.mix(UiPalette.IDLE, 0xFFFFFFFF, 0.35f), UiPalette.IDLE, UiPalette.IDLE},
                new float[]{0f, 0.4f, 1f}, Shader.TileMode.CLAMP), PorterDuff.Mode.MULTIPLY);
        // concave well: its wall is in shadow under the light and lit on the far side
        well = new LinearGradient(-wr, -wr, wr, wr, new int[]{0xFF000000, 0xFF08080C, 0xFF2C2C38},
                new float[]{0f, 0.45f, 1f}, Shader.TileMode.CLAMP);
        wellShade = wallBand(wr, 0xCC000000, new LinearGradient(-wr, -wr, wr, wr,
                new int[]{0xFF000000, 0x00000000}, new float[]{0f, 0.55f}, Shader.TileMode.CLAMP));
        wellLight = wallBand(wr, 0x4DFFFFFF, new LinearGradient(-wr, -wr, wr, wr,
                new int[]{0x00000000, 0x00000000, 0xFF000000}, new float[]{0f, 0.45f, 1f}, Shader.TileMode.CLAMP));
        // cut gem: flat table of smoked glass inside six bevels, a soft specular spot toward the light
        float ti = TABLE * hr;
        gemBody = new RadialGradient(-0.3f * ti, -0.4f * ti, 1.7f * ti,
                new int[]{UiPalette.mix(body, UiPalette.BG, 0.32f), UiPalette.mix(body, UiPalette.BG, 0.6f),
                        UiPalette.mix(body, UiPalette.BG, 0.84f)},
                new float[]{0f, 0.5f, 1f}, Shader.TileMode.CLAMP);
        spec = new RadialGradient(-0.42f * hr, -0.55f * hr, 0.62f * hr, 0x73FFFFFF, 0x00FFFFFF, Shader.TileMode.CLAMP);
        int edge = tone != 0 && state != State.ERROR ? UiPalette.mix(tone, 0xFFFFFFFF, 0.6f) : UiPalette.SILVER;
        gemEdge = new LinearGradient(-hr, -hr, hr, hr,
                new int[]{edge, alpha(edge, 0x59), alpha(edge, 0)},
                new float[]{0f, 0.45f, 0.8f}, Shader.TileMode.CLAMP);
    }

    @Override
    protected void onDraw(Canvas canvas) {
        float w = getWidth();
        float r = w / 2f - 4f * d;
        float rr = 0.78f * r;
        float sw = 9f * d;
        float wr = rr - sw / 2f - 3f * d;
        float hr = 0.42f * r;
        boolean off = state == State.OFF || state == State.ERROR;
        int tone = tone();
        buildShaders(w, r, rr, sw, wr, hr, tone);

        canvas.save();
        canvas.translate(w / 2f, getHeight() / 2f);

        // 0. light the core throws onto its surroundings; none when off so "off" reads as dark
        paint.setStyle(Paint.Style.FILL);
        if (tone != 0) {
            paint.setShader(glow);
            canvas.drawCircle(0f, 0f, w / 2f, paint);
        }

        // 1. tick ring, each tick as bright as it faces the light
        paint.setShader(null);
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeCap(Paint.Cap.BUTT);
        paint.setStrokeWidth(1.5f * d);
        int tickBase = off ? UiPalette.IDLE : UiPalette.SILVER;
        for (int i = 0; i < TICKS; i++) {
            double deg = i * 360.0 / TICKS;
            float len = (i % 6 == 0 ? 10f : 6f) * d;
            float c = (float) Math.cos(Math.toRadians(deg));
            float s = (float) Math.sin(Math.toRadians(deg));
            paint.setColor(UiPalette.mix(UiPalette.BG, tickBase, 0.22f + 0.78f * Math.max(0f, facing(deg))));
            canvas.drawLine(c * (r - len), s * (r - len), c * r, s * r, paint);
        }

        // 2. recessed well, lit from inside by the gem; soft wall bands rather than a lip stroke
        paint.setStyle(Paint.Style.FILL);
        paint.setColor(0xFF000000);
        paint.setShader(well);
        canvas.drawCircle(0f, 0f, wr, paint);
        if (tone != 0) {
            paint.setShader(innerGlow);
            canvas.drawCircle(0f, 0f, wr, paint);
        }
        paint.setShader(wellShade);
        canvas.drawCircle(0f, 0f, wr, paint);
        paint.setShader(wellLight);
        canvas.drawCircle(0f, 0f, wr, paint);
        paint.setStyle(Paint.Style.STROKE);

        // 3. tubular segmented ring; segment i spans [i*30+3, i*30+27] deg from the top (-90).
        // butt caps: round caps would close the 6-degree gaps between segments
        oval.set(-rr, -rr, rr, rr);
        paint.setStrokeWidth(sw);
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
            paint.setShader(lit ? ringLit : ringIdle);
            if (lit) paint.setShadowLayer(10f * d, 0f, 0f, alpha(tone, 0xCC)); // bloom
            canvas.drawArc(oval, -90f + i * 30f + 3f, 24f, false, paint);
            paint.clearShadowLayer();
        }

        // 4. gem: shadow cast down-right into the well, bevels shaded by how they face the light,
        // smoked-glass table, specular spot, rim light
        hexPath(hr);
        paint.setShader(null);
        paint.setStyle(Paint.Style.FILL);
        paint.setColor(0xFF000000);
        paint.setShadowLayer(12f * d, 5f * d, 9f * d, 0xF2000000);
        canvas.drawPath(hex, paint);
        paint.clearShadowLayer();
        int body = tone != 0 && state != State.ERROR ? tone : UiPalette.GEM_NEUTRAL;
        float lift = off ? 0.3f : 0.5f; // an off gem catches less light so it still reads as off
        float ti = TABLE * hr;
        for (int i = 0; i < 6; i++) {
            int j = (i + 1) % 6;
            float f = facing(-60 + 60 * i); // bevel i lies between vertices i and i+1
            paint.setColor(f > 0 ? UiPalette.mix(body, 0xFFFFFFFF, lift * f) : UiPalette.mix(body, UiPalette.BG, 0.3f - 0.5f * f));
            glyph.reset();
            glyph.moveTo(vx(hr, i), vy(hr, i));
            glyph.lineTo(vx(hr, j), vy(hr, j));
            glyph.lineTo(vx(ti, j), vy(ti, j));
            glyph.lineTo(vx(ti, i), vy(ti, i));
            glyph.close();
            canvas.drawPath(glyph, paint);
        }
        paint.setColor(0xFF000000); // shader draws take their alpha from the paint colour
        paint.setShader(gemBody);
        glyph.reset();
        for (int i = 0; i < 6; i++) {
            if (i == 0) glyph.moveTo(vx(ti, i), vy(ti, i)); else glyph.lineTo(vx(ti, i), vy(ti, i));
        }
        glyph.close();
        canvas.drawPath(glyph, paint);
        canvas.save();
        canvas.clipPath(hex);
        paint.setShader(spec);
        canvas.drawCircle(-0.42f * hr, -0.55f * hr, 0.62f * hr, paint);
        canvas.restore();
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(1.25f * d);
        paint.setStrokeJoin(Paint.Join.ROUND);
        paint.setShader(gemEdge);
        canvas.drawPath(hex, paint);
        paint.setShader(null);

        // 5. symbol, glowing in the state colour
        paint.setColor(UiPalette.TEXT_PRIMARY);
        paint.setStrokeWidth(2.5f * d);
        paint.setStrokeCap(Paint.Cap.ROUND);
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
