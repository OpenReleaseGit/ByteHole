// GLSL for the scene. Lengths are in Schwarzschild radii: the event horizon is at r = 1.

const NOISE = /* glsl */ `
float hash12(vec2 p) { vec3 q = fract(vec3(p.xyx) * .1031); q += dot(q, q.yzx + 33.33); return fract((q.x + q.y) * q.z); }
float hash13(vec3 q) { q = fract(q * .1031); q += dot(q, q.zyx + 31.32); return fract((q.x + q.y) * q.z); }
float noise3(vec3 p) {
  vec3 i = floor(p), f = fract(p); f = f * f * (3. - 2. * f);
  float a = mix(mix(hash13(i), hash13(i + vec3(1, 0, 0)), f.x), mix(hash13(i + vec3(0, 1, 0)), hash13(i + vec3(1, 1, 0)), f.x), f.y);
  float b = mix(mix(hash13(i + vec3(0, 0, 1)), hash13(i + vec3(1, 0, 1)), f.x), mix(hash13(i + vec3(0, 1, 1)), hash13(i + vec3(1, 1, 1)), f.x), f.y);
  return mix(a, b, f.z);
}
float fbm3(vec3 p) { return noise3(p) * .5 + noise3(p * 2.1 + 7.) * .3 + noise3(p * 4.3 + 19.) * .2; }
`;

export const FULLSCREEN_VERT = /* glsl */ `
varying vec2 vUv;
void main() { vUv = uv; gl_Position = vec4(position.xy, 0., 1.); }
`;

/**
 * The black hole. Every pixel's light ray is bent step by step through Schwarzschild space, so the far side of the
 * disc rises over the top of the shadow and its underside shows beneath, as in the real thing.
 */
