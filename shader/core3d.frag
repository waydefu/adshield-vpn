// AdShield 3D home core: the CoreStaticView design as real geometry. One pass, no textures, no FBO.
// Host prepends "#version 300 es" and precision. Output is premultiplied so the app background shows through.
// Units: status ring radius = 1, face normal = +z, key light from the top left like CoreStaticView.
out vec4 fragColor;
uniform vec2 uRes;
uniform int uAA;          // samples per axis: 1 while moving, 2 at rest
uniform float uLit[12];   // status ring segments, clockwise from the top
uniform float uRise[12];  // 1 seated in the channel, 0 sunk into the body (an open gap)
uniform vec4 uGem;        // x lift, y spin (rad), z glow, w flash
uniform vec4 uGlyph;      // weights: power, shield, bars, alert
uniform vec3 uTone;       // linear state colour
uniform vec2 uCam;        // pitch, yaw (rad)
uniform vec3 uGimbal;     // tilt of the nested rings, outermost first (rad); 0 lies flat
uniform vec2 uLock;       // x floor iris (0 shut, 1 open), y rotor click (rad)

const float TAU = 6.2831853;
const vec3 KEY = vec3(-0.50, 0.58, 0.643);

mat2 g0, g1, g2;          // uGimbal as rotations, set once per pixel

mat2 rot(float a) { float c = cos(a), s = sin(a); return mat2(c, -s, s, c); }
float smax(float a, float b, float k) { float h = max(k - abs(a - b), 0.0) / k; return max(a, b) + h * h * k * 0.25; }

// Clockwise angle from the top, in segments (0..12).
float dial(vec2 p) { return fract(atan(p.x, p.y) / TAU) * 12.0; }

float box(vec3 q, vec3 b) { q = abs(q) - b; return length(max(q, 0.0)) + min(max(q.x, max(q.y, q.z)), 0.0); }
// Angle within one of n cells around the dial, in radians, 0 at the cell centre.
float cell(vec2 p, float n) { return (fract(atan(p.x, p.y) / TAU * n) - 0.5) * TAU / n; }

// The same from an angle that is already known, in turns.
float cellAt(float w, float n) { return (fract(w * n) - 0.5) * TAU / n; }

// Twelve machined blocks with slanted ends and a chamfered top; light only leaves through a slit.
float ring(vec3 p, float w) {
    float r = length(p.xy) - 1.0, z = p.z - 0.02 + (1.0 - uRise[int(fract(w) * 12.0) % 12]) * 0.26;
    float a = cellAt(w, 12.0) + r * 0.55;
    float d = box(vec3(a, r, z), vec3(0.222, 0.078, 0.07));
    d = max(d, (abs(r) + z - 0.115) * 0.7071);
    return max(d, -box(vec3(a, r, z - 0.07), vec3(0.19, 0.021, 0.022)));
}

float body(vec3 p, float w) {
    float r = length(p.xy);
    float d = max(r - 1.13, abs(p.z + 0.24) - 0.24);
    d = max(d, -max(r - 0.875, -0.14 - p.z));                       // stepped well
    d = max(d, -max(r - 0.66, -0.30 - p.z));
    d = max(d, uLock.x * 0.88 - r);                                 // floor iris, opens for the rings
    d = max(d, (r - 1.13 + p.z + 0.03) * 0.7071);                   // hard chamfer
    d = max(d, -max(abs(r - 1.0) - 0.092, -0.10 - p.z));            // ring channel
    float f = max(abs(r - 1.20) - 0.17, abs(p.z + 0.2) - 0.05);     // flange with six cut-outs
    float a = cellAt(w, 6.0);
    f = max(f, -max(abs(a) * r - 0.13 - (r - 1.3) * 0.6, 1.30 - r));
    a = cellAt(w + 0.5 / 72.0, 72.0);
    float major = step(abs(fract(w * 12.0 + 0.5) - 0.5), 0.08);
    d = min(d, box(vec3(a * r, r - 1.225 + 0.015 * major, p.z + 0.15), vec3(0.006 + 0.004 * major, 0.03 + 0.02 * major, 0.012)));
    return min(d, f);
}

