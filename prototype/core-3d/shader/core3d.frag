// AdShield 3D home core: the CoreStaticView design as real geometry. One pass, no textures, no FBO.
// Host prepends "#version 300 es" and precision. Output is premultiplied so the app background shows through.
// Units: status ring radius = 1, face normal = +z, key light from the top left like CoreStaticView.
out vec4 fragColor;
uniform vec2 uRes;
uniform int uAA;          // samples per axis: 1 while moving, 2 at rest
uniform float uLit[12];   // status ring segments, clockwise from the top
uniform float uRise[12];  // 1 seated in the channel, 0 sunk into the body (an open gap)
uniform vec4 uGem;        // x lift, y spin (rad), z glow, w flash
uniform vec3 uGlyph;      // weights: power, shield, bars
uniform vec3 uTone;       // linear state colour
uniform vec2 uCam;        // pitch, yaw (rad)

const float TAU = 6.2831853;
const vec3 KEY = vec3(-0.50, 0.58, 0.643);

mat2 rot(float a) { float c = cos(a), s = sin(a); return mat2(c, -s, s, c); }
float smax(float a, float b, float k) { float h = max(k - abs(a - b), 0.0) / k; return max(a, b) + h * h * k * 0.25; }

// Clockwise angle from the top, in segments (0..12).
float dial(vec2 p) { return fract(atan(p.x, p.y) / TAU) * 12.0; }

float ring(vec3 p) {
    float s = dial(p.xy);
    int i = int(s) % 12;
    float a = (fract(s) - 0.5) * TAU / 12.0;
    float r = length(p.xy);
    float z = p.z - 0.03 + (1.0 - uRise[i]) * 0.26;
    float e = 2.0 * sin(max(abs(a) - 0.148, 0.0) * 0.5);  // chord past the end of the arc: round caps
    return sqrt((r - 1.0) * (r - 1.0) + z * z + r * e * e) - 0.076;
}

