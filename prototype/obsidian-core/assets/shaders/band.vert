// Layer 5: woven light bands. One instance per strand; vertices are (segment index, side).
layout(location = 0) in vec2 aSeg;      // x: 0..SEGMENTS, y: -1 or +1

uniform mat4  uViewProj;
uniform float uTime;
uniform float uFlow;                    // phase advanced by the host (speed curve)
uniform float uZ5;                      // layer 5 centre z
uniform float uSpread;                  // 0 collapsed onto the crystal .. 1 full orbit radius
uniform vec4  uAxis[12];                // xyz orbit axis, w radius
uniform vec4  uWeave[12];               // x lobes, y amplitude, z phase, w ribbon half width
uniform float uSegments;

out float vSide;
out float vU;
out float vFade;
flat out int vId;

void main() {
    int id = gl_InstanceID;
    vec3 ax = normalize(uAxis[id].xyz);
    vec3 t1 = normalize(cross(ax, abs(ax.z) < 0.9 ? vec3(0.0, 0.0, 1.0) : vec3(1.0, 0.0, 0.0)));
    vec3 t2 = cross(ax, t1);
    float th = aSeg.x / uSegments * 6.28318531;
    vec4 w = uWeave[id];
    float ph = w.z + uFlow * (0.25 + 0.05 * float(id % 3));
    float R = uAxis[id].w * uSpread + w.y * sin(w.x * th + ph);
    float lift = w.y * 1.3 * cos(w.x * th + ph);
    vec3 radial = cos(th) * t1 + sin(th) * t2;
    vec3 c = radial * R + ax * lift + vec3(0.0, 0.0, uZ5);
    // ribbon twists between facing the axis and facing outward
    float tw = 0.9 * sin(w.x * th + ph * 0.7);
    vec3 bin = normalize(ax * cos(tw) + radial * sin(tw));
    vec3 pos = c + bin * aSeg.y * w.w * (0.6 + 0.4 * uSpread);
    vSide = aSeg.y;
    vU = aSeg.x / uSegments;
    vFade = 0.55 + 0.45 * sin(th * 2.0 + ph);
    vId = id;
    gl_Position = uViewProj * vec4(pos, 1.0);
}
