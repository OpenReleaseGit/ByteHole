#version 330 core
in vec2 uv;
out vec4 color;
uniform sampler2D scene;
uniform sampler2D glowNear;
uniform sampler2D glowFar;
uniform float glow;
uniform float listTop; // the screen darkens below this height so the list stays readable

void main() {
    vec3 c = texture(scene, uv).rgb + texture(glowNear, uv).rgb * 0.55 * glow + texture(glowFar, uv).rgb * 0.75 * glow;
    c = (c * (2.51 * c + 0.03)) / (c * (2.43 * c + 0.59) + 0.14);
    c = pow(clamp(c, 0.0, 1.0), vec3(1.0 / 2.2));
    vec2 v = uv - 0.5;
    c *= 1.0 - 0.55 * dot(v, v);
    c *= mix(0.30, 1.0, smoothstep(listTop - 0.12, listTop + 0.10, uv.y));
    // Quiet the corners behind the header text.
    float side = smoothstep(0.36, 0.05, uv.x) + smoothstep(0.62, 0.92, uv.x);
    c *= 1.0 - 0.72 * side * smoothstep(listTop, listTop + 0.22, uv.y);
    // Dither away banding in the near-black gradients.
    float n = fract(sin(dot(gl_FragCoord.xy, vec2(12.9898, 78.233))) * 43758.5453);
    color = vec4(c + (n - 0.5) / 255.0, 1.0);
}
