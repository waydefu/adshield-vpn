package com.waydefu.adshield;

/** Decides whether the live log list rebuild must wait (user is touching or just let go). */
public final class LogRenderGate {
    private LogRenderGate() {}

    static boolean shouldDefer(boolean touching, long now, long freezeUntil) {
        return touching || now < freezeUntil;
    }
}
