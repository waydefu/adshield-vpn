package com.waydefu.adshield;

import com.waydefu.adshield.Core3dMotion.State;

import java.util.Random;

/** Host tests of the 3D core's motion. With "dump" it prints poses for test/parity.mjs instead. */
public final class Core3dMotionTest {
    private static final float DT = 1f / 120f;
    private static int checks;

    public static void main(String[] args) {
        if (args.length > 0) {
            dump();
            return;
        }
        settlesOnTheSamePoseFromAnywhere();
        onlyActiveClosesTheRing();
        interruptionsAreContinuous();
        restIsStable();
        stalledFrameIsBounded();
        System.out.println("CORE3D_MOTION_TESTS_PASS (" + checks + " checks)");
    }

    private static void check(boolean ok, String what) {
        checks++;
        if (!ok) throw new AssertionError(what);
    }

    private static float[] settled(State s) {
        Core3dMotion m = new Core3dMotion();
        m.setState(s);
        m.snap();
        return m.x.clone();
    }

    private static int settle(Core3dMotion m) {
        int frames = 0;
        while (m.update(DT)) check(++frames < 480, "settles within 4 s: " + m.state());
        return frames;
    }

    private static void settlesOnTheSamePoseFromAnywhere() {
        Random random = new Random(26);
        State[] all = State.values();
        for (int run = 0; run < 300; run++) {
            Core3dMotion m = new Core3dMotion();
            for (int k = 0; k < 6; k++) {
                m.setState(all[random.nextInt(all.length)]);
                for (int f = random.nextInt(60); f > 0; f--) m.update(DT);
            }
            settle(m);
            float[] want = settled(m.state());
            for (int i = 0; i < Core3dMotion.N; i++) {
                boolean toneWhenOff = m.state() == State.OFF && i >= Core3dMotion.TONE && i < Core3dMotion.PITCH;
                check(toneWhenOff || m.x[i] == want[i], m.state() + " channel " + i);
                check(m.v[i] == 0f, "no residual speed");
            }
            check(m.flash() == 0f, "no flash at rest");
        }
    }

    private static void onlyActiveClosesTheRing() {
        Core3dMotion m = new Core3dMotion();
        m.setState(State.STARTING);
        for (int f = 0; f < 1200; f++) {
            m.update(DT);
            check(m.x[Core3dMotion.RISE] == 0f && m.x[Core3dMotion.RISE + 11] == 0f, "gap stays open unconfirmed");
            check(m.x[Core3dMotion.SHIELD] == 0f && m.x[Core3dMotion.GLOW] == 0f, "no shield unconfirmed");
        }
        m.setState(State.ACTIVE);
        settle(m);
        for (int i = 0; i < 12; i++) check(m.x[Core3dMotion.RISE + i] == 1f && m.x[i] == 1f, "ring closed and lit");
        // a refused start must not leave a pending lock behind
        m = new Core3dMotion();
        m.setState(State.ACTIVE);
        m.update(DT);
        m.setState(State.ERROR);
        settle(m);
        check(m.x[Core3dMotion.RISE] == 0f && m.x[Core3dMotion.SHIELD] == 0f, "error cancels the delayed lock");
    }

    private static void interruptionsAreContinuous() {
        Random random = new Random(7);
        State[] all = State.values();
        Core3dMotion m = new Core3dMotion();
        float[] before = new float[Core3dMotion.N];
        for (int f = 0; f < 60_000; f++) {
            if (random.nextInt(25) == 0) m.setState(all[random.nextInt(all.length)]);
            System.arraycopy(m.x, 0, before, 0, before.length);
            m.update(DT);
            for (int i = 0; i < before.length; i++) {
                check(Math.abs(m.x[i] - before[i]) < 0.16f, "no jump in channel " + i + ": " + (m.x[i] - before[i]));
            }
        }
    }

    private static void restIsStable() {
        for (State s : State.values()) {
            Core3dMotion m = new Core3dMotion();
            m.setState(s);
            settle(m);
            float[] pose = m.x.clone();
            for (int f = 0; f < 50; f++) check(!m.update(60f), "stays at rest");
            check(java.util.Arrays.equals(pose, m.x), "redraws never move the pose");
        }
    }

    private static void stalledFrameIsBounded() {
        Core3dMotion m = new Core3dMotion();
        m.setState(State.ACTIVE);
        m.update(Float.POSITIVE_INFINITY);
        m.update(-1f);
        m.update(30f);
        for (float x : m.x) check(!Float.isNaN(x) && Math.abs(x) < 3f, "bounded after a stall");
        settle(m);
    }

    private static void dump() {
        Core3dMotion m = new Core3dMotion();
        Object[][] script = {{0, State.STARTING}, {60, State.ACTIVE}, {200, State.PAUSED}, {230, State.ACTIVE},
                {260, State.OFF}, {270, State.ACTIVE}, {300, State.ERROR}, {500, State.STARTING}, {520, State.OFF}};
        for (int f = 0, k = 0; f < 700; f++) {
            if (k < script.length && (Integer) script[k][0] == f) m.setState((State) script[k++][1]);
            boolean moving = m.update(DT);
            StringBuilder line = new StringBuilder(m.state() + " " + moving + " " + m.flash());
            for (float x : m.x) line.append(' ').append(x);
            System.out.println(line);
        }
    }
}
