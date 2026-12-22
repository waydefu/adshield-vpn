package com.waydefu.adshield;

/**
 * Pose of the 3D core as a set of springs. Pure Java, one thread. A state change only moves spring
 * targets, so any interruption is continuous in position and speed, and a settled pose never drifts.
 * STARTING charges ten segments in neutral silver; only ACTIVE closes the ring and turns it green.
 */
final class Core3dMotion {
    enum State { OFF, STARTING, ACTIVE, PAUSED, ERROR }

    static final int LIT = 0, RISE = 12, LIFT = 24, SPIN = 25, GLOW = 26, POWER = 27, SHIELD = 28, BARS = 29,
            TONE = 30, PITCH = 33, YAW = 34, N = 35;
    private static final float H = 1f / 240f;
    /** A stalled frame may not advance the animation by more than this. */
    private static final float MAX_DT = 0.1f;
    private static final float REST_PITCH = 0.40f;

    final float[] x = new float[N];
    final float[] v = new float[N];
    private final float[] target = new float[N];
    private final float[] next = new float[N];
    private final float[] wait = new float[N];
    private State state = State.OFF;
    private float carry;

    Core3dMotion() {
        setState(State.OFF);
        snap();
    }

    State state() { return state; }

    void setState(State s) {
        state = s;
        boolean closed = s == State.ACTIVE || s == State.PAUSED;
        float charged = 0f;
        for (int i = 1; i < 11; i++) charged += Math.min(x[LIT + i] / 0.6f, 1f) / 10f;
        // from cold the light has to travel up the ring before the top pair can lock
        float lock = s == State.ACTIVE ? 0.30f * Math.max(0f, 1f - charged) : 0f;
        for (int i = 0; i < 12; i++) {
            int up = i < 6 ? 5 - i : i - 6; // 0 at the bottom pair, 5 at the top pair
            boolean top = up == 5;
            boolean lit = s == State.ACTIVE || s == State.STARTING && !top
                    || s == State.PAUSED && i % 2 == 0 || s == State.ERROR && up == 4;
            boolean charging = s == State.ACTIVE || s == State.STARTING;
            to(LIT + i, !lit ? 0f : s == State.STARTING ? 0.6f : 1f, top ? lock : charging ? 0.055f * up : 0.02f * (5 - up));
            to(RISE + i, top && !closed ? 0f : s == State.PAUSED && !lit ? 0.62f : 1f, top ? lock : 0f);
        }
        to(LIFT, s == State.ACTIVE ? 1f : s == State.STARTING ? 0.45f : s == State.PAUSED ? 0.5f : 0f, lock);
        to(SPIN, closed ? (float) (Math.PI / 3) : 0f, lock);
        to(GLOW, s == State.ACTIVE ? 1f : s == State.PAUSED ? 0.75f : 0f, lock);
        to(POWER, closed ? 0f : 1f, lock);
        to(SHIELD, s == State.ACTIVE ? 1f : 0f, lock);
        to(BARS, s == State.PAUSED ? 1f : 0f, lock);
        to(PITCH, s == State.STARTING ? REST_PITCH + 0.16f : REST_PITCH, lock);
        to(YAW, s == State.STARTING ? -0.20f : 0f, lock);
        int tone = s == State.ACTIVE ? UiPalette.PROTECTED : s == State.PAUSED ? UiPalette.PAUSED
                : s == State.ERROR ? UiPalette.BLOCKED : s == State.STARTING ? UiPalette.SILVER : 0;
        for (int c = 0; c < 3 && tone != 0; c++) { // OFF keeps the last colour and fades its light instead
            to(TONE + c, linear((tone >> (16 - 8 * c)) & 0xFF), s == State.ACTIVE ? lock : 0f);
        }
        if (s == State.ERROR) v[YAW] += 2.2f; // a short refusal shake
    }

    private void to(int i, float value, float delay) {
        next[i] = value;
        wait[i] = delay;
        if (delay <= 0f) target[i] = value;
    }

    /** Advances by dt seconds; returns false once every spring rests exactly on its target. */
    boolean update(float dt) {
        carry += Math.min(Math.max(dt, 0f), MAX_DT);
        boolean moving = true;
        while (carry >= H - 1e-5f && moving) {
            carry -= H;
            moving = step();
        }
        if (!moving) carry = 0f;
        return moving;
    }

    private boolean step() {
        boolean moving = false;
        for (int i = 0; i < N; i++) {
            if (wait[i] > 0f) {
                moving = true;
                if ((wait[i] -= H) <= 1e-5f) target[i] = next[i];
            }
            float w = i < RISE ? 22f : i < LIFT ? 26f : i < GLOW ? 13f : i < PITCH ? 17f : 9f;
            float damp = i >= RISE && i < LIFT ? 0.55f : i == SPIN || i == LIFT ? 0.6f : i == YAW ? 0.5f : 1f;
            v[i] += (w * w * (target[i] - x[i]) - 2f * damp * w * v[i]) * H;
            x[i] += v[i] * H;
            if (Math.abs(target[i] - x[i]) > 5e-4f || Math.abs(v[i]) > 5e-3f) moving = true;
        }
        if (!moving) snap();
        return moving;
    }

    /** Lands on the final pose at once. */
    void snap() {
        for (int i = 0; i < N; i++) {
            x[i] = target[i] = next[i];
            v[i] = wait[i] = 0f;
        }
        carry = 0f;
    }

    /** Brief energy release, tied to how fast the gem lights up; 0 at rest. */
    float flash() { return Math.min(1f, Math.max(0f, v[GLOW] * 0.14f)); }

    private static float linear(int c8) { return (float) Math.pow(c8 / 255.0, 2.2); }
}