export const HOLE_FRAG = /* glsl */ `
precision highp float;
varying vec2 vUv;
uniform vec3 uCam;
uniform mat3 uBasis;      // camera right, up, forward
uniform vec2 uView;       // tan(half field of view): horizontal, vertical
uniform float uTime, uPower, uFrame;
uniform int uSteps;

const float IN = 2.15, HOT_OUT = 9., OUT = 14.5, BOUND = 24.;
${NOISE}
// Value noise that repeats every "period" cells along y, so it can wrap around the disc.
float ring(vec2 p, float period) {
  vec2 i = floor(p), f = fract(p); f = f * f * (3. - 2. * f);
  float y0 = mod(i.y, period), y1 = mod(i.y + 1., period);
  return mix(mix(hash12(vec2(i.x, y0)), hash12(vec2(i.x + 1., y0)), f.x), mix(hash12(vec2(i.x, y1)), hash12(vec2(i.x + 1., y1)), f.x), f.y);
}

// Turns around the disc, advanced by orbital motion: inner gas laps outer gas.
float turns(vec3 p, float r) { return atan(p.z, p.x) / 6.2831853 - uTime * .16 * pow(r, -1.5) * (.6 + .6 * uPower); }

// Light from the thin, hot inner disc where a ray crosses its plane. Alpha is how much it hides what lies behind.
vec4 hotDisc(vec3 p, vec3 dir) {
  float r = length(p.xz);
  if (r < IN || r > HOT_OUT) return vec4(0.);
  float a = turns(p, r);
  float strands = ring(vec2(r * 6., a * 5.), 5.) * .42 + ring(vec2(r * 13. + 3.7, a * 9.), 9.) * .34 + ring(vec2(r * 27., a * 16.), 16.) * .24;
  strands = smoothstep(.3, .72, strands);
  float x = (r - IN) / (HOT_OUT - IN);
  float heat = pow(IN / r, 2.4) * smoothstep(IN, IN * 1.12, r) * (1. - smoothstep(.55, 1., x));
  vec3 tint = mix(vec3(1., .94, 1.), vec3(1., .5, .86), smoothstep(0., .22, x));
  tint = mix(tint, vec3(.66, .3, 1.), smoothstep(.18, .5, x));
  tint = mix(tint, vec3(1., .47, .2), smoothstep(.42, .85, x));
  // Gas coming towards the camera is beamed brighter.
  float beam = 1. + .3 * dot(normalize(vec3(-p.z, 0., p.x)), -dir);
  float glow = heat * (.18 + 1.25 * strands) * beam * beam * (1.6 + .45 * uPower);
  return vec4(tint * glow, clamp(heat * 2.6 * (.35 + strands), 0., .96));
}

// The cool, dusty outer disc is a thick slab: x is its density at p, y the slab's half height there.
vec2 dust(vec3 p, float r) {
  float a = turns(p, r);
  float clouds = ring(vec2(r * .55 + 11., a * 5.), 5.) * .5 + ring(vec2(r * 1.7, a * 11.), 11.) * .3 + ring(vec2(r * 5.2, a * 29.), 29.) * .2;
  float h = (.02 + .035 * smoothstep(3.5, 13., r)) * r * (.3 + 1.2 * clouds * clouds);
  float fade = smoothstep(3.6, 7., r) * (1. - smoothstep(OUT * .62, OUT, r));
  float wisps = .15 + 1.7 * smoothstep(.3, .75, fbm3(vec3(p.x, p.y * 3.5, p.z) * .9 + uTime * .02));
  return vec2(exp(-p.y * p.y / (h * h)) * fade * smoothstep(.3, .66, clouds) * wisps, h);
}

vec3 sky(vec3 d) {
  vec3 c = vec3(0.);
  for (int layer = 0; layer < 2; layer++) {
    vec3 q = d * (layer == 0 ? 70. : 150.), id = floor(q), f = fract(q) - .5;
    float h = hash13(id + float(layer) * 7.);
    if (h > .94) {
      vec3 offset = (vec3(hash13(id + 1.3), hash13(id + 2.7), hash13(id + 4.1)) - .5) * .6;
      float b = smoothstep(.13, 0., length(f - offset)) * (h - .94) / .06;
      c += b * b * mix(vec3(.72, .8, 1.), vec3(1., .78, .7), hash13(id + 9.)) * 1.6;
    }
  }
  float n = fbm3(d * 1.6 + 3.);
  return c + mix(vec3(.085, .016, .035), vec3(.012, .02, .075), smoothstep(-.6, .7, d.x + d.y * .4)) * n * n * .55;
}

void main() {
  vec2 s = vUv * 2. - 1.;
  vec3 v = normalize(uBasis[2] + s.x * uView.x * uBasis[0] + s.y * uView.y * uBasis[1]);
  vec3 p = uCam, light = vec3(0.);
  float through = 1., nearest = 1e3;
  bool swallowed = false;

  // Space is close to flat far out, so the march starts where bending begins to matter.
  float b = dot(p, v), c = dot(p, p) - BOUND * BOUND, disc = b * b - c;
  if (c > 0. && disc > 0.) p += v * (-b - sqrt(disc));
  if (c <= 0. || disc > 0.) {
    vec3 spin = cross(p, v);
    float h2 = dot(spin, spin);
    p += v * hash12(gl_FragCoord.xy + uFrame * 3.7) * .2;
    for (int i = 0; i < 220; i++) {
      if (i >= uSteps || through < .015) break;
      float r2 = dot(p, p), r = sqrt(r2);
      if (r < 1.02) { swallowed = true; break; }
      if (r > BOUND + 1. && dot(p, v) > 0.) break;
      nearest = min(nearest, r);

      float flat_ = length(p.xz), dt = r * mix(.055, .11, smoothstep(2., 8., r));
      vec2 slab = flat_ > 3.4 && flat_ < OUT ? dust(p, flat_) : vec2(0., .2);
      float inside = .07 + .045 * flat_;
      dt = min(dt, inside + max(abs(p.y) - 2.2 * slab.y, 0.) * .7);
      // Short steps close to the hot disc place each crossing exactly, which keeps its fine strands crisp.
      if (flat_ < HOT_OUT + 1.) dt = min(dt, .025 + .55 * abs(p.y));
      if (slab.x > .003) {
        // Dust glows faintly in the hole's light and dims whatever is behind it.
        float lit = 1.2 / (1. + .08 * flat_ * flat_);
        vec3 tint = mix(vec3(1., .42, .5), vec3(.95, .44, .16), smoothstep(4., 9., flat_)) * (.07 + lit) * (.75 + .3 * uPower);
        float amount = 1. - exp(-slab.x * dt * .7);
        light += through * tint * amount * .55;
        through *= 1. - amount;
      }

      vec3 before = p;
      v += -1.5 * h2 * p / (r2 * r2 * r) * dt;
      p += v * dt;
      if (before.y * p.y < 0.) {
        vec4 hot = hotDisc(mix(before, p, before.y / (before.y - p.y)), normalize(v));
        light += through * hot.rgb * hot.a;
        through *= 1. - hot.a;
      }
    }
  }
  if (!swallowed) light += through * sky(normalize(v));
  // Light that skims the photon sphere piles up into a thin bright ring; a haze of it hangs over the shadow.
  light += vec3(1., .55, .95) * exp(-pow((nearest - 1.5) * 2.2, 2.)) * (swallowed ? .012 : .1) * (.7 + .4 * uPower);
  gl_FragColor = vec4(light, 1.);
}
`;

