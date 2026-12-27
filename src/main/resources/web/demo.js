// A made-up session for looking at the interface without downloading anything: open the page with ?demo.
const names = [
  ['Ubuntu 26.10 Desktop amd64.iso', 6.1e9], ['Blender Open Movies Collection 4K', 48e9], ['Wikipedia English 2026-12 (no pictures)', 2.3e9],
  ['Debian 14.2 netinst.iso', 7.4e8], ['OpenStreetMap Planet 2026-12-21', 86e9], ['Project Gutenberg Top 1000', 1.9e8],
  ['Arch Linux 2026.12.01', 1.2e9], ['Big Buck Bunny 1080p', 9.2e8],
];
const clients = ['qBittorrent 5.2', 'Transmission 4.1', 'libtorrent 2.1', 'Deluge 2.2', 'rTorrent 0.16', 'BiglyBT 4.0'];

/** The DHT index as the page shows it: running by default, or off, warming, paused, full, or still to be asked about. */
function demoDht(kind, seconds) {
  const capBytes = 512e6, grown = Math.floor(seconds / 4);
  const running = { on: true, asked: true, running: true, paused: false, reason: '', torrents: 48210 + grown, files: 1264300 + grown * 26, bytes: 212e6 + grown * 4300, capBytes, queued: 310, perMinute: 27 };
  const empty = { torrents: 0, files: 0, bytes: 0, queued: 0, perMinute: 0 };
  if (kind === 'off' || kind === 'ask') return { ...running, ...empty, on: false, asked: kind === 'off', running: false };
  if (kind === 'warming') return { ...running, ...empty, queued: 12 };
  if (kind === 'paused') return { ...running, running: false, paused: true, reason: 'Paused because your VPN is off. Nothing is sent until it is back.', perMinute: 0 };
  if (kind === 'full') return { ...running, torrents: 118400 + grown, files: 3105000 + grown * 26, bytes: capBytes * 0.97 };
  return running;
}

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
      uploaded: size * progress * 0.18, shared: phase === 'seeding' ? 4200 : 0, mergeable: true, helping: i === 0 ? 1 : 0, matching: 0, merged: i === 0 ? size * progress * 0.3 : 0, outside: !!options.moved && (i === 2 || i === 5), oldCopy: options.moved && i === 1 ? 'C:\\Users\\you\\Downloads\\ByteHole' : null, finishedAt: phase === 'seeding' ? Date.now() - 42e5 : 0,
      connected: 40 + i * 23, seeds: 12 + i * 9, offering: 9 + i * 4, swarmSeeds: 300 + i * 120, error: null, saveDir: options.moved && i === 1 ? 'D:\\Downloads\\Torrents' : 'C:\\Users\\you\\Downloads\\ByteHole',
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
  const link = options.wifi === '5g'
    ? { kind: 'wifi', level: 'good', label: 'Wi-Fi · 5 GHz · 2.4 Gbps', adapter: 'Intel Wi-Fi 6E AX211', mbps: 2400, signal: 92, radio: '802.11ax', vpn: false, tips: ['Fast 5 GHz Wi-Fi connection.'] }
    : options.wifi
      ? { kind: 'wifi', level: 'bad', label: 'Wi-Fi · 2.4 GHz · 72 Mbps', adapter: 'Intel Wi-Fi 6 AX201', mbps: 72, signal: 41, radio: '802.11n', vpn: false, tips: ['A network cable would be faster and steadier, and this PC has a port for one.', 'The signal is only 41%. Move closer to the router.', 'You are on the crowded 2.4 GHz band. Join the 5 GHz network if your router has one.'] }
      : { kind: 'ethernet', level: 'good', label: 'Ethernet · 1 Gbps', adapter: 'Intel Ethernet Controller I226-V', mbps: 1000, signal: 0, radio: '', vpn: false, tips: ['Wired is the best case for downloads.'] };
  return {
    windows: true, arrivals: 0,
    session: { live, true: live * 0.96, up: 2.9e6, connected: torrents.reduce((sum, t) => sum + t.connected, 0), dht: 412, reachable: true, portMapped: true, port: 41872, uploadCap: 0, peak: 9e7, free: 412e9, gentle: false, guarded: !!options.guarded,
      history: Array.from({ length: 180 }, (_, i) => live * (0.55 + 0.4 * Math.sin((i + seconds) * 0.11) * Math.sin(i * 0.031) + 0.25 * i / 180)) },
    torrents, notices: [], alerts: [], portCheck: 'open', phone: 'http://192.168.1.20:41088/?k=0123456789abcdef0123456789abcdef',
    ending: { action: options.ending ? 'shutdown' : '', seconds: 42 }, link, testing: options.testing || '', line: { state: 'done', mbps: 940 }, wifi: options.wifi === '2' ? { state: 'good', text: 'Steady. Router answers in 3 ms, nothing lost.' } : { state: 'idle', text: '' }, overdrive: { on: !!options.overdrive, busy: false },
    assistant: { connected: !options.signedout, waiting: false, email: 'you@example.com', problem: '', limit: false, thinking: options.thinking ? 'Testing your connection' : '', version: 1, voice: 'ready', voiceProgress: 1,
      asks: options.asks ? [{ id: 4, text: 'Your Debian download has had no seeds for an hour.', label: 'Get Debian 14.2 netinst amd64', why: '390 seeds, same size as yours', state: 'open' }] : [],
      models: [{ id: 'a', name: 'Standard' }, { id: 'b', name: 'Large' }] },
    rules: { SCRIPTS: { folder: null, busy: false }, UNSCANNED: { folder: null, busy: false } },
    dht: demoDht(options.dht, seconds),
    threats: options.alert ? [{ torrent: 'demo3', file: 'D:\\Downloads\\ByteHole\\setup.exe', threat: 'Trojan:Win32/Wacatac.B!ml', gone: true, at: Date.now() }] : [],
    settings: { swarmMerge: 'true', aiWatch: 'true', aiActs: 'true', aiModel: '', aiWelcomed: options.welcome ? 'false' : 'true', voice: 'false', voiceName: 'clara', fileLock: 'true', folderLock: 'true', programBlock: 'true', internetMark: 'true', defenderAlerts: 'true', view: options.list ? 'list' : 'orbit', topDock: 'true', folderGuard: 'true', chosenDir: 'D:\\Downloads', dockShows: options.shows ?? 'cycle', downloadDir: options.moved ? 'D:\\Downloads\\Torrents' : 'C:\\Users\\you\\Downloads\\ByteHole', seedAfter: 'true', extraTrackers: 'true', keepAwake: 'true', guardUplink: 'true', dht: 'true', lsd: 'true', portMapping: 'true', closeToTray: 'true', sequential: 'false', preallocate: 'false', antivirusSkip: 'false', setupDone: options.wizard ? 'false' : 'true', maxConnections: '1500', downLimitKb: '0', upLimitKb: '0', seedRatioPercent: '0', listenPort: '41872', encryption: 'allow', utp: 'auto',
      reviewAdds: 'true', notifyDone: 'true', autoSort: 'false', whenDone: 'nothing', gentle: 'hours', gentleFrom: '08:00', gentleTo: '23:00', gentleDownKb: '2000', gentleUpKb: '200',
      activeDownloads: '5', vpnGuard: 'false', vpnName: '', defenderScan: 'false', watchDir: '', watchFolder: 'false', clipboard: 'false', phoneRemote: options.phone ? 'true' : 'false', dhtIndexMb: '512', dhtFetchPerMinute: '30' },
  };
}

