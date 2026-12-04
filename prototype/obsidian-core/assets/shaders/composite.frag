// Depth of field (CoC from view depth), bloom add, tone map, grade, vignette and dither.
in vec2 vUv;
layout(location = 0) out vec4 fragColor;
uniform sampler2D uScene;
uniform sampler2D uBloomA;   // tight
uniform sampler2D uBloomB;   // wide
uniform vec2  uTexel;
uniform float uFocus;        // focus view depth
uniform float uAperture;     // CoC scale (0 disables)
uniform float uBloom;
uniform float uExposure;
uniform float uTime;

vec3 aces(vec3 x) { return clamp((x * (2.51 * x + 0.03)) / (x * (2.43 * x + 0.59) + 0.14), 0.0, 1.0); }

void main() {
    vec4 s = texture(uScene, vUv);
    vec3 c = s.rgb;
#if QUALITY >= 1
    float coc = clamp(abs(s.a - uFocus) * uAperture, 0.0, 6.0);
    if (coc > 0.4) {
        vec3 acc = c; float wsum = 1.0;
        for (int i = 0; i < 12; i++) {
            float a = float(i) * 2.39996323, r = sqrt(float(i) + 0.5) / sqrt(12.0) * coc;
            vec4 t = texture(uScene, vUv + vec2(cos(a), sin(a)) * r * uTexel);
            float w = clamp(abs(t.a - uFocus) * uAperture / max(r, 0.5), 0.0, 1.0); // avoid sharp bleed
            acc += t.rgb * w; wsum += w;
        }
        c = acc / wsum;
    }
#endif
    c += (texture(uBloomA, vUv).rgb * 0.8 + texture(uBloomB, vUv).rgb * 1.2) * uBloom;
    c = aces(c * uExposure);
    // cool silver grade: lift nothing (AMOLED black stays black), slight violet in highlights
    c = pow(c, vec3(1.0, 1.0, 0.97));
    vec2 q = vUv - 0.5;
    c *= 1.0 - 0.55 * dot(q, q);
    float n = fract(sin(dot(gl_FragCoord.xy + uTime, vec2(12.9898, 78.233))) * 43758.5453);
    c += (n - 0.5) / 255.0;
    fragColor = vec4(c, 1.0);
}
