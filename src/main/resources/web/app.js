// Everything around the scene: the speed readout, dock, panels, settings and first-run setup.
import { createScene } from './scene.js';
import { demoState } from './demo.js';
import { $, action, duration, make, rate, rateText, size, text, toggle } from './util.js';
import { createDiscover } from './discover.js';
import { createProviders } from './providers.js';
import { createReview } from './review.js';
import { createDownloads, isStopped, percentText as percent, speedOf } from './downloads.js';
import { createPicker } from './picker.js';
import { createStrip } from './strip.js';
import { createAssistant, isQuestion } from './assistant.js';
import { createUpdater } from './update.js';
import { createDht } from './dht.js';
import qrcode from './vendor/qrcode.js';

const params = new URLSearchParams(location.search);
const demo = params.has('demo') ? Object.fromEntries(params) : null;
const scene = createScene($('space'));
window.bytehole = { scene };   // the Windows shell around the page calls into this

let state = null, selectedId = null, settingsTab = 'downloads', confirmUnscanned = false, lastArrivals = 0, wizardStep = -1, started = performance.now();
let shellStatus = { default: false, startup: false }, trayTip = '', traySynced = false, warnedLink = '', view = '';

// ---- Talking to the download service and to the window it runs in ----

async function send(op, query = {}, body) {
  if (demo) return true;
  const url = '/api/' + op + '?' + new URLSearchParams(query);
  const reply = await fetch(url, { method: 'POST', headers: { 'X-ByteHole': '1' }, body }).catch(() => null);
  refresh();
  return !!reply?.ok;
}

const providers = createProviders({ send, demo });
const discover = createDiscover({ send, toast, demo, providers, drawAnswers: (body) => assistant.draw(body) });
const updater = createUpdater({ toast, demo, onStateChange: () => { if (!$('settings').hidden && settingsTab === 'app') renderSettings(false); } });
const review = createReview({ send, demo });
const dht = createDht({ send, demo, getState: () => state });
const picker = createPicker({ send, demo });
const chooseFolder = () => picker.open(state.settings.chosenDir, true, (path) => send('folder', { path }));
const chooseWatched = () => picker.open(state.settings.watchDir || state.settings.chosenDir, false, (path) => send('folder', { path, for: 'watch' }));

const downloads = createDownloads({ send, pick });
const strip = createStrip({ send, shell, scene, fullView: () => (view === 'list' ? 'bare' : 'full'), set: (key, value) => set(key, value) });
const assistant = createAssistant({ send, demo, select: (id) => { discover.close(); select(id); }, set: (key, value) => set(key, value),
  show: () => discover.open('answers'), redraw: () => discover.redraw('answers') });
Object.assign(window.bytehole, { dock: strip.dock, shape: strip.shape });

/** Asks the Windows shell around the page to do something only it can. Resolves to null outside the app's window. */
async function shell(command) {
  if (!window.bhShell) return null;
  try {
    return JSON.parse(await window.bhShell(command));
  } catch {
    return null;
  }
}

async function refresh() {
  try {
    const next = demo ? demoState((performance.now() - started) / 1000, demo) : await (await fetch('/api/state')).json();
    if (demo && state) next.settings = state.settings;
    state = next;
    render();
  } catch {
    // The service is closing or busy; the next poll tries again.
  }
}

// ---- Words and numbers ----


function labelFor(t) {
  const stat = t.phase === 'downloading' ? [percent(t), rateText(speedOf(t)), duration(t.eta > 0 ? t.eta : t.etaLive)].filter(Boolean).join('  ·  ')
    : t.phase === 'seeding' ? 'Seeding  ·  ' + rateText(t.up)
    : t.phase === 'checking' ? 'Checking  ·  ' + percent(t)
    : t.phaseLabel + (t.phase === 'paused' ? '  ·  ' + percent(t) : '');
  return [t.name, stat];
}

function toast(message) {
  const el = document.createElement('div');
  el.className = 'toast';
  el.textContent = message;
  $('toasts').append(el);
  setTimeout(() => el.remove(), 6200);
}

// ---- Drawing the state ----

function render() {
  const s = state.session, torrents = state.torrents;
  scene.update(state, labelFor);
  state.notices.forEach(toast);
  // Windows notifications reach the user even while the window is closed.
  state.alerts.forEach((message) => shell('notify:' + message));
  if (state.arrivals !== lastArrivals) { lastArrivals = state.arrivals; scene.wave(); }
  if (selectedId && !torrents.some((t) => t.id === selectedId)) select(null);

  const downloading = torrents.some((t) => t.phase === 'downloading' || t.phase === 'metadata');
  document.body.classList.toggle('empty', torrents.length === 0);
  const shown = downloading && s.true > 0 ? s.true : s.live;
  const [value, unit] = rate(shown);
  scene.setReadout(value, unit, !downloading ? (torrents.length ? 'IDLE' : 'READY') : s.true > 0 ? 'TRUE SPEED' : 'LIVE SPEED');
  const gentle = s.gentle ? '  ·  <b>gentle mode</b>' : '';
  $('speed-detail').innerHTML = `live <b>${rateText(s.live)}</b>  ·  up <b>${rateText(s.up)}</b>  ·  <b>${s.connected}</b> peers  ·  <b>${s.dht}</b> DHT nodes${gentle}`;
  renderBanner();
  review.render(state);

  const link = state.link;
  $('link').dataset.level = link.level;
  $('link').title = link.label;
  text($('link-label'), link.label);
  text($('link-title'), link.label);
  text($('link-adapter'), link.signal ? `${link.signal}% signal` : link.adapter);
  $('link-title').title = [link.adapter, link.radio].filter(Boolean).join('  ·  ');
  const tips = $('link-tips');
  if (tips.dataset.key !== link.tips.join('|')) {
    tips.dataset.key = link.tips.join('|');
    tips.replaceChildren(...link.tips.map((tip) => Object.assign(document.createElement('li'), { textContent: tip })));
  }
  // Say it once when the connection is holding downloads back; the chip keeps the details.
  if (link.level !== 'good' && link.kind !== warnedLink && !demo) { warnedLink = link.kind; toast(link.tips[0]); }
  renderChecks();

  const od = document.querySelector('[data-act=overdrive]');
  od.classList.toggle('on', state.overdrive.on);
  od.classList.toggle('busy', state.overdrive.busy);
  od.dataset.tip = state.overdrive.on ? 'Overdrive is on. Click to restore Windows.' : 'Overdrive: tune Windows for speed';

  // The tray icon's tooltip carries the speed while the window is hidden.
  const busy = torrents.filter((t) => t.phase === 'downloading').length;
  const tip = busy ? `ByteHole  ·  ${rateText(shown)}  ·  ${busy} downloading` : 'ByteHole';
  if (tip !== trayTip) shell('tip:' + (trayTip = tip));
  if (!traySynced) { traySynced = true; shell(state.settings.closeToTray === 'true' ? 'tray-on' : 'tray-off'); shell(state.settings.topDock === 'true' ? 'autodock-on' : 'autodock-off'); }

  if (!view) showView(state.settings.view);
  downloads.render(state, selectedId);
  strip.render(state);
  assistant.render(state);
  dht.render(state);
  renderDetail();
  if (!$('settings').hidden) renderSettings(false);
  if (wizardStep < 0 && state.settings.setupDone !== 'true') openWizard();
}