export function demoTalk(state) {
  return { notes: !state.assistant.connected ? [] : [
    { id: 2, from: 'you', text: 'I need Ubuntu before 8 tonight', torrent: null, did: [], cards: [] },
    { id: 3, from: 'ai', text: 'Easily. Ubuntu is first in line now and will be done in about 2 minutes. Debian has been stuck without seeds, so here is a healthier copy.', torrent: null, did: ['Moved Ubuntu 26.10 Desktop amd64.iso to the front'],
      cards: [{ id: 9, label: 'Get Debian 14.2 netinst amd64', why: '390 seeds, same size as yours', state: 'open' }] }] };
}

function demoThumb(bg1, bg2, accent, caption) {
  const svg = `<svg xmlns="http://www.w3.org/2000/svg" width="160" height="220" viewBox="0 0 160 220"><defs><linearGradient id="g" x1="0" y1="0" x2="1" y2="1"><stop offset="0%" stop-color="${bg1}"/><stop offset="100%" stop-color="${bg2}"/></linearGradient></defs><rect width="160" height="220" fill="url(#g)"/><circle cx="80" cy="86" r="38" fill="none" stroke="${accent}" stroke-width="5" opacity=".9"/><circle cx="80" cy="86" r="18" fill="${accent}" opacity=".28"/><text x="80" y="176" text-anchor="middle" fill="#f4eefc" font-family="sans-serif" font-size="16" font-weight="700">${caption}</text></svg>`;
  return 'data:image/svg+xml;charset=utf-8,' + encodeURIComponent(svg);
}

