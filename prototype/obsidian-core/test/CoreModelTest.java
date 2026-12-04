package com.waydefu.obsidiancore;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;

/** Plain-JVM tests for the prototype's timeline, state machine and camera. usage: CoreModelTest timeline.json */
public final class CoreModelTest {
    private static int checks;

    public static void main(String[] args) throws Exception {
        String json = new String(Files.readAllBytes(Paths.get(args[0])), StandardCharsets.UTF_8);
        holdWaitsForConfirmation(json);
        staleConfirmationIgnored(json);
        settlesAndStopsRendering(json);
        interruptionsAreContinuous(json);
        errorAndPause(json);
        explodeSettles(json);
        easesHitEndpoints();
        malformedTimelinesRejected(json);
        cameraInvariants(json);
        noMotionTier(json);
        System.out.println("CoreModelTest: " + checks + " checks passed");
    }

    static void holdWaitsForConfirmation(String json) {
        CoreModel m = new CoreModel(json);
        m.start();
        run(m, 10f);
        check(m.state() == CoreModel.State.STARTING, "still STARTING without confirmation");
        near(m.position(), m.hold, 1e-4f, "parked at hold");
        CoreModel.Frame f = new CoreModel.Frame();
        m.frame(f);
        check(f.lock < 0.05f, "lock not engaged before confirmation");
        check(m.animating(), "waiting pulse keeps animating");
    }

    static void staleConfirmationIgnored(String json) {
        CoreModel m = new CoreModel(json);
        int first = m.start();
        run(m, 0.5f);
        m.stop();
        int second = m.start();
        check(!m.confirmActive(first), "old request id rejected");
        run(m, 5f);
        check(m.state() == CoreModel.State.STARTING, "stale confirm did not complete the lock");
        check(m.confirmActive(second), "current id accepted");
        run(m, 5f);
        check(m.state() == CoreModel.State.ACTIVE, "ACTIVE after confirmation");
        check(!m.fail(first), "stale failure ignored");
    }

    static void settlesAndStopsRendering(String json) {
        CoreModel m = new CoreModel(json);
        int id = m.start();
        m.confirmActive(id);
        run(m, m.duration + CoreModel.SETTLE_SECONDS + 0.2f);
        check(m.state() == CoreModel.State.ACTIVE, "ACTIVE");
        check(!m.animating(), "settled ACTIVE stops continuous rendering");
        m.stop();
        check(m.animating(), "stop animates");
        run(m, 5f);
        check(m.state() == CoreModel.State.OFF && !m.animating(), "OFF and settled");
        CoreModel n = new CoreModel(json);
        check(!n.animating(), "fresh OFF does not render continuously");
    }

    static void interruptionsAreContinuous(String json) {
        // Start, stop half way, start again, confirm, stop during the lock, restart past the hold:
        // no value may move faster than the clean animation's own steepest step times the reverse speed.
        float dt = 1f / 120f;
        float[] clean = maxSteps(json, dt, new float[][]{{0f, 0}, {0f, 1}});
        float[] cut = maxSteps(json, dt, new float[][]{{0f, 0}, {0.9f, 5}, {1.3f, 0}, {2.0f, 1}, {3.3f, 5}, {3.6f, 0}, {5.5f, 1}});
        String[] names = {"timeline", "rotor", "camAz", "bolt", "iris", "crystal"};
        for (int k = 0; k < clean.length; k++) {
            float bound = clean[k] * CoreModel.STOP_SPEED * 1.05f + 1e-3f;
            check(cut[k] <= bound, names[k] + " step " + cut[k] + " exceeds " + bound);
        }
    }

    /** Max per-frame change of key outputs for a script of {time, action(0 start, 1 confirm, 5 stop)}. */
    private static float[] maxSteps(String json, float dt, float[][] script) {
        CoreModel m = new CoreModel(json);
        CoreModel.Frame a = new CoreModel.Frame(), b = new CoreModel.Frame();
        m.frame(a);
        float[] max = new float[6];
        float prevTl = m.position();
        int id = 0, next = 0;
        for (int i = 0; i < 120 * 9; i++) {
            float t = i * dt;
            while (next < script.length && script[next][0] <= t + dt / 2) {
                int act = (int) script[next][1];
                if (act == 0) id = m.start(); else if (act == 1) m.confirmActive(id); else m.stop();
                next++;
            }
            m.update(dt);
            m.frame(b);
            float[] d = {Math.abs(m.position() - prevTl), Math.abs(b.rotor - a.rotor), Math.abs(b.camAz - a.camAz),
                    Math.abs(b.bolt - a.bolt), Math.abs(b.blade[0] - a.blade[0]), Math.abs(b.crystal[0] - a.crystal[0])};
            for (int k = 0; k < d.length; k++) max[k] = Math.max(max[k], d[k]);
            prevTl = m.position();
            CoreModel.Frame s = a; a = b; b = s;
        }
        return max;
    }

