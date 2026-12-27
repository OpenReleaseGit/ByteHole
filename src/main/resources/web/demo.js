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
    const failed = options.failed && i === 3;
    const phase = asking ? 'review' : failed ? 'failed' : i % 6 === 5 ? 'seeding' : i === 7 ? 'paused' : i === 6 ? 'queued' : 'downloading';
    const live = phase === 'downloading' ? speed : 0;
    return {
      id: 'demo' + i, name, phase, phaseLabel: asking ? 'Choose files' : failed ? 'Stopped by an error' : phase === 'queued' ? 'Waiting its turn' : phase[0].toUpperCase() + phase.slice(1), progress: asking ? 0 : progress, done: size * progress, size,
      live, true: live * 0.96, average: live * 0.9, up: phase === 'seeding' ? 2.1e6 : live * 0.04,
      eta: live ? size * (1 - progress) / live : -1, etaLive: live ? size * (1 - progress) / live : -1, active: 600 + seconds, wasted: 3e5,
      uploaded: size * progress * 0.18, shared: phase === 'seeding' ? 4200 : 0, mergeable: true, helping: i === 0 ? 1 : 0, matching: 0, merged: i === 0 ? size * progress * 0.3 : 0, outside: !!options.moved && (i === 2 || i === 5), oldCopy: options.moved && i === 1 ? 'C:\\Users\\you\\Downloads\\ByteHole' : null, finishedAt: phase === 'seeding' ? Date.now() - 42e5 : 0,
      connected: 40 + i * 23, seeds: 12 + i * 9, offering: 9 + i * 4, swarmSeeds: 300 + i * 120, error: failed ? 'The disk is full. Free some space, then try again.' : null, saveDir: options.moved && i === 1 ? 'D:\\Downloads\\Torrents' : 'C:\\Users\\you\\Downloads\\ByteHole',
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
    ending: { action: options.ending ? 'shutdown' : '', seconds: 42 }, link, testing: options.testing || '', line: options.linefail ? { state: 'failed', mbps: 0, upMbps: 0, problem: 'The speed test server refused the request (error 403). Try again in a minute.' } : { state: 'done', mbps: 940, upMbps: 38, problem: '' }, wifi: options.wifi === '2' ? { state: 'good', text: 'Steady. Router answers in 3 ms, nothing lost.' } : { state: 'idle', text: '' }, overdrive: { on: !!options.overdrive, busy: false, trouble: options.overdrive === 'stuck' ? 'Windows kept some settings as they were: Receive side scaling (netsh int tcp set global rss=enabled failed with code 1).' : '' },
    assistant: { connected: !options.signedout, waiting: false, email: 'you@example.com', problem: '', limit: false, thinking: options.thinking ? 'Testing your connection' : '', version: 1, voice: 'ready', voiceProgress: 1,
      asks: options.asks ? [{ id: 4, text: 'Your Debian download has had no seeds for an hour.', label: 'Get Debian 14.2 netinst amd64', why: '390 seeds, same size as yours', state: 'open' }] : [],
      models: [{ id: 'a', name: 'Standard' }, { id: 'b', name: 'Large' }] },
    rules: { SCRIPTS: { folder: null, busy: false }, UNSCANNED: { folder: null, busy: false } },
    threats: options.alert ? [{ torrent: 'demo3', file: 'D:\\Downloads\\ByteHole\\setup.exe', threat: 'Trojan:Win32/Wacatac.B!ml', gone: true, at: Date.now() }] : [],
    settings: { swarmMerge: 'true', aiWatch: 'true', aiActs: 'true', aiWeb: 'true', voiceSpeed: '105', voiceVolume: '100', voicePause: 'short', voiceSays: 'both', aiModel: '', aiWelcomed: options.welcome ? 'false' : 'true', voice: options.voice ? 'true' : 'false', voiceName: 'clara', fileLock: 'true', folderLock: 'true', programBlock: 'true', internetMark: 'true', defenderAlerts: 'true', view: options.list ? 'list' : 'orbit', topDock: 'true', folderGuard: 'true', chosenDir: 'D:\\Downloads', dockShows: options.shows ?? 'cycle', downloadDir: options.moved ? 'D:\\Downloads\\Torrents' : 'C:\\Users\\you\\Downloads\\ByteHole', seedAfter: 'true', extraTrackers: 'true', keepAwake: 'true', guardUplink: 'true', dht: 'true', lsd: 'true', portMapping: 'true', closeToTray: 'true', sequential: 'false', preallocate: 'false', antivirusSkip: 'false', setupDone: options.wizard ? 'false' : 'true', maxConnections: '1500', downLimitKb: '0', upLimitKb: '0', seedRatioPercent: '0', listenPort: '41872', encryption: 'allow', utp: 'auto',
      reviewAdds: 'true', notifyDone: 'true', autoSort: 'false', whenDone: 'nothing', gentle: 'hours', gentleFrom: '08:00', gentleTo: '23:00', gentleDownKb: '2000', gentleUpKb: '200',
      activeDownloads: '5', vpnGuard: 'false', vpnName: '', defenderScan: 'false', watchDir: '', watchFolder: 'false', clipboard: 'false', phoneRemote: options.phone ? 'true' : 'false' },
  };
}

