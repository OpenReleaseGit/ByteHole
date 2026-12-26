// A made-up session for looking at the interface without downloading anything: open the page with ?demo.
const names = [
  ['Ubuntu 26.10 Desktop amd64.iso', 6.1e9], ['Blender Open Movies Collection 4K', 48e9], ['Wikipedia English 2026-12 (no pictures)', 2.3e9],
  ['Debian 14.2 netinst.iso', 7.4e8], ['OpenStreetMap Planet 2026-12-21', 86e9], ['Project Gutenberg Top 1000', 1.9e8],
  ['Arch Linux 2026.12.01', 1.2e9], ['Big Buck Bunny 1080p', 9.2e8],
];
const clients = ['qBittorrent 5.2', 'Transmission 4.1', 'libtorrent 2.1', 'Deluge 2.2', 'rTorrent 0.16', 'BiglyBT 4.0'];

export function demoState(seconds, options = {}) {
  const count = options.empty ? 0 : options.count ?? 6;
  const torrents = names.slice(0, count).map(([name, size], i) => {
    const speed = [38e6, 21e6, 9.5e6, 3.2e6, 15e6, 0][i % 6] * (0.85 + 0.15 * Math.sin(seconds * 0.7 + i));
    const start = [0.34, 0.62, 0.12, 0.88, 0.05, 1][i % 6];
    const progress = i % 6 === 5 ? 1 : Math.min(0.995, start + seconds * speed / size);
    const phase = i % 6 === 5 ? 'seeding' : i === 7 ? 'paused' : 'downloading';
    const live = phase === 'downloading' ? speed : 0;
    return {
      id: 'demo' + i, name, phase, phaseLabel: phase[0].toUpperCase() + phase.slice(1), progress, done: size * progress, size,
      live, true: live * 0.96, average: live * 0.9, up: phase === 'seeding' ? 2.1e6 : live * 0.04,
      eta: live ? size * (1 - progress) / live : -1, etaLive: live ? size * (1 - progress) / live : -1, active: 600 + seconds, wasted: 3e5,
      connected: 40 + i * 23, seeds: 12 + i * 9, offering: 9 + i * 4, swarmSeeds: 300 + i * 120, error: null, saveDir: 'C:\\Users\\you\\Downloads\\ByteHole',
      verdict: phase === 'downloading' ? [
        { level: 'good', headline: 'At full pull', detail: 'Within 10% of the fastest this connection has gone this session.' },
        { level: 'limited', headline: 'The swarm is the bottleneck', detail: '13 of 63 peers will send to you, averaging 1.6 MB/s each. More seeds are the only thing that raises this.' },
      ][i % 2] : undefined,
      peers: phase === 'downloading' ? Array.from({ length: 12 }, (_, k) => ({ address: `81.${i * 7 + 3}.${k * 13 + 1}.${k + 9}`, client: clients[(i + k) % clients.length], down: k < 9 ? live / (k + 2) : 0, up: 2e4, progress: 1 })) : [],
      files: Array.from({ length: i === 1 ? 6 : 1 }, (_, k) => ({ index: k, name: i === 1 ? `Open Movie ${k + 1}.mkv` : name, size: size / (i === 1 ? 6 : 1), done: size / (i === 1 ? 6 : 1) * progress, wanted: k !== 4 })),
    };
  });
  const live = torrents.reduce((sum, t) => sum + t.live, 0);
  const link = options.wifi
    ? { kind: 'wifi', level: 'bad', label: 'Wi-Fi · 2.4 GHz · 72 Mbps', adapter: 'Intel Wi-Fi 6 AX201', mbps: 72, signal: 41, radio: '802.11n', vpn: false, tips: ['Wi-Fi shares the air and resends lost packets, which costs speed. A network cable is faster and steadier, and this PC has a port for one.', 'The signal is only 41%. Move closer to the router.', 'You are on the crowded 2.4 GHz band. Join the 5 GHz network if your router has one.'] }
    : { kind: 'ethernet', level: 'good', label: 'Ethernet · 1 Gbps', adapter: 'Intel Ethernet Controller I226-V', mbps: 1000, signal: 0, radio: '', vpn: false, tips: ['Wired is the best case for downloads.'] };
  return {
    windows: true, arrivals: 0,
    session: { live, true: live * 0.96, up: 2.9e6, connected: torrents.reduce((sum, t) => sum + t.connected, 0), dht: 412, reachable: true, portMapped: true, port: 41872, uploadCap: 0, peak: 9e7,
      history: Array.from({ length: 180 }, (_, i) => live * (0.55 + 0.4 * Math.sin((i + seconds) * 0.11) * Math.sin(i * 0.031) + 0.25 * i / 180)) },
    torrents, notices: [], link, line: { state: 'done', mbps: 940 }, overdrive: { on: !!options.overdrive, busy: false },
    settings: { downloadDir: 'C:\\Users\\you\\Downloads\\ByteHole', seedAfter: 'true', extraTrackers: 'true', keepAwake: 'true', guardUplink: 'true', dht: 'true', lsd: 'true', portMapping: 'true', closeToTray: 'true', sequential: 'false', preallocate: 'false', antivirusSkip: 'false', setupDone: options.wizard ? 'false' : 'true', maxConnections: '1500', downLimitKb: '0', upLimitKb: '0', seedRatioPercent: '0', listenPort: '41872', encryption: 'allow', utp: 'auto', quality: 'auto' },
  };
}
