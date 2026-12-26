// The scene, drawn flat: a black hole in the middle, a planet for every torrent orbiting it, and the peers
// feeding each one as a web of nodes on the rim.

const TAU = Math.PI * 2;
const MAX_BODIES = 28, PEERS_EACH = 10;
const PLANETS = [['#3fa7ff', '#bfe6ff'], ['#19c7a3', '#b8f5e3'], ['#ff7a59', '#ffd0a6'], ['#9a6bff', '#e3ccff'], ['#f2b84b', '#fff0c2'], ['#ff5fa8', '#ffc9e3']];
// The glow around the hole, as flat rings from the outside in, and the arcs that turn on top of them.
const HALO = [[1.74, '#3b2a8c'], [1.52, '#8f6bff'], [1.33, '#ffb4ec'], [1.15, '#ffffff']];
const VORTEX = [
  { at: 1.24, width: 0.05, color: '#ffb4ec', arcs: [[0.0, 1.5], [3.3, 1.1]] },
  { at: 1.425, width: 0.05, color: '#ffffff', arcs: [[0.9, 1.2], [3.7, 0.8], [5.3, 0.5]] },
  { at: 1.63, width: 0.05, color: '#c9b3ff', arcs: [[2.1, 1.6], [5.4, 0.9]] },
  { at: 1.9, width: 0.035, color: '#8f6bff', arcs: [[0.3, 1.5], [2.6, 1.1], [4.4, 1.6]] },
];
// The dust band across the hole, from its outer edge inwards: how wide, how tall, how thick, and the colour.
const BAND = [[2.3, 0.8, 0.13, '#ff8a4c'], [2.04, 0.68, 0.075, '#ffc46b'], [1.84, 0.6, 0.04, '#fff0c2']];
const INK = '#f4eefc', FAINT = '#9d92b0', CYAN = '#7fe3ff', PINK = '#ffb4ec';

/** The colours of a torrent's planet, so lists can show the same ones. */
export const planetOf = (id) => PLANETS[Math.floor(hash(id, 1) * PLANETS.length)];

/** A steady number in [0, 1) from text, so a torrent or peer always lands in the same place. */
function hash(text, salt = 0) {
  let h = 2166136261 ^ salt;
  for (let i = 0; i < text.length; i++) h = Math.imul(h ^ text.charCodeAt(i), 16777619);
  h ^= h >>> 13; h = Math.imul(h, 0x5bd1e995); h ^= h >>> 15;
  return (h >>> 0) / 4294967296;
}
const clamp = (x, lo, hi) => Math.min(hi, Math.max(lo, x));
const ease = (x) => x * x * (3 - 2 * x);