export const BACKDROP_FRAG = /* glsl */ `
varying vec2 vUv;
uniform sampler2D uHole;
void main() { gl_FragColor = vec4(texture2D(uHole, vUv).rgb, 1.); }
`;

/** A torrent: a planet or a star, stretched towards the hole and eaten away from the side that faces it. */
export const BODY_VERT = /* glsl */ `
varying vec3 vLocal, vNormal, vWorld;
void main() {
  vLocal = position;
  vNormal = normalize(mat3(modelMatrix) * normal);
  vec4 world = modelMatrix * vec4(position, 1.);
  vWorld = world.xyz;
  gl_Position = projectionMatrix * viewMatrix * world;
}
`;

export const BODY_FRAG = /* glsl */ `
precision highp float;
varying vec3 vLocal, vNormal, vWorld;
uniform vec3 uColor, uColor2, uCenter;
uniform float uStar, uEaten, uSeed, uTime, uDim, uHover;
${NOISE}
void main() {
  vec3 n = normalize(vNormal), toHole = normalize(-uCenter), view = normalize(cameraPosition - vWorld);
  vec3 q = vLocal * 3. + uSeed * 17.;
  float facing = dot(normalize(vLocal), vec3(0., 0., 1.)) * .5 + .5;   // the mesh's +z points at the hole
  float bite = fbm3(q * 1.4) * .6 + facing * .55;
  float edge = bite - (1.12 - uEaten * .8);
  if (edge > 0.) discard;
  float rim = pow(1. - max(dot(n, view), 0.), 2.5);
  vec3 c;
  if (uStar > .5) {
    float cells = fbm3(q * 2.2 + uTime * .12);
    c = mix(uColor, uColor2, cells * cells) * (.42 + .75 * cells) * (.5 + .5 * max(dot(n, view), 0.)) + uColor * rim * .5;
  } else {
    float bands = fbm3(vec3(q.x * .5, q.y * 3.2 + fbm3(q) * 1.4, q.z * .5));
    float day = smoothstep(-.25, .7, dot(n, toHole));
    c = mix(uColor, uColor2, bands) * (.1 + day * 1.05) + mix(uColor2, vec3(1., .6, .9), .5) * rim * (.25 + .9 * day);
  }
  // The torn edge glows hot.
  c += vec3(1., .62, .9) * smoothstep(-.12, 0., edge) * 1.8 * step(.01, uEaten);
  gl_FragColor = vec4(c * (uDim + uHover * .5), 1.);
}
`;

/** Matter torn from a body, spiralling into the hole. Each point's place on the path is worked out from its phase. */
export const STREAM_VERT = /* glsl */ `
attribute vec4 aSeed;
uniform float uTime, uRadius, uAngle, uTilt, uNode, uRate, uSize, uScale;
uniform vec3 uColor;
varying vec4 vColor;
void main() {
  float s = fract(aSeed.x + uTime * (.05 + .05 * aSeed.y));
  float fall = pow(s, 1.9);
  float r = mix(uRadius, 1.25, fall);
  float angle = uAngle + 1.9 * log(uRadius / r) + (aSeed.z - .5) * .5 * s;
  float tilt = uTilt * pow(1. - fall, 1.6);
  vec3 p = vec3(r * cos(angle), 0., r * sin(angle));
  p = vec3(p.x, -p.z * sin(tilt), p.z * cos(tilt));
  p = vec3(p.x * cos(uNode) + p.z * sin(uNode), p.y, -p.x * sin(uNode) + p.z * cos(uNode));
  float spread = uSize * (.5 + 1.6 * s) * (1. - fall * .9);
  p += (vec3(aSeed.y, aSeed.z, aSeed.w) - .5) * spread;
  vec4 mv = modelViewMatrix * vec4(p, 1.);
  gl_Position = projectionMatrix * mv;
  float shown = step(aSeed.w, uRate);
  gl_PointSize = shown * uScale * (.035 + .06 * aSeed.y) * (1. - .45 * fall) / -mv.z;
  vColor = vec4(mix(uColor, vec3(1., .7, .95), smoothstep(.1, .8, fall)) * (1.1 + 1.6 * fall), smoothstep(0., .04, s) * (1. - smoothstep(.93, 1., s)));
}
`;

