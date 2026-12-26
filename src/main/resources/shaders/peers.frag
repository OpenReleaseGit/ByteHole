#version 330 core
in vec3 tint;
out vec4 color;
void main() {
    float d = length(gl_PointCoord - 0.5) * 2.0;
    color = vec4(tint * (exp(-d * d * 5.0) * 2.2) * step(d, 1.0), 1.0);
}
