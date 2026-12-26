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
    const asking = options.review && i === 1;
    const phase = asking ? 'review' : i % 6 === 5 ? 'seeding' : i === 7 ? 'paused' : 'downloading';
    const live = phase === 'downloading' ? speed : 0;
    return {
      id: 'demo' + i, name, phase, phaseLabel: asking ? 'Choose files' : phase[0].toUpperCase() + phase.slice(1), progress: asking ? 0 : progress, done: size * progress, size,
      live, true: live * 0.96, average: live * 0.9, up: phase === 'seeding' ? 2.1e6 : live * 0.04,
      eta: live ? size * (1 - progress) / live : -1, etaLive: live ? size * (1 - progress) / live : -1, active: 600 + seconds, wasted: 3e5,
      uploaded: size * progress * 0.18, shared: phase === 'seeding' ? 4200 : 0, finishedAt: phase === 'seeding' ? Date.now() - 42e5 : 0,
      connected: 40 + i * 23, seeds: 12 + i * 9, offering: 9 + i * 4, swarmSeeds: 300 + i * 120, error: null, saveDir: 'C:\\Users\\you\\Downloads\\ByteHole',
      verdict: phase === 'downloading' ? [
        { level: 'good', headline: 'At full pull', detail: 'Within 10% of the fastest this connection has gone this session.' },
        { level: 'limited', headline: 'The swarm is the bottleneck', detail: '13 of 63 peers will send to you, averaging 1.6 MB/s each. More seeds are the only thing that raises this.' },
      ][i % 2] : undefined,
      peers: phase === 'downloading' ? Array.from({ length: 12 }, (_, k) => ({ address: `81.${i * 7 + 3}.${k * 13 + 1}.${k + 9}`, client: clients[(i + k) % clients.length], down: k < 9 ? live / (k + 2) : 0, up: 2e4, progress: 1 })) : [],
      watch: i === 3, ready: i === 3 ? 0.5 : 0, plays: i === 1 || i === 7, speedStep: 5,
      warning: asking ? 'There is a program in with the video or music. It isn\'t needed to play anything and may be harmful.' : null,
      speeds: Array.from({ length: 120 }, (_, k) => speed * (0.75 + 0.2 * Math.sin(k / 9 + i) + 0.12 * Math.sin(k * 1.7)) * Math.min(1, k / 12)),
      files: Array.from({ length: i === 1 ? 6 : 1 }, (_, k) => ({ index: k, suspect: asking && k === 5, name: i === 1 ? (asking && k === 5 ? 'Player Setup.exe' : `Open Movie ${k + 1}.mkv`) : name, size: size / (i === 1 ? 6 : 1), done: size / (i === 1 ? 6 : 1) * progress, wanted: k !== 4 })),
    };
  });
  const live = torrents.reduce((sum, t) => sum + t.live, 0);
  const link = options.wifi
    ? { kind: 'wifi', level: 'bad', label: 'Wi-Fi · 2.4 GHz · 72 Mbps', adapter: 'Intel Wi-Fi 6 AX201', mbps: 72, signal: 41, radio: '802.11n', vpn: false, tips: ['A network cable would be faster and steadier, and this PC has a port for one.', 'The signal is only 41%. Move closer to the router.', 'You are on the crowded 2.4 GHz band. Join the 5 GHz network if your router has one.'] }
    : { kind: 'ethernet', level: 'good', label: 'Ethernet · 1 Gbps', adapter: 'Intel Ethernet Controller I226-V', mbps: 1000, signal: 0, radio: '', vpn: false, tips: ['Wired is the best case for downloads.'] };
  return {
    windows: true, arrivals: 0,
    session: { live, true: live * 0.96, up: 2.9e6, connected: torrents.reduce((sum, t) => sum + t.connected, 0), dht: 412, reachable: true, portMapped: true, port: 41872, uploadCap: 0, peak: 9e7, free: 412e9, gentle: false, guarded: !!options.guarded,
      history: Array.from({ length: 180 }, (_, i) => live * (0.55 + 0.4 * Math.sin((i + seconds) * 0.11) * Math.sin(i * 0.031) + 0.25 * i / 180)) },
    torrents, notices: [], alerts: [], portCheck: 'open', phone: 'http://192.168.1.20:41088/?k=0123456789abcdef0123456789abcdef',
    ending: { action: options.ending ? 'shutdown' : '', seconds: 42 }, link, testing: options.testing || '', line: { state: 'done', mbps: 940 }, wifi: options.wifi === '2' ? { state: 'good', text: 'Steady. Router answers in 3 ms, nothing lost.' } : { state: 'idle', text: '' }, overdrive: { on: !!options.overdrive, busy: false },
    assistant: { connected: !options.signedout, waiting: false, email: 'you@example.com', problem: '', limit: false, thinking: options.thinking ? 'Testing your connection' : '', version: 1, last: 3, voice: 'ready', voiceProgress: 1,
      models: [{ id: 'a', name: 'Standard' }, { id: 'b', name: 'Large' }] },
    settings: { aiWatch: 'true', aiActs: 'true', aiModel: '', aiWelcomed: options.welcome ? 'false' : 'true', voice: 'false', voiceName: 'bella', view: options.list ? 'list' : 'orbit', topDock: 'true', dockShows: options.shows ?? 'cycle', downloadDir: 'C:\\Users\\you\\Downloads\\ByteHole', seedAfter: 'true', extraTrackers: 'true', keepAwake: 'true', guardUplink: 'true', dht: 'true', lsd: 'true', portMapping: 'true', closeToTray: 'true', sequential: 'false', preallocate: 'false', antivirusSkip: 'false', setupDone: options.wizard ? 'false' : 'true', maxConnections: '1500', downLimitKb: '0', upLimitKb: '0', seedRatioPercent: '0', listenPort: '41872', encryption: 'allow', utp: 'auto',
      reviewAdds: 'true', notifyDone: 'true', autoSort: 'false', whenDone: 'nothing', gentle: 'hours', gentleFrom: '08:00', gentleTo: '23:00', gentleDownKb: '2000', gentleUpKb: '200',
      activeDownloads: '5', vpnGuard: 'false', vpnName: '', defenderScan: 'false', watchDir: '', watchFolder: 'false', clipboard: 'false', phoneRemote: options.phone ? 'true' : 'false' },
  };
}

