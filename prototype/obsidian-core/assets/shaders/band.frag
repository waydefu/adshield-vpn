// Additive band shading with travelling highlights. Depth-tested against the solid layers.
in float vSide;
in float vU;
in float vFade;
flat in int vId;
layout(location = 0) out vec4 fragColor;

uniform vec3  uAccent;
uniform float uFlow;
uniform float uBandGain;                 // overall intensity (state driven)

void main() {
    float core = 1.0 - vSide * vSide;
    float prof = core * core * 0.7 + pow(core, 12.0) * 1.6;      // soft body + bright centre filament
    float k = float(vId);
    float dash = pow(0.5 + 0.5 * sin(vU * 6.28318531 * (5.0 + mod(k, 4.0)) - uFlow * (2.0 + 0.3 * k)), 14.0);
    vec3 silver = vec3(0.78, 0.8, 0.9);
    vec3 c = mix(silver, uAccent, 0.35 + 0.4 * fract(k * 0.37)) * prof * (0.1 + 0.9 * vFade) * (0.22 + 2.6 * dash);
    fragColor = vec4(c * uBandGain, 0.0);
}
