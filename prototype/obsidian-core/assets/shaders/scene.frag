// OBSIDIAN CORE IV - solid layers 1-4, 6 and 7 (original design, AdShield project).
// Host prepends: #version 300 es, precision, and #define QUALITY 0..2 (0 saver, 1 standard, 2 extreme).
// Output: rgb = linear HDR radiance, a = view depth (for DoF). gl_FragDepth matches the band pass projection.

in vec2 vUv;
layout(location = 0) out vec4 fragColor;

uniform vec2  uRes;
uniform float uTime;
uniform vec3  uCamPos;
uniform mat3  uCamRot;      // columns: right, up, forward
uniform vec2  uTan;         // tan(half fov) x, y
uniform vec2  uNearFar;
uniform mat3  uEnvRot;      // studio frame: identity when assembled; keeps lights camera-relative in the exploded view

uniform float uLayerZ[7];   // layer 1..7 z positions (assembled or exploded)
uniform float uExplode;     // 0 assembled .. 1 exploded
uniform vec3  uAccent;      // state colour (violet active, amber paused, red error, dim off)
uniform float uWake;        // L1 ambient / overall exposure 0..1
uniform float uCircuit;     // L2 energy 0..1
uniform float uPulse;       // L2 pulse phase (monotonic)
uniform float uScanZ;       // scan plane z (world)
uniform float uScan;        // scan intensity
uniform float uRotor;       // L3 main rotor angle
uniform float uRotor2;      // L3 counter rotor angle
uniform vec4  uCrystal;     // L4 x: scale, y: spin angle, z: tilt angle, w: inner glow
uniform float uBlade[6];    // L6 iris closure per blade, 0 open .. 1 closed (may overshoot)
uniform float uBolt;        // L6 bolts 0 retracted .. 1 engaged (may overshoot)
uniform float uLock;        // L6 lock indicator 0..1
uniform float uRelease;     // energy release flash 0..1
uniform float uSweep;       // L7 glass highlight sweep position -1..2
uniform float uHud;         // L7 HUD fill 0..1
uniform float uErr;         // error shake / tint 0..1

#if QUALITY >= 2
#define STEPS 110
#define SHADOW_STEPS 28
#elif QUALITY == 1
#define STEPS 80
#define SHADOW_STEPS 18
#else
#define STEPS 56
#define SHADOW_STEPS 0
#endif

const float PI = 3.14159265;
const float TAU = 6.28318531;

// ---------------------------------------------------------------- helpers
mat2 rot(float a) { float c = cos(a), s = sin(a); return mat2(c, s, -s, c); }
float sdBox(vec3 p, vec3 b) { vec3 q = abs(p) - b; return length(max(q, 0.0)) + min(max(q.x, max(q.y, q.z)), 0.0); }
float sdBox2(vec2 p, vec2 b) { vec2 q = abs(p) - b; return length(max(q, 0.0)) + min(max(q.x, q.y), 0.0); }
// Ring of rounded-rectangle cross-section around the z axis.
float sdRing(vec3 p, float R, vec2 h, float rr) { vec2 q = vec2(length(p.xy) - R, p.z); return sdBox2(q, h - rr) - rr; }
float sdCyl(vec3 p, float r, float h) { vec2 d = abs(vec2(length(p.xy), p.z)) - vec2(r, h); return min(max(d.x, d.y), 0.0) + length(max(d, 0.0)); }
// Polar repetition: returns the cell-local angle, cell index in id.
vec2 polarRep(vec2 p, float n, out float id) {
    float a = atan(p.y, p.x), s = TAU / n;
    id = floor((a + s * 0.5) / s);
    a = mod(a + s * 0.5, s) - s * 0.5;
    return vec2(cos(a), sin(a)) * length(p);
}
float hash(vec2 p) { return fract(sin(dot(p, vec2(127.1, 311.7))) * 43758.5453); }

// ---------------------------------------------------------------- layers
// Each returns a signed distance; material ids: 1 base, 2 strut, 3 circuit, 4 rotor, 5 counter rotor,
// 6 crystal, 7 housing, 8 bolt, 9 blade, 10 node.

