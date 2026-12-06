package com.waydefu.adshield;

/** AMOLED colour tokens (ARGB). Pure Java so JVM tests can check contrast. */
public final class UiPalette {
    private UiPalette() {}

    public static final int BG = 0xFF000000;
    public static final int SURFACE = 0xFF0E0E14;
    public static final int SURFACE_2 = 0xFF17171F;
    public static final int HAIRLINE = 0xFF26262F;
    public static final int TEXT_PRIMARY = 0xFFF4F4F7;
    public static final int TEXT_SECONDARY = 0xFFA6A6B4;
    public static final int TEXT_MUTED = 0xFF9898A8;
    public static final int BRAND = 0xFFA78BFA;
    public static final int BRAND_DIM = 0x33A78BFA;
    public static final int SILVER = 0xFFC9CDD6;
    public static final int PROTECTED = 0xFF34D399;
    public static final int PROTECTED_BG = 0xFF0B2A20;
    public static final int PAUSED = 0xFFFBBF24;
    public static final int PAUSED_BG = 0xFF2B2310;
    public static final int BLOCKED = 0xFFFB7185;
    public static final int BLOCKED_BG = 0xFF2B1219;
    public static final int ALLOWED = 0xFF7C7C8A;
    // BRAND violet is last so the first (largest) slice never matches the selected-legend outline
    public static final int[] CATEGORICAL = {
            0xFF38BDF8, 0xFFF472B6, 0xFFCBD5E1, 0xFF818CF8, 0xFFE879F9, 0xFFA78BFA};
    /** Inactive core strokes: dim but still >= 3:1 on BG (WCAG 1.4.11). */
    public static final int IDLE = 0xFF6B6B78;
    public static final int CATEGORICAL_OTHER = 0xFF787886;

    // Static "soft glass": a pre-blurred light behind translucent panels; no runtime blur (#26).
    public static final int GLOW_AMBIENT = 0x1FA78BFA;
    public static final int GLOW_AMBIENT_2 = 0x1438BDF8;
    public static final int GLASS_TOP = 0x10FFFFFF;
    public static final int GLASS_BOTTOM = 0x05FFFFFF;
    public static final int GLASS_EDGE = 0x1AFFFFFF;
    public static final int GLASS_SHEEN = 0x52FFFFFF;
    /** Centre alpha of the core's status-colour glow. */
    public static final int CORE_GLOW_ALPHA = 0x50;
    /** Core gem body when there is no status tone (off / error). */
    public static final int GEM_NEUTRAL = 0xFF5C5C6A;
    /** How far a lit core segment falls toward BG on its shadow side (0..1). */
    public static final float SHADE = 0.4f;

    /** Opaque linear blend a -> b by t (0..1). */
    public static int mix(int a, int b, float t) {
        int r = Math.round(((a >> 16) & 0xFF) + (((b >> 16) & 0xFF) - ((a >> 16) & 0xFF)) * t);
        int g = Math.round(((a >> 8) & 0xFF) + (((b >> 8) & 0xFF) - ((a >> 8) & 0xFF)) * t);
        int bl = Math.round((a & 0xFF) + ((b & 0xFF) - (a & 0xFF)) * t);
        return 0xFF000000 | (r << 16) | (g << 8) | bl;
    }

    private static double lin(int c8) {
        double c = c8 / 255.0;
        return c <= 0.03928 ? c / 12.92 : Math.pow((c + 0.055) / 1.055, 2.4);
    }

    private static double luminance(int argb) {
        return 0.2126 * lin((argb >> 16) & 0xFF) + 0.7152 * lin((argb >> 8) & 0xFF) + 0.0722 * lin(argb & 0xFF);
    }

    /** WCAG 2.x contrast ratio, 1..21. */
    public static double contrast(int a, int b) {
        double la = luminance(a);
        double lb = luminance(b);
        return (Math.max(la, lb) + 0.05) / (Math.min(la, lb) + 0.05);
    }
}
