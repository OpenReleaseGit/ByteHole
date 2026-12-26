// The 3D scene: the black hole, a star or planet for every torrent, and the peers feeding them.
import * as THREE from './vendor/three.js';
import * as GLSL from './shaders.js';

const TAU = Math.PI * 2;
const STAR_BYTES = 4e9;            // torrents this large or larger are stars; smaller ones are planets
const MAX_BODIES = 28, STREAM_POINTS = 520, MAX_PEERS = 110, PEERS_EACH = 9, LINK_STEPS = 14, PULSES = 3;
const ORBIT_OUT = 9.4, ORBIT_IN = 4.3, HALO = 10.6;
const PLANETS = [[0x3fa7ff, 0xbfe6ff], [0x19c7a3, 0xd9fff0], [0xd96a3a, 0xffd9a6], [0x9a6bff, 0xf0c8ff], [0xd9b36a, 0x8a5a2c], [0x4f7dff, 0xff9fd6]];
const STARS = [[0xffd27a, 0xfff6d6], [0x9fc4ff, 0xffffff], [0xff9a5a, 0xffe0a8], [0xff6f7f, 0xffc4a8]];

/** A steady number in [0, 1) from text, so a torrent or peer always lands in the same place. */
function hash(text, salt = 0) {
  let h = 2166136261 ^ salt;
  for (let i = 0; i < text.length; i++) h = Math.imul(h ^ text.charCodeAt(i), 16777619);
  h ^= h >>> 13; h = Math.imul(h, 0x5bd1e995); h ^= h >>> 15;
  return (h >>> 0) / 4294967296;
}

const ease = (x) => x * x * (3 - 2 * x);
const clamp = (x, lo, hi) => Math.min(hi, Math.max(lo, x));

