#version 330 core
// Traces light through the curved space around a non-rotating black hole.
// Units: the event horizon has radius 1.
in vec2 uv;
out vec4 color;

uniform vec2 resolution;
uniform vec2 centre;      // where the hole sits on screen, 0..1
uniform float zoom;       // screen heights per unit at the hole
uniform mat3 camera;
uniform float distance0;
uniform float time;       // seconds, for slow drift
uniform float spin;       // accumulated disc rotation; runs faster as downloads do
uniform float feed;       // 0..1, how hard the hole is being fed
uniform float waveAge[4]; // seconds since each gravitational wave left, negative when idle
uniform int steps;

const float HORIZON = 1.0;
const float DISC_IN = 2.35;
const float DISC_OUT = 8.6;
const float PI = 3.14159265;

float hash(vec3 p) {
    p = fract(p * vec3(0.1031, 0.1030, 0.0973));
    p += dot(p, p.yxz + 33.33);
    return fract((p.x + p.y) * p.z);
}

float noise(vec3 p) {
    vec3 i = floor(p), f = fract(p);
    f = f * f * (3.0 - 2.0 * f);
    return mix(mix(mix(hash(i), hash(i + vec3(1, 0, 0)), f.x), mix(hash(i + vec3(0, 1, 0)), hash(i + vec3(1, 1, 0)), f.x), f.y),
               mix(mix(hash(i + vec3(0, 0, 1)), hash(i + vec3(1, 0, 1)), f.x), mix(hash(i + vec3(0, 1, 1)), hash(i + vec3(1, 1, 1)), f.x), f.y), f.z);
}

float fbm(vec3 p) {
    float sum = 0.0, amp = 0.5;
    for (int i = 0; i < 4; i++) {
        sum += amp * noise(p);
        p = p * 2.03 + 17.1;
        amp *= 0.5;
    }
    return sum;
}

// Colour of a glowing body, t = 0 deep ember to 1 blue-white.
vec3 heat(float t) {
    vec3 ember = vec3(0.55, 0.07, 0.01), amber = vec3(1.0, 0.42, 0.10), pale = vec3(1.0, 0.86, 0.66), blue = vec3(0.72, 0.86, 1.0);
    return t < 0.4 ? mix(ember, amber, t / 0.4) : t < 0.75 ? mix(amber, pale, (t - 0.4) / 0.35) : mix(pale, blue, min((t - 0.75) / 0.25, 1.0));
}

// Stars sit on a cube-map grid, so cells stay square on the sky and each star comes out round.
vec3 starLayer(vec3 d, float scale, float density) {
    vec3 m = abs(d);
    vec2 face;
    float side;
    if (m.x > m.y && m.x > m.z) { face = d.yz / m.x; side = d.x > 0.0 ? 1.0 : 2.0; }
    else if (m.y > m.z) { face = d.xz / m.y; side = d.y > 0.0 ? 3.0 : 4.0; }
    else { face = d.xy / m.z; side = d.z > 0.0 ? 5.0 : 6.0; }
    vec2 cell = floor(face * scale);
    vec3 id = vec3(cell, side * 17.0);
    float pick = hash(id);
    if (pick > density) return vec3(0.0);
    vec2 offset = (vec2(hash(id + 7.1), hash(id + 13.7)) - 0.5) * 0.6;
    float r = length(fract(face * scale) - 0.5 - offset);
    float bright = pow(hash(id + 41.0), 5.0) * 4.0 + 0.35;
    float twinkle = 0.85 + 0.15 * sin(time * (1.0 + 3.0 * hash(id + 3.0)) + pick * 400.0);
    return mix(vec3(1.0, 0.80, 0.62), vec3(0.70, 0.83, 1.0), hash(id + 61.0)) * bright * twinkle * smoothstep(0.10, 0.0, r);
}

vec3 sky(vec3 d) {
    vec3 c = starLayer(d, 40.0, 0.07) * 1.3 + starLayer(d, 75.0, 0.10) * 0.8;
    // A dim band of dust with cold and warm regions, like a galactic plane.
    float band = exp(-pow(dot(d, normalize(vec3(0.25, 0.9, 0.35))) * 2.6, 2.0));
    float dust = fbm(d * 3.2 + 4.0);
    float fine = fbm(d * 9.0);
    c += band * pow(dust, 2.2) * mix(vec3(0.10, 0.13, 0.24), vec3(0.30, 0.13, 0.08), fine) * 1.3;
    c += band * smoothstep(0.45, 0.8, fine) * vec3(0.05, 0.05, 0.07);
    return c;
}

// Ripples of stretched space travelling outwards; returns displacement at radius r.
float ripple(float r) {
    float sum = 0.0;
    for (int i = 0; i < 4; i++) {
        if (waveAge[i] < 0.0) continue;
        float front = waveAge[i] * 9.0;
        float x = r - front;
        sum += sin(x * 2.4) * exp(-x * x * 0.10) * exp(-waveAge[i] * 0.55);
    }
    return sum;
}