float band(vec3 p, float r, float w, float h) { return max(abs(length(p.xy) - r) - w, abs(p.z) - h); }

// Three nested rings on crossed axes, each carried by the one outside it, like an armillary sphere.
// Flat they fill the well; the toothed middle one turns against the gem and clicks one tooth when it locks.
vec3 rings(vec3 p) {
    p.z += 0.115;
    p.yz = g0 * p.yz;
    float a = min(band(p, 0.840, 0.023, 0.035), length(p - vec3(0.0, sign(p.y) * 0.80, 0.0)) - 0.028);
    p.xz = g1 * p.xz;
    float b = length(p - vec3(sign(p.x) * 0.69, 0.0, 0.0)) - 0.024;
    vec3 q = p;
    q.xy = rot(-uGem.y * 1.5 - uLock.y) * q.xy;
    float t = band(q, 0.742, 0.042, 0.035), r = length(q.xy);
    t = max(t, -max(abs(cell(q.xy, 36.0)) * r - 0.022, 0.762 - r));
    t = max(t, -max(abs(cell(q.xy, 3.0)) - 0.09, abs(r - 0.755) - 0.030));
    p.yz = g2 * p.yz;
    return vec3(a, min(t, b), band(p, 0.655, 0.016, 0.028));
}

// Engraved light on the smooth rings: degree marks on the outer one, a fine line around the inner one.
float engraving(vec3 p) {
    p.z += 0.115;
    p.yz = g0 * p.yz;
    float r = length(p.xy), a = abs(cell(p.xy, 72.0)) * r;
    if (abs(r - 0.840) < 0.028 && abs(p.z) < 0.04) return smoothstep(0.007, 0.003, a);
    p.xz = g1 * p.xz;
    p.yz = g2 * p.yz;
    r = length(p.xy);
    if (abs(r - 0.655) > 0.02 || abs(p.z) > 0.032) return 0.0;
    return smoothstep(0.009, 0.004, min(abs(r - 0.655), abs(p.z)));
}

float hex(vec2 p, float r) { p = abs(p); return max(p.x, dot(p, vec2(0.5, 0.8660254))) - r; }

vec3 gemSpace(vec3 p) { p.z -= 0.02 + 0.16 * uGem.x; p.xy = rot(uGem.y) * p.xy; return p; }

float gem(vec3 p) {
    p = gemSpace(p);
    float h = hex(p.xy, 0.0);
    float d = max(h - 0.47, (h - 0.47) * 0.64 + (p.z - 0.02) * 0.77); // girdle and crown bevel
    d = max(d, (h - 0.47) * 0.55 - (p.z + 0.03) * 0.835);             // pavilion
    return max(d, abs(p.z + 0.04) - 0.17);
}

float seg(vec2 p, vec2 a, vec2 b) { p -= a; b -= a; return length(p - b * clamp(dot(p, b) / dot(b, b), 0.0, 1.0)); }

// The symbol with the most weight, and how far it is out: the old one sinks into the gem before the new one rises.
float shown() { return max(max(uGlyph.x, uGlyph.y), max(uGlyph.z, uGlyph.w)); }
float risen() { return smoothstep(0.52, 0.94, shown()); }

// Its stroke distance on the gem table.
float glyph(vec2 p) {
    p /= 0.225;
    vec2 q = vec2(abs(p.x), p.y);
    float w = shown(), d;
    if (uGlyph.x == w) d = min(max(abs(length(p) - 0.95), (p.y - q.x * 1.5) * 0.55), max(q.x, abs(p.y - 0.75) - 0.45));
    else if (uGlyph.y == w) {
        d = max(max(q.x - 0.88, dot(q - vec2(0.0, 1.12), vec2(0.42, 0.907))), dot(q - vec2(0.88, -0.12), vec2(0.755, -0.656)));
        d = min(abs(d), min(seg(p, vec2(-0.40, 0.02), vec2(-0.08, -0.32)), seg(p, vec2(-0.08, -0.32), vec2(0.42, 0.36))));
    } else if (uGlyph.z == w) d = max(abs(q.x - 0.42), abs(q.y) - 0.8);
    else {
        d = abs(max(q.x * 0.866 + (p.y + 0.25) * 0.5, -p.y - 0.25) - 0.62);
        d = min(d, min(seg(p, vec2(0.0, 0.34), vec2(0.0, -0.18)), length(p - vec2(0.0, -0.52)) - 0.02));
    }
    return (d - 0.088) * 0.225;
}

