// Everything around the scene: the speed readout, dock, panels, settings and first-run setup.
import { createScene } from './scene.js';
import { demoState } from './demo.js';

const $ = (id) => document.getElementById(id);
const params = new URLSearchParams(location.search);
const demo = params.has('demo') ? Object.fromEntries(params) : null;
const scene = createScene($('space'), $('labels'));
window.bytehole = { scene };

let state = null, selectedId = null, settingsTab = 'easy', lastArrivals = 0, wizardStep = -1, started = performance.now();
let shellStatus = { default: false, startup: false }, trayTip = '', traySynced = false, warnedLink = '';

// ---- Talking to the download service and to the window it runs in ----

async function send(op, query = {}, body) {
  if (demo) return;
  const url = '/api/' + op + '?' + new URLSearchParams(query);
  await fetch(url, { method: 'POST', headers: { 'X-ByteHole': '1' }, body }).catch(() => {});
  refresh();
}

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

function rate(bytesPerSecond) {
  const v = Math.max(0, bytesPerSecond);
  if (v >= 1e9) return [(v / 1e9).toFixed(2), 'GB/s'];
  if (v >= 1e6) return [(v / 1e6).toFixed(v >= 1e8 ? 0 : 1), 'MB/s'];
  if (v >= 1e3) return [(v / 1e3).toFixed(0), 'KB/s'];
  return ['0', 'KB/s'];
}
const rateText = (v) => rate(v).join(' ');
function size(bytes) {
  if (bytes >= 1e12) return (bytes / 1e12).toFixed(2) + ' TB';
  if (bytes >= 1e9) return (bytes / 1e9).toFixed(bytes >= 1e10 ? 1 : 2) + ' GB';
  if (bytes >= 1e6) return (bytes / 1e6).toFixed(0) + ' MB';
  return Math.max(0, bytes / 1e3).toFixed(0) + ' KB';
}
function duration(seconds) {
  if (!(seconds >= 0) || seconds > 8640000) return '';
  if (seconds < 60) return Math.ceil(seconds) + 's';
  if (seconds < 3600) return Math.round(seconds / 60) + 'm';
  if (seconds < 86400) return Math.floor(seconds / 3600) + 'h ' + Math.round(seconds % 3600 / 60) + 'm';
  return Math.floor(seconds / 86400) + 'd ' + Math.round(seconds % 86400 / 3600) + 'h';
}
const percent = (t) => (t.progress >= 1 ? '100' : (Math.floor(t.progress * 1000) / 10).toFixed(1)) + '%';
const speedOf = (t) => (t.true > 0 ? t.true : t.live);

function labelFor(t) {
  const stat = t.phase === 'downloading' ? [percent(t), rateText(speedOf(t)), duration(t.eta > 0 ? t.eta : t.etaLive)].filter(Boolean).join('  ·  ')
    : t.phase === 'seeding' ? 'Seeding  ·  ' + rateText(t.up)
    : t.phase === 'checking' ? 'Checking  ·  ' + percent(t)
    : t.phaseLabel + (t.phase === 'paused' ? '  ·  ' + percent(t) : '');
  return [t.name, stat];
}