float L1Base(vec3 p) {
    vec3 q = p - vec3(0.0, 0.0, uLayerZ[0]);
    float r = length(q.xy);
    float d = sdRing(q, 1.0, vec2(0.98, 0.075), 0.03);                      // plinth disc r 0..1.98
    d = max(d, -sdRing(q - vec3(0, 0, 0.075), 0.62, vec2(0.38, 0.035), 0.01)); // recessed inner dish
    // three machined grooves on the top face
    float g = abs(mod(r - 1.12, 0.22) - 0.11) - 0.012;
    d = max(d, -max(g, max(-(q.z - 0.055), r - 1.88)));
    // radial ribs (relief, cast shadows)
    float id; vec2 pr = polarRep(q.xy, 18.0, id);
    float rib = sdBox(vec3(pr.x - 1.5, pr.y, q.z - 0.085), vec3(0.34, 0.018, 0.025));
    return min(d, rib);
}

float Struts(vec3 p) {
    float id; vec2 pr = polarRep(p.xy, 6.0, id);
    float z0 = uLayerZ[0] + 0.07, z1 = uLayerZ[2] - 0.02;
    vec3 q = vec3(pr.x - 1.62, pr.y, p.z - (z0 + z1) * 0.5);
    float h = max(0.0, (z1 - z0) * 0.5);
    float d = sdCyl(q, 0.032, h);
    d = min(d, sdCyl(q - vec3(0, 0, -h + 0.03), 0.055, 0.03));             // foot collar
    d = min(d, sdCyl(q - vec3(0, 0, h - 0.03), 0.05, 0.025));               // head collar
    return d;
}

float L2Circuit(vec3 p, out float nodeD) {
    vec3 q = p - vec3(0.0, 0.0, uLayerZ[1]);
    float d = sdRing(q, 1.0, vec2(0.52, 0.016), 0.006);                     // plate r 0.48..1.52
    float id; vec2 pr = polarRep(q.xy, 8.0, id);
    nodeD = sdCyl(vec3(pr.x - 1.06, pr.y, q.z - 0.022), 0.034, 0.014) - 0.004;
    return d;
}

float L3Rotor(vec3 p, out float counterD) {
    vec3 q = p - vec3(0.0, 0.0, uLayerZ[2]);
    vec3 qa = vec3(rot(uRotor) * q.xy, q.z);
    float d = sdRing(qa, 1.3, vec2(0.15, 0.1), 0.028);
    float id; vec2 pr = polarRep(qa.xy, 48.0, id);
    d = max(d, -sdBox(vec3(pr.x - 1.45, pr.y, qa.z), vec3(0.04, 0.026, 0.2)));   // outer teeth
    d = max(d, -sdRing(qa - vec3(0, 0, 0.1), 1.3, vec2(0.08, 0.02), 0.005));      // top channel
    vec2 pr3 = polarRep(qa.xy, 3.0, id);
    d = min(d, sdBox(vec3(pr3.x - 1.3, pr3.y, qa.z + 0.02), vec3(0.2, 0.05, 0.12)) - 0.01); // drive blocks
    vec3 qb = vec3(rot(uRotor2) * q.xy, q.z - 0.04);
    float c = sdRing(qb, 0.88, vec2(0.065, 0.07), 0.018);
    vec2 pr2 = polarRep(qb.xy, 12.0, id);
    c = max(c, -sdBox(vec3(pr2.x - 0.88, pr2.y, qb.z), vec3(0.09, 0.035, 0.03)));  // window slots
    counterD = c;
    return d;
}

float sdCrystal(vec3 p) {
    vec3 q = p - vec3(0.0, 0.0, uLayerZ[3]);
    q.xz = rot(uCrystal.z) * q.xz;
    q.xy = rot(uCrystal.y) * q.xy;
    q /= max(uCrystal.x, 0.05);
    q.z *= 0.78;                                                           // elongate toward the viewer
    vec3 a = abs(q);
    float oct = (a.x + a.y + a.z - 0.46) * 0.57735;
    // dodecahedral facets (golden-ratio normals) cut the octahedron into a gem
    const float G = 1.618034;
    vec3 n1 = normalize(vec3(0.0, 1.0, G)), n2 = normalize(vec3(1.0, G, 0.0)), n3 = normalize(vec3(G, 0.0, 1.0));
    float dod = max(max(dot(a, n1), dot(a, n2)), dot(a, n3)) - 0.36;
    return max(oct, dod) * max(uCrystal.x, 0.05);
}

