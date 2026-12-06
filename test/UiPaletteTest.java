package com.waydefu.adshield;

public final class UiPaletteTest {
    private static void check(boolean ok, String msg) {
        if (!ok) {
            System.err.println("FAIL: " + msg);
            System.exit(1);
        }
    }

    private static void min(int fg, int bg, double ratio, String name) {
        double c = UiPalette.contrast(fg, bg);
        check(c >= ratio, name + " contrast " + c + " < " + ratio);
    }

    /** Source-over composite of a translucent colour onto an opaque one. */
    private static int over(int fg, int bg) {
        double a = (fg >>> 24) / 255.0;
        int r = (int) Math.round(((fg >> 16) & 0xFF) * a + ((bg >> 16) & 0xFF) * (1 - a));
        int g = (int) Math.round(((fg >> 8) & 0xFF) * a + ((bg >> 8) & 0xFF) * (1 - a));
        int b = (int) Math.round((fg & 0xFF) * a + (bg & 0xFF) * (1 - a));
        return 0xFF000000 | (r << 16) | (g << 8) | b;
    }

    public static void main(String[] args) {
        int[] surfaces = {UiPalette.BG, UiPalette.SURFACE, UiPalette.SURFACE_2};
        int[] texts = {UiPalette.TEXT_PRIMARY, UiPalette.TEXT_SECONDARY, UiPalette.TEXT_MUTED};
        for (int t : texts) for (int s : surfaces) min(t, s, 4.5, "text " + Integer.toHexString(t) + " on " + Integer.toHexString(s));

        int[] bgs2 = {UiPalette.BG, UiPalette.SURFACE};
        int[] semantic = {UiPalette.BRAND, UiPalette.PROTECTED, UiPalette.PAUSED, UiPalette.BLOCKED};
        for (int c : semantic) for (int s : bgs2) min(c, s, 4.5, "semantic " + Integer.toHexString(c));
        for (int s : bgs2) {
            min(UiPalette.ALLOWED, s, 3.0, "ALLOWED");
            min(UiPalette.CATEGORICAL_OTHER, s, 3.0, "OTHER");
            for (int c : UiPalette.CATEGORICAL) min(c, s, 3.0, "categorical " + Integer.toHexString(c));
        }
        for (int c : UiPalette.CATEGORICAL) {
            check(c != UiPalette.PROTECTED && c != UiPalette.PAUSED && c != UiPalette.BLOCKED && c != UiPalette.ALLOWED,
                    "categorical collides with semantic colour");
        }
        min(UiPalette.BG, UiPalette.BRAND, 4.5, "BG text on BRAND");
        min(UiPalette.IDLE, UiPalette.BG, 3.0, "IDLE core strokes");

        // pairs the UI actually draws; *_DIM is translucent so composite it first
        min(UiPalette.PROTECTED, UiPalette.PROTECTED_BG, 4.5, "status pill protected");
        min(UiPalette.PAUSED, UiPalette.PAUSED_BG, 4.5, "status pill / DNS warning paused");
        min(UiPalette.BLOCKED, UiPalette.BLOCKED_BG, 4.5, "blocked badge");
        min(UiPalette.BRAND, over(UiPalette.BRAND_DIM, UiPalette.SURFACE), 4.5, "selected chip on SURFACE");
        min(UiPalette.BRAND, over(UiPalette.BRAND_DIM, UiPalette.BG), 4.5, "selected chip on BG");
        check(Math.abs(UiPalette.contrast(0xFF000000, 0xFFFFFFFF) - 21.0) < 1e-6, "contrast black/white == 21");

        // Soft glass: worst case = brightest glass stop over both ambient glows stacked at their peaks.
        int lit = over(UiPalette.GLOW_AMBIENT, over(UiPalette.GLOW_AMBIENT_2, UiPalette.BG));
        int glass = over(UiPalette.GLASS_TOP, lit);
        for (int t : texts) min(t, glass, 4.5, "text on glass " + Integer.toHexString(t));
        for (int c : semantic) min(c, glass, 4.5, "semantic on glass " + Integer.toHexString(c));
        min(UiPalette.ALLOWED, glass, 3.0, "ALLOWED on glass");
        min(UiPalette.CATEGORICAL_OTHER, glass, 3.0, "OTHER on glass");
        for (int c : UiPalette.CATEGORICAL) min(c, glass, 3.0, "categorical on glass " + Integer.toHexString(c));
        min(UiPalette.TEXT_PRIMARY, over(UiPalette.BRAND_DIM, glass), 4.5, "selected chip / filter banner on glass");
        min(UiPalette.BRAND, over(UiPalette.BRAND_DIM, glass), 3.0, "nav icon on selection pill");
        min(UiPalette.BRAND, over(UiPalette.GLASS_TOP, UiPalette.BG), 4.5, "selected nav label on tab bar");
        min(UiPalette.TEXT_SECONDARY, over(UiPalette.GLASS_TOP, UiPalette.BG), 4.5, "nav label on tab bar");

        // Core glow: glyph on the tinted hex over the glow peak; segments where the glow has faded to ~30%.
        int a = UiPalette.CORE_GLOW_ALPHA << 24;
        int[] tones = {UiPalette.PROTECTED, UiPalette.PAUSED, UiPalette.BLOCKED};
        for (int tone : tones) {
            int peak = over(a | (tone & 0xFFFFFF), UiPalette.BG);
            min(UiPalette.TEXT_PRIMARY, over(0x1F000000 | (UiPalette.PROTECTED & 0xFFFFFF), peak), 4.5, "glyph on hex " + Integer.toHexString(tone));
            min(UiPalette.PROTECTED, over(0x1F000000 | (UiPalette.PROTECTED & 0xFFFFFF), peak), 3.0, "check on hex");
            int seg = over(((int) Math.ceil(UiPalette.CORE_GLOW_ALPHA * 0.3) << 24) | (tone & 0xFFFFFF), UiPalette.BG);
            min(UiPalette.IDLE, seg, 3.0, "idle segment over glow " + Integer.toHexString(tone));
            min(tone, seg, 3.0, "lit segment over glow " + Integer.toHexString(tone));
        }

        check(LogRenderGate.shouldDefer(true, 100, 0), "touching defers");
        check(LogRenderGate.shouldDefer(false, 99, 100), "freeze window defers");
        check(!LogRenderGate.shouldDefer(false, 100, 100), "after freeze renders");
        // Lit core segments still read on BG at their shadow end.
        for (int tone : tones) min(UiPalette.mix(tone, UiPalette.BG, UiPalette.SHADE), UiPalette.BG, 3.0, "shaded segment " + Integer.toHexString(tone));
        // Glyph on the brightest part of the smoked-glass gem; check mark on its mid tone.
        int[] bodies = {UiPalette.PROTECTED, UiPalette.PAUSED, UiPalette.GEM_NEUTRAL};
        for (int b : bodies) min(UiPalette.TEXT_PRIMARY, UiPalette.mix(b, UiPalette.BG, 0.3f), 3.0, "glyph on gem " + Integer.toHexString(b));
        min(UiPalette.PROTECTED, UiPalette.mix(UiPalette.PROTECTED, UiPalette.BG, 0.5f), 3.0, "check on gem");
        check(UiPalette.mix(0xFF000000, 0xFFFFFFFF, 0.5f) == 0xFF808080, "mix midpoint");
        check(UiPalette.mix(UiPalette.BLOCKED, UiPalette.BG, 0f) == UiPalette.BLOCKED, "mix t=0");
        System.out.println("UiPaletteTest OK");
    }
}