export function createScene(canvas) {
  const g = canvas.getContext('2d');
  const sky = Array.from({ length: 150 }, () => ({ x: Math.random(), y: Math.random(), size: 0.5 + Math.random() * 1.2, phase: Math.random() * TAU }));
  const bodies = new Map();
  const waves = [];
  let torrents = [], history = [], session = { live: 0, peak: 0 };
  let readout = { value: '', unit: '', caption: '' };
  let selected = null, hovered = null, pickHandler = () => {};
  let width = 0, height = 0, ratio = 1, clock = 0, power = 0;
  let mini = false, bare = false, quiet = false, falling = false;
  let centerX = 0, insetLeft = 0, insetRight = 0;
  // Layout, recomputed when the window changes: the hole's radius, the orbit band, the rim where peers sit, and how
  // far orbits stretch sideways to use a wide window.
  let hole = 80, orbitIn = 200, orbitOut = 340, rim = 400, stretch = 1, centerY = 0;

  function resize() {
    const w = canvas.clientWidth, h = canvas.clientHeight, r = Math.min(window.devicePixelRatio || 1, 2);
    if (!w || !h) return false;
    if (w !== width || h !== height || r !== ratio) {
      width = w; height = h; ratio = r;
      canvas.width = Math.round(w * r);
      canvas.height = Math.round(h * r);
      if (!centerX) centerX = w / 2;
    }
    if (mini) {
      centerX = width / 2;
      centerY = height / 2;
      rim = Math.min(width, height) / 2 - (bare ? 2 : 8);
      hole = rim * (bare ? 0.44 : 0.36);
      orbitIn = hole * 2.2;
      orbitOut = rim;
      stretch = 1;
      return true;
    }
    const usable = Math.max(360, width - insetLeft - insetRight);
    centerY = height / 2 - 8;
    const reach = Math.min(height / 2 - 112, usable / 2 - 60);   // room for the dock below and labels beside
    rim = Math.max(150, reach);
    hole = clamp(rim * 0.23, 46, 110);
    orbitIn = hole * 3.05;
    orbitOut = Math.max(orbitIn + 40, rim - 40);
    stretch = clamp((usable / 2 - 150) / rim, 1, 1.55);
    return true;
  }

  /** How much wider than tall an orbit of this radius is. Close to the hole orbits become round. */
  const widen = (radius) => 1 + (stretch - 1) * clamp((radius - hole * 1.2) / (orbitIn - hole * 1.2), 0, 1);
  function place(radius, angle, out) {
    out.x = centerX + Math.cos(angle) * radius * widen(radius);
    out.y = centerY + Math.sin(angle) * radius;
    return out;
  }
  function orbitPath(radius) {
    g.beginPath();
    g.ellipse(centerX, centerY, radius * widen(radius), radius, 0, 0, TAU);
  }

  function makeBody(t, index) {
    const [color, light] = planetOf(t.id);
    return { color, light, look: Math.floor(hash(t.id, 2) * 3), ringed: hash(t.id, 3) < 0.35, tilt: hash(t.id, 5) - 0.5,
      angle: index * 2.39996 + hash(t.id, 4), lane: hash(t.id, 8),
      radius: rim * 1.6, rate: 0, hover: 0, born: clock, x: 0, y: 0, size: 10, peers: [], name: '', stat: '' };
  }

  // ---- Drawing ----

  const point = { x: 0, y: 0 };

  function drawBackdrop() {
    g.fillStyle = '#08070f';
    g.fillRect(0, 0, width, height);
    g.fillStyle = '#ffffff';
    for (const s of sky) {
      g.globalAlpha = 0.18 + 0.3 * (0.5 + 0.5 * Math.sin(clock * 0.8 + s.phase));
      g.fillRect(s.x * width, s.y * height, s.size, s.size);
    }
    g.globalAlpha = 1;
    g.lineWidth = 1;
    g.strokeStyle = 'rgba(166, 120, 255, 0.16)';
    for (let i = 0; i <= 3; i++) {
      orbitPath(orbitIn + (orbitOut - orbitIn) * i / 3);
      g.stroke();
    }
    g.setLineDash([2, 9]);
    g.strokeStyle = 'rgba(127, 227, 255, 0.22)';
    orbitPath(rim);
    g.stroke();
    g.setLineDash([]);
  }

  /** Half of the dust band: the far half is drawn before the hole, the near half over it. */
  function drawBand(near) {
    g.lineCap = 'round';
    for (const [rx, ry, thick, color] of BAND) {
      g.strokeStyle = color;
      g.lineWidth = hole * thick;
      g.beginPath();
      g.ellipse(centerX, centerY, hole * rx, hole * ry, -0.12, near ? 0.02 : Math.PI + 0.02, near ? Math.PI - 0.02 : TAU - 0.02);
      g.stroke();
    }
    // Clumps of dust riding the band, faster the harder the hole is pulling.
    g.fillStyle = '#08070f';
    for (let i = 0; i < 9; i++) {
      const a = (i * 0.698 + clock * (0.12 + 0.5 * power)) % TAU;
      if ((a < Math.PI) !== near) continue;
      const x = Math.cos(a) * hole * 2.3, y = Math.sin(a) * hole * 0.8, tilt = -0.12;
      g.beginPath();
      g.arc(centerX + x * Math.cos(tilt) - y * Math.sin(tilt), centerY + x * Math.sin(tilt) + y * Math.cos(tilt), hole * 0.028, 0, TAU);
      g.fill();
    }
    g.lineCap = 'butt';
  }

  function drawHole() {
    drawBand(false);
    for (const [at, color] of HALO) {
      g.fillStyle = color;
      g.beginPath();
      g.arc(centerX, centerY, hole * at * (1 + 0.012 * Math.sin(clock * 2 + at * 5) * (0.4 + power)), 0, TAU);
      g.fill();
    }
    const spin = 0.3 + 1.2 * power;
    g.lineCap = 'round';
    for (const ring of VORTEX) {
      g.strokeStyle = ring.color;
      g.lineWidth = hole * ring.width;
      const turn = clock * spin * Math.pow(ring.at, -1.5) * 1.6;
      for (const [start, length] of ring.arcs) {
        g.beginPath();
        g.arc(centerX, centerY, hole * ring.at, start + turn, start + turn + length);
        g.stroke();
      }
    }
    g.lineCap = 'butt';

    // The last minute and a half of speed, as bars around the hole. The newest is at the top.
    const samples = bare ? [] : history.slice(-90), top = Math.max(1, ...samples), inner = hole * 2.5;
    g.lineWidth = Math.max(1.5, hole * 0.03);
    for (let i = 0; i < samples.length; i++) {
      const a = -Math.PI / 2 - (samples.length - 1 - i) / 90 * TAU, length = hole * (0.03 + 0.26 * samples[i] / top);
      g.strokeStyle = `rgba(255, 180, 236, ${0.2 + 0.7 * i / samples.length})`;
      g.beginPath();
      g.moveTo(centerX + Math.cos(a) * inner, centerY + Math.sin(a) * inner);
      g.lineTo(centerX + Math.cos(a) * (inner + length), centerY + Math.sin(a) * (inner + length));
      g.stroke();
    }

    g.fillStyle = '#000';
    g.beginPath();
    g.arc(centerX, centerY, hole, 0, TAU);
    g.fill();
    drawBand(true);

    for (let i = waves.length - 1; i >= 0; i--) {
      const age = clock - waves[i];
      if (age > 2.4) { waves.splice(i, 1); continue; }
      g.strokeStyle = `rgba(255, 180, 236, ${0.7 * (1 - age / 2.4)})`;
      g.lineWidth = 2;
      orbitPath(hole + (rim * 1.25 - hole) * ease(age / 2.4));
      g.stroke();
    }

    if (bare) return;
    g.textAlign = 'center';
    g.textBaseline = 'middle';
    g.fillStyle = INK;
    let size = hole * 0.4;
    g.font = `400 ${size}px Michroma, sans-serif`;
    const wide = g.measureText(readout.value).width;
    if (wide > hole * 1.45) g.font = `400 ${size * hole * 1.45 / wide}px Michroma, sans-serif`;
    g.fillText(readout.value, centerX, centerY - hole * 0.2);
    g.fillStyle = PINK;
    g.font = `400 ${hole * 0.15}px Michroma, sans-serif`;
    g.fillText(readout.unit, centerX, centerY + hole * 0.14);
    g.fillStyle = FAINT;
    g.font = `600 ${Math.max(8, hole * 0.105)}px Barlow, sans-serif`;
    g.fillText(readout.caption, centerX, centerY + hole * 0.34);
  }

  function drawBody(t, b, dt) {
    const active = t.phase === 'downloading' || t.phase === 'metadata' || t.phase === 'checking';
    const finished = t.phase === 'seeding' || t.phase === 'done';
    const k = 1 - Math.exp(-dt * (falling ? 9 : 1.6));
    const home = falling ? hole * 0.5 : finished ? orbitOut + 22 : orbitOut - (orbitOut - orbitIn) * ease(clamp(t.progress, 0, 1)) + (b.lane - 0.5) * 14;
    b.radius += (home - b.radius) * k;
    b.rate += ((active && t.live > 0 ? clamp(0.2 + 0.8 * t.live / Math.max(session.live, 1), 0, 1) : 0) - b.rate) * k;
    b.angle += dt * (falling ? 2.4 : 0.22) * Math.pow(b.radius / orbitOut, -1.5) * (active ? 1 : finished ? 0.45 : 0.08);
    const picked = t.id === selected, hot = picked || t.id === hovered;
    b.hover += ((hot ? 1 : 0) - b.hover) * (1 - Math.exp(-dt * 12));
    place(b.radius, b.angle, b);
    const bytes = Math.max(t.size, 2e7);
    b.size = clamp(15 + Math.log10(bytes / 1e9) * 5.5, 8, 28) * (finished ? 0.5 : 1) * clamp(rim / 330, 0.8, 1.25);
    const dim = t.phase === 'paused' || t.phase === 'failed' ? 0.4 : 1;

    // Its orbit, and the stretch of it the body has just travelled.
    g.lineWidth = 1;
    g.strokeStyle = `rgba(255, 255, 255, ${picked ? 0.4 : 0.05 + 0.15 * b.hover})`;
    orbitPath(b.radius);
    g.stroke();
    if (!finished) {
      g.lineWidth = 3;
      g.lineCap = 'round';
      g.strokeStyle = b.color;
      for (let i = 0; i < 14; i++) {
        g.globalAlpha = 0.7 * dim * (1 - i / 14);
        g.beginPath();
        place(b.radius, b.angle - i * 0.045, point); g.moveTo(point.x, point.y);
        place(b.radius, b.angle - (i + 1) * 0.045, point); g.lineTo(point.x, point.y);
        g.stroke();
      }
      g.lineCap = 'butt';
    }

    // Matter torn off it, spiralling into the hole: a ribbon that thins as it falls, thicker the faster the download.
    if (b.rate > 0.02) {
      const steps = 44, into = hole * 1.9;
      g.lineCap = 'round';
      for (let i = 0; i < steps; i++) {
        const s = i / steps, s2 = (i + 1) / steps;
        const flow = 0.5 + 0.5 * Math.sin(s * 30 - clock * 7 + b.lane * 9);
        if (flow < 0.12) continue;
        g.strokeStyle = s > 0.72 ? '#ffffff' : s > 0.4 ? b.light : b.color;
        g.globalAlpha = dim * (0.35 + 0.65 * b.rate) * (1 - 0.35 * s);
        g.lineWidth = (1.2 + 4.2 * b.rate) * (1 - 0.72 * s);
        g.beginPath();
        place(b.radius + (into - b.radius) * Math.pow(s, 1.4), b.angle + 2.9 * s, point); g.moveTo(point.x, point.y);
        place(b.radius + (into - b.radius) * Math.pow(s2, 1.4), b.angle + 2.9 * s2, point); g.lineTo(point.x, point.y);
        g.stroke();
      }
      g.lineCap = 'butt';
      const grains = Math.round(16 * b.rate);
      for (let i = 0; i < grains; i++) {
        const s = (i / 16 + clock * (0.1 + 0.06 * hash(t.id, i))) % 1;
        place(b.radius + (into - b.radius) * Math.pow(s, 1.4) + (hash(t.id, 50 + i) - 0.5) * 22 * (1 - s), b.angle + 2.9 * s, point);
        g.globalAlpha = Math.min(1, s * 10) * (1 - s * 0.6);
        g.fillStyle = b.light;
        g.beginPath();
        g.arc(point.x, point.y, 2.2 - 1.2 * s, 0, TAU);
        g.fill();
      }
      g.globalAlpha = 1;
    }

    if (!mini) drawPeers(t, b, active);

    const size = b.size * (1 + 0.15 * b.hover) * Math.min(1, (clock - b.born) * 2 + 0.2);
    g.globalAlpha = dim;
    drawPlanet(b, size, dim);
    g.globalAlpha = 1;

    // Progress, as a ring around it.
    if (!finished) {
      g.lineWidth = 2.5;
      g.strokeStyle = 'rgba(255, 255, 255, 0.14)';
      g.beginPath(); g.arc(b.x, b.y, size + 6, 0, TAU); g.stroke();
      g.strokeStyle = t.phase === 'failed' ? '#ff6b81' : '#ffffff';
      g.lineCap = 'round';
      g.beginPath(); g.arc(b.x, b.y, size + 6, -Math.PI / 2, -Math.PI / 2 + TAU * clamp(t.progress, 0.004, 1)); g.stroke();
      g.lineCap = 'butt';
    }
    if (picked) {
      g.setLineDash([4, 6]);
      g.lineDashOffset = -clock * 14;
      g.strokeStyle = PINK;
      g.lineWidth = 1.5;
      g.beginPath(); g.arc(b.x, b.y, size + 13, 0, TAU); g.stroke();
      g.setLineDash([]);
    }
  }

  /** Flat planets: striped, cratered or capped, some with a ring, and always dark on the side away from the hole. */
  function drawPlanet(b, size, dim) {
    const ring = (from, to) => {
      g.strokeStyle = b.light;
      g.lineWidth = Math.max(1.5, size * 0.16);
      g.beginPath();
      g.ellipse(b.x, b.y, size * 1.75, size * 0.5, b.tilt, from, to);
      g.stroke();
    };
    if (b.ringed) ring(Math.PI, TAU);
    g.save();
    g.beginPath(); g.arc(b.x, b.y, size, 0, TAU); g.clip();
    g.translate(b.x, b.y);
    g.rotate(b.tilt);
    g.fillStyle = b.color;
    g.fillRect(-size, -size, size * 2, size * 2);
    g.fillStyle = b.light;
    g.globalAlpha = 0.75 * dim;
    if (b.look === 0) {
      g.fillRect(-size, -size * 0.45, size * 2, size * 0.3);
      g.fillRect(-size, size * 0.2, size * 2, size * 0.16);
    } else if (b.look === 1) {
      for (const [x, y, r] of [[-0.35, -0.3, 0.26], [0.3, 0.1, 0.18], [-0.1, 0.5, 0.14], [0.35, -0.55, 0.12]]) {
        g.beginPath(); g.arc(x * size, y * size, r * size, 0, TAU); g.fill();
      }
    } else {
      g.beginPath(); g.ellipse(0, -size, size * 0.8, size * 0.45, 0, 0, TAU); g.fill();
      g.beginPath(); g.ellipse(size * 0.1, size * 0.25, size * 0.55, size * 0.2, 0.3, 0, TAU); g.fill();
    }
    g.rotate(-b.tilt);
    const away = Math.atan2(b.y - centerY, b.x - centerX);
    g.fillStyle = '#05040a';
    g.globalAlpha = 0.5 * dim;
    g.beginPath(); g.arc(Math.cos(away) * size * 0.7, Math.sin(away) * size * 0.7, size, 0, TAU); g.fill();
    g.restore();
    g.globalAlpha = dim;
    if (b.ringed) ring(0, Math.PI);
  }

  /** Peers sit on the rim near their torrent. Each links to it and to its neighbour, and data pulses run inward. */
  function drawPeers(t, b, active) {
    if (!active || !b.peers.length) return;
    let previous = null;
    g.lineWidth = 1;
    for (const peer of b.peers) {
      place(rim * (0.97 + 0.09 * peer.depth), b.angle + peer.offset, peer);
      const on = peer.down > 500, strength = clamp(peer.down / Math.max(t.live, 1) * 3, 0, 1);
      g.strokeStyle = `rgba(127, 227, 255, ${on ? 0.25 + 0.4 * strength : 0.1})`;
      g.beginPath(); g.moveTo(peer.x, peer.y); g.lineTo(b.x, b.y); g.stroke();
      if (previous) {
        g.strokeStyle = 'rgba(166, 120, 255, 0.45)';
        g.beginPath(); g.moveTo(previous.x, previous.y); g.lineTo(peer.x, peer.y); g.stroke();
      }
      previous = peer;
      if (on) {
        g.fillStyle = '#ffffff';
        for (let i = 0; i < 2; i++) {
          const u = (clock * (0.3 + 0.5 * strength) + i / 2 + peer.phase) % 1;
          g.globalAlpha = Math.sin(u * Math.PI);
          g.beginPath(); g.arc(peer.x + (b.x - peer.x) * u, peer.y + (b.y - peer.y) * u, 1.8, 0, TAU); g.fill();
        }
        g.globalAlpha = 1;
      }
    }
    for (const peer of b.peers) {
      g.fillStyle = peer.down > 500 ? CYAN : '#4d5d78';
      g.beginPath(); g.arc(peer.x, peer.y, peer.down > 500 ? 3.6 : 2.4, 0, TAU); g.fill();
    }
  }

  /** Draws a body's label unless it would land on one already drawn; `taken` collects the boxes used so far. */
  function drawLabel(t, b, taken) {
    const finished = t.phase === 'seeding' || t.phase === 'done', hot = t.id === selected || t.id === hovered;
    if ((finished || quiet) && !hot) return;
    // Labels point away from the hole, unless that would run them under a side panel or off the window.
    const room = 250 + b.size, pad = 8;
    const right = b.x >= centerX ? b.x + room < width - insetRight || b.x - room < insetLeft : b.x - room < insetLeft && b.x + room < width - insetRight;
    const x = b.x + (right ? 1 : -1) * (b.size + 16);
    g.textAlign = right ? 'left' : 'right';
    g.textBaseline = 'middle';
    g.font = '600 13px Barlow, sans-serif';
    let name = b.name;
    while (name.length > 4 && g.measureText(name).width > 210) name = name.slice(0, -2);
    if (name !== b.name) name = name.trimEnd() + '…';
    const nameWidth = g.measureText(name).width;
    g.font = '500 12px Barlow, sans-serif';
    const w = Math.max(nameWidth, g.measureText(b.stat).width) + pad * 2;
    const box = { left: right ? x - pad : x + pad - w, top: b.y - 21, right: (right ? x - pad : x + pad - w) + w, bottom: b.y + 21 };
    if (!hot && taken.some((o) => box.left < o.right && o.left < box.right && box.top < o.bottom && o.top < box.bottom)) return;
    taken.push(box);
    if (hot) {
      g.fillStyle = '#16121f';
      g.strokeStyle = t.id === selected ? PINK : '#3a3350';
      g.lineWidth = 1;
      g.beginPath();
      g.roundRect(box.left, box.top, w, 42, 9);
      g.fill(); g.stroke();
    }
    // A dark edge keeps the words readable over orbits and peer links.
    g.lineJoin = 'round';
    g.lineWidth = 4;
    g.strokeStyle = '#08070f';
    g.fillStyle = t.phase === 'failed' ? '#ff6b81' : t.phase === 'paused' ? FAINT : CYAN;
    if (!hot) g.strokeText(b.stat, x, b.y + 9);
    g.fillText(b.stat, x, b.y + 9);
    g.font = '600 13px Barlow, sans-serif';
    g.fillStyle = INK;
    if (!hot) g.strokeText(name, x, b.y - 8);
    g.fillText(name, x, b.y - 8);
  }

  function step(dt, draw = true) {
    clock += dt;
    if (!resize()) return;
    centerX += (insetLeft + (width - insetLeft - insetRight) / 2 - centerX) * (1 - Math.exp(-dt * 7));
    const pull = session.live > 0 ? clamp(0.3 + 0.7 * session.live / Math.max(session.peak, 2e6), 0, 1) : 0;
    power += (pull - power) * (1 - Math.exp(-dt * 1.5));
    g.setTransform(ratio, 0, 0, ratio, 0, 0);
    if (!draw) {            // keep the motion going without painting anything
      g.save(); g.beginPath(); g.rect(0, 0, 0, 0); g.clip();
    }
    if (mini) { g.fillStyle = '#08070f'; g.fillRect(0, 0, width, height); } else drawBackdrop();
    // Hovered and selected bodies are drawn last, so nothing covers them or their labels.
    const order = torrents.filter((t) => t.id !== selected && t.id !== hovered)
      .concat(torrents.filter((t) => t.id === selected || t.id === hovered));
    // Bodies that drift close together ease apart along their orbits, so they and their labels stay readable.
    const all = [...bodies.values()];
    for (let i = 0; i < all.length; i++) for (let k = i + 1; k < all.length; k++) {
      const a = all[i], c = all[k], gap = Math.hypot(a.x - c.x, (a.y - c.y) * 1.6), need = a.size + c.size + 48;
      if (gap >= need || !a.x || !c.x) continue;
      const turn = Math.sin(a.angle - c.angle) >= 0 ? 1 : -1, push = dt * 1.4 * (1 - gap / need);
      a.angle += turn * push; c.angle -= turn * push;
    }
    if (!bare) for (const t of order) drawBody(t, bodies.get(t.id), dt);
    drawHole();
    // Picked and hovered labels come first and always show; the rest show fastest first, where there is room.
    const clear = hole * 1.8, taken = [{ left: centerX - clear, right: centerX + clear, top: centerY - clear, bottom: centerY + clear }];
    if (!mini) for (const t of order.slice().reverse().sort((a, c) => (c.id === selected || c.id === hovered) - (a.id === selected || a.id === hovered) || c.live - a.live)) drawLabel(t, bodies.get(t.id), taken);
    if (!draw) g.restore();
  }

  function nearest(x, y) {
    let best = null, bestDistance = 18;
    for (const [id, b] of bodies) {
      const d = Math.hypot(b.x - x, b.y - y) - b.size;
      if (d < bestDistance) { best = id; bestDistance = d; }
    }
    return best;
  }
  canvas.addEventListener('pointermove', (e) => {
    hovered = nearest(e.offsetX, e.offsetY);
    canvas.style.cursor = hovered ? 'pointer' : 'default';
  });
  canvas.addEventListener('pointerleave', () => { hovered = null; });
  canvas.addEventListener('click', (e) => pickHandler(nearest(e.offsetX, e.offsetY)));

  let running = true, last = performance.now();
  function loop(now) {
    requestAnimationFrame(loop);
    if (!running || document.hidden) { last = now; return; }
    step(Math.min((now - last) / 1000, 0.1));
    last = now;
  }
  requestAnimationFrame(loop);

  return {
    /** Takes the latest picture of the session. `describe` gives each body's two label lines. */
    update(state, describe) {
      session = state.session;
      history = state.session.history || [];
      torrents = state.torrents.slice(0, MAX_BODIES);
      const live = new Set(torrents.map((t) => t.id));
      for (const id of [...bodies.keys()]) if (!live.has(id)) bodies.delete(id);
      for (const t of torrents) {
        let b = bodies.get(t.id);
        if (!b) bodies.set(t.id, b = makeBody(t, bodies.size));
        [b.name, b.stat] = describe(t);
        b.peers = (t.peers || []).slice(0, PEERS_EACH)
          .map((p) => ({ down: p.down, offset: (hash(p.address, 11) - 0.5) * 1.1, depth: hash(p.address, 12), phase: hash(p.address, 15), x: 0, y: 0 }))
          .sort((a, c) => a.offset - c.offset);
      }
    },
    /** The big number inside the hole. */
    setReadout(value, unit, caption) { readout = { value, unit, caption }; },
    /** Space taken by open side panels, so the hole stays centred in what is left. */
    setInsets(left, right) { insetLeft = left; insetRight = right; },
    select(id) { selected = id; },
    /** The torrent drawn at a point of the canvas, or null. */
    at(x, y) { return nearest(x, y); },
    /** Leaves names off the planets, for when a list next to them has them already. */
    setQuiet(on) { quiet = on; },
    /** What to draw: 'full', 'mini' for the hole and its planets, or 'bare' for the hole alone. */
    setView(view) { mini = view !== 'full'; bare = view === 'bare'; centerX = 0; width = 0; },
    /** Pulls every planet into the hole. */
    fall() { falling = true; if (waves.length < 4) waves.push(clock); },
    /** Lets them fly back out to their orbits. */
    burst() { falling = false; for (const b of bodies.values()) b.radius = hole; waves.push(clock); },
    /** Where the hole is on the page. */
    center() { return { x: centerX, y: centerY }; },
    onPick(handler) { pickHandler = handler; },
    /** Sends a ripple out from the hole. */
    wave() { if (waves.length < 4) waves.push(clock); },
    /** Stops drawing while the window is hidden in the tray. */
    pause(on) { running = !on; },
    /** For tests and still pictures: stops the clock and draws exactly the moments asked for. */
    freeze() { running = false; },
    advance(seconds, frames = 1) { for (let i = 1; i <= frames; i++) step(seconds / frames, i === frames); },
  };
}