/** The three connection tests: what each one looks at, its last result as [level, words], and how to run it. */
const CHECKS = [
  { kind: 'line', op: 'linetest', name: 'Internet speed', about: 'How fast your plan delivers', busy: 'Measuring your internet speed…',
    result: ({ line }) => line.mbps > 0 ? ['good', `${Math.round(line.mbps)} Mbps, up to ${(line.mbps / 8).toFixed(line.mbps < 80 ? 1 : 0)} MB/s`]
      : line.state === 'failed' ? ['bad', 'No answer. Try again in a minute.'] : null },
  { kind: 'wifi', op: 'wifitest', name: 'Wi-Fi', about: 'How steady it is between this PC and your router', busy: 'Checking the link to your router…',
    result: ({ wifi }) => wifi.text ? [{ good: 'good', fair: 'warn', poor: 'bad' }[wifi.state] || '', wifi.text] : null },
  { kind: 'port', op: 'portcheck', name: 'Incoming peers', about: 'Whether other people can connect to you', busy: 'Asking a server to knock on your door…',
    result: ({ portCheck, session: { reachable, port }, link }) => reachable || portCheck === 'open' ? ['good', `They can reach you on port ${port}`]
      : portCheck === 'closed' ? ['bad', `Port ${port} is closed. ` + (link.vpn ? 'Turn on port forwarding in your VPN app.' : `Turn on Overdrive, or forward port ${port} in your router.`)]
      : portCheck === 'failed' ? ['', 'No answer. Try again in a minute.'] : null },
];

function renderChecks() {
  const box = $('checks'), shown = CHECKS.filter((c) => c.kind !== 'wifi' || state.link.kind === 'wifi');
  if (!box.children.length) {
    box.append(...CHECKS.map((c) => {
      const row = make('div', 'check', '', make('i', 'dot'), make('div', '', '', make('b', '', c.name), make('p', 'faint')), action('Test', () => send(c.op), 'ghost'));
      row.lastChild.setAttribute('aria-label', 'Test ' + c.name);
      return row;
    }));
  }
  CHECKS.forEach((c, i) => {
    const row = box.children[i], busy = state.testing === c.kind, [level, words] = c.result(state) || ['', c.about];
    row.hidden = !shown.includes(c);
    row.dataset.level = busy ? 'busy' : level || 'none';
    text(row.querySelector('p'), busy ? c.busy : words);
    text(row.lastChild, busy ? 'Testing' : 'Test');
    row.lastChild.disabled = !!state.testing;
  });
  text($('checks-note'), state.testing === 'line' || state.testing === 'wifi' ? 'Downloads are on hold. They continue in a few seconds.'
    : `Safe while downloading. ${state.link.kind === 'wifi' ? 'The speed and Wi-Fi tests hold' : 'The speed test holds'} downloads for a few seconds, then ${state.link.kind === 'wifi' ? 'let' : 'lets'} them continue.`);
}

/** The one line that needs attention now, if any. */
function renderBanner() {
  const banner = $('banner'), { action: ending, seconds } = state.ending;
  const kind = ending ? 'ending' : state.session.guarded ? 'guarded' : '';
  banner.hidden = !kind;
  if (kind) {
    text($('banner-text'), ending ? `Downloads are done. The PC will ${ending === 'sleep' ? 'sleep' : 'shut down'} in ${seconds} s.` : 'Your VPN is off, so everything is paused.');
    text($('banner-act'), ending ? 'Stay on' : 'Settings');
  }
  banner.dataset.kind = kind;
}
$('banner-act').addEventListener('click', () => {
  if ($('banner').dataset.kind === 'ending') send('stay-on');
  else { settingsTab = 'security'; openSettings(); }
});

/** Keeps the hole centred in the space the side panels leave free. */
function layout() {
  const wide = innerWidth >= 1000, left = 0, right = wide && !$('detail').hidden ? 362 : 0;
  scene.setInsets(left, right);
  $('list').style.right = right ? right + 22 + 'px' : '';
  $('readout').style.left = left + 'px';
  $('readout').style.right = right + 'px';
}
addEventListener('resize', layout);

/** Switches between the two views: 'orbit', the scene, and 'list', a table with the black hole in its corner. */
function showView(next) {
  view = next;
  document.body.classList.toggle('listing', view === 'list');
  $('list').hidden = view !== 'list';
  for (const name of ['orbit', 'list']) document.querySelector(`[data-act=${name}]`).classList.toggle('on', name === view);
  if (strip.current() === 'full') scene.setView(view === 'list' ? 'bare' : 'full');
  layout();
}
function chooseView(next) {
  if (next === view) return;
  showView(next);
  if (next === 'orbit') scene.burst();
  set('view', next);
  render();
}

/** A click on a download: the file chooser while it waits for one, the detail panel otherwise. */
function pick(id) {
  if (state.torrents.find((t) => t.id === id)?.phase === 'review') review.open(id);
  else select(id);
}

function select(id) {
  selectedId = id;
  scene.select(id);
  $('detail').hidden = !id;
  layout();
  $('d-confirm').hidden = true;
  $('d-actions').hidden = false;
  $('d-files').dataset.key = '';
  send('focus', { id: id || '' });
  if (state) render();
}