float bladeSDF(vec3 p, int i, float zBase) {
    float a0 = float(i) * (TAU / 6.0);
    float close = uBlade[i];
    vec2 pivot = vec2(cos(a0), sin(a0)) * 1.04;
    vec2 q = p.xy - pivot;
    q = rot(-(a0 + 0.35 + close * 1.02)) * q;                               // swing about the pivot
    // crescent blade: inside a big circle, outside a smaller offset circle
    float d2 = max(length(q - vec2(-0.18, 0.62)) - 0.74, -(length(q - vec2(0.28, 0.98)) - 0.72));
    d2 = max(d2, length(q) - 1.34);
    float z = p.z - (zBase + 0.02 + float(i) * 0.011);
    vec2 w = vec2(d2, abs(z) - 0.0055);
    return min(max(w.x, w.y), 0.0) + length(max(w, 0.0)) - 0.002;
}

float L6Lock(vec3 p, out float boltD, out float bladeD) {
    vec3 q = p - vec3(0.0, 0.0, uLayerZ[5]);
    float d = sdRing(q, 1.24, vec2(0.13, 0.055), 0.022);                    // housing r 1.11..1.37
    float id; vec2 pr = polarRep(rot(PI * 0.25) * q.xy, 4.0, id);
    d = max(d, -sdBox(vec3(pr.x - 1.24, pr.y, q.z), vec3(0.2, 0.05, 0.03))); // bolt channels
    float rb = mix(1.5, 1.2, uBolt);
    boltD = sdBox(vec3(pr.x - rb, pr.y, q.z), vec3(0.11, 0.032, 0.022)) - 0.006;
    boltD = min(boltD, sdCyl(vec3(pr.x - (rb + 0.15), pr.y, q.z - 0.045), 0.03, 0.02)); // lock cylinder cap
    float b = 1e5;
    if (length(q.xy) < 1.45 && abs(q.z) < 0.15) {
        for (int i = 0; i < 6; i++) b = min(b, bladeSDF(p, i, uLayerZ[5]));
    }
    bladeD = b;
    return d;
}

vec2 opU(vec2 a, float d, float id) { return d < a.x ? vec2(d, id) : a; }

vec2 map(vec3 p, bool withCrystal) {
    float nodeD, counterD, boltD, bladeD;
    vec2 res = vec2(L1Base(p), 1.0);
    res = opU(res, Struts(p), 2.0);
    res = opU(res, L2Circuit(p, nodeD), 3.0);
    res = opU(res, nodeD, 10.0);
    res = opU(res, L3Rotor(p, counterD), 4.0);
    res = opU(res, counterD, 5.0);
    if (withCrystal) res = opU(res, sdCrystal(p), 6.0);
    res = opU(res, L6Lock(p, boltD, bladeD), 7.0);
    res = opU(res, boltD, 8.0);
    res = opU(res, bladeD, 9.0);
    return res;
}

vec3 calcNormal(vec3 p, bool wc) {
    const vec2 e = vec2(0.0012, -0.0012);
    return normalize(e.xyy * map(p + e.xyy, wc).x + e.yyx * map(p + e.yyx, wc).x +
                     e.yxy * map(p + e.yxy, wc).x + e.xxx * map(p + e.xxx, wc).x);
}

// Ray against the bounding cylinder of the whole stack.
vec2 bounds(vec3 ro, vec3 rd) {
    float z0 = uLayerZ[0] - 0.2, z1 = uLayerZ[5] + 0.2;
    float tz0 = (z0 - ro.z) / rd.z, tz1 = (z1 - ro.z) / rd.z;
    float tn = min(tz0, tz1), tf = max(tz0, tz1);
    float a = dot(rd.xy, rd.xy), b = dot(ro.xy, rd.xy), c = dot(ro.xy, ro.xy) - 2.05 * 2.05;
    float h = b * b - a * c;
    if (h < 0.0) return vec2(-1.0);
    h = sqrt(h);
    tn = max(tn, (-b - h) / a); tf = min(tf, (-b + h) / a);
    return vec2(max(tn, 0.0), tf);
}