/** The files of a made-up download, as the service would list them for the row that opens in the list. */
const demoChoices = new Map();
export function demoFiles(t) {
  if (!t) return [];
  if (!demoChoices.has(t.id)) {
    const films = ['Sintel', 'Tears of Steel', 'Cosmos Laundromat', 'Spring', 'Charge', 'Wing It'];
    const names = t.id === 'demo1' ? films.flatMap((film, k) => [[`${t.name}/${film}/${film}.2160p.mkv`, 0.16], [`${t.name}/${film}/${film}.en.srt`, 0.0001]]).concat([[`${t.name}/Posters/all-posters.zip`, 0.03], [`${t.name}/readme.txt`, 0.00001]])
      : t.id === 'demo4' ? Array.from({ length: 64 }, (_, k) => [`${t.name}/${['africa', 'asia', 'europe', 'north-america'][k % 4]}/region-${String(k + 1).padStart(2, '0')}.osm.pbf`, 1 / 64])
      : [[t.name, 1]];
    demoChoices.set(t.id, names.map(([name, share], index) => ({ index, name, share, wanted: !(t.id === 'demo1' && index === 8), suspect: false })));
  }
  const files = demoChoices.get(t.id), total = files.reduce((sum, f) => sum + f.share, 0);
  for (const f of files) {
    f.size = Math.round(t.size * f.share / total);
    f.done = f.wanted ? Math.round(f.size * Math.min(1, t.progress * (1.3 - 0.6 * ((f.index * 7) % 10) / 10))) : 0;
  }
  return files;
}

export function demoTalk(state) {
  const live = !!state.assistant.thinking && state.assistant.connected;
  return { draft: live ? 'The official installer is the one to take. It is the newest version, and' : '',
    steps: live ? ['Searched for \u201clibreoffice\u201d in software', 'Searched for \u201clibreoffice 25.8 windows\u201d', 'Read what a result holds', 'Looked it up on the web'] : [],
    notes: !state.assistant.connected ? [] : [
    { id: 2, from: 'you', text: 'I need Ubuntu before 8 tonight', torrent: null, did: [], cards: [] },
    { id: 3, from: 'ai', text: 'Easily. Ubuntu is first in line now and will be done in about 2 minutes. Debian has been stuck without seeds, so here is a healthier copy.', torrent: null, did: ['Moved Ubuntu 26.10 Desktop amd64.iso to the front'],
      cards: [{ id: 9, label: 'Get Debian 14.2 netinst amd64', why: '390 seeds, same size as yours', state: 'open' }] },
    { id: 4, from: 'you', text: 'Find me the best copy of LibreOffice', torrent: null, did: [], cards: [] },
    ...(live ? [] : [{ id: 5, from: 'ai', text: 'I would take the first one: it comes from the makers themselves and is the newest version. The second is the same thing for older PCs.', torrent: null, did: [], cards: [], search: 'libreoffice',
      picks: [
        { id: 11, state: 'open', name: 'LibreOffice 25.8, Windows 64-bit', title: 'LibreOffice_25.8.4_Win_x86-64.msi', facts: '0.4 GB \u00b7 always online \u00b7 FOSS Torrents \u00b7 official installer, all languages', why: 'The newest release, straight from the makers, and the size matches their website.', risks: '' },
        { id: 12, state: 'open', name: 'LibreOffice 25.8, Windows 32-bit', title: 'LibreOffice_25.8.4_Win_x86.msi', facts: '0.3 GB \u00b7 always online \u00b7 FOSS Torrents \u00b7 official installer', why: 'The same release for older PCs.', risks: 'Only worth it when your Windows is 32-bit.' },
        { id: 13, state: 'done', name: 'LibreOffice 24.2 portable', title: 'LibreOffice Portable 24.2.7 MultilingualStandard', facts: '0.2 GB \u00b7 38 seeds \u00b7 Prowlarr \u00b7 runs without installing', why: 'Handy on a USB stick.', risks: 'Two versions behind, and not from the makers: check it with Defender before running.' }] }])] };
}