function renderDetail() {
  const t = state.torrents.find((x) => x.id === selectedId);
  if (!t) return;
  text($('d-phase'), t.phaseLabel);
  text($('d-name'), t.name);
  $('d-bar').style.width = t.progress * 100 + '%';
  text($('d-percent'), percent(t));
  text($('d-size'), t.size ? `${size(t.done)} of ${size(t.size)}` : '');
  const stats = [
    ['True speed', t.true > 0 ? rateText(t.true) : '—'], ['Live speed', rateText(t.live)],
    ['Time left', duration(t.eta > 0 ? t.eta : t.etaLive) || '—'], ['Average', t.average > 0 ? rateText(t.average) : '—'],
    ['Peers', `${t.connected} connected, ${t.offering} sending`], ['Seeds', `${t.seeds} here, ${t.swarmSeeds} known`],
    ['Uploading', rateText(t.up)], ['Uploaded', size(t.uploaded)],
    ['Time spent', duration(t.active) || '—'], ['Wasted data', size(t.wasted)],
    ['Matching torrents', t.helping ? t.helping + ' helping' : t.matching ? 'checking ' + t.matching : 'none in use'], ['Came from them', size(t.merged)],
  ];
  const dl = $('d-stats');
  if (!dl.children.length) dl.innerHTML = stats.map(() => '<div><dt></dt><dd></dd></div>').join('');
  stats.forEach(([name, value], i) => { text(dl.children[i].children[0], name); text(dl.children[i].children[1], value); });
  const verdict = t.error ? { level: 'blocked', headline: 'Stopped by an error', detail: t.error } : t.verdict;
  $('d-verdict').hidden = !verdict;
  if (verdict) {
    $('d-verdict').dataset.level = verdict.level;
    text($('d-headline'), verdict.headline);
    text($('d-why'), verdict.detail);
  }
  const alerts = state.threats.filter((a) => a.torrent === t.id);
  $('d-alert').hidden = !alerts.length;
  if (alerts.length) {
    text($('d-alert').firstChild, alerts.map((a) => `Defender ${a.gone ? 'removed' : 'blocked'} ${a.file.split(/[\\/]/).pop()} (${a.threat}).`).join(' '));
  }
  $('d-warning').hidden = !t.warning;
  text($('d-warning'), t.warning || '');
  const playable = t.plays && t.ready >= PLAY_FROM, watching = t.watch || t.progress >= 1;
  $('d-play').hidden = !t.plays;
  $('d-play').disabled = watching && !playable;
  text($('d-play'), playable ? 'Play' : watching ? `Ready to play soon (${Math.floor(Math.max(0, t.ready) * 100)}%)` : 'Watch while downloading');
  text($('d-where'), 'Saved in ' + t.saveDir);
  $('d-old').hidden = !t.oldCopy;
  text($('d-old').firstChild, t.oldCopy ? `Moved and checked. The old copy in ${t.oldCopy} is no longer needed by ByteHole. Keep it if another torrent app still uses it.` : '');
  $('d-match').hidden = !t.mergeable || t.phase !== 'downloading';
  $('d-relocate').hidden = !t.outside;
  $('d-first').hidden = state.torrents[0].id === t.id || t.progress >= 1;
  drawSpeeds(t);
  text($('d-toggle'), t.phase === 'paused' || t.phase === 'done' || t.phase === 'failed' ? 'Resume' : 'Pause');

  const files = $('d-files'), key = t.id + ':' + t.files.length;
  $('d-files-title').hidden = !t.files.length;
  if (files.dataset.key !== key) {
    files.dataset.key = key;
    files.replaceChildren(...t.files.map((f) => {
      const row = document.createElement('label');
      row.className = 'file' + (f.suspect ? ' suspect' : '');
      row.innerHTML = '<input type="checkbox"><span></span><em></em>';
      row.querySelector('span').textContent = f.name.split(/[\\/]/).pop();
      row.title = f.name;
      row.querySelector('input').addEventListener('change', (e) => send('want', { id: t.id, index: f.index, on: e.target.checked ? 1 : 0 }));
      return row;
    }));
  }
  t.files.forEach((f, i) => {
    const row = files.children[i], box = row.querySelector('input');
    if (document.activeElement !== box) box.checked = f.wanted;
    text(row.querySelector('em'), f.size ? Math.floor(f.done / f.size * 100) + '% of ' + size(f.size) : '');
  });
}

/** Enough of the file, from its start, for a player to open it and stay ahead. */
const PLAY_FROM = 0.03;

function play(t) {
  if (t.ready >= PLAY_FROM) return send('play', { id: t.id });
  toast('Downloading it in order now. Play it as soon as the start is here.');
  return send('watch', { id: t.id, on: 1 });
}

/** The download's speed over its whole life, with its true average as a line across. */
function drawSpeeds(t) {
  const canvas = $('d-speeds'), points = t.speeds;
  $('d-speeds-box').hidden = points.length < 3;
  if (points.length < 3) return;
  const w = canvas.clientWidth, h = canvas.clientHeight, r = devicePixelRatio || 1, g = canvas.getContext('2d');
  canvas.width = w * r;
  canvas.height = h * r;
  g.scale(r, r);
  const top = Math.max(...points) * 1.08 || 1, x = (i) => i / (points.length - 1) * w, y = (v) => h - v / top * (h - 2);
  g.beginPath();
  g.moveTo(0, h);
  points.forEach((v, i) => g.lineTo(x(i), y(v)));
  g.lineTo(w, h);
  g.fillStyle = '#3b2a8c';
  g.fill();
  g.beginPath();
  points.forEach((v, i) => g[i ? 'lineTo' : 'moveTo'](x(i), y(v)));
  g.strokeStyle = '#ffb4ec';
  g.lineWidth = 2;
  g.lineJoin = 'round';
  g.stroke();
  const mean = points.reduce((sum, v) => sum + v, 0) / points.length;
  g.setLineDash([3, 4]);
  g.strokeStyle = '#7fe3ff';
  g.lineWidth = 1;
  g.beginPath();
  g.moveTo(0, y(mean));
  g.lineTo(w, y(mean));
  g.stroke();
  text($('d-speeds-text'), `Average ${rateText(mean)}  ·  best ${rateText(Math.max(...points))}  ·  over ${duration(points.length * t.speedStep)}`);
}

$('detail').addEventListener('click', (e) => {
  const op = e.target.dataset.op, t = state && state.torrents.find((x) => x.id === selectedId);
  if (!op || !t) return;
  const confirming = op === 'remove';
  if (op === 'toggle') send(e.target.textContent === 'Resume' ? 'resume' : 'pause', { id: t.id });
  else if (op === 'remove-keep' || op === 'remove-all') { send('remove', { id: t.id, files: op === 'remove-all' ? 1 : 0 }); select(null); return; }
  else if (op === 'play') play(t);
  else if (op === 'first') send('move', { id: t.id, place: 0 });
  else if (!op.startsWith('remove')) send(op, { id: t.id });
  $('d-confirm').hidden = !confirming;
  $('d-actions').hidden = confirming;
});

// ---- Settings ----

