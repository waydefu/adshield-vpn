package com.waydefu.obsidiancore;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.Locale;

/** Prints model frames for the shared parity script as JSON lines; test/parity.mjs compares them with JS. */
public final class ParityDump {
    // time (s), action: 0 start, 1 confirm, 2 fail, 3 pause, 4 resume, 5 stop, 6 toggle explode
    static final float[][] SCRIPT = {{0f, 0}, {0.8f, 5}, {1.1f, 0}, {2.2f, 1}, {4.6f, 3}, {5.2f, 4},
            {5.5f, 6}, {6.9f, 6}, {7.4f, 5}, {7.9f, 0}, {8.3f, 2}};

    public static void main(String[] args) throws Exception {
        CoreModel m = new CoreModel(new String(Files.readAllBytes(Paths.get(args[0])), StandardCharsets.UTF_8));
        CoreModel.Frame f = new CoreModel.Frame();
        CoreCamera cam = new CoreCamera();
        float dt = 1f / 90f;
        int id = 0, next = 0;
        StringBuilder out = new StringBuilder();
        for (int i = 0; i <= 90 * 11; i++) {
            float t = i * dt;
            while (next < SCRIPT.length && SCRIPT[next][0] <= t + 1e-6f) {
                switch ((int) SCRIPT[next][1]) {
                    case 0: id = m.start(); break;
                    case 1: m.confirmActive(id); break;
                    case 2: m.fail(id); break;
                    case 3: m.pause(); break;
                    case 4: m.resume(); break;
                    case 5: m.stop(); break;
                    default: m.setExplode(!m.explodeTarget()); break;
                }
                next++;
            }
            m.update(dt);
            m.frame(f);
            cam.update(f, 0.45f);
            out.append(String.format(Locale.ROOT,
                    "{\"i\":%d,\"state\":\"%s\",\"tl\":%.6f,\"rotor\":%.6f,\"rotor2\":%.6f,\"bolt\":%.6f,\"lock\":%.6f,"
                            + "\"iris0\":%.6f,\"iris5\":%.6f,\"camAz\":%.6f,\"camEl\":%.6f,\"camDist\":%.6f,\"crys\":%.6f,"
                            + "\"accent\":[%.6f,%.6f,%.6f],\"z6\":%.6f,\"flow\":%.6f,\"err\":%.6f,\"anim\":%b,"
                            + "\"vp\":[%.6f,%.6f,%.6f,%.6f],\"env\":[%.6f,%.6f,%.6f]}\n",
                    i, m.state(), m.position(), f.rotor, f.rotor2, f.bolt, f.lock, f.blade[0], f.blade[5],
                    f.camAz, f.camEl, f.camDist, f.crystal[0], f.accent[0], f.accent[1], f.accent[2], f.layerZ[6],
                    f.flow, f.err, m.animating(), cam.viewProj[0], cam.viewProj[5], cam.viewProj[10], cam.viewProj[14],
                    cam.envRot[0], cam.envRot[4], cam.envRot[8]));
        }
        System.out.print(out);
    }
}
