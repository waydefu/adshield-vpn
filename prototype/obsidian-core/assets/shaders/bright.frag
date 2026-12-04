// Bloom prefilter + 4x downsample (13-tap box) with a soft knee.
in vec2 vUv;
layout(location = 0) out vec4 fragColor;
uniform sampler2D uTex;
uniform vec2 uTexel;     // source texel size
void main() {
    vec3 c = vec3(0.0);
    c += texture(uTex, vUv + uTexel * vec2(-1.0, -1.0)).rgb;
    c += texture(uTex, vUv + uTexel * vec2( 1.0, -1.0)).rgb;
    c += texture(uTex, vUv + uTexel * vec2(-1.0,  1.0)).rgb;
    c += texture(uTex, vUv + uTexel * vec2( 1.0,  1.0)).rgb;
    c *= 0.25;
    float l = max(c.r, max(c.g, c.b));
    float knee = clamp((l - 0.55) / 0.6, 0.0, 1.0);
    fragColor = vec4(c * knee * knee, 1.0);
}