float symbol(vec3 p) {
    float z = p.z - 0.15 - 0.16 * uGem.x + 0.034 * (1.0 - risen());
    return length(max(vec2(glyph(p.xy), abs(z) - 0.012), 0.0)) - 0.002;
}

vec2 un(vec2 a, float d, float id) { return d < a.x ? vec2(d, id) : a; }

vec2 map(vec3 p) {
    float w = atan(p.x, p.y) / TAU;
    vec2 h = un(vec2(body(p, w), 1.0), ring(p, w), 2.0);
    float s = length(p + vec3(0, 0, 0.115)) - 0.87;
    if (s > 0.12) return un(h, s, 5.0);
    vec3 k = rings(p);
    h = un(h, min(k.x, min(k.y, k.z)), 5.0);
    float g = length(p) - 0.62;
    if (g > 0.15) return un(h, g, 3.0);
    return un(un(h, gem(p), 3.0), symbol(p), 4.0);
}

vec3 normal(vec3 p) {
    const vec2 e = vec2(1, -1) * 0.0008;
    return normalize(e.xyy * map(p + e.xyy).x + e.yyx * map(p + e.yyx).x + e.yxy * map(p + e.yxy).x + e.xxx * map(p + e.xxx).x);
}

// Dark studio: one broad softbox at the top left, a thin strip on the right, faint sky.
vec3 env(vec3 d, float rough) {
    float w = 0.04 + rough * 0.5;
    float box = smoothstep(0.86 - w, 0.90 + w * 0.6, dot(d, KEY));
    float strip = smoothstep(0.10 + w, 0.02, abs(d.x - 0.72)) * smoothstep(-0.5, 0.5, d.y + d.z);
    float horizon = smoothstep(0.30 + w, 0.0, abs(d.y + 0.30)) * smoothstep(0.95, 0.2, d.z); // low bounce card
    return vec3(0.016, 0.016, 0.021) + vec3(0.055, 0.057, 0.070) * smoothstep(-0.2, 1.0, d.y) + vec3(0.20, 0.19, 0.18) * horizon
         + vec3(1.0, 0.98, 0.95) * box * mix(2.4, 0.7, rough) + vec3(0.55, 0.6, 0.75) * strip * mix(0.5, 0.12, rough);
}

float shadow(vec3 p) {
    float s = 1.0, t = 0.03;
    for (int i = 0; i < 14; i++) {
        float h = map(p + KEY * t).x;
        s = min(s, 7.0 * h / t);
        t += clamp(h, 0.03, 0.16);
        if (s < 0.02) break;
    }
    return clamp(s, 0.0, 1.0);
}

float occlusion(vec3 p, vec3 n) {
    float o = 0.0;
    for (int i = 1; i < 4; i++) { float h = 0.06 * float(i); o += (h - map(p + n * h).x) / float(i); }
    return clamp(1.0 - 3.9 * o, 0.0, 1.0);
}

float litAt(vec2 p) {
    float s = dial(p) - 0.5;
    int i = int(floor(s) + 12.0) % 12;
    return mix(uLit[i], uLit[(i + 1) % 12], smoothstep(0.0, 1.0, fract(s)));
}

