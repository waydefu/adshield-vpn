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

        check(LogRenderGate.shouldDefer(true, 100, 0), "touching defers");
        check(LogRenderGate.shouldDefer(false, 99, 100), "freeze window defers");
        check(!LogRenderGate.shouldDefer(false, 100, 100), "after freeze renders");
        System.out.println("UiPaletteTest OK");
    }
}