export function demoSearch() {
  const result = (title, type, label, sub, year, bytes, seeds, peers, popularity, source, opts = {}) => (
    { title, type, label, sub, thumb: !!opts.thumbUrl, thumbUrl: opts.thumbUrl || '', year, size: bytes, seeds, peers, popularity, source, license: opts.license || '', magnet: opts.magnet ?? true, page: opts.page ?? true,
      subs: opts.subs || (sub ? [sub] : []), tags: opts.tags || [], key: opts.key || '', account: source === 'RuTracker' }
  );
  const archive = 'Internet Archive', rutracker = 'RuTracker', foss = 'FOSS Torrents';
  const results = [
    result('reFX - Nexus 5.1.2 VSTi, VST3, AAX [WIN x64] {CE-V.R}', 'SOFTWARE', 'Windows plugin', 'Audio plugin', 2024, 12.3e9, 400, 54, 37200, rutracker, { subs: ['Audio plugin', 'Windows'], tags: ['VST', 'AAX', 'x64'] }),
    result('reFX - Nexus 5.0.4 VST3 AAX x64 WIN/MAC', 'SOFTWARE', 'Audio plugin', 'Audio plugin', 2024, 9.6e9, 61, 8, 5200, 'Prowlarr', { subs: ['Audio plugin', 'Windows', 'macOS'], tags: ['VST', 'AAX', 'x64'] }),
    result('reFX - Nexus 4.5.13 STANDALONE, VSTi, VST3, AU, AAX macOS', 'SOFTWARE', 'macOS plugin', 'Audio plugin', 2024, 8.9e9, 142, 19, 14600, rutracker, { subs: ['Audio plugin', 'macOS'], tags: ['VST', 'AU', 'AAX', 'Standalone'] }),
    result('reFX - Nexus Expansion: Future Bass & EDM Vol. 2 [Soundbank & Presets]', 'AUDIO', 'Sample pack', 'Sample pack', 2024, 3.4e9, 96, 12, 8900, rutracker),
    result('Splice Sounds - Lex Luger Drumkit (WAV, AIF)', 'AUDIO', 'Sample pack', 'Sample pack', 2024, 1.4e9, 78, 9, 6400, rutracker),
    result('Nexus (2024) 2160p UHD BluRay x265 HDR10', 'VIDEO', 'Movie', 'Movie', 2024, 21.4e9, 288, 41, -1, 'Prowlarr', { thumbUrl: demoThumb('#28143d', '#0f0c1d', '#ffb4ec', 'NEXUS'), tags: ['2160p', 'BluRay', 'HEVC', 'HDR'], key: 'a'.repeat(40) }),
    result('Nexus.2024.2160p.UHD.BluRay.x265.HDR10-GROUP', 'VIDEO', 'Movie', 'Movie', 2024, 21.4e9, 96, 12, 7400, rutracker, { tags: ['2160p', 'BluRay', 'HEVC', 'HDR'], key: 'a'.repeat(40) }),
    result('Nexus (2024) 1080p WEB-DL DDP5.1 H.264', 'VIDEO', 'Movie', 'Movie', 2024, 6.2e9, 514, 77, -1, 'DHT index', { tags: ['1080p', 'WEB-DL', 'H.264'] }),
    result('Nexus Chronicles S01E01-E08 Complete 1080p WEB-DL', 'VIDEO', 'TV series', 'TV series', 2025, 14.6e9, 118, 23, -1, 'Prowlarr', { thumbUrl: demoThumb('#142544', '#0b0e1e', '#7fe3ff', 'S01'), tags: ['1080p', 'WEB-DL'] }),
    result('Nexus: The Jupiter Incident [GOG] Complete Edition', 'GAME', 'PC game', 'PC', 2021, 2.1e9, 52, 6, 4200, rutracker, { tags: ['GOG'], thumbUrl: demoThumb('#211647', '#0d0c1f', '#b79eff', 'GAME') }),
    result('Ubuntu Studio 26.04 LTS Nexus Audio Edition amd64.iso', 'SYSTEM', 'Linux OS', 'Linux', 2026, 4.8e9, 320, 18, -1, foss, { tags: ['x64'] }),
    result('Nexus: A Brief History of Information Networks (EPUB + PDF)', 'BOOK', 'eBook', 'eBook', 2024, 18.4e6, -1, -1, 42100, archive, { license: 'Creative Commons', magnet: false, thumbUrl: demoThumb('#362312', '#120e1b', '#ffc46b', 'BOOK') }),
    result('Nexus Synthwave Anthology (2018-2024) [FLAC 24-bit]', 'AUDIO', 'Album', 'Album', 2024, 1.1e9, -1, -1, 14800, archive, { magnet: false, thumbUrl: demoThumb('#10313d', '#0d0e1c', '#7fe3ff', 'FLAC'), tags: ['FLAC'] }),
    result('NexusFont 2.7.1 Portable x64 Windows', 'SOFTWARE', 'Windows', 'Windows', 2025, 42e6, 28, 2, -1, foss, { tags: ['x64', 'Portable'] }),
    result('Nexus Large-Scale Audio Benchmark Dataset v3', 'DATA', 'Dataset', 'Dataset', 2025, 6.7e9, 14, 3, -1, 'Academic Torrents', { magnet: false }),
    result('Scarlet Nexus Ultimate Edition [FitGirl Repack]', 'GAME', 'PC game', 'PC', 2022, 11.2e9, 3, 11, -1, 'Prowlarr', { page: false, tags: ['Repack'] }),
    result('Nexus Archive Unsorted Notes (2019)', 'OTHER', '', '', 2019, 640e6, 0, 1, 510, archive, { magnet: false }),
  ];
  return { id: 1, query: 'nexus', category: 'all', running: false, problems: [], waiting: [], results: results.map((r, n) => ({ ...r, n })), sources: [] };
}