export function createScene(canvas, labelLayer) {
  const renderer = new THREE.WebGLRenderer({ canvas, antialias: false, powerPreference: 'high-performance' });
  renderer.autoClear = false;
  const camera = new THREE.PerspectiveCamera(40, 1, 0.1, 200);
  const scene = new THREE.Scene();

  // ---- The hole, drawn into its own target so its cost can be scaled without blurring anything else ----
  const quad = new THREE.PlaneGeometry(2, 2);
  const holeUniforms = {
    uCam: { value: new THREE.Vector3() }, uBasis: { value: new THREE.Matrix3() }, uView: { value: new THREE.Vector2() },
    uTime: { value: 0 }, uPower: { value: 0 }, uFrame: { value: 0 }, uSteps: { value: 150 },
  };
  const holeScene = new THREE.Scene();
  holeScene.add(new THREE.Mesh(quad, new THREE.ShaderMaterial({ uniforms: holeUniforms, vertexShader: GLSL.FULLSCREEN_VERT, fragmentShader: GLSL.HOLE_FRAG, depthTest: false, depthWrite: false })));
  const flatCamera = new THREE.OrthographicCamera(-1, 1, 1, -1, 0, 1);
  const targetOptions = { type: THREE.HalfFloatType, depthBuffer: false };
  const holeTarget = new THREE.WebGLRenderTarget(4, 4, targetOptions);

  const backdrop = new THREE.Mesh(quad, new THREE.ShaderMaterial({ uniforms: { uHole: { value: holeTarget.texture } }, vertexShader: GLSL.FULLSCREEN_VERT, fragmentShader: GLSL.BACKDROP_FRAG, depthTest: false, depthWrite: false }));
  backdrop.frustumCulled = false;
  backdrop.renderOrder = -10;
  scene.add(backdrop);
  // Writes depth only, so anything that passes behind the shadow is hidden by it.
  const shadow = new THREE.Mesh(new THREE.SphereGeometry(2.45, 48, 24), new THREE.MeshBasicMaterial({ colorWrite: false }));
  shadow.renderOrder = -5;
  scene.add(shadow);

  // ---- Post-processing ----
  const composer = new THREE.EffectComposer(renderer, new THREE.WebGLRenderTarget(4, 4, { type: THREE.HalfFloatType }));
  composer.addPass(new THREE.RenderPass(scene, camera));
  const bloom = new THREE.UnrealBloomPass(new THREE.Vector2(4, 4), 0.55, 0.7, 0.85);
  composer.addPass(bloom);
  const finalPass = new THREE.ShaderPass({ uniforms: { tDiffuse: { value: null }, uAspect: { value: 1 }, uTime: { value: 0 }, uWaves: { value: new THREE.Vector3(-1, -1, -1) } }, vertexShader: GLSL.FULLSCREEN_VERT, fragmentShader: GLSL.FINAL_FRAG });
  composer.addPass(finalPass);

  // ---- Peers and links ----
  const additive = { transparent: true, blending: THREE.AdditiveBlending, depthWrite: false };
  function tinted(count, fragmentShader) {
    const geometry = new THREE.BufferGeometry();
    geometry.setAttribute('position', new THREE.BufferAttribute(new Float32Array(count * 3), 3).setUsage(THREE.DynamicDrawUsage));
    geometry.setAttribute('aColor', new THREE.BufferAttribute(new Float32Array(count * 4), 4).setUsage(THREE.DynamicDrawUsage));
    geometry.setAttribute('aSize', new THREE.BufferAttribute(new Float32Array(count), 1).setUsage(THREE.DynamicDrawUsage));
    geometry.setDrawRange(0, 0);
    const material = new THREE.ShaderMaterial({ uniforms: { uScale: { value: 1 } }, vertexShader: GLSL.TINT_VERT, fragmentShader, ...additive });
    return { geometry, material, at: 0 };
  }
  const links = tinted(MAX_PEERS * (LINK_STEPS + 2) * 2, GLSL.LINE_FRAG);
  const dots = tinted(MAX_PEERS * (1 + PULSES), GLSL.POINT_FRAG);
  for (const [part, Kind] of [[links, THREE.LineSegments], [dots, THREE.Points]]) {
    const object = new Kind(part.geometry, part.material);
    object.frustumCulled = false;
    scene.add(object);
  }
  function put(part, p, r, g, b, a, size = 0) {
    const i = part.at++;
    part.geometry.attributes.position.setXYZ(i, p.x, p.y, p.z);
    part.geometry.attributes.aColor.setXYZW(i, r, g, b, a);
    part.geometry.attributes.aSize.setX(i, size);
  }

  // ---- Bodies ----
  const sphere = new THREE.SphereGeometry(1, 48, 32);
  const streamGeometry = new THREE.BufferGeometry();
  {
    const seeds = new Float32Array(STREAM_POINTS * 4);
    for (let i = 0; i < seeds.length; i++) seeds[i] = Math.random();
    streamGeometry.setAttribute('aSeed', new THREE.BufferAttribute(seeds, 4));
    streamGeometry.setAttribute('position', new THREE.BufferAttribute(new Float32Array(STREAM_POINTS * 3), 3));
  }
  const orbitGeometry = new THREE.BufferGeometry().setFromPoints(Array.from({ length: 129 }, (_, i) => new THREE.Vector3(Math.cos(i / 128 * TAU), 0, Math.sin(i / 128 * TAU))));
  const bodies = new Map();
  let torrents = [], selected = null, hovered = null, pickHandler = () => {};

  function makeBody(t, index) {
    const star = t.size >= STAR_BYTES || (t.size === 0 && hash(t.id, 5) > 0.6);
    const palette = (star ? STARS : PLANETS)[Math.floor(hash(t.id, 1) * (star ? STARS : PLANETS).length)];
    const color = new THREE.Color(palette[0]), color2 = new THREE.Color(palette[1]);
    const uniforms = { uColor: { value: color }, uColor2: { value: color2 }, uCenter: { value: new THREE.Vector3() }, uStar: { value: star ? 1 : 0 }, uEaten: { value: 0 }, uSeed: { value: hash(t.id, 2) }, uTime: { value: 0 }, uDim: { value: 1 }, uHover: { value: 0 } };
    const mesh = new THREE.Mesh(sphere, new THREE.ShaderMaterial({ uniforms, vertexShader: GLSL.BODY_VERT, fragmentShader: GLSL.BODY_FRAG }));
    const glow = new THREE.Mesh(new THREE.PlaneGeometry(1, 1), new THREE.ShaderMaterial({ uniforms: { uColor: { value: color }, uStrength: { value: 1 } }, vertexShader: GLSL.GLOW_VERT, fragmentShader: GLSL.GLOW_FRAG, ...additive }));
    const streamUniforms = { uTime: holeUniforms.uTime, uRadius: { value: 8 }, uAngle: { value: 0 }, uTilt: { value: 0 }, uNode: { value: 0 }, uRate: { value: 0 }, uSize: { value: 0.3 }, uScale: { value: 1 }, uColor: { value: star ? color : color2 } };
    const stream = new THREE.Points(streamGeometry, new THREE.ShaderMaterial({ uniforms: streamUniforms, vertexShader: GLSL.STREAM_VERT, fragmentShader: GLSL.POINT_FRAG, ...additive }));
    stream.frustumCulled = false;
    const orbit = new THREE.LineLoop(orbitGeometry, new THREE.LineBasicMaterial({ color: 0xd9a6ff, transparent: true, opacity: 0.06, ...additive }));
    const tiltSign = hash(t.id, 3) < 0.5 ? -1 : 1;
    const label = document.createElement('button');
    label.className = 'label';
    label.innerHTML = '<span class="label-name"></span><span class="label-stat"></span>';
    label.addEventListener('click', () => pickHandler(t.id));
    label.addEventListener('pointerenter', () => { hovered = t.id; });
    label.addEventListener('pointerleave', () => { if (hovered === t.id) hovered = null; });
    labelLayer.append(label);
    scene.add(mesh, glow, stream, orbit);
    return {
      star, mesh, glow, stream, orbit, label, uniforms, streamUniforms, color,
      angle: index * 2.39996 + hash(t.id, 4), node: hash(t.id, 6) * TAU, tilt: tiltSign * (0.1 + hash(t.id, 7) * 0.2), lane: hash(t.id, 8),
      radius: 30, eaten: 0, rate: 0, born: clock, position: new THREE.Vector3(), screen: new THREE.Vector3(), shown: 0, peers: [],
    };
  }

  function dropBody(id) {
    const b = bodies.get(id);
    scene.remove(b.mesh, b.glow, b.stream, b.orbit);
    b.mesh.material.dispose(); b.glow.material.dispose(); b.glow.geometry.dispose(); b.stream.material.dispose(); b.orbit.material.dispose();
    b.label.remove();
    bodies.delete(id);
  }

  /** A peer's place in the small constellation that trails outside its torrent: x outward, y up, z along the orbit. */
  function peerOffset(address) {
    return new THREE.Vector3(1.6 + hash(address, 11) * 2.8, (hash(address, 12) - 0.5) * 4.6, (hash(address, 13) - 0.5) * 5.4);
  }

  // ---- Camera ----
  const view = { azimuth: 0.35, tilt: 0.085, distance: 18, azimuthTo: 0.35, tiltTo: 0.085, distanceTo: 18, pointerX: 0, pointerY: 0 };
  let dragging = null;
  canvas.addEventListener('pointerdown', (e) => { dragging = { x: e.clientX, y: e.clientY, moved: 0 }; canvas.setPointerCapture(e.pointerId); });
  canvas.addEventListener('pointermove', (e) => {
    view.pointerX = e.clientX / canvas.clientWidth * 2 - 1;
    view.pointerY = e.clientY / canvas.clientHeight * 2 - 1;
    if (dragging) {
      const dx = e.clientX - dragging.x, dy = e.clientY - dragging.y;
      dragging.moved += Math.abs(dx) + Math.abs(dy);
      dragging.x = e.clientX; dragging.y = e.clientY;
      view.azimuthTo -= dx * 0.005;
      view.tiltTo = clamp(view.tiltTo + dy * 0.004, 0.03, 0.75);
    } else {
      hovered = nearest(e.clientX, e.clientY);
      canvas.style.cursor = hovered ? 'pointer' : 'grab';
    }
  });
  canvas.addEventListener('pointerup', (e) => {
    if (dragging && dragging.moved < 6) pickHandler(nearest(e.clientX, e.clientY));
    dragging = null;
  });
  canvas.addEventListener('wheel', (e) => { view.distanceTo = clamp(view.distanceTo * Math.exp(e.deltaY * 0.001), 11, 30); e.preventDefault(); }, { passive: false });
  canvas.addEventListener('dblclick', () => { view.azimuthTo = Math.round(view.azimuth / TAU) * TAU + 0.35; view.tiltTo = 0.085; view.distanceTo = 18; });

  function nearest(x, y) {
    let best = null, bestDistance = Infinity;
    for (const [id, b] of bodies) {
      if (b.shown < 0.3) continue;
      const d = Math.hypot(b.screen.x - x, b.screen.y - y) - b.screen.z;
      if (d < 14 && d < bestDistance) { best = id; bestDistance = d; }
    }
    return best;
  }

  // ---- Sizing and quality ----
  let width = 0, height = 0, holeScale = 0.75, quality = 'auto', slowFrames = 0, fastFrames = 0;
  function resize() {
    const w = canvas.clientWidth, h = canvas.clientHeight;
    if (!w || !h) return;
    const ratio = Math.min(window.devicePixelRatio || 1, quality === 'low' ? 1 : 1.5);
    if (w !== width || h !== height || renderer.getPixelRatio() !== ratio) {
      width = w; height = h;
      renderer.setPixelRatio(ratio);
      renderer.setSize(w, h, false);
      composer.setPixelRatio(ratio);
      composer.setSize(w, h);
      camera.aspect = w / h;
      camera.updateProjectionMatrix();
      finalPass.uniforms.uAspect.value = w / h;
      sizeHole();
    }
  }
  function sizeHole() {
    const ratio = renderer.getPixelRatio() * holeScale;
    holeTarget.setSize(Math.max(2, Math.round(width * ratio)), Math.max(2, Math.round(height * ratio)));
  }
  /** Trades the hole's sharpness for smoothness on slower graphics chips, and back when there is headroom. */
  function tune(frameMillis) {
    if (quality !== 'auto') return;
    slowFrames = frameMillis > 24 ? slowFrames + 1 : 0;
    fastFrames = frameMillis < 13 ? fastFrames + 1 : 0;
    if (slowFrames > 20 && holeScale > 0.36) { holeScale = Math.max(0.35, holeScale - 0.1); slowFrames = 0; sizeHole(); }
    if (fastFrames > 240 && holeScale < 1) { holeScale = Math.min(1, holeScale + 0.1); fastFrames = 0; sizeHole(); }
  }

  // ---- Frame ----
  let clock = 0, power = 0, frame = 0, session = { live: 0, peak: 0 };
  const waves = [-1, -1, -1];
  const right = new THREE.Vector3(), up = new THREE.Vector3(), forward = new THREE.Vector3(), tmp = new THREE.Vector3(), mid = new THREE.Vector3(), lineA = new THREE.Vector3(), lineB = new THREE.Vector3();

  function step(dt, draw = true) {
    clock += dt;
    frame++;
    resize();
    const k = 1 - Math.exp(-dt * 6);
    view.azimuth += (view.azimuthTo - view.azimuth) * k;
    view.tilt += (view.tiltTo - view.tilt) * k;
    view.distance += (view.distanceTo - view.distance) * k;
    // A narrow window pulls the camera back so the orbits still fit.
    const distance = view.distance * Math.max(1, 1.55 / camera.aspect);
    const azimuth = view.azimuth + view.pointerX * 0.03, tilt = view.tilt - view.pointerY * 0.012;
    camera.position.set(Math.sin(azimuth) * Math.cos(tilt), Math.sin(tilt), Math.cos(azimuth) * Math.cos(tilt)).multiplyScalar(distance);
    camera.lookAt(0, 0, 0);
    camera.updateMatrixWorld();
    camera.matrixWorld.extractBasis(right, up, forward);
    holeUniforms.uCam.value.copy(camera.position);
    holeUniforms.uBasis.value.set(right.x, up.x, -forward.x, right.y, up.y, -forward.y, right.z, up.z, -forward.z);
    const tanV = Math.tan(camera.fov * Math.PI / 360);
    holeUniforms.uView.value.set(tanV * camera.aspect, tanV);
    holeUniforms.uTime.value = clock;
    holeUniforms.uFrame.value = frame % 64;
    const pull = session.live > 0 ? clamp(0.35 + 0.65 * session.live / Math.max(session.peak, 2e6), 0, 1) : 0;
    power += (pull - power) * (1 - Math.exp(-dt * 1.5));
    holeUniforms.uPower.value = power;
    for (let i = 0; i < 3; i++) if (waves[i] >= 0) waves[i] = waves[i] > 4 ? -1 : waves[i] + dt;
    finalPass.uniforms.uWaves.value.set(waves[0], waves[1], waves[2]);
    finalPass.uniforms.uTime.value = frame % 240;

    const pointScale = height * renderer.getPixelRatio() / tanV;
    links.material.uniforms.uScale.value = dots.material.uniforms.uScale.value = pointScale;
    links.at = dots.at = 0;
    const topRate = Math.max(1, ...torrents.map((t) => t.live));
    for (const t of torrents) {
      const b = bodies.get(t.id);
      if (b) moveBody(t, b, dt, topRate, pointScale);
    }
    for (const part of [links, dots]) {
      part.geometry.setDrawRange(0, part.at);
      for (const name of ['position', 'aColor', 'aSize']) part.geometry.attributes[name].needsUpdate = true;
    }

    if (!draw) return;
    renderer.setRenderTarget(holeTarget);
    renderer.render(holeScene, flatCamera);
    composer.render();
  }

  function moveBody(t, b, dt, topRate, pointScale) {
    const active = t.phase === 'downloading' || t.phase === 'metadata' || t.phase === 'checking';
    const finished = t.phase === 'seeding' || t.phase === 'done';
    const k = 1 - Math.exp(-dt * 1.4);
    const home = finished ? HALO + b.lane * 1.3 : ORBIT_OUT - (ORBIT_OUT - ORBIT_IN) * ease(clamp(t.progress, 0, 1)) + (b.lane - 0.5) * 0.9;
    b.radius += (home - b.radius) * k;
    b.eaten += ((finished ? 0 : t.progress) - b.eaten) * k;
    b.rate += ((active ? clamp(0.15 + 0.85 * t.live / topRate, 0, 1) * (t.live > 0 ? 1 : 0) : 0) - b.rate) * k;
    b.angle += dt * 0.32 * Math.pow(b.radius / 8, -1.5) * (active ? 1 : finished ? 0.5 : 0.1);

    const tilt = finished ? b.tilt * 0.35 : b.tilt;
    const x = b.radius * Math.cos(b.angle), z = b.radius * Math.sin(b.angle);
    const y1 = -z * Math.sin(tilt), z1 = z * Math.cos(tilt);
    b.position.set(x * Math.cos(b.node) + z1 * Math.sin(b.node), y1, -x * Math.sin(b.node) + z1 * Math.cos(b.node));

    const bytes = Math.max(t.size, 2e7);
    const base = finished ? 0.15 : b.star ? clamp(0.36 + Math.log10(bytes / STAR_BYTES) * 0.15, 0.36, 0.56) : clamp(0.22 + Math.log10(bytes / 1e8) * 0.11, 0.2, 0.4);
    const size = base * (1 - 0.45 * b.eaten) * Math.min(1, (clock - b.born) * 1.5 + 0.2);
    const picked = t.id === selected, hot = t.id === hovered || picked;
    b.mesh.position.copy(b.position);
    b.mesh.lookAt(0, 0, 0);
    b.mesh.scale.set(size, size, size * (1 + 0.55 * b.eaten * (active ? 1 : 0.3)));
    b.uniforms.uCenter.value.copy(b.position);
    b.uniforms.uEaten.value = b.eaten;
    b.uniforms.uTime.value = clock;
    b.uniforms.uDim.value = finished ? 1.5 : t.phase === 'paused' ? 0.45 : t.phase === 'failed' ? 0.3 : 1;
    b.uniforms.uHover.value += ((hot ? 1 : 0) - b.uniforms.uHover.value) * (1 - Math.exp(-dt * 10));
    if (finished) { b.uniforms.uStar.value = 1; b.uniforms.uColor.value.set(0xbfe9ff); b.uniforms.uColor2.value.set(0xffffff); }
    b.glow.position.copy(b.position);
    const halo = size * (b.star || finished ? 6.5 : 3.2) * (1 + 0.25 * b.uniforms.uHover.value);
    b.glow.scale.set(halo, halo, 1);
    b.glow.material.uniforms.uStrength.value = (b.star || finished ? 0.3 : 0.08 + 0.2 * b.rate) * (t.phase === 'paused' ? 0.3 : 1);

    const s = b.streamUniforms;
    s.uRadius.value = b.radius; s.uAngle.value = b.angle; s.uTilt.value = tilt; s.uNode.value = b.node;
    s.uRate.value = b.rate; s.uSize.value = size; s.uScale.value = pointScale;
    b.stream.visible = b.rate > 0.01;
    b.orbit.scale.setScalar(b.radius);
    b.orbit.rotation.set(0, 0, 0);
    b.orbit.rotateY(b.node); b.orbit.rotateX(tilt);
    b.orbit.material.opacity = picked ? 0.42 : hot ? 0.24 : finished ? 0.025 : 0.07;

    // Peers: a node each, a curved link to the body, and pulses of data running down the link.
    const outward = tmp.copy(b.position).setY(0).normalize(), ox = outward.x, oz = outward.z;
    for (const peer of b.peers) peer.home.set(ox * peer.offset.x - oz * peer.offset.z, peer.offset.y, oz * peer.offset.x + ox * peer.offset.z).add(b.position);
    for (const peer of active ? b.peers : []) {
      if (dots.at + 1 + PULSES > MAX_PEERS * (1 + PULSES)) break;
      const strength = clamp(peer.down / Math.max(t.live, 1) * 3, 0, 1), on = peer.down > 500;
      const from = peer.home;
      mid.addVectors(from, b.position).multiplyScalar(0.5);
      mid.y += (from.y - b.position.y) * 0.45;
      put(dots, from, 0.45, 0.85, 1, on ? 0.8 : 0.3, 0.022 + 0.035 * strength);
      let previous = lineA.copy(from), point = lineB;
      for (let i = 1; i <= LINK_STEPS; i++) {
        const u = i / LINK_STEPS;
        bezier(from, mid, b.position, u, point);
        const alpha = (on ? 0.06 + 0.22 * strength : 0.03) * (0.3 + 0.7 * u);
        put(links, previous, 0.35, 0.75, 1, alpha);
        put(links, point, 0.35, 0.75, 1, alpha);
        [previous, point] = [point, previous];
      }
      if (on) {
        for (let i = 0; i < PULSES; i++) {
          const u = (clock * (0.25 + 0.5 * strength) + i / PULSES + peer.phase) % 1;
          put(dots, bezier(from, mid, b.position, u, tmp), 0.7, 0.95, 1, Math.sin(u * Math.PI), 0.02 + 0.025 * strength);
        }
      }
      if (peer.friend) {
        put(links, from, 0.6, 0.5, 1, 0.09);
        put(links, peer.friend.home, 0.6, 0.5, 1, 0.09);
      }
    }

    // Label
    tmp.copy(b.position).project(camera);
    const behind = tmp.z > 1 || camera.position.distanceTo(b.position) > camera.position.length() && Math.hypot(tmp.x * camera.aspect, tmp.y) * camera.position.length() * Math.tan(camera.fov * Math.PI / 360) < 3.1;
    b.mesh.visible = b.glow.visible = !behind;
    b.shown += ((behind ? 0 : 1) - b.shown) * (1 - Math.exp(-dt * 8));
    const pixels = size / camera.position.distanceTo(b.position) / Math.tan(camera.fov * Math.PI / 360) * height / 2;
    b.screen.set((tmp.x + 1) / 2 * width, (1 - tmp.y) / 2 * height, pixels);
    const quiet = finished && !hot;
    b.label.style.opacity = b.shown * (quiet ? 0 : 1);
    b.label.style.pointerEvents = b.shown > 0.5 && !quiet ? 'auto' : 'none';
    b.label.style.transform = `translate(${b.screen.x.toFixed(1)}px, ${(b.screen.y + pixels + 10).toFixed(1)}px) translateX(-50%)`;
    b.label.classList.toggle('picked', picked);
  }

  function bezier(a, b, c, u, out) {
    const v = 1 - u;
    return out.set(v * v * a.x + 2 * v * u * b.x + u * u * c.x, v * v * a.y + 2 * v * u * b.y + u * u * c.y, v * v * a.z + 2 * v * u * b.z + u * u * c.z);
  }

  let running = true, last = performance.now();
  function loop(now) {
    requestAnimationFrame(loop);
    if (!running || document.hidden) { last = now; return; }
    const elapsed = now - last;
    last = now;
    tune(elapsed);
    step(Math.min(elapsed / 1000, 0.1));
  }
  requestAnimationFrame(loop);

  return {
    /** Takes the latest picture of the session. `describe` gives each body's two label lines. */
    update(state, describe) {
      session = state.session;
      torrents = state.torrents.slice(0, MAX_BODIES);
      const live = new Set(torrents.map((t) => t.id));
      for (const id of [...bodies.keys()]) if (!live.has(id)) dropBody(id);
      for (const t of torrents) {
        let b = bodies.get(t.id);
        if (!b) {
          bodies.set(t.id, b = makeBody(t, bodies.size));
          if (clock > 1) this.wave();
        }
        const [name, stat] = describe(t);
        b.label.children[0].textContent = name;
        b.label.children[1].textContent = stat;
        b.label.dataset.phase = t.phase;
        b.peers = t.peers.slice(0, PEERS_EACH).map((p) => ({ down: p.down, offset: peerOffset(p.address), home: new THREE.Vector3(), phase: hash(p.address, 15) }));
        // Each node also links to its nearest neighbour, which knits the constellation together.
        for (const peer of b.peers) {
          let bestDistance = Infinity;
          for (const other of b.peers) {
            const d = other === peer ? Infinity : peer.offset.distanceToSquared(other.offset);
            if (d < bestDistance) { peer.friend = other; bestDistance = d; }
          }
        }
      }
    },
    select(id) { selected = id; },
    onPick(handler) { pickHandler = handler; },
    /** Sends a gravitational ripple out from the hole. */
    wave() { waves[waves.indexOf(Math.min(...waves))] = 0; },
    setQuality(q) {
      if (q === quality) return;
      quality = q;
      holeScale = q === 'low' ? 0.5 : q === 'high' ? 1 : 0.75;
      holeUniforms.uSteps.value = q === 'low' ? 100 : 150;
      width = 0;
    },
    /** Stops drawing while the window is hidden in the tray. */
    pause(on) { running = !on; },
    /** For tests and still pictures: stops the clock and draws exactly the moments asked for. */
    freeze() { running = false; },
    advance(seconds, frames = 1) { for (let i = 1; i <= frames; i++) step(seconds / frames, i === frames); },
    view,
  };
}
