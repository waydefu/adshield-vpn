// Separable 9-tap Gaussian (linear sampling) used for bloom.
in vec2 vUv;
layout(location = 0) out vec4 fragColor;
uniform sampler2D uTex;
uniform vec2 uDir;       // texel step along one axis
void main() {
    vec3 c = texture(uTex, vUv).rgb * 0.2270270;
    c += texture(uTex, vUv + uDir * 1.3846154).rgb * 0.3162162;
    c += texture(uTex, vUv - uDir * 1.3846154).rgb * 0.3162162;
    c += texture(uTex, vUv + uDir * 3.2307692).rgb * 0.0702703;
    c += texture(uTex, vUv - uDir * 3.2307692).rgb * 0.0702703;
    fragColor = vec4(c, 1.0);
}