/** What is inside a result, as the service reads it from the torrent file. One result has nobody answering. */
export function demoResultFiles(r) {
  if (r.title.includes('Scarlet Nexus')) return { files: [], more: 0, total: 0, note: 'Nobody who has this torrent answered, so its files are not known yet. Try again in a moment.' };
  const folder = r.title.replace(/[\\/:*?"<>|]/g, '').slice(0, 48).trim();
  const names = r.type === 'VIDEO' ? ['Nexus.2024.2160p.mkv', 'Subs/English.srt', 'Subs/Spanish.srt', 'Sample/sample.mkv', 'RARBG.txt']
    : r.type === 'AUDIO' ? Array.from({ length: 18 }, (_, i) => `CD1/${String(i + 1).padStart(2, '0')} - Track ${i + 1}.flac`).concat(['cover.jpg', 'album.cue', 'eac.log'])
    : r.type === 'BOOK' ? ['Nexus.epub', 'Nexus.pdf', 'cover.jpg']
    : ['Setup/setup.exe', 'Setup/setup-1.bin', 'Setup/setup-2.bin', 'Crack/readme.txt', 'Crack/patch.exe', 'Content/Factory Library.nxs', 'Content/Expansions/Trance.nxs', 'Content/Expansions/Trap.nxs', 'Manual.pdf', 'install notes.txt'];
  const share = names.map((_, i) => 1 / (i + 1)), whole = share.reduce((a, b) => a + b, 0);
  return { files: names.map((name, i) => ({ name: folder + '/' + name, size: Math.round(r.size * share[i] / whole) })), more: 0, total: r.size, note: '' };
}

export function demoPostDetails(r) {
  if (r.title.includes('Nexus 5.1.2')) {
    return {
      author: 'AudioMaster',
      posted: '18 Nov 2024 · 14:22',
      categoryPath: 'Pro Audio › Virtual Instruments › VSTi & Synthesizers',
      fields: [
        ['Version', '5.1.2 (Build 5120)'],
        ['Developer', 'reFX Audio Software'],
        ['Format', 'STANDALONE, VSTi, VST3, AAX'],
        ['Architecture', '64-bit (x64)'],
        ['Platform', 'Windows 10 / 11'],
        ['Release group', 'CE-V.R (pre-activated)'],
        ['Interface', 'English'],
        ['Content size', '12.3 GB Factory Library + Core'],
      ],
      summary: 'Nexus 5 is a next-generation ROMpler and synthesizer workstation built for electronic, pop, hip-hop, and film scoring production. Version 5 introduces a redesigned vector librarian, real-time sample slicing, multi-layer arpeggiator lanes, and full backward compatibility with Nexus 2, 3, and 4 libraries.\n\nThis release includes the complete factory content bank alongside updated routing presets and low-latency ASIO standalone mode. No separate hardware dongle is required.',
      spoilers: [
        {
          title: 'Included Factory & Bonus Banks (6)',
          body: '• Factory Presets 5.1 (1,450+ presets)\n• Classic Trance & Eurodance Core\n• Modern Trap & 808 Essentials\n• Analog Pads & Cinema Textures\n• Plucks, Arps & Melodic Leads\n• Drum Transients & FX Sweeps',
        },
        {
          title: 'Installation Notes',
          body: '1. Run Setup Nexus v5.1.2.exe as Administrator.\n2. Point the Nexus Content folder to an SSD with at least 15 GB free.\n3. Rescan VST3/AAX plugin directories inside your DAW (FL Studio, Ableton Live, Cubase, Logic).\n4. Launch standalone once to index the preset library.',
        },
      ],
      files: [],
      sourceUrl: 'https://rutracker.org/forum/viewtopic.php?t=6594210',
      note: '',
    };
  }
  if (r.title.includes('Lex Luger Drumkit')) {
    return {
      author: 'BeatVault',
      posted: '04 Oct 2024 · 21:08',
      categoryPath: 'Samples & Soundbanks › Drum Kits & One-Shots',
      fields: [
        ['Publisher', 'Splice Sounds'],
        ['Format', 'WAV (24-bit / 44.1 kHz), AIF'],
        ['Contents', '420 one-shots, 808s, snares, hi-hat rolls & FX'],
        ['Compatibility', 'Any DAW (FL Studio, Ableton, Logic, MPC)'],
      ],
      summary: 'Official Lex Luger signature trap drum kit curated from classic Atlanta production sessions. Includes punchy 808 subs tuned to C, crisp layered claps, brass stabs, risers, and clean royalty-free WAV one-shots ready for immediate drag-and-drop.',
      spoilers: [
        {
          title: 'Folder Breakdown',
          body: '• 01_808s_and_Subs (64 files)\n• 02_Kicks (48 files)\n• 03_Snares_and_Claps (92 files)\n• 04_HiHats_and_Percs (118 files)\n• 05_FX_Chants_and_Stabs (98 files)',
        },
      ],
      files: [],
      sourceUrl: 'https://rutracker.org/forum/viewtopic.php?t=6511092',
      note: '',
    };
  }
  if (r.source === 'Internet Archive') {
    return {
      author: 'Open Library Community',
      posted: r.year ? String(r.year) : '2024',
      categoryPath: 'Internet Archive › Community Texts & Media',
      fields: [
        ['Source', r.source],
        ['Category', r.label || 'Archive item'],
        ['License', r.license || 'Public / Open Access'],
      ],
      summary: `Archived open-access edition of “${r.title}” hosted on the Internet Archive with permanent BitTorrent web-seeding for fast, reliable downloads.`,
      spoilers: [],
      files: [
        { name: 'Nexus_Information_Networks.epub', size: 6420000 },
        { name: 'Nexus_Information_Networks.pdf', size: 11980000 },
        { name: 'cover_front.jpg', size: 420000 },
      ],
      sourceUrl: 'https://archive.org/details/nexus-demo',
      note: '',
    };
  }
  return {
    author: r.source,
    posted: r.year ? String(r.year) : '',
    categoryPath: [r.source, r.label].filter(Boolean).join(' › '),
    fields: [
      ['Source', r.source],
      ['Category', r.label || 'General'],
      r.year > 0 ? ['Year', String(r.year)] : null,
      r.license ? ['License', r.license] : null,
    ].filter(Boolean),
    summary: `Full release details for ${r.title}. Use “Open original post” to view comments, screenshots, and tracker discussion in your browser.`,
    spoilers: [],
    files: [],
    sourceUrl: 'https://example.org/topic/' + r.n,
    note: '',
  };
}

export function demoProviders() {
  const site = (id, name, about, state, more = {}) => ({ id, name, about, on: true, own: false, login: false, state, millis: 640, found: 34, at: 0, problem: null, restUntil: 0, fields: [], ...more });
  const field = (name, type, label, value = '', options = []) => ({ name, type, label, value, saved: !!value, options });
  const ago = (minutes) => Date.now() - minutes * 60000;
  return { version: 1, accountFor: '', browserSignIn: true, limits: {},
    python: { available: true, bundled: true, version: '3.12.10' },
    plugins: [{ id: 'sample_plugin', name: 'Sample qBittorrent Plugin', url: 'https://example.org', sourceUrl: 'https://example.org/sample_plugin.py', enabled: true, hasDownload: false, categories: ['all', 'movies', 'tv', 'software'] }],
    servers: [{ name: 'Prowlarr', url: 'http://localhost:9696' }], providers: [
    site('fosstorrents', 'FOSS Torrents', 'Linux systems and open-source apps', 'GOOD', { at: ago(4) }),
    site('academictorrents', 'Academic Torrents', 'Datasets, courses and papers', 'GOOD', { millis: 2300, found: 120, at: ago(4), fields: [
      field('sort', 'select', 'Sort results by', 'seeders', [['seeders', 'Most seeders'], ['date', 'Newest'], ['size', 'Largest']]),
      field('verified', 'checkbox', 'Only verified uploads', 'true'),
      field('note', 'info', '', 'These options apply to every search on this site.')] }),
    site('openfilms', 'Blender open films', 'Creative Commons films from Blender', 'UNTRIED', { on: false }),
    site('internet-archive', 'Internet Archive', 'Films, music, books and software', 'FAILING', { problem: 'it answered with error 500', millis: 5200, found: 0, at: ago(4) }),
    site('libre-library', 'Libre Library', 'Free-culture books and music', 'RESTING', { problem: 'it asked for fewer requests (error 429)', millis: 900, found: 0, at: ago(38), restUntil: Date.now() + 25 * 60000 }),
    site('ubuntu', 'Ubuntu releases', "Ubuntu's own desktop and server downloads", 'GOOD', { found: 8, at: ago(190) }),
    site('linuxtracker', 'Linux Tracker', 'A site you added', 'GOOD', { own: true, millis: 810, found: 57, at: ago(12) }),
    site('members', 'Members library', 'A site file you added', 'SIGN_IN', { own: true, login: true, fields: [field('username', 'text', 'User name'), field('password', 'password', 'Password')] })] };
}

export function demoFeeds() {
  return [{ url: 'https://example.org/linux-releases.rss', words: 'desktop amd64 -beta', problem: null,
    items: [['Ubuntu 26.10 Desktop amd64', 6.1e9, 812], ['Debian 14.2 netinst amd64', 7.4e8, 390]].map(([title, bytes, seeds]) => ({ id: title, title, size: bytes, seeds })) }];
}
