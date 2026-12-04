package com.waydefu.obsidiancore;

/**
 * Camera for the scene and band passes (pure Java, mirrored by camera() in web/index.html).
 * Orbits the core's +z face axis; exploding rolls screen-up from world y to the stack axis z so the
 * seven layers stack vertically on a portrait screen, and the studio frame (envRot) follows it.
 */
final class CoreCamera {
    static final float EXPLODED_AZ = 37.6f, EXPLODED_EL = 55f, EXPLODED_DIST = 10.4f;
    static final float NEAR = 0.1f, FAR = 30f;

    final float[] pos = new float[3];
    final float[] rot = new float[9];      // column-major mat3: right, up, forward
    final float[] envRot = new float[9];   // column-major mat3: Rref * Rcur^T
    final float[] viewProj = new float[16];
    final float[] tan = new float[2];
    float focus;

    private final float[] f = new float[3], r = new float[3], u = new float[3];
    private final float[] rf = new float[3], rr = new float[3], ru = new float[3], rp = new float[3];

    void update(CoreModel.Frame fr, float aspect) {
        float e = CoreModel.smooth(fr.explode);
        float az = CoreModel.mix(fr.camAz, EXPLODED_AZ, e);
        float el = CoreModel.mix(fr.camEl, EXPLODED_EL, e);
        float d = CoreModel.mix(fr.camDist, EXPLODED_DIST, e);
        float[] up = norm(new float[]{0f, 1f - e, e + 1e-4f});
        basis(az, el, d, fr.camTargetZ, up, pos, f, r, u);
        basis(fr.camAz, fr.camEl, fr.camDist, fr.camTargetZ, new float[]{0f, 1f, 0f}, rp, rf, rr, ru);
        float[][] R = {rr, ru, rf}, C = {r, u, f};
        for (int col = 0; col < 3; col++) {
            for (int row = 0; row < 3; row++) {
                float v = 0f;
                for (int k = 0; k < 3; k++) v += R[k][row] * C[k][col];
                envRot[col * 3 + row] = v;
            }
        }
        System.arraycopy(r, 0, rot, 0, 3);
        System.arraycopy(u, 0, rot, 3, 3);
        System.arraycopy(f, 0, rot, 6, 3);
        float tanY = (2.6f / d) * Math.max(1f, 1f / aspect), tanX = tanY * aspect;
        tan[0] = tanX;
        tan[1] = tanY;
        float A = (FAR + NEAR) / (FAR - NEAR), B = -2f * FAR * NEAR / (FAR - NEAR);
        float[] m = viewProj;
        m[0] = r[0] / tanX; m[1] = u[0] / tanY; m[2] = A * f[0]; m[3] = f[0];
        m[4] = r[1] / tanX; m[5] = u[1] / tanY; m[6] = A * f[1]; m[7] = f[1];
        m[8] = r[2] / tanX; m[9] = u[2] / tanY; m[10] = A * f[2]; m[11] = f[2];
        m[12] = -dot(r, pos) / tanX; m[13] = -dot(u, pos) / tanY; m[14] = -A * dot(f, pos) + B; m[15] = -dot(f, pos);
        focus = d;
    }

    private static void basis(float azDeg, float elDeg, float d, float tz, float[] up,
                              float[] pos, float[] f, float[] r, float[] u) {
        double az = Math.toRadians(azDeg), el = Math.toRadians(elDeg);
        pos[0] = (float) (d * Math.sin(az) * Math.cos(el));
        pos[1] = (float) (d * Math.sin(el));
        pos[2] = (float) (tz + d * Math.cos(az) * Math.cos(el));
        set(f, norm(new float[]{-pos[0], -pos[1], tz - pos[2]}));
        set(r, norm(cross(f, up)));
        set(u, cross(r, f));
    }

    private static void set(float[] dst, float[] src) { System.arraycopy(src, 0, dst, 0, 3); }
    static float dot(float[] a, float[] b) { return a[0] * b[0] + a[1] * b[1] + a[2] * b[2]; }
    static float[] cross(float[] a, float[] b) {
        return new float[]{a[1] * b[2] - a[2] * b[1], a[2] * b[0] - a[0] * b[2], a[0] * b[1] - a[1] * b[0]};
    }
    static float[] norm(float[] v) {
        float l = (float) Math.sqrt(dot(v, v));
        return new float[]{v[0] / l, v[1] / l, v[2] / l};
    }
}
