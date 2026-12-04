package com.waydefu.obsidiancore;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Timeline and state model for the OBSIDIAN CORE IV prototype. No GL here, so it runs in JVM tests.
 * Mirrored by web/core-model.js; CoreModelParityTest compares both on the same script.
 *
 * One timeline position moves forward (start) or backward (stop/error), so any request can interrupt
 * any other without a jump. The lock only completes after confirmActive() with the current request id.
 */
public final class CoreModel {

    public enum State { OFF, STARTING, ACTIVE, PAUSED, STOPPING, ERROR }

    static final int MAX_BANDS = 12;
    static final String[] TRACKS = {"camAz", "camEl", "camDist", "wake", "circuit", "scanPos", "scan", "rotor",
            "rotor2", "crysScale", "crysSpin", "crysTilt", "crysGlow", "iris", "bolt", "lock", "release",
            "bandSpread", "bandGain", "bandSpeed", "sweep", "hud", "aperture"};
    static final float STOP_SPEED = 1.7f;
    static final float ERROR_SPEED = 1.2f;
    static final float SETTLE_SECONDS = 1.5f;
    static final float[] COL_OFF = {0.42f, 0.43f, 0.5f};
    static final float[] COL_ACTIVE = {0.58f, 0.42f, 1.0f};
    static final float[] COL_PAUSED = {1.0f, 0.62f, 0.2f};
    static final float[] COL_ERROR = {1.0f, 0.2f, 0.24f};

    final float duration;
    final float hold;
    final float stagger;
    final float[] layerZ = new float[7];
    final float[] layerZExploded = new float[7];
    final float[][] bandAxis;   // x, y, z, radius
    final float[][] bandWeave;  // lobes, amp, phase, width
    private final Map<String, float[][]> tracks = new HashMap<>();
    private final Map<String, String[]> eases = new HashMap<>();

    private State state = State.OFF;
    private int request;           // id of the latest start request
    private boolean confirmed;
    private float tl;              // timeline position, seconds
    private float pauseMix, errMix, explodeMix;
    private boolean explode;
    private float idle;            // seconds spent settled in ACTIVE
    private float flow, pulse, clock;
    private boolean idleLoop;
    private boolean noMotion;      // "無動畫": every request lands on its final pose in one frame

    /** Parses the shared timeline asset. Throws IllegalArgumentException on malformed or incomplete data. */
    public CoreModel(String timelineJson) {
        Map<String, Object> root = MiniJson.obj(MiniJson.parse(timelineJson));
        duration = MiniJson.num(MiniJson.get(root, "duration"));
        hold = MiniJson.num(MiniJson.get(root, "hold"));
        stagger = MiniJson.num(MiniJson.get(root, "bladeStagger"));
        List<Object> z = MiniJson.arr(MiniJson.get(root, "layerZ"));
        List<Object> ze = MiniJson.arr(MiniJson.get(root, "layerZExploded"));
        if (z.size() != 7 || ze.size() != 7) throw new IllegalArgumentException("layerZ needs 7 entries");
        for (int i = 0; i < 7; i++) {
            layerZ[i] = MiniJson.num(z.get(i));
            layerZExploded[i] = MiniJson.num(ze.get(i));
        }
        if (!(hold > 0f && hold < duration)) throw new IllegalArgumentException("hold must lie inside duration");
        Map<String, Object> tr = MiniJson.obj(MiniJson.get(root, "tracks"));
        for (Map.Entry<String, Object> en : tr.entrySet()) {
            List<Object> keys = MiniJson.arr(en.getValue());
            if (keys.isEmpty()) throw new IllegalArgumentException("empty track " + en.getKey());
            float[][] kv = new float[keys.size()][2];
            String[] es = new String[keys.size()];
            for (int k = 0; k < keys.size(); k++) {
                List<Object> key = MiniJson.arr(keys.get(k));
                kv[k][0] = MiniJson.num(key.get(0));
                kv[k][1] = MiniJson.num(key.get(1));
                es[k] = key.size() > 2 ? (String) key.get(2) : "lin";
                if (k > 0 && !(kv[k][0] > kv[k - 1][0])) {
                    throw new IllegalArgumentException("keys not increasing in " + en.getKey());
                }
            }
            tracks.put(en.getKey(), kv);
            eases.put(en.getKey(), es);
        }
        for (String need : TRACKS) {
            if (!tracks.containsKey(need)) throw new IllegalArgumentException("missing track " + need);
        }
        List<Object> bands = MiniJson.arr(MiniJson.get(root, "bands"));
        if (bands.isEmpty() || bands.size() > MAX_BANDS) throw new IllegalArgumentException("1.." + MAX_BANDS + " bands");
        bandAxis = new float[bands.size()][4];
        bandWeave = new float[bands.size()][4];
        for (int i = 0; i < bands.size(); i++) {
            Map<String, Object> b = MiniJson.obj(bands.get(i));
            List<Object> ax = MiniJson.arr(MiniJson.get(b, "axis"));
            bandAxis[i] = new float[]{MiniJson.num(ax.get(0)), MiniJson.num(ax.get(1)), MiniJson.num(ax.get(2)),
                    MiniJson.num(MiniJson.get(b, "radius"))};
            bandWeave[i] = new float[]{MiniJson.num(MiniJson.get(b, "lobes")), MiniJson.num(MiniJson.get(b, "amp")),
                    MiniJson.num(MiniJson.get(b, "phase")), MiniJson.num(MiniJson.get(b, "width"))};
        }
    }

