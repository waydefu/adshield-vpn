package com.waydefu.adshield;

import android.graphics.Typeface;
import android.os.Build;

/**
 * Type weights from the system font (MiSans / Roboto are variable on current Android), so no font
 * files ship in the APK. API 26-27 fall back to the named legacy families.
 */
final class UiType {
    private UiType() {}

    static final Typeface LIGHT = weight(300, "sans-serif-light");
    static final Typeface REGULAR = weight(400, "sans-serif");
    static final Typeface MEDIUM = weight(500, "sans-serif-medium");
    static final Typeface SEMIBOLD = weight(600, "sans-serif-medium");

    private static Typeface weight(int w, String legacyFamily) {
        return Build.VERSION.SDK_INT >= 28
                ? Typeface.create(Typeface.DEFAULT, w, false)
                : Typeface.create(legacyFamily, Typeface.NORMAL);
    }
}
