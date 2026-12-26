#version 330 core
in float fade;
in float crest;
in vec3 view;
out vec4 color;
uniform float distance0;
void main() {
    vec3 calm = vec3(0.075, 0.105, 0.19), lifted = vec3(0.85, 0.50, 0.24);
    // The hole and its bright inner ring cover whatever lies behind them.
    float covered = view.z < 0.0 ? smoothstep(3.7, 4.1, length(view.xy) * distance0 / (distance0 - view.z)) : 1.0;
    color = vec4(mix(calm, lifted, crest * crest) * fade * covered * (0.55 + 1.6 * crest), 1.0);
}