function text(el, value) {
  if (el.textContent !== value) el.textContent = value;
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
  scene.setQuality(state.settings.quality);
  state.notices.forEach(toast);
  if (state.arrivals !== lastArrivals) { lastArrivals = state.arrivals; scene.wave(); }
  if (selectedId && !torrents.some((t) => t.id === selectedId)) select(null);

  const downloading = torrents.some((t) => t.phase === 'downloading' || t.phase === 'metadata');
  document.body.classList.toggle('empty', torrents.length === 0);
  const shown = downloading && s.true > 0 ? s.true : s.live;
  const [value, unit] = rate(shown);
  text($('speed-value'), value);
  text($('speed-unit'), unit);
  text($('speed-caption'), !downloading ? (torrents.length ? 'IDLE' : '') : s.true > 0 ? 'TRUE SPEED' : 'LIVE SPEED');
  $('speed-detail').innerHTML = `live <b>${rateText(s.live)}</b>  ·  up <b>${rateText(s.up)}</b>  ·  <b>${s.connected}</b> peers  ·  <b>${s.dht}</b> DHT nodes`;
  spark(s.history);

  const link = state.link;
  $('link').dataset.level = link.level;
  text($('link-label'), link.label);
  text($('link-title'), link.label);
  text($('link-adapter'), [link.adapter, link.radio, link.signal ? 'signal ' + link.signal + '%' : ''].filter(Boolean).join('  ·  '));
  const tips = $('link-tips');
  if (tips.dataset.key !== link.tips.join('|')) {
    tips.dataset.key = link.tips.join('|');
    tips.replaceChildren(...link.tips.map((tip) => Object.assign(document.createElement('li'), { textContent: tip })));
  }
  // Say it once when the connection is holding downloads back; the chip keeps the details.
  if (link.level !== 'good' && link.kind !== warnedLink && !demo) { warnedLink = link.kind; toast(link.tips[0]); }
  const line = state.line;
  text($('line-result'), line.state === 'running' ? 'Measuring your line…' : line.mbps > 0 ? `Your line: ${Math.round(line.mbps)} Mbps (${(line.mbps / 8).toFixed(0)} MB/s)` : 'Line speed not measured yet');
  $('line-test').disabled = line.state === 'running';
  text($('port-status'), s.reachable ? `Port ${s.port} is open: peers can connect to you.` : s.portMapped ? `Port ${s.port} is mapped on your router. Waiting for the first incoming peer.` : `Port ${s.port}: no incoming peers yet. Overdrive opens the Windows firewall.`);

  const od = document.querySelector('[data-act=overdrive]');
  od.classList.toggle('on', state.overdrive.on);
  od.classList.toggle('busy', state.overdrive.busy);
  od.dataset.tip = state.overdrive.on ? 'Overdrive is on. Click to restore Windows.' : 'Overdrive: tune Windows for speed';

  // The tray icon's tooltip carries the speed while the window is hidden.
  const busy = torrents.filter((t) => t.phase === 'downloading').length;
  const tip = busy ? `ByteHole  ·  ${rateText(shown)}  ·  ${busy} downloading` : 'ByteHole';
  if (tip !== trayTip) shell('tip:' + (trayTip = tip));
  if (!traySynced) { traySynced = true; shell(state.settings.closeToTray === 'true' ? 'tray-on' : 'tray-off'); }

  renderList();
  renderDetail();
  if (!$('settings').hidden) renderSettings(false);
  if (wizardStep < 0 && state.settings.setupDone !== 'true') openWizard();
}

function spark(history) {
  const canvas = $('spark'), g = canvas.getContext('2d'), w = canvas.width, h = canvas.height;
  const samples = history.slice(-90), top = Math.max(1, ...samples);
  g.clearRect(0, 0, w, h);
  if (samples.length < 2) return;
  g.beginPath();
  samples.forEach((v, i) => g[i ? 'lineTo' : 'moveTo'](i / (samples.length - 1) * w, h - 3 - v / top * (h - 8)));
  const stroke = g.createLinearGradient(0, 0, w, 0);
  stroke.addColorStop(0, 'rgba(166,120,255,0)');
  stroke.addColorStop(1, '#ffb4ec');
  g.strokeStyle = stroke;
  g.lineWidth = 2.5;
  g.lineJoin = 'round';
  g.stroke();
}