    // ------------------------------------------------------------------ requests (UI / service events)

    /** Starts or resumes the forward motion. Returns the request id the system confirmation must carry. */
    public int start() {
        request++;
        confirmed = false;
        state = State.STARTING;
        return request;
    }

    /** System confirmed ACTIVE for request {@code id}. Stale ids (a later start/stop happened) are ignored. */
    public boolean confirmActive(int id) {
        if (state != State.STARTING || id != request) return false;
        confirmed = true;
        return true;
    }

    /** Permission denied or start failure for request {@code id}. */
    public boolean fail(int id) {
        if (id != request || (state != State.STARTING && state != State.ACTIVE && state != State.PAUSED)) return false;
        request++;
        state = State.ERROR;
        return true;
    }

    public void stop() {
        if (state == State.OFF) return;
        request++;
        confirmed = false;
        state = State.STOPPING;
    }

    public void pause() {
        if (state == State.ACTIVE) state = State.PAUSED;
    }

    public void resume() {
        if (state == State.PAUSED) state = State.ACTIVE;
    }

    public void setExplode(boolean on) { explode = on; }
    public boolean explodeTarget() { return explode; }
    public void setIdleLoop(boolean on) { idleLoop = on; idle = 0f; }
    /** No-motion tier (also used when the system animator scale is 0): states change without transitions. */
    public void setNoMotion(boolean on) { noMotion = on; }
    public boolean noMotion() { return noMotion; }
    public State state() { return state; }
    public float position() { return tl; }

    // ------------------------------------------------------------------ simulation

    /** Advances by dt seconds. Returns true while frames must keep coming (not settled). */
    public boolean update(float dt) {
        dt = Math.min(dt, 0.1f);
        clock += dt;
        if (noMotion) dt = 60f;   // one step reaches every target; clock-driven glints stay frozen below
        switch (state) {
            case STARTING: {
                if (!confirmed && tl > hold) {
                    // restarted past the hold (stop arrived during the lock): rewind to it and wait there
                    tl = Math.max(hold, tl - dt * STOP_SPEED);
                } else {
                    tl = Math.min(confirmed ? duration : hold, tl + dt);
                }
                if (confirmed && tl >= duration) { state = State.ACTIVE; idle = 0f; }
                break;
            }
            case STOPPING:
                tl = Math.max(0f, tl - dt * STOP_SPEED);
                if (tl <= 0f) state = State.OFF;
                break;
            case ERROR:
                tl = Math.max(0f, tl - dt * ERROR_SPEED);
                if (tl <= 0f) state = State.OFF;
                break;
            case ACTIVE:
            case PAUSED:
                idle += dt;
                break;
            default:
                break;
        }
        pauseMix = approach(pauseMix, state == State.PAUSED ? 1f : 0f, dt * 4f);
        errMix = approach(errMix, state == State.ERROR ? 1f : 0f, dt * (state == State.ERROR ? 6f : 0.9f));
        explodeMix = approach(explodeMix, explode ? 1f : 0f, dt * 1.4f);
        float speed = value("bandSpeed", tl) * (1f - 0.85f * pauseMix);
        flow += speed * dt;
        pulse += (0.6f + 2.0f * value("circuit", tl)) * dt;
        return animating();
    }

    public boolean animating() {
        if (noMotion) return state == State.STOPPING || state == State.ERROR
                || (state == State.STARTING && confirmed) || notSettled(errMix, state == State.ERROR ? 1f : 0f);
        boolean transient_ = state == State.STARTING || state == State.STOPPING || state == State.ERROR;
        boolean mixing = notSettled(pauseMix, state == State.PAUSED ? 1f : 0f)
                || notSettled(errMix, 0f) || notSettled(explodeMix, explode ? 1f : 0f);
        boolean idling = (state == State.ACTIVE || state == State.PAUSED) && (idleLoop || idle < SETTLE_SECONDS);
        return transient_ || mixing || idling;
    }

    private static boolean notSettled(float v, float target) { return Math.abs(v - target) > 1e-3f; }

    private static float approach(float v, float target, float step) {
        if (v < target) return Math.min(target, v + step);
        return Math.max(target, v - step);
    }

    // ------------------------------------------------------------------ outputs