export const POINT_FRAG = /* glsl */ `
varying vec4 vColor;
void main() {
  float d = length(gl_PointCoord - .5);
  gl_FragColor = vec4(vColor.rgb, 1.) * vColor.a * smoothstep(.5, .05, d);
}
`;

/** Peers and the links that carry their data: points and lines with their own colour and fade per vertex. */
export const TINT_VERT = /* glsl */ `
attribute vec4 aColor;
attribute float aSize;
uniform float uScale;
varying vec4 vColor;
void main() {
  vColor = aColor;
  vec4 mv = modelViewMatrix * vec4(position, 1.);
  gl_Position = projectionMatrix * mv;
  gl_PointSize = aSize * uScale / -mv.z;
}
`;

export const LINE_FRAG = /* glsl */ `
varying vec4 vColor;
void main() { gl_FragColor = vec4(vColor.rgb * vColor.a, 1.); }
`;

export const GLOW_FRAG = /* glsl */ `
varying vec2 vUv;
uniform vec3 uColor;
uniform float uStrength;
void main() {
  float d = length(vUv - .5) * 2.;
  float g = pow(max(1. - d, 0.), 2.6);
  gl_FragColor = vec4(uColor * g * uStrength, 1.);
}
`;

export const GLOW_VERT = /* glsl */ `
varying vec2 vUv;
void main() {
  vUv = uv;
  vec4 mv = modelViewMatrix * vec4(0., 0., 0., 1.);
  mv.xy += position.xy * vec2(length(modelMatrix[0].xyz), length(modelMatrix[1].xyz));
  gl_Position = projectionMatrix * mv;
}
`;

/** Last step: gravitational ripples, a touch of lens colour fringing, tone mapping, vignette and grain. */
export const FINAL_FRAG = /* glsl */ `
varying vec2 vUv;
uniform sampler2D tDiffuse;
uniform float uAspect, uTime;
uniform vec3 uWaves;     // age in seconds of up to three ripples; negative means none
vec3 aces(vec3 x) { return clamp((x * (2.51 * x + .03)) / (x * (2.43 * x + .59) + .14), 0., 1.); }
void main() {
  vec2 c = (vUv - .5) * vec2(uAspect, 1.);
  float d = length(c);
  vec2 dir = d > 0. ? c / d : vec2(0.);
  float push = 0.;
  for (int i = 0; i < 3; i++) {
    float age = uWaves[i];
    if (age < 0.) continue;
    float front = .12 + age * .55, x = (d - front) / .07;
    push += sin(x * 5.) * exp(-x * x) * .02 * exp(-age * 1.3);
  }
  vec2 uv = vUv + dir * push / vec2(uAspect, 1.);
  float fringe = .0012 * d * d + abs(push) * .25;
  vec3 col = vec3(texture2D(tDiffuse, uv + dir * fringe).r, texture2D(tDiffuse, uv).g, texture2D(tDiffuse, uv - dir * fringe).b);
  col += vec3(.9, .7, 1.) * abs(push) * 6.;
  col = aces(col * 1.05);
  col *= 1. - smoothstep(.45, 1.15, d) * .55;
  col = pow(col, vec3(1. / 2.2));
  col += (fract(sin(dot(gl_FragCoord.xy + uTime * 61., vec2(12.9898, 78.233))) * 43758.5453) - .5) * .022;
  gl_FragColor = vec4(col, 1.);
}
`;