    static void errorAndPause(String json) {
        CoreModel m = new CoreModel(json);
        m.pause();
        check(m.state() == CoreModel.State.OFF, "pause ignored when OFF");
        int id = m.start();
        run(m, 1f);
        check(m.fail(id), "failure accepted while starting");
        check(m.state() == CoreModel.State.ERROR, "ERROR");
        run(m, 3f);
        check(m.state() == CoreModel.State.OFF, "error rewinds to OFF");
        CoreModel.Frame f = new CoreModel.Frame();
        run(m, 3f);
        m.frame(f);
        check(f.err < 0.01f, "error tint fades out");
        id = m.start();
        m.confirmActive(id);
        run(m, 4f);
        m.pause();
        check(m.state() == CoreModel.State.PAUSED, "PAUSED");
        run(m, 1f);
        m.frame(f);
        check(f.accent[0] > 0.9f && f.accent[2] < 0.35f, "paused accent is amber");
        m.resume();
        check(m.state() == CoreModel.State.ACTIVE, "resumed");
        run(m, 3f);
        m.frame(f);
        check(f.accent[2] > 0.95f, "active accent is violet");
    }

    static void explodeSettles(String json) {
        CoreModel m = new CoreModel(json);
        m.setExplode(true);
        check(m.animating(), "explode animates");
        run(m, 2f);
        check(!m.animating(), "explode settles");
        CoreModel.Frame f = new CoreModel.Frame();
        m.frame(f);
        for (int i = 0; i < 7; i++) near(f.layerZ[i], m.layerZExploded[i], 1e-4f, "exploded layer " + (i + 1));
        for (int i = 1; i < 7; i++) check(f.layerZ[i] > f.layerZ[i - 1] || i == 4, "layers ordered along z");
    }

    static void easesHitEndpoints() {
        for (String e : new String[]{"lin", "inCubic", "outCubic", "inOutCubic", "outExpo", "outBack", "outElastic"}) {
            near(CoreModel.ease(e, 0f), 0f, 1e-4f, e + "(0)");
            near(CoreModel.ease(e, 1f), 1f, 1e-4f, e + "(1)");
        }
    }

    static void malformedTimelinesRejected(String json) {
        rejects(json.replace("\"camAz\"", "\"camAzX\""), "missing track");
        rejects(json.replace("\"hold\": 1.55", "\"hold\": 9.0"), "hold outside duration");
        rejects(json.replace("[[0, -46], [0.9, -10", "[[0, -46], [0.0, -10"), "non-increasing keys");
        rejects(json.substring(0, json.length() / 2), "truncated");
    }

    static void cameraInvariants(String json) {
        CoreModel m = new CoreModel(json);
        CoreModel.Frame f = new CoreModel.Frame();
        CoreCamera cam = new CoreCamera();
        for (float ex : new float[]{0f, 1f}) {
            m.setExplode(ex > 0f);
            run(m, 2f);
            m.frame(f);
            cam.update(f, 9f / 20f);
            float[] p = {0f, 0f, f.camTargetZ, 1f};
            float[] c = new float[4];
            for (int r = 0; r < 4; r++) for (int k = 0; k < 4; k++) c[r] += cam.viewProj[k * 4 + r] * p[k];
            near(c[0] / c[3], 0f, 1e-4f, "target at screen centre x");
            near(c[1] / c[3], 0f, 1e-4f, "target at screen centre y");
            check(c[2] / c[3] > -1f && c[2] / c[3] < 1f, "target inside depth range");
            for (int i = 0; i < 3; i++) {
                for (int j = 0; j < 3; j++) {
                    float d = 0f;
                    for (int k = 0; k < 3; k++) d += cam.envRot[i * 3 + k] * cam.envRot[j * 3 + k];
                    near(d, i == j ? 1f : 0f, 1e-4f, "envRot orthonormal");
                    if (ex == 0f) near(cam.envRot[i * 3 + j], i == j ? 1f : 0f, 1e-4f, "envRot identity when assembled");
                }
            }
        }
    }

    static void noMotionTier(String json) {
        CoreModel m = new CoreModel(json);
        m.setNoMotion(true);
        int id = m.start();
        m.update(1f / 60f);
        near(m.position(), m.hold, 1e-4f, "no-motion start lands on the hold");
        check(!m.animating(), "no-motion waiting state renders one frame only");
        check(m.confirmActive(id), "confirm");
        check(m.animating(), "confirmation needs one more frame");
        m.update(1f / 60f);
        check(m.state() == CoreModel.State.ACTIVE, "no-motion ACTIVE after one frame");
        m.update(1f / 60f);
        check(!m.animating(), "settled immediately");
        m.pause();
        m.update(1f / 60f);
        m.update(1f / 60f);
        check(!m.animating(), "pause settles in no-motion");
        m.stop();
        m.update(1f / 60f);
        check(m.state() == CoreModel.State.OFF, "no-motion stop lands on OFF");
        id = m.start();
        m.update(1f / 60f);
        m.fail(id);
        m.update(1f / 60f);
        m.update(1f / 60f);
        check(m.state() == CoreModel.State.OFF && !m.animating(), "no-motion error clears without a loop");
        m.setExplode(true);
        m.update(1f / 60f);
        check(!m.animating(), "explode jumps");
    }

    // ------------------------------------------------------------------ helpers

    private static void run(CoreModel m, float seconds) {
        for (float t = 0f; t < seconds; t += 1f / 60f) m.update(1f / 60f);
    }

    private static void rejects(String json, String what) {
        try {
            new CoreModel(json);
        } catch (IllegalArgumentException | ClassCastException | IndexOutOfBoundsException expected) {
            checks++;
            return;
        }
        throw new AssertionError("accepted malformed timeline: " + what);
    }

    private static void near(float a, float b, float eps, String what) {
        check(Math.abs(a - b) <= eps, what + " (" + a + " vs " + b + ")");
    }

    private static void check(boolean ok, String what) {
        checks++;
        if (!ok) throw new AssertionError(what);
    }
}
