#version 330 core
in vec2 uv;
out vec4 color;
uniform sampler2D source;
uniform vec2 direction; // one texel along the blur axis
uniform float threshold;

vec3 pick(vec2 at) {
    vec3 c = texture(source, at).rgb;
    float peak = max(c.r, max(c.g, c.b));
    return c * max(peak - threshold, 0.0) / max(peak, 1e-4);
}

void main() {
    vec3 sum = pick(uv) * 0.227;
    sum += (pick(uv + direction * 1.385) + pick(uv - direction * 1.385)) * 0.316;
    sum += (pick(uv + direction * 3.231) + pick(uv - direction * 3.231)) * 0.0703;
    color = vec4(sum, 1.0);
}