function renderList() {
  const rows = $('list-rows'), key = state.torrents.map((t) => t.id).join();
  if (rows.dataset.key !== key) {
    rows.dataset.key = key;
    rows.replaceChildren(...state.torrents.map((t) => {
      const row = document.createElement('button');
      row.className = 'item';
      row.dataset.id = t.id;
      row.innerHTML = '<b></b><div class="bar"><i></i></div><small><span></span><span></span></small>';
      row.addEventListener('click', () => select(t.id));
      return row;
    }));
  }
  state.torrents.forEach((t, i) => {
    const row = rows.children[i];
    row.classList.toggle('picked', t.id === selectedId);
    text(row.querySelector('b'), t.name);
    row.querySelector('i').style.width = t.progress * 100 + '%';
    const [left, right] = row.querySelectorAll('span');
    text(left, t.phase === 'downloading' ? percent(t) + ' of ' + size(t.size) : t.phaseLabel + '  ·  ' + size(t.size));
    text(right, t.phase === 'downloading' ? rateText(speedOf(t)) : t.phase === 'seeding' ? '↑ ' + rateText(t.up) : '');
  });
}

function select(id) {
  selectedId = id;
  scene.select(id);
  $('detail').hidden = !id;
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
    ['Uploading', rateText(t.up)], ['Wasted data', size(t.wasted)],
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
  text($('d-toggle'), t.phase === 'paused' || t.phase === 'done' || t.phase === 'failed' ? 'Resume' : 'Pause');

  const files = $('d-files'), key = t.id + ':' + t.files.length;
  $('d-files-title').hidden = !t.files.length;
  if (files.dataset.key !== key) {
    files.dataset.key = key;
    files.replaceChildren(...t.files.map((f) => {
      const row = document.createElement('label');
      row.className = 'file';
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

$('detail').addEventListener('click', (e) => {
  const op = e.target.dataset.op, t = state && state.torrents.find((x) => x.id === selectedId);
  if (!op || !t) return;
  const confirming = op === 'remove';
  if (op === 'toggle') send(e.target.textContent === 'Resume' ? 'resume' : 'pause', { id: t.id });
  else if (op === 'remove-keep' || op === 'remove-all') { send('remove', { id: t.id, files: op === 'remove-all' ? 1 : 0 }); select(null); return; }
  else if (!op.startsWith('remove')) send(op, { id: t.id });
  $('d-confirm').hidden = !confirming;
  $('d-actions').hidden = confirming;
});

// ---- Settings ----

const EASY = [
  ['folder'],
  ['seedAfter', 'Keep sharing when a download finishes', 'Uploading is what makes other peers send to you faster.'],
  ['keepAwake', 'Keep the PC awake while downloading'],
  ['closeToTray', 'Keep running when I close the window', 'ByteHole stays in the hidden icons by the clock. Right-click it there to quit.'],
  ['startup'],
  ['default'],
  ['overdrive'],
  ['quality', 'Graphics', '', { auto: 'Automatic', high: 'Full detail', low: 'Light' }],
  ['wizard'],
];
const ADVANCED = [
  ['maxConnections', 'Connections at once', 'More peers means more sources. Weak routers may want 300 to 500.', 'number'],
  ['downLimitKb', 'Download limit, KB/s', '0 means no limit.', 'number'],
  ['upLimitKb', 'Upload limit, KB/s', '0 lets ByteHole manage it.', 'number'],
  ['guardUplink', 'Protect downloads from my own uploads', 'Trims uploads when they start to delay incoming data.'],
  ['seedRatioPercent', 'Stop sharing at this ratio, percent', '100 means you gave back as much as you took. 0 never stops.', 'number'],
  ['listenPort', 'Port for incoming peers', 'Forward this port in your router if automatic mapping fails.', 'number'],
  ['portMapping', 'Ask the router to open the port', 'UPnP and NAT-PMP.'],
  ['encryption', 'Encryption', 'Requiring it hides torrents from your provider but loses peers that cannot encrypt.', { allow: 'Allow both', require: 'Require', off: 'Off' }],
  ['utp', 'uTP connections', 'TCP is faster. Automatic adds uTP only when peers are scarce.', { auto: 'Automatic', on: 'Always', off: 'Never' }],
  ['dht', 'DHT', 'Finds peers without a tracker.'],
  ['lsd', 'Local peer discovery', 'Finds peers on your own network.'],
  ['extraTrackers', 'Add public trackers to public torrents'],
  ['sequential', 'Download in order', 'Lets you start watching early. Slightly slower overall.'],
  ['preallocate', 'Reserve disk space up front', 'Keeps files in one piece on hard drives. New downloads only.'],
  ['antivirusSkip', 'Overdrive: no antivirus scan while writing', 'Faster on quick lines. Windows still scans a file when you open it. Applies the next time Overdrive is turned on.'],
];

function field(title, hint) {
  const row = document.createElement('div');
  row.className = 'field';
  row.innerHTML = '<div><b></b><p></p></div>';
  row.querySelector('b').textContent = title;
  row.querySelector('p').textContent = hint || '';
  return row;
}
function toggle(on, change) {
  const button = document.createElement('button');
  button.className = 'switch' + (on ? ' on' : '');
  button.addEventListener('click', () => change(!button.classList.contains('on'), button));
  return button;
}
function action(label, run) {
  const button = document.createElement('button');
  button.textContent = label;
  button.addEventListener('click', run);
  return button;
}
function set(key, value) {
  state.settings[key] = String(value);
  send('set', { key, value });
  if (key === 'closeToTray') shell(value === true || value === 'true' ? 'tray-on' : 'tray-off');
}

function settingRow([key, title, hint, kind]) {
  const s = state.settings;
  let row;
  if (key === 'folder') {
    row = field('Save downloads to', s.downloadDir);
    row.querySelector('p').className = 'path';
    row.append(action('Change', () => send('folder')));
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
  } else if (key === 'wizard') {
    row = field('Setup', 'Walk through the first-run choices again.');
    row.append(action('Run setup', () => { $('settings').hidden = true; openWizard(); }));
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

/** Rebuilds the page when asked to; between polls it only refreshes what can change behind the user's back. */
function renderSettings(rebuild) {
  const body = $('settings-body');
  const key = settingsTab + state.settings.downloadDir + state.overdrive.on + shellStatus.default + shellStatus.startup;
  if (!rebuild && body.dataset.key === key) return;
  body.dataset.key = key;
  body.replaceChildren(...(settingsTab === 'easy' ? EASY : ADVANCED).map(settingRow).filter(Boolean));
  document.querySelectorAll('.tabs button').forEach((b) => b.classList.toggle('on', b.dataset.tab === settingsTab));
}

async function openSettings() {
  $('settings').hidden = false;
  renderSettings(true);
  shellStatus = await shell('status') || shellStatus;
  renderSettings(true);
}
document.querySelector('.tabs').addEventListener('click', (e) => {
  if (e.target.dataset.tab) { settingsTab = e.target.dataset.tab; renderSettings(true); }
});

// ---- First-run setup ----

const wizard = { default: true, startup: true, tray: true, overdrive: false };
const STEPS = [
  () => ['<div class="orb"></div>', '<h1>Welcome to ByteHole</h1>', '<p class="lead">Every download is a star or a planet. The hole eats it at the fastest speed your line and the swarm allow. Four quick choices and you are in.</p>'],
  () => ['<h1>Where should downloads land?</h1>', '<p class="lead">Pick a drive with room to spare. An SSD keeps up with fast lines.</p>',
    choice('Download folder', state.settings.downloadDir, action('Change', () => send('folder')), 'path')],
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
function openMagnet() {
  $('magnet').hidden = false;
  const input = $('magnet-input');
  input.value = '';
  input.focus();
}
$('magnet').addEventListener('submit', (e) => {
  e.preventDefault();
  if (addMagnets($('magnet-input').value)) $('magnet').hidden = true;
  else toast('That is not a magnet link.');
});
$('file').addEventListener('change', (e) => { addFiles(e.target.files); e.target.value = ''; });
document.addEventListener('paste', (e) => {
  if (e.target.matches?.('input')) return;
  if (!addMagnets(e.clipboardData.getData('text'))) toast('Copy a magnet link first, then paste it here.');
});
let dragDepth = 0;
addEventListener('dragenter', (e) => { e.preventDefault(); if (++dragDepth === 1) document.body.classList.add('dropping'); });
addEventListener('dragleave', () => { if (--dragDepth <= 0) { dragDepth = 0; document.body.classList.remove('dropping'); } });
addEventListener('dragover', (e) => e.preventDefault());
addEventListener('drop', (e) => {
  e.preventDefault();
  dragDepth = 0;
  document.body.classList.remove('dropping');
  if (e.dataTransfer.files.length) addFiles(e.dataTransfer.files);
  else addMagnets(e.dataTransfer.getData('text'));
});

// ---- Dock, panels and keys ----

const ACTIONS = {
  add: () => $('file').click(),
  magnet: openMagnet,
  list: () => { $('list').hidden = !$('list').hidden; },
  overdrive: () => send('overdrive'),
  settings: openSettings,
};
$('dock').addEventListener('click', (e) => ACTIONS[e.target.closest('button')?.dataset.act]?.());
$('dock').addEventListener('pointerover', (e) => {
  const button = e.target.closest('button');
  if (!button) return;
  const box = button.getBoundingClientRect(), tip = $('tip');
  tip.textContent = button.dataset.tip;
  tip.style.left = box.left + box.width / 2 + 'px';
  tip.style.top = box.top - 10 + 'px';
  tip.style.opacity = 1;
});
$('dock').addEventListener('pointerout', () => { $('tip').style.opacity = 0; });
$('link').addEventListener('click', () => { $('link-card').hidden = !$('link-card').hidden; });
$('line-test').addEventListener('click', () => send('linetest'));
scene.onPick((id) => select(id === selectedId ? null : id));
document.addEventListener('click', (e) => {
  const close = e.target.closest('[data-close]');
  if (close) {
    const panel = close.closest('aside, section');
    if (panel.id === 'detail') select(null);
    else panel.hidden = true;
  }
  if (e.target.classList.contains('veil') && e.target.id === 'settings') e.target.hidden = true;
  if (!e.target.closest('#magnet, [data-act=magnet]')) $('magnet').hidden = true;
  if (!e.target.closest('#link-card, #link')) $('link-card').hidden = true;
});
addEventListener('keydown', (e) => {
  const typing = e.target.matches?.('input, select');
  const current = state && state.torrents.find((t) => t.id === selectedId);
  if (e.key === 'Escape') {
    if (!$('magnet').hidden) $('magnet').hidden = true;
    else if (!$('settings').hidden) $('settings').hidden = true;
    else if (!$('link-card').hidden) $('link-card').hidden = true;
    else if (selectedId) select(null);
    else $('list').hidden = true;
  } else if (e.ctrlKey && e.key.toLowerCase() === 'o') { e.preventDefault(); ACTIONS.add(); }
  else if (typing || !$('wizard').hidden) return;
  else if (e.key === ' ' && current) { e.preventDefault(); send(current.phase === 'paused' || current.phase === 'done' ? 'resume' : 'pause', { id: current.id }); }
  else if (e.key === 'Delete' && current) { $('d-confirm').hidden = false; $('d-actions').hidden = true; }
  else if ((e.key === 'ArrowDown' || e.key === 'ArrowUp') && state?.torrents.length) {
    const i = state.torrents.findIndex((t) => t.id === selectedId), n = state.torrents.length;
    select(state.torrents[(i + (e.key === 'ArrowDown' ? 1 : n - 1) + (i < 0 && e.key === 'ArrowUp' ? 1 : 0)) % n].id);
  }
});
addEventListener('contextmenu', (e) => { if (!e.target.matches?.('input')) e.preventDefault(); });

refresh();
setInterval(refresh, demo ? 1000 : 500);
shell('status').then((status) => {
  if (!status) return;
  shellStatus = status;
  if (status.hidden) scene.pause(true);   // started with Windows, straight into the tray
});