/** The settings, by tab: its name, its icon, and its rows. A row starting with '#' is a heading. */
const TABS = {
  downloads: ['Downloads', 'M12 4v11m-4.5-4 4.5 4.5 4.5-4.5M5 20h14', [
    ['folder'],
    ['reviewAdds', 'Let me choose files first', 'Shows what is inside before anything downloads, and warns about fakes.'],
    ['autoSort', 'Sort finished downloads into folders', 'Videos, Music, Documents and so on, by what is inside.'],
    ['seedAfter', 'Keep sharing when a download finishes', 'Uploading is what makes other peers send to you faster.'],
    ['notifyDone', 'Tell me when a download finishes'],
    ['whenDone', 'When everything is done', 'Applies once, with a minute to change your mind.', { nothing: 'Do nothing', sleep: 'Sleep', shutdown: 'Shut down' }],
    ['#', 'Add torrents by themselves'],
    ['watchDir'],
    ['clipboard', 'Catch magnet links I copy', 'Copy one anywhere and ByteHole picks it up.'],
    ['#', 'Queue and disk'],
    ['activeDownloads', 'Downloads at once', 'The rest wait their turn. Drag them in the list to change the order. 0 runs everything.', 'number'],
    ['seedRatioPercent', 'Stop sharing at this ratio, percent', '100 means you gave back as much as you took. 0 never stops.', 'number'],
    ['sequential', 'Download everything in order', 'Slightly slower overall. You can also turn this on for one download with its Watch button.'],
    ['preallocate', 'Reserve disk space up front', 'Keeps files in one piece on hard drives. New downloads only.'],
  ]],
  speed: ['Speed', 'M4.5 18a9 9 0 1 1 15 0M12 14l4-5', [
    ['overdrive'],
    ['antivirusSkip', 'Overdrive: no antivirus scan while writing', 'Faster on quick lines. Windows still scans a file when you open it. Applies the next time Overdrive is turned on.'],
    ['guardUplink', 'Protect downloads from my own uploads', 'Trims uploads when they start to delay incoming data.'],
    ['swarmMerge', 'Merge swarms when a download is slow', 'Searches your sites for other torrents with exactly the same files and downloads from them too. Every piece is checked against your own torrent. Private torrents are left alone.'],
    ['#', 'Slow down for other things'],
    ['gentle', 'Slow down so the PC stays usable', '', { off: 'Never', using: "While I'm using it", hours: 'At set hours' }],
    ['gentleFrom', 'Slow down from', '', 'time', (s) => s.gentle === 'hours'],
    ['gentleTo', 'Full speed again at', '', 'time', (s) => s.gentle === 'hours'],
    ['gentleDownKb', 'Download speed while slowed, KB/s', '0 means no limit.', 'number', (s) => s.gentle !== 'off'],
    ['gentleUpKb', 'Upload speed while slowed, KB/s', '0 means no limit.', 'number', (s) => s.gentle !== 'off'],
    ['#', 'Limits'],
    ['downLimitKb', 'Download limit, KB/s', '0 means no limit.', 'number'],
    ['upLimitKb', 'Upload limit, KB/s', '0 lets ByteHole manage it.', 'number'],
    ['maxConnections', 'Connections at once', 'More peers means more sources. Weak routers may want 300 to 500.', 'number'],
  ]],
  search: ['Search', 'M10.5 4a6.5 6.5 0 1 0 0 13 6.5 6.5 0 0 0 0-13zM15.5 15.5 20 20', []],     // its list comes from providers.js
  security: ['Security', 'M12 3.5 5 6v5.5c0 4.2 2.9 7.6 7 9 4.1-1.4 7-4.8 7-9V6zM9 12l2.2 2.2L15.2 10', [
    ['#', 'ByteHole folder'],
    ['folderGuard', 'Protect the ByteHole folder', 'While ByteHole runs, its files can be copied but not deleted, renamed or moved. Remove downloads here instead.'],
    ['fileLock', 'Lock finished files', 'While ByteHole runs, no other program can change a finished download. Copies you make are free to edit.', 'flag', (s) => s.folderGuard === 'true'],
    ['folderLock', 'Let only ByteHole change the folder', 'You can open and copy everything in it, but other programs can\'t add, change or delete files there, even while ByteHole is closed.'],
    ['programBlock', 'Block programs in the ByteHole folder', 'Windows refuses to run any program from there, even while ByteHole is closed. To use one you trust, copy it somewhere else first.'],
    ['internetMark', 'Mark finished files as from the internet', 'Windows then warns you before it opens an unknown program, like it does for browser downloads.'],
    ['#', 'Microsoft Defender'],
    ['defenderAlerts', 'Tell me when Defender removes a file', 'Shows which download it was, and what you can do about it.'],
    ['defenderScan', 'Scan finished downloads with Defender', 'Off by default. Large downloads can take a while.'],
    ['UNSCANNED'],
    ['#', 'Extra protection'],
    ['SCRIPTS'],
    ['#', 'Privacy'],
    ['vpnGuard', 'Only download through my VPN', 'Ties torrents to the VPN. If it drops, everything stops until it is back.'],
    ['vpnName', 'VPN adapter name', 'Leave empty to find it automatically.', 'text', (s) => s.vpnGuard === 'true'],
    ['encryption', 'Encryption', 'Requiring it hides torrents from your provider but loses peers that cannot encrypt.', { allow: 'Allow both', require: 'Require', off: 'Off' }],
  ]],
  connection: ['Connection', 'M5 10a10 10 0 0 1 14 0M8 13.5a5.5 5.5 0 0 1 8 0M12 17.5v.01', [
    ['#', 'Reaching peers'],
    ['listenPort', 'Port for incoming peers', 'Forward this port in your router if automatic mapping fails.', 'number'],
    ['portMapping', 'Ask the router to open the port', 'UPnP and NAT-PMP.'],
    ['utp', 'uTP connections', 'TCP is faster. Automatic adds uTP only when peers are scarce.', { auto: 'Automatic', on: 'Always', off: 'Never' }],
    ['#', 'Finding peers'],
    ['dht', 'DHT', 'Finds peers without a tracker.'],
    ['lsd', 'Local peer discovery', 'Finds peers on your own network.'],
    ['extraTrackers', 'Add public trackers to public torrents'],
    ['#', 'Search sites'],
    ['providerSeconds', 'Give up on a site after', 'Seconds. The other sites carry on meanwhile.', 'number'],
    ['providerCacheMinutes', 'Remember pages for', 'Minutes. Searching again within that time does not ask the site twice. 0 always asks.', 'number'],
    ['providerGapMs', 'Pause between requests', 'Milliseconds. Some sites ask for more, and get it.', 'number'],
  ]],
  assistant: ['Assistant', 'M12 4l1.7 4.8 4.8 1.7-4.8 1.7L12 17l-1.7-4.8-4.8-1.7 4.8-1.7zM18.5 16v4M16.5 18h4', []],     // its rows come from assistant.js
  app: ['App', 'M4 5h16v11H4zM9 20h6M12 16v4', [
    ['#', 'This PC'],
    ['startup'],
    ['default'],
    ['keepAwake', 'Keep the PC awake while downloading'],
    ['closeToTray', 'Keep running when I close the window', 'ByteHole stays in the hidden icons by the clock. Right-click it there to quit.'],
    ['topDock', 'Dock to the top of the screen when minimized', 'A slim bar with the black hole and your downloads.'],
    ['dockShows', 'The dock shows', '', { cycle: 'Each in turn', overall: 'Overall status' }, (s) => s.topDock === 'true'],
    ['#', 'Updates'],
    ['updates'],
    ['#', 'Phone'],
    ['phoneRemote'],
    ['#', 'Setup'],
    ['wizard'],
  ]],
};