vec2 march(vec3 ro, vec3 rd, float tmin, float tmax, bool wc) {
    float t = tmin;
    for (int i = 0; i < STEPS; i++) {
        vec2 h = map(ro + rd * t, wc);
        if (h.x < 0.0006 * t) return vec2(t, h.y);
        t += h.x * 0.9;
        if (t > tmax) break;
    }
    return vec2(-1.0, 0.0);
}

// ---------------------------------------------------------------- lighting
vec3 env(vec3 d) {
    d = uEnvRot * d;
    // Procedural studio: near-black room, a broad overhead softbox in front of the core, a key spot
    // upper-left, a thin horizontal strip, a vertical kicker on the right and an accent rim behind.
    vec3 c = vec3(0.006, 0.006, 0.008) + vec3(0.03, 0.03, 0.038) * smoothstep(-0.3, 1.0, d.y);
    // front card below the lens axis: what the camera-facing faces mirror (gradient sweep across discs)
    float card = dot(d, normalize(vec3(0.2, -0.32, 0.93)));
    c += vec3(0.5, 0.51, 0.56) * smoothstep(0.78, 0.97, card);
    float soft = dot(d, normalize(vec3(-0.15, 0.62, 0.77)));
    c += vec3(0.62, 0.63, 0.68) * smoothstep(0.80, 0.93, soft);
    vec3 kd = normalize(vec3(-0.45, 0.62, 0.65));
    float k = max(dot(d, kd), 0.0);
    c += vec3(1.0, 0.97, 0.93) * (smoothstep(0.965, 0.985, k) * 6.0 + pow(k, 24.0) * 0.5);
    float strip = smoothstep(0.03, 0.0, abs(d.y - 0.12 - 0.08 * d.x)) * smoothstep(-0.1, 0.7, d.z);
    c += vec3(0.85, 0.88, 1.0) * strip * 2.4;
    float kick = smoothstep(0.05, 0.0, abs(d.x - 0.78)) * smoothstep(-0.4, 0.3, d.y) * step(0.0, d.z);
    c += vec3(0.7, 0.75, 0.9) * kick * 1.4;
    float rim = pow(max(dot(d, normalize(vec3(0.55, -0.25, -0.8))), 0.0), 6.0);
    c += uAccent * rim * 1.6;
    return c * (0.55 + 0.45 * uWake);
}

float softShadow(vec3 ro, vec3 rd) {
#if SHADOW_STEPS > 0
    float res = 1.0, t = 0.02;
    for (int i = 0; i < SHADOW_STEPS; i++) {
        float h = map(ro + rd * t, true).x;
        res = min(res, 10.0 * h / t);
        t += clamp(h, 0.02, 0.25);
        if (res < 0.01 || t > 3.0) break;
    }
    return clamp(res, 0.0, 1.0);
#else
    return 1.0;
#endif
}

float ambientOcc(vec3 p, vec3 n) {
    float o = 0.0, s = 1.0;
    for (int i = 1; i <= 4; i++) {
        float h = 0.025 * float(i * i);
        o += (h - map(p + n * h, true).x) * s;
        s *= 0.7;
    }
    return clamp(1.0 - 2.4 * o, 0.0, 1.0);
}

float ggx(float nh, float r) { float a = r * r; float a2 = a * a; float d = nh * nh * (a2 - 1.0) + 1.0; return a2 / (PI * d * d); }
vec3 fresnel(float c, vec3 f0) { return f0 + (1.0 - f0) * pow(1.0 - c, 5.0); }

struct Mat { vec3 albedo; float metal; float rough; vec3 emit; };