export function demoTalk(state) {
  const at = Date.now(), quiet = state.assistant.connected ? [] : [{ id: 1, at, from: 'app', text: 'OpenStreetMap Planet 2026-12-21 fell from 15.2 MB/s to 1.9 MB/s.', torrent: 'demo4', did: [], cards: [] }];
  return { notes: !state.assistant.connected ? quiet : [
    { id: 1, at: at - 9e5, from: 'ai', text: 'OpenStreetMap Planet slowed down because only 2 of its 61 people were sending. I asked for more, and it is back at 15 MB/s.', torrent: 'demo4', did: ['Asked for more peers for OpenStreetMap Planet 2026-12-21'], cards: [] },
    { id: 2, at: at - 6e4, from: 'you', text: 'I need Ubuntu before 8 tonight', torrent: null, did: [], cards: [] },
    { id: 3, at, from: 'ai', text: 'Easily. Ubuntu is first in line now and will be done in about 2 minutes. Debian has been stuck without seeds, so here is a healthier copy.', torrent: null, did: ['Moved Ubuntu 26.10 Desktop amd64.iso to the front'],
      cards: [{ id: 9, label: 'Get Debian 14.2 netinst amd64', why: '390 seeds, same size as yours', state: 'open' }] }] };
}

export function demoSearch() {
  const result = (title, bytes, seeds, source = 'Internet Archive') => ({ title, size: bytes, seeds, peers: 3, source });
  return { id: 1, query: 'open movies', running: false, problems: [], sources: [{ name: 'Prowlarr', url: 'http://localhost:9696' }], results: [
    result('Blender Open Movies Collection 4K', 48e9, 214, 'Prowlarr'), result('Sintel 2010 1080p', 1.2e9, 96, 'Prowlarr'), result('Tears of Steel 2160p', 6.7e9, 3, 'Prowlarr'),
    result('Night of the Living Dead (1968)', 4.1e9, -1), result('Big Buck Bunny', 9.2e8, -1), result('Elephants Dream', 8.5e8, -1), result('Charge (2022) making-of', 2.2e9, 0, 'Prowlarr')] };
}

export function demoFeeds() {
  return [{ url: 'https://example.org/linux-releases.rss', words: 'desktop amd64 -beta', problem: null,
    items: [['Ubuntu 26.10 Desktop amd64', 6.1e9, 812], ['Debian 14.2 netinst amd64', 7.4e8, 390]].map(([title, bytes, seeds]) => ({ id: title, title, size: bytes, seeds })) }];
}