function field(title, hint) {
  const row = document.createElement('div');
  row.className = 'field';
  row.innerHTML = '<div><b></b><p></p></div>';
  row.querySelector('b').textContent = title;
  row.querySelector('p').textContent = hint || '';
  return row;
}
function set(key, value) {
  state.settings[key] = String(value);
  send('set', { key, value });
  if (['folderGuard', 'gentle', 'vpnGuard', 'phoneRemote', 'topDock'].includes(key)) renderSettings(true);
  if (key === 'topDock') shell(value === true || value === 'true' ? 'autodock-on' : 'autodock-off');
  if (key === 'closeToTray') shell(value === true || value === 'true' ? 'tray-on' : 'tray-off');
}

function settingRow([key, title, hint, kind, when]) {
  const s = state.settings;
  if (key === '#') return make('h3', '', title);
  if (when && !when(s)) return null;
  let row;
  if (key === 'folder') {
    row = field('Save downloads to', s.downloadDir);
    row.querySelector('p').className = 'path';
    row.append(action('Change', chooseFolder));
  } else if (key === 'watchDir') {
    row = field('Watch a folder', s.watchDir || 'Torrent files saved there start by themselves.');
    if (s.watchDir) row.querySelector('p').className = 'path';
    row.append(make('span', 'pair', '', action(s.watchDir ? 'Change' : 'Choose', chooseWatched),
      ...(s.watchDir ? [toggle(s.watchFolder === 'true', (on, button) => { button.classList.toggle('on', on); set('watchFolder', on); })] : [])));
  } else if (key === 'phoneRemote') {
    row = field('Phone remote', 'Check progress and add torrents from your phone, on the same Wi-Fi.');
    row.append(toggle(s.phoneRemote === 'true', (on) => set('phoneRemote', on)));
    if (s.phoneRemote === 'true') return make('div', '', '', row, phoneCode());
  } else if (key === 'startup') {
    if (!window.bhShell) return null;
    row = field('Start with Windows', 'Opens quietly in the hidden icons and picks up where it left off.');
    row.append(toggle(shellStatus.startup, async (on) => { shellStatus = await shell(on ? 'startup-on' : 'startup-off') || shellStatus; renderSettings(true); }));
  } else if (key === 'default') {
    if (!window.bhShell) return null;
    row = field('Open torrents and magnet links with ByteHole', shellStatus.default ? 'ByteHole is the default torrent app.' : 'Windows may ask you to confirm the choice.');
    if (!shellStatus.default) row.append(action('Make default', async () => { shellStatus = await shell('default') || shellStatus; renderSettings(true); }));
  } else if (key === 'overdrive') {
    row = field('Overdrive', 'Tunes Windows itself: firewall, TCP, power plan, Wi-Fi power saving. Needs an administrator prompt, and one click undoes it.');
    row.append(toggle(state.overdrive.on, () => send('overdrive')));
  } else if (key === 'SCRIPTS') {
    row = ruleRow(key, 'Block scripts and installers too', 'Uses AppLocker, a Windows setting for the whole PC, with a rule only for the ByteHole folder. It misses some kinds of scripts. Needs an administrator prompt, and turning it off removes the rule.',
      (on) => send('rule', { kind: key, on: on ? 1 : 0 }));
  } else if (key === 'UNSCANNED') {
    row = ruleRow(key, 'Stop Defender checking the ByteHole folder', 'Not recommended. Defender would no longer remove files there, or warn you about dangerous ones. Needs an administrator prompt.',
      (on) => { confirmUnscanned = on; if (!on) send('rule', { kind: key, on: 0 }); renderSettings(true); });
    if (confirmUnscanned) return make('div', '', '', row, make('div', 'warning confirm', '',
      make('p', '', 'Malware in a download would go unnoticed until you copy it somewhere else. Keep the other protections on.'),
      make('span', 'pair', '', action('Stop checking', () => { confirmUnscanned = false; send('rule', { kind: key, on: 1 }); renderSettings(true); }),
        action('Cancel', () => { confirmUnscanned = false; renderSettings(true); }))));
  } else if (key === 'updates') {
    return updater.renderSettingsRow(field);
  } else if (key === 'wizard') {
    row = field('Setup', 'Walk through the first-run choices again.');
    row.append(action('Run setup', () => { $('settings').hidden = true; openWizard(); }));
  } else if (kind === 'time' || kind === 'text') {
    row = field(title, hint);
    const input = Object.assign(document.createElement('input'), { type: kind, value: s[key] });
    input.addEventListener('change', () => { if (input.value || kind === 'text') set(key, input.value); });
    row.append(input);
  } else if (kind === 'number') {
    row = field(title, hint);
    const input = Object.assign(document.createElement('input'), { type: 'number', value: s[key] });
    input.addEventListener('change', () => set(key, input.value));
    row.append(input);
  } else if (typeof kind === 'object') {
    row = field(title, hint);
    const choice = document.createElement('select');
    for (const [value, label] of Object.entries(kind)) choice.append(new Option(label, value, false, s[key] === value));
    choice.addEventListener('change', () => set(key, choice.value));
    row.append(choice);
  } else {
    row = field(title, hint);
    row.append(toggle(s[key] === 'true', (on, button) => { button.classList.toggle('on', on); set(key, on); }));
  }
  return row;
}

/** A PC-wide Windows rule. It belongs to one folder, so after the folder changes it has to be set again. */
function ruleRow(kind, title, hint, turn) {
  const { folder, busy } = state.rules[kind], stale = folder !== null && folder !== state.settings.downloadDir;
  const row = field(title, busy ? 'Waiting for Windows. Look for its administrator prompt.' : stale ? `In place for ${folder}, not for your current folder.` : hint);
  const button = toggle(folder !== null, turn);
  button.disabled = busy;
  row.append(stale && !busy ? make('span', 'pair', '', action('Update', () => send('rule', { kind, on: 1 })), button) : button);
  return row;
}