// Procedural circuit traces on the L2 plate (polar). Returns emissive mask with travelling pulses.
float circuit(vec2 xy) {
    float r = length(xy), a = atan(xy.y, xy.x);
    float n = 24.0, cell = floor(a / TAU * n);
    float ac = (fract(a / TAU * n) - 0.5) * TAU / n * r;                      // arc distance to spoke
    float h = hash(vec2(cell, 3.0));
    float spokeLen = mix(0.62, 1.46, h);
    float spoke = smoothstep(0.006, 0.0, abs(ac)) * step(r, spokeLen) * step(0.56, r);
    float ringR = 0.7 + floor(h * 4.0) * 0.18;
    float arc = smoothstep(0.005, 0.0, abs(r - ringR)) * step(fract(a / TAU * n), 0.62);
    float pad = smoothstep(0.022, 0.012, length(vec2(ac, r - spokeLen)));
    float m = max(max(spoke, arc), pad);
    float pulse = pow(fract(r * 1.4 - uPulse * 0.9 + h * 0.6), 18.0) * 3.0;
    return m * (0.18 + pulse);
}

Mat material(float id, vec3 p, vec3 n) {
    Mat m = Mat(vec3(0.04), 1.0, 0.4, vec3(0.0));
    float r = length(p.xy);
    if (id < 1.5) {                                   // base: black anodised, brushed rings
        float br = 0.5 + 0.5 * sin(r * 260.0);
        m = Mat(vec3(0.16 + 0.05 * br), 1.0, 0.34 + 0.14 * br, vec3(0.0));
    } else if (id < 2.5) {                            // struts: chrome
        m = Mat(vec3(0.62), 1.0, 0.16, vec3(0.0));
    } else if (id < 3.5) {                            // circuit plate: smoked ceramic + traces
        float c = n.z > 0.5 ? circuit(p.xy) : 0.0;
        m = Mat(vec3(0.03), 0.0, 0.2, uAccent * c * uCircuit * 2.4);
    } else if (id < 4.5) {                            // main rotor: satin silver
        m = Mat(vec3(0.78, 0.78, 0.8), 1.0, 0.27, vec3(0.0));
        float ch = smoothstep(0.012, 0.0, abs(length(p.xy) - 1.3)) * step(0.0, n.z - 0.6);
        m.emit = uAccent * ch * uCircuit * 1.5;
    } else if (id < 5.5) {                            // counter rotor: gunmetal, glowing slot edges
        m = Mat(vec3(0.3, 0.3, 0.34), 1.0, 0.33, vec3(0.0));
        m.emit = uAccent * smoothstep(0.05, 0.0, abs(length(p.xy) - 0.88) - 0.03) * 0.25 * uCircuit;
    } else if (id < 7.5) {                            // housing: titanium
        m = Mat(vec3(0.5, 0.5, 0.53), 1.0, 0.3, vec3(0.0));
    } else if (id < 8.5) {                            // bolts: polished, tip glows when engaged
        m = Mat(vec3(0.92), 1.0, 0.1, vec3(0.0));
        m.emit = uAccent * smoothstep(1.3, 1.1, r) * uLock * 2.5;
    } else if (id < 9.5) {                            // blades: glossy obsidian
        m = Mat(vec3(0.2, 0.2, 0.23), 1.0, 0.14, vec3(0.0));
    } else {                                          // nodes
        m = Mat(vec3(0.6), 1.0, 0.2, uAccent * (0.4 + 2.5 * pow(0.5 + 0.5 * sin(uPulse * 6.0 + p.x * 3.0), 6.0)) * uCircuit);
    }
    return m;
}