float body(vec3 p) {
    float r = length(p.xy);
    float d = smax(r - 1.13, abs(p.z + 0.22) - 0.22, 0.05);       // drum
    d = smax(d, 1.208 - length(p - vec3(0, 0, 0.868)), 0.03);     // concave well
    d = smax(d, 0.093 - length(vec2(r - 1.0, p.z - 0.01)), 0.02); // ring channel
    d = min(d, smax(abs(r - 1.18) - 0.18, abs(p.z + 0.2) - 0.05, 0.03)); // flange
    float a = (fract(atan(p.x, p.y) / TAU * 72.0 + 0.5) - 0.5) * TAU / 72.0;
    float major = step(abs(fract(atan(p.x, p.y) / TAU * 12.0 + 0.5) - 0.5), 0.08);
    vec3 t = abs(vec3(sin(a) * r, r * cos(a) - 1.255 + 0.02 * major, p.z + 0.15)) - vec3(0.007, 0.035 + 0.02 * major, 0.018);
    return min(d, length(max(t, 0.0)) + min(max(t.x, max(t.y, t.z)), 0.0) - 0.004);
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

// Stroke distance of the blended symbol, on the gem table.
float glyph(vec2 p) {
    p /= 0.215;
    vec2 q = vec2(abs(p.x), p.y);
    float power = min(q.x < p.y * 0.577 ? length(q - vec2(0.5, 0.866)) : abs(length(p) - 1.0), seg(p, vec2(0, 0.25), vec2(0, 1.15)));
    // shield outline: straight shoulders, sides curving to the tip
    float s = max(max(q.x - 0.92, dot(q - vec2(0.0, 1.1), vec2(0.30, 0.954))), length(q - vec2(-0.72, 0.22)) - 1.64);
    float shield = min(abs(s), min(seg(p, vec2(-0.42, 0.0), vec2(-0.1, -0.34)), seg(p, vec2(-0.1, -0.34), vec2(0.46, 0.34))));
    float bars = seg(q, vec2(0.45, -0.8), vec2(0.45, 0.8));
    return (dot(vec3(power, shield, bars), uGlyph) - 0.125) * 0.215;
}

float symbol(vec3 p) {
    float z = p.z - 0.15 - 0.16 * uGem.x;
    return length(max(vec2(glyph(p.xy), abs(z) - 0.012), 0.0)) - 0.006;
}

vec2 un(vec2 a, float d, float id) { return d < a.x ? vec2(d, id) : a; }

vec2 map(vec3 p) {
    vec2 h = un(vec2(body(p), 1.0), ring(p), 2.0);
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
    return vec3(0.02, 0.02, 0.026) + vec3(0.05, 0.05, 0.065) * smoothstep(-0.4, 1.0, d.y)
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
    return clamp(1.0 - 3.2 * o, 0.0, 1.0);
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

vec3 shade(vec3 p, vec3 rd, float id) {
    vec3 n = normal(p), r = reflect(rd, n);
    float nv = max(-dot(n, rd), 0.0), fr = pow(1.0 - nv, 5.0);
    float ao = occlusion(p, n), nl = max(dot(n, KEY), 0.0);
    if (id < 1.5) { // black anodised body with fine turned rings, silver ticks
        float rad = length(p.xy);
        float tick = step(1.18, rad) * smoothstep(-0.147, -0.135, p.z);
        float turned = 0.5 + 0.5 * sin(rad * 230.0);
        float sh = shadow(p + n * 0.01);
        vec3 f0 = mix(vec3(0.034, 0.034, 0.042) + 0.012 * turned, vec3(0.80, 0.82, 0.86), tick);
        float rough = mix(0.42 + 0.1 * turned, 0.3, tick);
        vec3 c = env(r, rough) * (f0 * 1.3 + (1.0 - f0) * fr * 0.6) * mix(0.35, 1.0, sh) + f0 * nl * sh * mix(0.25, 0.9, tick);
        return c * ao + spill(p, n) * mix(0.55, 0.9, tick);
    }
    if (id < 2.5) { // light tubes: smoked glass when idle, hot core when lit
        float l = clamp(uLit[int(dial(p.xy)) % 12], 0.0, 1.3);
        vec3 idle = vec3(0.085, 0.085, 0.11) * (0.35 + 0.65 * nl) + env(r, 0.18) * (0.10 + 0.9 * fr);
        vec3 hot = mix(uTone, vec3(1.0), 0.55 * pow(nv, 5.0)) * (0.5 + 0.95 * nv) + env(r, 0.1) * (0.05 + 0.5 * fr);
        return mix(idle * mix(0.4, 1.0, ao), hot * (1.0 + 0.8 * uGem.w), l);
    }
    vec3 tint = mix(vec3(0.105, 0.105, 0.135), uTone, clamp(uGem.z, 0.0, 1.0));
    if (id < 3.5) { // smoked cut glass: surface reflection over a glimpse of the far facets
        vec3 q = gemSpace(p), rf = refract(rd, n, 0.62);
        rf.xy = rot(uGem.y) * rf.xy;
        vec3 b = q + rf * 0.24;
        float fa = floor(atan(b.x, b.y) / TAU * 6.0 + 0.5) * TAU / 6.0;
        vec3 bn = normalize(vec3(sin(fa) * 0.75, cos(fa) * 0.75, -0.66));
        float back = pow(max(dot(reflect(rf, bn), normalize(vec3(-0.35, 0.45, 0.82))), 0.0), 3.0);
        float core = exp(-5.0 * dot(b.xy, b.xy));
        float edge = smoothstep(0.045, 0.0, abs(hex(q.xy, 0.33 )) ) * step(0.0, q.z);
        float top = step(0.9, n.z), dg = dot(p.xy, vec2(-0.6, 0.8));                  // table, and the light's diagonal
        vec3 c = tint * mix(0.02 + 0.75 * nl * nl * nl, 0.02 + 0.17 * smoothstep(-0.3, 0.42, dg), top);
        c += tint * (0.22 * back + 0.16 * core * uGem.z);
        c += env(r, 0.06) * (0.05 + 0.95 * fr) * mix(1.0, 0.5, top);
        c += mix(vec3(1.0), tint, 0.35) * (top * 0.085 * smoothstep(0.10, 0.13, dg) * smoothstep(0.44, 0.2, dg) + edge * 0.12 * smoothstep(-0.4, 0.4, dg));
        return c * mix(0.4, 1.0, ao) + spill(p, n) * 0.2 + tint * uGem.w * 0.5;
    }
    return mix(vec3(0.50, 0.50, 0.55), mix(vec3(1.0), uTone, 0.12) * 1.05, clamp(uGem.z + 0.35, 0.0, 1.0)) * (0.8 + 0.2 * nl);
}

vec4 trace(vec2 uv) {
    float cp = cos(uCam.x), sp = sin(uCam.x), cy = cos(uCam.y), sy = sin(uCam.y);
    vec3 f = -vec3(sy * cp, -sp, cy * cp);           // forward: the top edge leans away from the viewer
    vec3 rt = vec3(cy, 0.0, -sy), up = cross(rt, f);
    vec3 ro = -f * 5.6 - up * 0.10, rd = normalize(f * 3.75 + rt * uv.x + up * uv.y);
    float t = max((0.36 - ro.z) / rd.z, 0.0), glow = 0.0;
    vec2 h = vec2(1.0, 0.0);
    bool hit = false;
    for (int i = 0; i < 72; i++) {
        vec3 p = ro + rd * t;
        h = map(p);
        if (h.x < 0.0012) { hit = true; break; }
        if (p.z < -0.5) break;
        t += h.x * 0.85;
    }
    // bloom: closest approach of the ray to the lit tubes, taken on the ring plane
    vec3 q = ro + rd * ((0.03 - ro.z) / rd.z);
    for (int i = 0; i < 12; i++) {
        float a = (float(i) + 0.5) * TAU / 12.0;
        vec2 v = q.xy - vec2(sin(a), cos(a));
        glow += uLit[i] * (0.11 * exp(-dot(v, v) * 14.0) + 0.030 * exp(-dot(v, v) * 3.2));
    }
    glow *= 1.0 + 2.0 * uGem.w;
    vec3 c = hit ? shade(ro + rd * t, rd, h.y) : vec3(0.0);
    c += uTone * glow * (hit ? 0.12 : 1.0);
    c = c / (1.0 + max(max(c.r, c.g), c.b) * 0.22) * 1.1;   // soft shoulder that keeps the hue
    c = pow(clamp(c, 0.0, 1.0), vec3(0.4545));
    float fade = smoothstep(1.0, 0.8, length(uv));          // never a visible square edge
    float a = hit ? 1.0 : max(c.r, max(c.g, c.b));
    return vec4(c, a) * fade;
}

void main() {
    vec4 s = vec4(0.0);
    for (int y = 0; y < uAA; y++) for (int x = 0; x < uAA; x++) {
        vec2 o = (vec2(x, y) + 0.5) / float(uAA) - 0.5;
        s += trace(((gl_FragCoord.xy + o) * 2.0 - uRes) / uRes.y);
    }
    fragColor = s / float(uAA * uAA);
}