function phoneCode() {
  if (!state.phone) return make('p', 'phone faint', 'Getting the address ready. This PC needs to be on your home network.');
  const code = qrcode(0, 'M');
  code.addData(state.phone);
  code.make();
  const picture = make('img', 'qr');
  picture.alt = 'Code to scan with your phone';
  picture.src = code.createDataURL(5, 3);
  return make('div', 'phone', '', picture, make('div', '', '',
    make('p', '', 'Scan this with your phone camera.'),
    make('p', 'faint', 'If the page does not open, turn on Overdrive so Windows lets your phone in. Anyone with this code can add and pause downloads.'),
    action('Make a new code', async () => { await send('phone-new'); setTimeout(() => renderSettings(true), 700); })));
}

/** Rebuilds the page when asked to; between polls it only refreshes what can change behind the user's back. */
function renderSettings(rebuild) {
  const body = $('settings-body');
  const key = settingsTab + (settingsTab === 'assistant' ? assistant.settingsKey() : '') + (settingsTab === 'app' ? updater.settingsKey() : '') + state.settings.downloadDir + state.overdrive.on + shellStatus.default + shellStatus.startup + state.settings.watchDir + state.phone + state.settings.whenDone + JSON.stringify(state.rules);
  if (!rebuild && (body.dataset.key === key || body.contains(document.activeElement) && document.activeElement.matches('input'))) return;
  const scrolled = body.scrollTop;
  body.dataset.key = key;
  body.replaceChildren(...(settingsTab === 'assistant' ? assistant.settingRows(field, () => renderSettings(true)) : TABS[settingsTab][2].map(settingRow).filter(Boolean)));
  if (settingsTab === 'search') {
    const sites = make('div');
    body.prepend(sites);
    providers.draw(sites);
    sites.after(dht.panel());
  }
  body.scrollTop = scrolled;
  text($('settings-title'), TABS[settingsTab][0]);
  document.querySelectorAll('#settings-tabs button').forEach((b) => b.classList.toggle('on', b.dataset.tab === settingsTab));
}

async function openSettings() {
  $('settings').hidden = false;
  renderSettings(true);
  shellStatus = await shell('status') || shellStatus;
  renderSettings(true);
}
$('settings-tabs').append(...Object.entries(TABS).map(([id, [name, icon]]) => {
  const tab = action('', () => {
    settingsTab = id;
    confirmUnscanned = false;
    renderSettings(true);
    $('settings-body').scrollTop = 0;
  });
  tab.dataset.tab = id;
  tab.innerHTML = `<svg viewBox="0 0 24 24"><path d="${icon}"/></svg>${name}`;
  return tab;
}));

// ---- First-run setup ----

const wizard = { default: true, startup: true, tray: true, overdrive: false };
const STEPS = [
  () => ['<div class="orb"></div>', '<h1>Welcome to ByteHole</h1>', '<p class="lead">Every download is a planet. The hole eats it at the fastest speed your line and the swarm allow. Four quick choices and you are in.</p>'],
  () => ['<h1>Where should downloads land?</h1>', '<p class="lead">Pick a drive with room to spare. An SSD keeps up with fast lines.</p>',
    choice('Download folder', state.settings.downloadDir, action('Change', chooseFolder), 'path')],
  () => ['<h1>Make ByteHole your torrent app</h1>', '<p class="lead">Double-click a torrent file or click a magnet link anywhere, and it lands here.</p>',
    choice('Open torrents and magnet links with ByteHole', 'Windows may ask you to confirm.', wizardToggle('default'))],
  () => ['<h1>Always ready</h1>', '<p class="lead">ByteHole can keep working after you close its window.</p>',
    choice('Start with Windows', 'Opens quietly and resumes your downloads.', wizardToggle('startup')),
    choice('Keep running when I close the window', 'It waits in the hidden icons by the clock. Right-click it there to quit.', wizardToggle('tray'))],
  () => ['<h1>Go faster</h1>', '<p class="lead">Overdrive tunes Windows for downloads: firewall, TCP, power plan and Wi-Fi power saving. Windows asks for administrator approval, and one click puts everything back.</p>',
    choice('Turn on Overdrive', 'You can do this later from the bolt in the dock.', wizardToggle('overdrive'))],
];
function choice(title, hint, control, hintClass = '') {
  const row = document.createElement('div');
  row.className = 'choice';
  row.innerHTML = `<div><b></b><p class="${hintClass}"></p></div>`;
  row.querySelector('b').textContent = title;
  row.querySelector('p').textContent = hint;
  row.append(control);
  return row;
}
const wizardToggle = (key) => toggle(wizard[key], (on, button) => { wizard[key] = on; button.classList.toggle('on', on); });

function openWizard() {
  $('wizard').hidden = false;
  showStep(0, 'in');
}
function showStep(index, direction) {
  wizardStep = index;
  const box = $('wizard-step');
  box.replaceChildren(...STEPS[index]().map((part) => typeof part === 'string' ? document.createRange().createContextualFragment(part) : part));
  box.className = '';
  void box.offsetWidth;
  box.className = direction;
  $('wizard-dots').innerHTML = STEPS.map((_, i) => `<i class="${i === index ? 'on' : ''}"></i>`).join('');
  $('wizard-back').style.visibility = index ? 'visible' : 'hidden';
  text($('wizard-next'), index === 0 ? 'Begin' : index === STEPS.length - 1 ? 'Finish' : 'Next');
  scene.wave();
}
$('wizard-back').addEventListener('click', () => showStep(wizardStep - 1, 'back'));
$('wizard-next').addEventListener('click', async () => {
  if (wizardStep < STEPS.length - 1) return showStep(wizardStep + 1, 'in');
  $('wizard').hidden = true;
  set('setupDone', true);
  set('closeToTray', wizard.tray);
  await shell(wizard.startup ? 'startup-on' : 'startup-off');
  if (wizard.default) await shell('default');
  if (wizard.overdrive !== state.overdrive.on) send('overdrive');
});
// The folder shown in setup changes when the picker closes.
setInterval(() => { if (!$('wizard').hidden && wizardStep === 1) text(document.querySelector('#wizard-step .path'), state.settings.downloadDir); }, 500);

// ---- Adding torrents ----

async function addFiles(files) {
  for (const file of files) {
    if (file.name.toLowerCase().endsWith('.torrent')) await send('torrent', { name: file.name }, await file.arrayBuffer());
    else toast(file.name + ' is not a torrent file.');
  }
}
function addMagnets(textValue) {
  const links = textValue.split(/\s+/).filter((part) => /^magnet:/i.test(part));
  if (links.length) send('magnet', {}, links.join('\n'));
  return links.length > 0;
}