vec3 shade(vec3 p, vec3 rd, float id, vec3 n, bool full) {
    Mat m = material(id, p, n);
    vec3 v = -rd;
    vec3 f0 = mix(vec3(0.04), m.albedo, m.metal);
    float nv = max(dot(n, v), 1e-3);
    vec3 F = fresnel(nv, f0);
    float ao = full ? ambientOcc(p, n) : 0.8;
    vec3 col = vec3(0.0);
    // key light
    vec3 L = transpose(uEnvRot) * normalize(vec3(-0.45, 0.62, 0.65));
    vec3 H = normalize(L + v);
    float nl = max(dot(n, L), 0.0);
    float sh = full ? softShadow(p + n * 0.004, L) : 1.0;
    vec3 kd = (1.0 - F) * (1.0 - m.metal) * m.albedo / PI;
    vec3 spec = ggx(max(dot(n, H), 0.0), max(m.rough, 0.2)) * fresnel(max(dot(H, v), 0.0), f0) / (4.0 * nv + 1e-3);
    col += (kd + spec) * nl * sh * vec3(2.2, 2.12, 2.05);
    // rim light (behind, accent)
    vec3 L2 = transpose(uEnvRot) * normalize(vec3(0.6, -0.3, -0.75));
    vec3 H2 = normalize(L2 + v);
    col += ggx(max(dot(n, H2), 0.0), max(m.rough, 0.12)) * max(dot(n, L2), 0.0) * uAccent * 0.18;
    // environment reflection (roughness fades to an averaged lobe)
    vec3 R = reflect(rd, n);
    vec3 e = mix(env(R), env(normalize(n + R)) * 0.45, m.rough * m.rough * 1.6);
    col += e * F * ao;
    col += m.albedo * (1.0 - m.metal) * 0.02 * ao;
    col += m.emit;
    // scan plane: a thin bright contour where surfaces cross the sweeping z plane
    col += uAccent * uScan * smoothstep(0.012, 0.0, abs(p.z - uScanZ)) * 3.0;
    return col * (0.45 + 0.55 * uWake);
}

// ---------------------------------------------------------------- glass + HUD (layer 7, analytic plane)
vec3 glassHud(vec3 ro, vec3 rd, float tScene, inout vec3 col) {
    float z7 = uLayerZ[6];
    float t = (z7 - ro.z) / rd.z;
    if (t <= 0.0 || (tScene > 0.0 && t > tScene)) return col;
    vec3 p = ro + rd * t;
    float r = length(p.xy);
    if (r > 1.62) return col;
    float a = atan(p.y, p.x);
    float edge = smoothstep(1.62, 1.6, r);
    vec3 n = vec3(0.0, 0.0, 1.0);
    float F = 0.04 + 0.96 * pow(1.0 - abs(dot(-rd, n)), 5.0);
    col *= mix(1.0, 0.9, edge);
    col += env(reflect(rd, n)) * F * 0.9 * edge;
    // bevelled rim catches light
    col += vec3(0.9, 0.92, 1.0) * smoothstep(0.02, 0.0, abs(r - 1.6)) * (0.6 + 1.6 * uRelease) * uWake;
    // highlight sweep across the glass
    float sw = smoothstep(0.08, 0.0, abs(dot(p.xy, normalize(vec2(1.0, 0.6))) - mix(-1.8, 1.8, uSweep)));
    col += vec3(0.9, 0.9, 1.0) * sw * 0.55 * edge;
    // HUD: fine tick ring, progress arc, micro data bars, crosshair
    float hud = 0.0;
    float tick = step(abs(fract(a / TAU * 120.0) - 0.5), 0.09) * step(1.5, r) * step(r, 1.54 + 0.03 * step(fract(a / TAU * 12.0), 0.08));
    hud += tick * 0.5;
    float ang = fract((a + PI * 0.5) / TAU);
    float arc = smoothstep(0.006, 0.0, abs(r - 1.455)) * step(ang, uHud);
    hud += arc * 1.4;
    for (int k = 0; k < 3; k++) {
        float ac = 2.2 + float(k) * 1.9;
        vec2 c = vec2(cos(ac), sin(ac)) * 1.36;
        vec2 dlt = rot(-ac) * (p.xy - c);
        float bars = step(abs(dlt.y), 0.06) * step(abs(dlt.x), 0.004 + 0.012 * step(0.5, fract(dlt.y * 40.0 + float(k) + floor(uTime * 3.0) * 0.37)));
        hud += bars * uHud * 0.8;
    }
    hud += smoothstep(0.0025, 0.0, min(abs(p.x), abs(p.y))) * step(1.2, r) * step(r, 1.42) * 0.5;
    col += mix(vec3(0.85, 0.87, 0.95), uAccent, 0.5) * hud * uWake * edge;
    return col;
}