vec3 spill(vec3 p, vec3 n) { // light the ring and the gem throw on their surroundings
    float r = max(length(p.xy), 1e-3);
    vec3 v = vec3(p.xy / r * (1.0 - r), 0.05 - p.z);
    float d2 = dot(v, v);
    float a = litAt(p.xy) * max(dot(n, v) / sqrt(d2 + 1e-4) * 0.8 + 0.2, 0.0) / (1.0 + 34.0 * d2 + 90.0 * d2 * d2) * 0.42;
    vec3 g = vec3(0, 0, 0.05) - p;
    a += uGem.z * max(dot(n, normalize(g)), 0.0) * 0.10 / (0.4 + 5.0 * dot(g, g));
    return uTone * a * (1.0 + 2.0 * uGem.w);
}

// Etched traces on the well floor: spokes with a jog and a pad, fed from the ring towards the gem.
float traces(vec2 p) {
    float r = length(p), k = floor(atan(p.x, p.y) / TAU * 24.0), a = cell(p, 24.0) * r;
    float odd = mod(k, 2.0), stop = odd > 0.5 ? 0.50 : 0.56;
    a += odd * clamp(0.6 - r, 0.0, 0.04) - 0.02 * odd;
    float line = smoothstep(0.007, 0.003, abs(a)) * step(stop, r);
    float pad = smoothstep(0.018, 0.013, length(vec2(a, r - stop)));
    return max(line, pad);
}

// Lathe-turned metal: grooves run around the dial, so a light smears into a fan across them.
float fan(vec3 t, vec3 n, vec3 h, float k) {
    float th = dot(t, h);
    return pow(max(1.0 - th * th, 0.0), k) * pow(max(dot(n, h), 0.0), 6.0);
}

const vec2 LAMP = vec2(-0.65, 0.76);   // where the key stands, seen from above

// Engine-turned braid on the flange: three waves woven around the dial. x is the line, y how much its slope
// faces the light, so the strands flash and fall dark by turns instead of looking printed.
vec2 guilloche(vec2 p) {
    float l = length(p), r = l - 1.315, a = atan(p.x, p.y) * 36.0, px = 3.0 / uRes.y, d = 1.0, slope = 0.0;
    for (int i = 0; i < 3; i++) {
        float f = a + float(i) * TAU / 3.0, e = abs(r - 0.026 * sin(f));
        if (e < d) { d = e; slope = 0.72 * cos(f); }
    }
    vec2 n = normalize(p / l - slope * vec2(p.y, -p.x) / l);
    float lobe = smoothstep(0.150, 0.175, abs(cell(p, 6.0)) * 1.3);  // stops short of the cut-outs
    return vec2(smoothstep(0.004 + px, 0.002, d) * step(abs(r), 0.036) * lobe, pow(abs(dot(n, LAMP)), 3.0));
}

// The gem lighting up sends one ring of light outwards. Its place follows the glow, its strength the flash.
float wave(float r) {
    if (uGem.w <= 0.0) return 0.0;
    float d = (r - 0.35 - 1.3 * uGem.z) / 0.085;
    return uGem.w * exp(-d * d);
}

// The pavilion star seen through the table. Each colour gets its own index, which splits the edges a little.
float star3(vec2 p, vec3 rd, float eta) {
    vec3 v = refract(rd, vec3(0.0, 0.0, 1.0), eta);
    vec2 q = rot(uGem.y) * (p + v.xy / -v.z * 0.16);
    float k = (floor(atan(q.x, q.y) / TAU * 12.0) + 0.5) * TAU / 12.0;
    float outer = step(0.17, hex(q, 0.0));                               // a second row of facets, half a step round
    k += outer * TAU / 24.0;
    vec3 n = normalize(vec3(vec2(sin(k), cos(k)) * rot(uGem.y) * (0.42 - 0.14 * outer), 1.0));
    float facet = pow(max(dot(reflect(rd, n), KEY), 0.0), 5.0) * smoothstep(0.34, 0.10, hex(q, 0.0));
    float ray = smoothstep(0.004 + 3.0 / uRes.y, 0.0, abs(cell(rot(TAU / 24.0) * q, 12.0)) * length(q));
    return 0.45 * facet + 0.12 * ray;
}