export function demoSearch() {
  const result = (title, type, label, sub, year, bytes, seeds, popularity, source, license = '', thumb = false) => (
    { title, type, label, sub, thumb, year, size: bytes, seeds, peers: 3, popularity, source, license }
  );
  const archive = 'Internet Archive', foss = 'FOSS Torrents';
  const results = [
    result('Blender Open Movies Collection 4K', 'VIDEO', 'Movie', 'Movie', 0, 48e9, 214, -1, 'Prowlarr', '', true),
    result('Blender 5.1.0 - Windows (x86_64)', 'SOFTWARE', 'Windows', 'Windows', 2026, -1, -1, -1, foss),
    result('Sintel', 'VIDEO', 'Movie', 'Movie', 2010, -1, -1, -1, 'Blender open films', 'Creative Commons', true),
    result('Big Buck Bunny', 'VIDEO', 'Movie', 'Movie', 2008, 9.2e8, -1, 1482000, archive, 'Creative Commons', true),
    result('Blender Fundamentals S01E01 1080p', 'VIDEO', 'TV series', 'TV series', 2024, 2.4e9, 41, -1, 'Prowlarr', '', true),
    result('Ubuntu Studio 26.04 amd64.iso', 'SYSTEM', 'Linux OS', 'Linux', 2026, 5.4e9, 320, -1, foss),
    result('Learning Blender: a complete illustrated guide to modelling, lighting, animation and rendering for beginners', 'BOOK', 'eBook', 'eBook', 2019, 8.5e7, -1, 21400, archive, 'Creative Commons', true),
    result('Blender Institute soundtrack', 'AUDIO', 'Soundtrack', 'Soundtrack', 2012, 3.1e8, -1, 8300, archive, '', true),
    result('Blender render benchmark results', 'DATA', 'Dataset', 'Dataset', 0, 2.2e9, -1, -1, 'Academic Torrents'),
    result('Charge (2022) making-of', 'OTHER', '', '', 2022, 2.2e9, 0, -1, 'Prowlarr'),
  ];
  return { id: 1, query: 'blender', category: 'all', running: false, problems: [], waiting: [], results: results.map((r, n) => ({ ...r, n })), sources: [] };
}

export function demoProviders() {
  const site = (id, name, about, state, more = {}) => ({ id, name, about, on: true, own: false, login: false, state, millis: 640, found: 34, at: 0, problem: null, restUntil: 0, fields: [], ...more });
  const field = (name, type, label, value = '') => ({ name, type, label, value, saved: !!value, options: [] });
  return { version: 1, browserSignIn: false, limits: {},
    python: { available: true, bundled: true, version: '3.12.10' },
    plugins: [{ id: 'sample_plugin', name: 'Sample qBittorrent Plugin', url: 'https://example.org', sourceUrl: 'https://example.org/sample_plugin.py', enabled: true, hasDownload: false, categories: ['all', 'movies', 'tv', 'software'] }],
    servers: [{ name: 'Prowlarr', url: 'http://localhost:9696' }], providers: [
    site('fosstorrents', 'FOSS Torrents', 'Linux systems and open-source apps', 'GOOD'), site('academictorrents', 'Academic Torrents', 'Datasets, courses and papers', 'GOOD', { millis: 2300, found: 120 }),
    site('openfilms', 'Blender open films', 'Creative Commons films from Blender', 'UNTRIED', { on: false }), site('internet-archive', 'Internet Archive', 'Films, music, books and software', 'FAILING', { problem: 'it answered with error 500' }),
    site('ubuntu', 'Ubuntu releases', "Ubuntu's own desktop and server downloads", 'GOOD', { found: 8 }),
    site('members', 'Members library', 'A site file you added', 'SIGN_IN', { own: true, login: true, fields: [field('username', 'text', 'User name'), field('password', 'password', 'Password')] })] };
}

export function demoFeeds() {
  return [{ url: 'https://example.org/linux-releases.rss', words: 'desktop amd64 -beta', problem: null,
    items: [['Ubuntu 26.10 Desktop amd64', 6.1e9, 812], ['Debian 14.2 netinst amd64', 7.4e8, 390]].map(([title, bytes, seeds]) => ({ id: title, title, size: bytes, seeds })) }];
}
