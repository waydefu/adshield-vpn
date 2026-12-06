package com.waydefu.adshield;

import android.content.Context;
import android.graphics.Typeface;
import android.os.Build;

/**
 * Type weights from the system font (MiSans / Roboto are variable on current Android); API 26-27
 * fall back to the named legacy families. Only two small Manrope subsets ship, for numerals and
 * the wordmark (see docs/third_party). Characters outside a subset fall back to the system font.
 */
final class UiType {
    private UiType() {}

    static final Typeface LIGHT = weight(300, "sans-serif-light");
    static final Typeface REGULAR = weight(400, "sans-serif");
    static final Typeface MEDIUM = weight(500, "sans-serif-medium");
    static final Typeface SEMIBOLD = weight(600, "sans-serif-medium");

    private static Typeface display, wordmark;

    /** Manrope Light (bundled, Latin + digits only) for display numerals; system light if it fails. */
    static Typeface display(Context c) {
        if (display == null) display = load(c, R.font.manrope_light, LIGHT);
        return display;
    }

    /** Manrope SemiBold subset to the "AdShield" wordmark only. */
    static Typeface wordmark(Context c) {
        if (wordmark == null) wordmark = load(c, R.font.manrope_semibold, SEMIBOLD);
        return wordmark;
    }

    private static Typeface load(Context c, int res, Typeface fallback) {
        try {
            Typeface t = c.getResources().getFont(res);
            return t != null ? t : fallback;
        } catch (RuntimeException e) {
            return fallback;
        }
    }

    private static Typeface weight(int w, String legacyFamily) {
        return Build.VERSION.SDK_INT >= 28
                ? Typeface.create(Typeface.DEFAULT, w, false)
                : Typeface.create(legacyFamily, Typeface.NORMAL);
    }
}