// Polished glass table: a crisp softbox at the top left on a faintly domed surface, so it slides as the view turns.
float gloss(vec2 p, vec3 rd) {
    vec3 r = reflect(rd, normalize(vec3(p * 1.1, 1.0)));
    vec2 a = vec2(dot(r, vec3(0.927, 0.373, 0.0)), dot(r, vec3(0.232, -0.576, 0.784)));
    float e = 0.012 + 6.0 / uRes.y;
    float pane = smoothstep(0.34 + e, 0.34 - e, abs(a.x)) * smoothstep(0.17 + e, 0.17 - e, abs(a.y));
    return pane * mix(0.35, 1.0, smoothstep(0.17, -0.17, a.y)) * step(0.0, r.z);
}

vec3 shade(vec3 p, vec3 rd, float id) {
    vec3 n = normal(p);
    float rim = length(p.xy);
    if (id < 1.5 && rim > 1.097 && rim < 1.137 && p.z > -0.145) { // coin-edge fluting, in the normal only
        n = normalize(n + 0.45 * sin(atan(p.x, p.y) * 120.0) * vec3(p.y, -p.x, 0.0) / rim);
    }
    vec3 r = reflect(rd, n);
    float nv = max(-dot(n, rd), 0.0), fr = pow(1.0 - nv, 5.0);
    float ao = occlusion(p, n), nl = max(dot(n, KEY), 0.0), rad = length(p.xy);
    float power = clamp(uGem.z, 0.0, 1.0), boost = 1.0 + 1.5 * uGem.w;
    if (id > 3.5 && id < 4.5) return mix(vec3(0.55, 0.56, 0.60), vec3(0.92), power) * (0.85 + 0.15 * nl) * mix(0.04, 1.0, risen());
    if (id > 2.5 && id < 3.5) { // obsidian gem: black faces, light only along the cut edges
        vec3 q = gemSpace(p);
        float h = hex(q.xy, 0.0), v = abs(fract(atan(q.x, q.y) / TAU * 6.0 + 0.5) - 0.5) * TAU / 6.0 * length(q.xy);
        float top = step(0.9, n.z), e = smoothstep(0.013, 0.005, abs(h - 0.335));
        e = max(e, smoothstep(0.011, 0.004, abs(h - 0.462)) * 0.9);
        e = max(e, smoothstep(0.009, 0.003, v) * step(0.335, h) * 0.8);
        float px = 3.0 / uRes.y, u = clamp((h - 0.335) / 0.127, 0.0, 1.0);
        float cut = u * 0.267 - abs(sin(cell(q.xy, 6.0))) * length(q.xy);      // star facets split the crown
        e = max(e, smoothstep(0.004 + px, 0.002, abs(cut) * 0.43) * step(0.335, h) * step(h, 0.462) * 0.45);
        vec3 star = vec3(0.0);
        if (top > 0.5 && h < 0.335) star = vec3(star3(p.xy, rd, 0.590), star3(p.xy, rd, 0.620), star3(p.xy, rd, 0.650));
        float halo = exp(-abs(h - 0.335) * 26.0) * 0.16 + (1.0 - top) * 0.02;
        // every crown facet leans its own way, so they flash in turn
        float lean = sign(cell(q.xy, 6.0)) * step(cut, 0.0) * (1.0 - top);
        vec2 face = normalize(n.xy + 0.24 * lean * vec2(p.y, -p.x) / max(rad, 1e-3) + vec2(1e-4));
        float hit = smoothstep(0.80, 0.97, dot(face, LAMP)) + 0.35 * smoothstep(0.90, 0.99, dot(face, vec2(0.94, -0.34)));
        vec3 c = vec3(0.009, 0.009, 0.012) + env(r, 0.05) * (0.05 + 0.95 * fr) * mix(0.6, 0.45, top);
        float inside = top * smoothstep(0.335, 0.322, h);
        c += vec3(0.95, 0.98, 1.0) * 0.17 * gloss(p.xy, rd) * inside;
        float pool = clamp(dot(p.xy, vec2(0.62, -0.78)) / 0.36, 0.0, 1.0) * inside;   // light gathered opposite the key
        // like a dark cut stone: a few facets answer the light whole, their neighbours stay black
        float lamp = max(dot(p.xy / max(rad, 1e-3), LAMP), 0.0);
        c += (1.0 - top) * hit * (0.55 + 0.45 * u) * (vec3(0.30, 0.31, 0.33) + uTone * 0.20 * power);
        c += vec3(1.0, 0.99, 0.97) * 0.55 * e * pow(lamp, 6.0);                 // cut edges glint towards the key
        vec3 inner = mix(vec3(0.10, 0.10, 0.12), uTone * 0.55 + 0.05, power) * (star + 0.55 * pool * pool * pool);
        return c * mix(0.5, 1.0, ao) + inner + mix(vec3(0.12, 0.12, 0.145) * e, uTone * (e * 1.5 + halo) * boost, power);
    }
    float tick = step(1.18, rad) * step(-0.145, p.z), turned = fract(sin(dot(floor(p.xy * 150.0), vec2(12.99, 78.23))) * 43758.5);
    float major = step(abs(fract(atan(p.x, p.y) / TAU * 12.0 + 0.5) - 0.5), 0.08);
    float edge = smoothstep(0.35, 0.60, n.z) * smoothstep(0.93, 0.80, n.z); // chamfers catch a little more light
    vec3 f0 = mix(vec3(0.075, 0.077, 0.087), vec3(0.50, 0.51, 0.55), uLock.x);
    float rough = mix(0.62, 0.28, uLock.x);
    float facing = max(dot(n.xy, LAMP) / max(length(n.xy), 0.05), 0.0), sweep = smoothstep(-1.25, 1.15, dot(p.xy, LAMP));
    edge *= mix(0.25, 2.6, facing * facing);
    if (id < 1.5) { f0 = mix(vec3(0.034, 0.035, 0.041) * (0.88 + 0.24 * turned) + 0.045 * edge, vec3(0.80, 0.82, 0.86) * mix(0.16, 0.52, major), tick); rough = mix(mix(0.72, 0.5, edge), 0.3, tick); }
    else if (id < 2.5) { f0 = vec3(0.052, 0.053, 0.061) * (0.88 + 0.24 * turned) + 0.06 * edge; rough = mix(0.66, 0.48, edge); }
    float sh = shadow(p + n * 0.01);
    vec3 c = env(r, rough) * (f0 * 1.3 + (1.0 - f0) * fr * 0.5) * mix(0.15, 1.0, sh) + f0 * nl * sh * mix(0.35, 0.9, tick);
    vec3 t = vec3(-p.y, p.x, 0.0) / max(rad, 1e-3);
    float brushed = (0.88 + 0.24 * turned) * (1.0 - tick) * (id > 4.5 ? 1.0 - uLock.x : 1.0);
    c += f0 * brushed * (vec3(1.0, 0.98, 0.95) * 1.7 * fan(t, n, normalize(KEY - rd), 14.0) * mix(0.15, 1.0, sh)
                       + vec3(0.62, 0.70, 0.90) * 0.6 * fan(t, n, normalize(vec3(0.80, 0.30, 0.52) - rd), 24.0));
    c *= mix(mix(0.22, 1.35, sweep * sweep), 1.0, max(tick * 0.6, id > 4.5 ? uLock.x : 0.0));
    vec2 braid = vec2(0.0);
    if (id < 1.5 && rad > 1.27 && n.z > 0.8) braid = guilloche(p.xy);
    c = c * (1.0 + braid.x * (4.5 * braid.y - 0.5)) + vec3(0.022) * braid.x * braid.y;
    c = c * ao + spill(p, n) * mix(0.25, 0.6, tick);
    c = mix(c, uTone * (0.25 + 0.9 * nl), tick * uGlyph.w * 0.75);        // the scale joins the alert
    c += uTone * (0.26 * litAt(p.xy) * braid.x * (0.35 + 0.9 * braid.y) + 0.9 * wave(rad) * (0.25 + 0.75 * max(n.z, 0.0)));
    if (id > 1.5 && id < 2.5) {
        float l = clamp(uLit[int(dial(p.xy)) % 12], 0.0, 1.3), a = cell(p.xy, 12.0) + (rad - 1.0) * 0.55;
        float slit = smoothstep(0.024, 0.018, abs(rad - 1.0)) * smoothstep(0.194, 0.186, abs(a)) * step(0.5, n.z);
        vec3 hot = mix(uTone, vec3(1.0), 0.45 * smoothstep(0.014, 0.0, abs(rad - 1.0))) * 1.7 * boost;
        c = mix(c, vec3(0.012), slit) + slit * hot * l + uTone * l * exp(-abs(rad - 1.0) * 30.0) * 0.14 * (1.0 - slit);
    } else if (id < 1.5 && rad < 0.65 && n.z > 0.5) {
        c = mix(c, mix(vec3(0.045, 0.045, 0.055), uTone * 0.75 * boost, power), traces(p.xy));
    } else if (id > 4.5) { // light carried by the nested rings while they are open
        c += uTone * uLock.x * (0.02 + 1.4 * engraving(p));
    }
    return c;
}

