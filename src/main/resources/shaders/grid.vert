#version 330 core
// Spacetime drawn as a sheet that sags into the hole and carries its waves.
layout(location = 0) in vec2 plane;
uniform mat3 camera;
uniform vec2 centre;
uniform float zoom;
uniform float distance0;
uniform float aspect;
uniform float time;
uniform float feed;
uniform float waveAge[4];
out float fade;
out float crest;
out vec3 view;

void main() {
    float r = length(plane);
    float wave = 0.10 * sin(r * 1.15 - time * 1.6) * smoothstep(3.0, 9.0, r) * (0.6 + feed);
    for (int i = 0; i < 4; i++) {
        if (waveAge[i] < 0.0) continue;
        float x = r - waveAge[i] * 9.0;
        wave += 0.85 * sin(x * 1.6) * exp(-x * x * 0.07) * exp(-waveAge[i] * 0.45);
    }
    float well = -2.3 - 6.5 / max(r - 0.35, 0.75);
    vec3 world = vec3(plane.x, well + wave, plane.y);
    vec3 eye = transpose(camera) * world;
    view = eye;
    float depth = distance0 - eye.z;
    vec2 screen = eye.xy * zoom * distance0 / max(depth, 0.1);
    vec2 ndc = (screen / vec2(aspect, 1.0) + centre) * 2.0 - 1.0;
    gl_Position = vec4(ndc * depth, 0.0, depth);
    fade = smoothstep(30.0, 9.0, r) * smoothstep(0.7, 3.2, r);
    crest = clamp(abs(wave) * 1.6, 0.0, 1.0);
}
