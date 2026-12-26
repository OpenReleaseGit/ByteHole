#version 330 core
// Each point is matter from one connected peer, spiralling in at a pace set by its real speed.
layout(location = 0) in vec4 orbit;  // angle, start radius, phase, tilt
layout(location = 1) in vec2 pace;   // 0..1 speed, brightness
uniform mat3 camera;
uniform vec2 centre;
uniform float zoom;
uniform float distance0;
uniform float aspect;
uniform float pixel;
out vec3 tint;

void main() {
    float life = orbit.z;
    float r = mix(orbit.y, 1.25, pow(life, 1.7));
    float a = orbit.x + 10.0 / sqrt(r) * (0.4 + life);
    vec3 world = vec3(cos(a) * r, sin(a * 1.0 + orbit.w) * orbit.w * r * 0.30, sin(a) * r);
    vec3 eye = transpose(camera) * world;
    float depth = distance0 - eye.z;
    vec2 screen = eye.xy * zoom * distance0 / max(depth, 0.1);
    gl_Position = vec4((screen / vec2(aspect, 1.0) + centre) * 2.0 - 1.0, 0.0, 1.0);
    // Behind the hole's disc on screen: hidden.
    float hidden = eye.z < 0.0 && length(eye.xy) < 2.6 ? 0.0 : 1.0;
    gl_PointSize = pixel * (1.6 + 2.6 * pace.x) * distance0 / depth;
    float fadeIn = smoothstep(0.0, 0.12, life) * smoothstep(1.0, 0.93, life);
    tint = mix(vec3(0.35, 0.55, 1.0), vec3(1.0, 0.62, 0.30), smoothstep(0.1, 0.8, life)) * pace.y * fadeIn * hidden;
}