vec4 trace(vec2 uv) {
    float cp = cos(uCam.x), sp = sin(uCam.x), cy = cos(uCam.y), sy = sin(uCam.y);
    vec3 f = -vec3(sy * cp, -sp, cy * cp);           // forward: the top edge leans away from the viewer
    vec3 rt = vec3(cy, 0.0, -sy), up = cross(rt, f);
    vec3 ro = -f * 5.6 - up * 0.10, rd = normalize(f * 3.75 + rt * uv.x + up * uv.y);
    float t = max(((uLock.x > 0.0 ? 0.78 : 0.36) - ro.z) / rd.z, 0.0), glow = 0.0;
    vec2 h = vec2(1.0, 0.0);
    bool hit = false;
    for (int i = 0; i < 72; i++) {
        vec3 p = ro + rd * t;
        h = map(p);
        if (h.x < 0.0012) { hit = true; break; }
        if (p.z < (uLock.x > 0.0 ? -1.0 : -0.5)) break;
        t += h.x * 0.85;
    }
    // bloom: closest approach of the ray to the lit tubes, taken on the ring plane
    vec3 q = ro + rd * ((0.03 - ro.z) / rd.z);
    for (int i = 0; i < 12; i++) {
        float a = (float(i) + 0.5) * TAU / 12.0;
        vec2 v = q.xy - vec2(sin(a), cos(a));
        glow += uLit[i] * (0.040 * exp(-dot(v, v) * 9.0) + 0.022 * exp(-dot(v, v) * 3.5));
    }
    glow = (glow + litAt(q.xy) * 0.18 * exp(-abs(length(q.xy) - 1.0) * 16.0)) * (1.0 + 2.0 * uGem.w) + 0.35 * wave(length(q.xy));
    vec3 c = hit ? shade(ro + rd * t, rd, h.y) : vec3(0.0);
    c += uTone * glow * (hit ? 0.20 : 1.0);
    c = c / (1.0 + max(max(c.r, c.g), c.b) * 0.22) * 1.1;   // soft shoulder that keeps the hue
    c = pow(clamp(c, 0.0, 1.0), vec3(0.4545));
    float fade = smoothstep(1.0, 0.8, length(uv));          // never a visible square edge
    float a = hit ? 1.0 : max(c.r, max(c.g, c.b));
    return vec4(c, a) * fade;
}

void main() {
    g0 = rot(uGimbal.x); g1 = rot(uGimbal.y); g2 = rot(uGimbal.z);
    vec4 s = vec4(0.0);
    for (int y = 0; y < uAA; y++) for (int x = 0; x < uAA; x++) {
        vec2 o = (vec2(x, y) + 0.5) / float(uAA) - 0.5;
        s += trace(((gl_FragCoord.xy + o) * 2.0 - uRes) / uRes.y);
    }
    fragColor = s / float(uAA * uAA);
}