// One bar for everything. It guesses whether the words are a search or a question, says so on its button, and lists the other choice below.
let omniChoice = 'search', omniPicked = false;
const OMNI = {
  search: { button: 'Search', label: (words) => `Search for \u201c${words}\u201d`, icon: '<circle cx="11" cy="11" r="6.5"/><path d="m16 16 4.5 4.5"/>', run: (words) => { remember(words); discover.search(words); } },
  ask: { button: 'Ask', label: (words) => `Ask \u201c${words}\u201d`, icon: '<path d="M12 4l1.7 4.8 4.8 1.7-4.8 1.7L12 17l-1.7-4.8-4.8-1.7 4.8-1.7z"/><path d="M18.5 16v4M16.5 18h4"/>',
    run: (words) => { if (assistant.isConnected()) $('omni-input').value = ''; assistant.ask(words); } },
};
// The last searches, newest first, offered again while the bar is empty.
const RECENT = 'bytehole.recent';
let recentAt = -1;
function recent() {
  try {
    const kept = JSON.parse(localStorage.getItem(RECENT));
    return Array.isArray(kept) ? kept : demo ? ['nexus vst3 os:windows', 'linux mint size:<4gb', 'blender 4.2'] : [];
  } catch {
    return [];
  }
}
function keepRecent(list) {
  try { localStorage.setItem(RECENT, JSON.stringify(list.slice(0, 8))); } catch { /* Private windows keep nothing. */ }
}
function remember(words) {
  keepRecent([words, ...recent().filter((w) => w.toLowerCase() !== words.toLowerCase())]);
}
function drawRecent(picks) {
  const list = recent();
  picks.hidden = !list.length || document.activeElement !== $('omni-input');
  if (picks.hidden) return;
  recentAt = Math.min(recentAt, list.length - 1);
  picks.replaceChildren(make('small', 'faint omni-head', 'Recent searches'), ...list.map((words, i) => {
    const row = make('button', i === recentAt ? 'on' : '');
    row.type = 'button';
    row.innerHTML = '<svg viewBox="0 0 24 24" aria-hidden="true"><circle cx="12" cy="12" r="8"/><path d="M12 8v4.5l3 1.5"/></svg>';
    const drop = make('i', 'omni-drop', '\u00d7');
    drop.title = 'Forget this search';
    drop.addEventListener('click', (e) => { e.stopPropagation(); keepRecent(recent().filter((w) => w !== words)); drawRecent(picks); });
    row.append(make('span', '', words), drop);
    row.addEventListener('mousedown', (e) => e.preventDefault());
    row.addEventListener('click', () => { $('omni-input').value = words; omniChoice = 'search'; omniPicked = true; runOmni(); });
    return row;
  }));
}
function drawOmni() {
  const words = $('omni-input').value.trim(), picks = $('omni-picks'), magnet = /^magnet:/i.test(words);
  if (!omniPicked) omniChoice = isQuestion(words) || discover.isOpen('answers') && assistant.isConnected() ? 'ask' : 'search';
  text($('omni-go'), magnet ? 'Add' : OMNI[omniChoice].button);
  $('omni-clear').hidden = !$('omni-input').value;
  if (!words) return drawRecent(picks);
  recentAt = -1;
  picks.hidden = magnet;
  if (picks.hidden) return;
  picks.replaceChildren(...[omniChoice, omniChoice === 'ask' ? 'search' : 'ask'].map((key, i) => {
    const row = make('button', i ? '' : 'on');
    row.type = 'button';
    row.innerHTML = `<svg viewBox="0 0 24 24" aria-hidden="true">${OMNI[key].icon}</svg>`;
    row.append(make('span', '', OMNI[key].label(words)), make('kbd', 'faint', i ? '\u2193' : 'Enter'));
    row.addEventListener('mousedown', (e) => e.preventDefault());
    row.addEventListener('click', () => { omniChoice = key; omniPicked = true; runOmni(); });
    return row;
  }));
}
function runOmni() {
  let words = $('omni-input').value.trim();
  if (!words && recentAt >= 0 && recent()[recentAt]) {
    words = $('omni-input').value = recent()[recentAt];
    omniChoice = 'search';
  }
  recentAt = -1;
  if (!words) return discover.open(discover.isOpen('answers') ? 'answers' : 'results');
  if (addMagnets(words)) { $('omni-input').value = ''; $('omni-input').blur(); }
  else OMNI[omniChoice].run(words);
  omniPicked = false;
  drawOmni();
  $('omni-picks').hidden = true;
}
$('omni').addEventListener('submit', (e) => { e.preventDefault(); runOmni(); });
$('omni-input').addEventListener('input', () => { omniPicked = false; drawOmni(); });
$('omni-clear').addEventListener('click', () => { $('omni-input').value = ''; omniPicked = false; $('omni-input').focus(); drawOmni(); });
$('omni-filter').addEventListener('click', () => discover.openFilters());
$('omni-input').addEventListener('keydown', (e) => {
  if (e.key !== 'ArrowDown' && e.key !== 'ArrowUp' || $('omni-picks').hidden) return;
  e.preventDefault();
  if (!$('omni-input').value.trim()) {
    const count = recent().length;
    recentAt = e.key === 'ArrowDown' ? (recentAt + 1) % count : (recentAt <= 0 ? count : recentAt) - 1;
    return drawRecent($('omni-picks'));
  }
  omniChoice = omniChoice === 'ask' ? 'search' : 'ask';
  omniPicked = true;
  drawOmni();
});
$('omni-input').addEventListener('blur', () => { $('omni-picks').hidden = true; });
$('omni-input').addEventListener('focus', () => { if (discover.hasResults() && !discover.isOpen('answers')) discover.open('results'); drawOmni(); });
$('file').addEventListener('change', (e) => { addFiles(e.target.files); e.target.value = ''; });
document.addEventListener('paste', (e) => {
  if (e.target.matches?.('input')) return;
  if (!addMagnets(e.clipboardData.getData('text'))) toast('Copy a magnet link first, then paste it here. To search, use the box at the top.');
});
let dragDepth = 0;
addEventListener('dragenter', (e) => { e.preventDefault(); if (++dragDepth === 1 && !downloads.dragging()) document.body.classList.add('dropping'); });
addEventListener('dragleave', () => { if (--dragDepth <= 0) { dragDepth = 0; document.body.classList.remove('dropping'); } });
addEventListener('dragover', (e) => e.preventDefault());
addEventListener('drop', (e) => {
  e.preventDefault();
  dragDepth = 0;
  if (downloads.dragging()) return;
  document.body.classList.remove('dropping');
  if (e.dataTransfer.files.length) addFiles(e.dataTransfer.files);
  else addMagnets(e.dataTransfer.getData('text'));
});