void main() {
    vec2 ndc = vUv * 2.0 - 1.0;
    vec3 rd = normalize(uCamRot * vec3(ndc * uTan, 1.0));
    vec3 ro = uCamPos;
    if (uErr > 0.0) ro += uCamRot * vec3(sin(uTime * 83.0), cos(uTime * 67.0), 0.0) * 0.012 * uErr;
    vec3 col = vec3(0.0);
    // background: AMOLED black with a faint accent haze behind the core
    float haze = exp(-3.0 * dot(ndc * vec2(uRes.x / uRes.y, 1.0), ndc * vec2(uRes.x / uRes.y, 1.0)));
    col += uAccent * haze * 0.018 * uWake;

    float tHit = -1.0, viewDepth = uNearFar.y;
    vec2 b = bounds(ro, rd);
    if (b.y > b.x) {
        vec2 h = march(ro, rd, b.x, b.y, true);
        if (h.x > 0.0) {
            tHit = h.x;
            vec3 p = ro + rd * h.x;
            if (h.y > 5.5 && h.y < 6.5) {
                // L4 crystal: reflection + refraction through the gem + inner glow
                vec3 n = calcNormal(p, true);
                float F = 0.05 + 0.95 * pow(1.0 - max(dot(n, -rd), 0.0), 5.0);
                vec3 rr = refract(rd, n, 1.0 / 1.65);
                // travel inside to the exit facet
                float ti = 0.01, glow = 0.0;
                vec3 c0 = vec3(0.0, 0.0, uLayerZ[3]);
                for (int i = 0; i < 14; i++) {
                    vec3 q = p + rr * ti;
                    float d = -sdCrystal(q);
                    glow += exp(-14.0 * dot(q - c0, q - c0)) * 0.08;
                    if (d < 0.001) break;
                    ti += max(d, 0.01);
                }
                vec3 pe = p + rr * ti;
                vec3 ne = -calcNormal(pe, true);
                vec3 ro2 = refract(rr, ne, 1.65);
                if (dot(ro2, ro2) < 0.01) ro2 = reflect(rr, ne);
                vec3 behind = vec3(0.0);
                vec2 b2 = bounds(pe, ro2);
                vec2 h2 = march(pe + ro2 * 0.01, ro2, 0.0, max(b2.y, 0.0), false);
                if (h2.x > 0.0) {
                    vec3 p2 = pe + ro2 * (0.01 + h2.x);
                    behind = shade(p2, ro2, h2.y, calcNormal(p2, false), false);
                } else {
                    behind = env(ro2) * 0.3;
                }
                vec3 tint = mix(vec3(1.0), uAccent, 0.45);
                // facet edges: bright where the normal changes quickly
                float facet = 1.0 - smoothstep(0.0, 0.2, length(n - calcNormal(p + rd * 0.006, true)));
                col = behind * tint * (1.0 - F) * 0.9 + env(reflect(rd, n)) * F * 1.6
                    + uAccent * glow * uCrystal.w * (2.0 + 6.0 * uRelease) + mix(vec3(0.9, 0.92, 1.0), uAccent, 0.4) * (1.0 - facet) * (0.5 + 1.5 * uCrystal.w);
            } else {
                vec3 n = calcNormal(p, true);
                col = shade(p, rd, h.y, n, true);
            }
            viewDepth = dot(p - uCamPos, uCamRot[2]);
        }
    }
    col = glassHud(ro, rd, tHit, col);
    // release flash: radial bloom feed from the core
    col += uAccent * uRelease * 0.35 * exp(-6.0 * length(ndc * vec2(uRes.x / uRes.y, 1.0)));

    float n = uNearFar.x, f = uNearFar.y;
    float zc = clamp(viewDepth, n, f);
    float ndcZ = (f + n) / (f - n) - (2.0 * f * n) / ((f - n) * zc);
    gl_FragDepth = tHit > 0.0 ? ndcZ * 0.5 + 0.5 : 1.0;
    fragColor = vec4(min(col, vec3(12.0)), viewDepth);   // firefly clamp keeps bloom stable on tiny glints
}