vec4 disc(vec3 p, vec3 dir) {
    float r = length(p.xz);
    if (r < DISC_IN * 0.92 || r > DISC_OUT) return vec4(0.0);
    float t = (r - DISC_IN) / (DISC_OUT - DISC_IN);
    float angle = atan(p.z, p.x);
    // Inner orbits are faster, so the gas shears into spirals. Two phases cross-fade to stop the shear winding up for ever.
    float orbit = 2.6 / pow(r, 1.5);
    float cycle = 14.0;
    float density = 0.0;
    for (int k = 0; k < 2; k++) {
        float phase = fract(spin / cycle + 0.5 * float(k));
        float a = angle - orbit * phase * cycle - 0.35 * r;
        float weight = 1.0 - abs(phase * 2.0 - 1.0);
        vec3 q = vec3(cos(a) * r * 0.55, r * 2.6, sin(a) * r * 0.55);
        density += weight * (0.62 * fbm(q * vec3(1.0, 1.0, 1.0) + float(k) * 9.0) + 0.38 * noise(vec3(cos(a) * 2.0, r * 9.0, sin(a) * 2.0)));
    }
    density = pow(smoothstep(0.16, 0.85, density), 1.35);
    density *= smoothstep(0.92, 1.12, r / DISC_IN) * smoothstep(1.0, 0.45, t);
    density *= 1.0 + 0.8 * ripple(r);

    // Gas turning towards us is brighter and bluer.
    vec3 velocity = normalize(vec3(-p.z, 0.0, p.x)) * sqrt(0.5 / max(r - 0.6, 0.4));
    float doppler = 1.0 / max(1.0 + dot(velocity, dir) * 0.85, 0.25);
    float redshift = sqrt(max(1.0 - 1.0 / r, 0.02));
    float shift = doppler * redshift;
    float temperature = clamp(pow(DISC_IN / r, 0.9) * shift * (0.78 + 0.22 * feed), 0.0, 1.0);
    float intensity = (1.15 + 0.95 * feed) * pow(shift, 3.0) * pow(DISC_IN / r, 1.5) * 3.2;
    return vec4(heat(temperature) * intensity * density, clamp(density * 1.15, 0.0, 0.96));
}

void main() {
    vec2 aspect = vec2(resolution.x / resolution.y, 1.0);
    vec2 s = (uv - centre) * aspect;

    // Passing waves squeeze the picture one way while stretching it the other, as real ones do.
    float bend = ripple(length(s) / zoom);
    float quad = cos(2.0 * atan(s.y, s.x) + time * 0.2);
    s *= 1.0 + 0.022 * bend * (0.55 + 0.45 * quad);

    vec3 pos = camera * vec3(0.0, 0.0, distance0);
    vec3 dir = normalize(camera * vec3(s / zoom, -distance0));

    vec3 light = vec3(0.0);
    float through = 1.0;
    bool swallowed = false;
    float nearest = 1e3;

    // Skip the empty stretch before the hole's influence matters.
    float skip = max(distance0 - 16.0, 0.0);
    pos += dir * skip;
    vec3 momentum = cross(pos, dir);
    float h2 = dot(momentum, momentum);

    for (int i = 0; i < steps; i++) {
        float r = length(pos);
        nearest = min(nearest, r);
        if (r < HORIZON) { swallowed = true; break; }
        if (r > 18.0 && dot(pos, dir) > 0.0) break;

        float step = clamp(0.16 * (r - 0.85), 0.035, 1.1);
        vec3 before = pos;
        dir += -1.5 * h2 * pos / pow(r, 5.0) * step;
        pos += normalize(dir) * step;

        if (before.y * pos.y < 0.0 && through > 0.02) {
            vec3 hit = mix(before, pos, before.y / (before.y - pos.y));
            vec4 gas = disc(hit, normalize(dir));
            light += through * gas.rgb;
            through *= 1.0 - gas.a;
        }
        // Thin glowing haze above the disc gives it volume.
        float rho = length(pos.xz);
        if (rho > DISC_IN && rho < DISC_OUT) {
            float haze = exp(-abs(pos.y) * 5.5) * smoothstep(DISC_OUT, DISC_IN, rho) * step;
            light += through * haze * heat(clamp(DISC_IN / rho * 0.75, 0.0, 1.0)) * (0.035 + 0.09 * feed);
        }
    }

    // Light that circled the hole before escaping piles up into the photon ring.
    float ring = exp(-pow((nearest - 1.53) * 9.0, 2.0));
    if (!swallowed) {
        light += through * ring * vec3(1.0, 0.72, 0.45) * (0.30 + 0.55 * feed);
        vec3 out_ = normalize(dir);
        light += through * sky(out_) * (1.0 + 1.5 * abs(bend));
    }
    light += abs(bend) * vec3(0.012, 0.018, 0.035);
    color = vec4(light, 1.0);
}