// ---- Dock, panels and keys ----

$('space').addEventListener('pointerdown', (e) => { if (strip.current() === 'mini' && e.button === 0) shell('drag'); });

/** The menu on a right-click, for a planet or a row in the list. */
function openMenu(id, x, y) {
  const t = state.torrents.find((item) => item.id === id), menu = $('menu');
  if (!t) return;
  const items = t.phase === 'review' ? [['Choose files', () => review.open(id)]] : [
    [isStopped(t) ? 'Resume' : 'Pause', () => send(isStopped(t) ? 'resume' : 'pause', { id })],
    t.plays && [t.ready >= PLAY_FROM ? 'Play' : 'Watch while downloading', () => play(t)],
    t.progress < 1 && ['Go first', () => send('move', { id, place: 0 })],
    ['Open folder', () => send('open', { id })],
    t.progress < 1 && ['Find more peers', () => send('hunt', { id })],
    t.mergeable && t.phase === 'downloading' && ['Find matching torrents', () => send('find-matching', { id })],
    ['Ask about this', () => assistant.ask('How is this download doing, and can it go faster?', id)],
    ['Details', () => select(id)],
  ];
  items.push(['Remove…', () => { select(id); $('d-confirm').hidden = false; $('d-actions').hidden = true; }, 'danger']);
  menu.replaceChildren(...items.filter(Boolean).map(([label, run, style]) => action(label, run, style)));
  menu.hidden = false;
  menu.style.left = Math.min(x, innerWidth - menu.offsetWidth - 8) + 'px';
  menu.style.top = Math.min(y, innerHeight - menu.offsetHeight - 8) + 'px';
}

const ACTIONS = {
  add: () => $('file').click(),
  feeds: () => discover.toggle('feeds'),
  mini: () => strip.become('mini'),
  minimise: () => strip.dock(),
  orbit: () => chooseView('orbit'),
  list: () => chooseView('list'),
  overdrive: () => send('overdrive'),
  settings: openSettings,
};
$('dock').addEventListener('click', (e) => ACTIONS[e.target.closest('button')?.dataset.act]?.());
$('dock').addEventListener('pointerover', (e) => {
  const button = e.target.closest('button');
  if (!button) return;
  const box = button.getBoundingClientRect(), tip = $('tip');
  tip.textContent = button.dataset.tip;
  tip.style.left = Math.min(innerWidth - tip.offsetWidth / 2 - 8, Math.max(tip.offsetWidth / 2 + 8, box.left + box.width / 2)) + 'px';
  tip.style.top = box.top - 10 + 'px';
  tip.style.opacity = 1;
});
$('dock').addEventListener('pointerout', () => { $('tip').style.opacity = 0; });
$('link').addEventListener('click', () => { updater.closeCard(); $('link-card').hidden = !$('link-card').hidden; });
$('update-chip').addEventListener('click', () => { $('link-card').hidden = true; });
scene.onPick((id) => { if (strip.current() === 'full') id === selectedId ? select(null) : id ? pick(id) : select(null); });
document.addEventListener('click', (e) => {
  const close = e.target.closest('[data-close]');
  if (close) {
    const panel = close.closest('aside, section');
    if (panel.id === 'review') review.later();
    if (panel.id === 'detail') select(null);
    else panel.hidden = true;
    layout();
  }
  if (e.target.classList.contains('veil') && e.target.id === 'settings') e.target.hidden = true;
  $('menu').hidden = true;
  if (!e.target.closest('#discover, #lightbox, #omni, #menu, [data-act=feeds]') && e.target.isConnected) discover.close();
  if (!e.target.closest('#link-card, #link')) $('link-card').hidden = true;
  if (!e.target.closest('#update-card, #update-chip')) updater.closeCard();
});
addEventListener('keydown', (e) => {
  const typing = e.target.matches?.('input, select') && e.target.offsetParent !== null;   // a field in a closed panel does not count
  const current = state && state.torrents.find((t) => t.id === selectedId);
  if (e.key === 'Escape') {
    if (strip.current() !== 'full') strip.become('full');
    else if (!$('menu').hidden) $('menu').hidden = true;
    else if (!$('lightbox').hidden) discover.closeLightbox();
    else if (!$('picker').hidden) $('picker').hidden = true;
    else if (!$('review').hidden) review.later();
    else if (!$('discover').hidden) { discover.close(); $('omni-input').blur(); }
    else if (!$('settings').hidden) $('settings').hidden = true;
    else if (!$('link-card').hidden) $('link-card').hidden = true;
    else if (updater.isCardOpen()) updater.closeCard();
    else if (selectedId) select(null);
  } else if (e.ctrlKey && e.key.toLowerCase() === 'o') { e.preventDefault(); ACTIONS.add(); }
  else if (typing || !$('wizard').hidden || !$('review').hidden || !$('picker').hidden || !$('lightbox').hidden) return;
  else if (e.key === 'Tab') { e.preventDefault(); chooseView(view === 'list' ? 'orbit' : 'list'); }
  else if (e.key === '/' || e.ctrlKey && e.key.toLowerCase() === 'f') { e.preventDefault(); $('omni-input').focus(); }
  else if (e.key === ' ' && current) { e.preventDefault(); send(current.phase === 'paused' || current.phase === 'done' ? 'resume' : 'pause', { id: current.id }); }
  else if (e.key === 'Delete' && current) { $('d-confirm').hidden = false; $('d-actions').hidden = true; }
  else if ((e.key === 'ArrowDown' || e.key === 'ArrowUp') && $('discover').hidden && state?.torrents.length) {
    const i = state.torrents.findIndex((t) => t.id === selectedId), n = state.torrents.length;
    select(state.torrents[(i + (e.key === 'ArrowDown' ? 1 : n - 1) + (i < 0 && e.key === 'ArrowUp' ? 1 : 0)) % n].id);
  }
});
addEventListener('contextmenu', (e) => {
  if (e.target.matches?.('input')) return;
  e.preventDefault();
  $('menu').hidden = true;
  if (strip.current() !== 'full') return;
  const id = e.target.id === 'space' ? scene.at(e.offsetX, e.offsetY) : e.target.closest?.('.item')?.dataset.id;
  if (id) openMenu(id, e.clientX, e.clientY);
});

refresh();
setInterval(refresh, demo ? 1000 : 500);
shell('status').then((status) => {
  if (!status) return;
  shellStatus = status;
  if (status.hidden) scene.pause(true);   // started with Windows, straight into the tray
});