    /** Fills {@code u} with the per-frame values the renderer turns into uniforms. */
    public void frame(Frame u) {
        float t = tl;
        float settle = state == State.ACTIVE || state == State.PAUSED ? idle : 0f;
        float waiting = state == State.STARTING && !confirmed && tl >= hold && !noMotion ? 1f : 0f;
        u.state = state;
        u.time = clock;
        u.explode = explodeMix;
        for (int i = 0; i < 7; i++) u.layerZ[i] = mix(layerZ[i], layerZExploded[i], smooth(explodeMix));
        float e = smooth(explodeMix);
        u.camAz = mix(value("camAz", t), 58f, e);
        u.camEl = mix(value("camEl", t), 17f, e);
        u.camDist = mix(value("camDist", t), 11.5f, e);
        u.camTargetZ = mix(-0.2f, -0.35f, e);
        float act = smooth(clamp01(t / hold));
        for (int c = 0; c < 3; c++) {
            float base = mix(COL_OFF[c], COL_ACTIVE[c], act);
            base = mix(base, COL_PAUSED[c], pauseMix);
            u.accent[c] = mix(base, COL_ERROR[c], errMix);
        }
        u.wake = value("wake", t) * (1f - 0.25f * pauseMix);
        u.circuit = value("circuit", t) * (1f - 0.5f * pauseMix) * (1f + 0.25f * waiting * (float) Math.sin(clock * 7f));
        u.pulse = pulse;
        u.scanZ = mix(u.layerZ[0] - 0.1f, u.layerZ[6], value("scanPos", t));
        u.scan = value("scan", t);
        u.rotor = value("rotor", t) + settle * 0.08f;
        u.rotor2 = value("rotor2", t) - settle * 0.05f;
        u.crystal[0] = value("crysScale", t) * (1f + 0.03f * waiting * (float) Math.sin(clock * 9f));
        u.crystal[1] = value("crysSpin", t) + settle * 0.15f;
        u.crystal[2] = value("crysTilt", t);
        u.crystal[3] = value("crysGlow", t) * (1f - 0.5f * pauseMix);
        for (int i = 0; i < 6; i++) u.blade[i] = value("iris", t - i * stagger) * (1f - 0.3f * pauseMix);
        u.bolt = value("bolt", t) * (1f - 0.6f * pauseMix);
        u.lock = value("lock", t) * (1f - 0.7f * pauseMix);
        u.release = value("release", t);
        u.sweep = value("sweep", t);
        u.hud = value("hud", t);
        u.err = errMix;
        u.bandSpread = value("bandSpread", t);
        u.bandGain = value("bandGain", t) * (1f - 0.7f * pauseMix);
        u.flow = flow;
        u.aperture = value("aperture", t) * (1f - 0.75f * e);
    }

    /** Values handed to the renderer for one frame. */
    public static final class Frame {
        public State state;
        public float time, explode, camAz, camEl, camDist, camTargetZ;
        public final float[] layerZ = new float[7];
        public final float[] accent = new float[3];
        public float wake, circuit, pulse, scanZ, scan, rotor, rotor2;
        public final float[] crystal = new float[4];
        public final float[] blade = new float[6];
        public float bolt, lock, release, sweep, hud, err, bandSpread, bandGain, flow, aperture;
    }

    // ------------------------------------------------------------------ timeline evaluation

    float value(String name, float t) {
        float[][] k = tracks.get(name);
        String[] es = eases.get(name);
        if (t <= k[0][0]) return k[0][1];
        for (int i = 1; i < k.length; i++) {
            if (t < k[i][0]) {
                float x = (t - k[i - 1][0]) / (k[i][0] - k[i - 1][0]);
                return k[i - 1][1] + (k[i][1] - k[i - 1][1]) * ease(es[i], x);
            }
        }
        return k[k.length - 1][1];
    }

    static float ease(String e, float x) {
        switch (e) {
            case "inCubic": return x * x * x;
            case "outCubic": { float y = 1f - x; return 1f - y * y * y; }
            case "inOutCubic": return x < 0.5f ? 4f * x * x * x : 1f - (float) Math.pow(-2f * x + 2f, 3) / 2f;
            case "outExpo": return x >= 1f ? 1f : 1f - (float) Math.pow(2f, -10f * x);
            case "outBack": { float c = 1.70158f, y = x - 1f; return 1f + (c + 1f) * y * y * y + c * y * y; }
            case "outElastic": {
                // damped mechanical ring-out that lands exactly on 1
                float d = 1f - (float) (Math.exp(-6.5 * x) * Math.cos(15.0 * x));
                return d + (1f - d) * x * x * x;
            }
            default: return x;
        }
    }

    static float mix(float a, float b, float t) { return a + (b - a) * t; }
    static float clamp01(float x) { return Math.max(0f, Math.min(1f, x)); }
    static float smooth(float x) { x = clamp01(x); return x * x * (3f - 2f * x); }
}
