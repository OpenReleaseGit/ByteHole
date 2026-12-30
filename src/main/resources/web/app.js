// Everything around the scene: the speed readout, dock, panels, settings and first-run setup.
import { createScene } from './scene.js';
import { demoState } from './demo.js';
import { $, action, duration, make, rate, rateText, size, text, toggle } from './util.js';
import { createDiscover } from './discover.js';
import { createProviders } from './providers.js';
import { createReview } from './review.js';
import { clockText, createDownloads, isStopped, percentText as percent, secondsLeft, speedOf } from './downloads.js';
import { createPicker } from './picker.js';
import { createStrip } from './strip.js';
import { createAssistant, isQuestion } from './assistant.js';
import { createUpdater } from './update.js';
import qrcode from './vendor/qrcode.js';
import { LANGUAGE_CHOICES, setLanguage, t as tr, tf } from './i18n.js';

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
const picker = createPicker({ send, demo });
const chooseFolder = () => picker.open(state.settings.chosenDir, true, (path) => send('folder', { path }));
const chooseWatched = () => picker.open(state.settings.watchDir || state.settings.chosenDir, false, (path) => send('folder', { path, for: 'watch' }));

const downloads = createDownloads({
  send,
  pick,
  open: (id) => pick(id, innerWidth >= 1000),   // beside the list there is only room for the details in a wide window
  close: () => select(null),
  details: () => showDetail(true),
});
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
    const language = next.settings?.language || 'en';
    if (!state || state.settings?.language !== language) applyChrome(language);
    state = next;
    render();
  } catch {
    // The service is closing or busy; the next poll tries again.
  }
}

// ---- Words and numbers ----


function labelFor(t) {
  const stat = t.phase === 'downloading' ? [percent(t), rateText(speedOf(t)), duration(t.eta > 0 ? t.eta : t.etaLive)].filter(Boolean).join('  ·  ')
    : t.phase === 'seeding' ? tr('Seeding  ·  ') + rateText(t.up)
    : t.phase === 'checking' ? tr('Checking  ·  ') + percent(t)
    : t.phaseLabel + (t.phase === 'paused' ? '  ·  ' + percent(t) : '');
  return [t.name, stat];
}

function chromeNotice(message) {
  if (message == null || message === '') return message;
  const exact = tr(message);
  if (exact !== message) return exact;
  const rules = [
    [/^Everything is saved in (.+) from now on\.$/, (m) => tf('Everything is saved in {path} from now on.', { path: m[1] })],
    [/^That folder cannot be used: (.+)$/, (m) => tf('That folder cannot be used: {error}', { error: m[1] })],
    [/^Could not open (.+)$/, (m) => tf('Could not open {path}', { path: m[1] })],
    [/^(.+) is not a valid torrent file\.$/, (m) => tf('{name} is not a valid torrent file.', { name: m[1] })],
    [/^Could not add torrent: (.+)$/, (m) => tf('Could not add torrent: {error}', { error: m[1] })],
    [/^(.+) needs (.+), but that drive has (.+) free\.$/, (m) => tf('{name} needs {need}, but that drive has {free} free.', { name: m[1], need: m[2], free: m[3] })],
    [/^Cannot write (.+): it lies in too many parts on the drive\.$/, (m) => tf('Cannot write {name}: it lies in too many parts on the drive.', { name: m[1] })],
    [/^Repairing (.+)\. Nothing you downloaded is lost, and it carries on by itself\.$/, (m) => tf('Repairing {name}. Nothing you downloaded is lost, and it carries on by itself.', { name: m[1] })],
    [/^(.+) needs repair, which takes (.+) of free space\. (.+) has (.+)\.$/, (m) => tf('{name} needs repair, which takes {need} of free space. {drive} has {free}.', { name: m[1], need: m[2], drive: m[3], free: m[4] })],
    [/^Moving it takes (.+)\. (.+) has (.+)\.$/, (m) => tf('Moving it takes {need}. {drive} has {free}.', { need: m[1], drive: m[2], free: m[3] })],
    [/^(.+) is paused\. It is saved in (.+), and moving it to your ByteHole folder takes (.+)\.$/, (m) => tf('{name} is paused. It is saved in {path}, and moving it to your ByteHole folder takes {need}.', { name: m[1], path: m[2], need: m[3] })],
    [/^Moving (.+) to (.+)\. It carries on there by itself\.$/, (m) => tf('Moving {name} to {path}. It carries on there by itself.', { name: m[1], path: m[2] })],
    [/^The file could not be repaired: (.+)\. Press Resume to try again\.$/, (m) => tf('The file could not be repaired: {error}. Press Resume to try again.', { error: m[1] })],
    [/^(.+) has finished\.$/, (m) => tf('{name} has finished.', { name: m[1] })],
    [/^(.+) was paused because its drive is almost full\. Free some space, then resume it\.$/, (m) => tf('{name} was paused because its drive is almost full. Free some space, then resume it.', { name: m[1] })],
    [/^Cannot write (.+): (.+)$/, (m) => tf('Cannot write {name}: {error}', { name: m[1], error: m[2] })],
    [/^Something went wrong: (.+)$/, (m) => tf('Something went wrong: {error}', { error: m[1] })],
    [/^The signal is only (\d+)%\. Move closer to the router\.$/, (m) => tf('The signal is only {n}%. Move closer to the router.', { n: m[1] })],
    [/^The cable link runs at (\d+) Mbps, about (\d+) MB\/s at most\. A Cat 5e or better cable in a gigabit port gives ten times that\.$/, (m) => tf('The cable link runs at {mbps} Mbps, about {speed} MB/s at most. A Cat 5e or better cable in a gigabit port gives ten times that.', { mbps: m[1], speed: m[2] })],
    [/^You are using all of your internet line, measured at (.+)\.$/, (m) => tf('You are using all of your internet line, measured at {speed}.', { speed: m[1] })],
  ];
  for (const [pattern, render] of rules) {
    const match = message.match(pattern);
    if (match) return render(match);
  }
  return message;
}

function chromeLinkLabel(label) {
  return String(label || 'Connection').split(' · ').map((part) => (/^\d+(\.\d+)? (Mbps|Gbps|GHz)$/.test(part) ? part : tr(part))).join(' · ');
}

function toast(message) {
  const el = document.createElement('div');
  el.className = 'toast';
  el.textContent = chromeNotice(message);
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
  scene.setReadout(value, unit, !downloading ? (torrents.length ? tr('IDLE') : tr('READY')) : s.true > 0 ? tr('TRUE SPEED') : tr('LIVE SPEED'));
  const gentle = s.gentle ? tr('  ·  <b>gentle mode</b>') : '';
  $('speed-detail').innerHTML = `${tr('live')} <b>${rateText(s.live)}</b>  ·  ${tr('up')} <b>${rateText(s.up)}</b>  ·  <b>${s.connected}</b> ${tr('peers')}  ·  <b>${s.dht}</b> ${tr('DHT nodes')}${gentle}`;
  renderBanner();
  review.render(state);

  const link = state.link;
  const linkLabel = chromeLinkLabel(link.label);
  $('link').dataset.level = link.level;
  $('link').title = linkLabel;
  text($('link-label'), linkLabel);
  text($('link-title'), linkLabel);
  text($('link-adapter'), link.signal ? tf('{signal}% signal', { signal: link.signal }) : link.adapter);
  $('link-title').title = [link.adapter, link.radio].filter(Boolean).join('  ·  ');
  const tips = $('link-tips');
  if (tips.dataset.key !== link.tips.join('|')) {
    tips.dataset.key = link.tips.join('|');
    tips.replaceChildren(...link.tips.map((tip) => Object.assign(document.createElement('li'), { textContent: chromeNotice(tip) })));
  }
  // Say it once when the connection is holding downloads back; the chip keeps the details.
  if (link.level !== 'good' && link.kind !== warnedLink && !demo) { warnedLink = link.kind; toast(link.tips[0]); }
  renderChecks();

  const od = document.querySelector('[data-act=overdrive]');
  od.classList.toggle('on', state.overdrive.on);
  od.classList.toggle('busy', state.overdrive.busy);
  od.dataset.tip = state.overdrive.on ? tr('Overdrive is on. Click to restore Windows.') : tr('Overdrive: tune Windows for speed');

  // The tray icon's tooltip carries the speed while the window is hidden.
  const busy = torrents.filter((t) => t.phase === 'downloading').length;
  const tip = busy ? tf('ByteHole  ·  {speed}  ·  {n} downloading', { speed: rateText(shown), n: busy }) : tr('ByteHole');
  if (tip !== trayTip) shell('tip:' + (trayTip = tip));
  if (!traySynced) { traySynced = true; shell(state.settings.closeToTray === 'true' ? 'tray-on' : 'tray-off'); shell(state.settings.topDock === 'true' ? 'autodock-on' : 'autodock-off'); }

  if (!view) showView(state.settings.view);
  downloads.render(state, selectedId);
  strip.render(state);
  assistant.render(state);
  renderDetail();
  if (!$('settings').hidden) renderSettings(false);
  if (wizardStep < 0 && state.settings.setupDone !== 'true') openWizard();
}

/** The three connection tests: what each one looks at, its last result as [level, words], and how to run it. */
const CHECKS = [
  { kind: 'line', op: 'linetest', name: tr('Internet speed'), about: tr('How fast your plan delivers'), busy: tr('Measuring your internet speed…'),
    result: ({ line }) => line.mbps > 0 ? ['good', tf('{mbps} Mbps, up to {speed} MB/s', { mbps: Math.round(line.mbps), speed: (line.mbps / 8).toFixed(line.mbps < 80 ? 1 : 0) })]
      : line.state === 'failed' ? ['bad', tr('No answer. Try again in a minute.')] : null },
  { kind: 'wifi', op: 'wifitest', name: 'Wi-Fi', about: tr('How steady it is between this PC and your router'), busy: tr('Checking the link to your router…'),
    result: ({ wifi }) => wifi.text ? [{ good: 'good', fair: 'warn', poor: 'bad' }[wifi.state] || '', chromeNotice(wifi.text)] : null },
  { kind: 'port', op: 'portcheck', name: tr('Incoming peers'), about: tr('Whether other people can connect to you'), busy: tr('Asking a server to knock on your door…'),
    result: ({ portCheck, session: { reachable, port }, link }) => reachable || portCheck === 'open' ? ['good', tf('They can reach you on port {port}', { port })]
      : portCheck === 'closed' ? ['bad', tf('Port {port} is closed. ', { port }) + (link.vpn ? tr('Turn on port forwarding in your VPN app.') : tf('Turn on Overdrive, or forward port {port} in your router.', { port }))]
      : portCheck === 'failed' ? ['', tr('No answer. Try again in a minute.')] : null },
];

function renderChecks() {
  const box = $('checks'), shown = CHECKS.filter((c) => c.kind !== 'wifi' || state.link.kind === 'wifi');
  if (!box.children.length) {
    box.append(...CHECKS.map((c) => {
      const row = make('div', 'check', '', make('i', 'dot'), make('div', '', '', make('b', '', tr(c.name)), make('p', 'faint')), action(tr('Test'), () => send(c.op), 'ghost'));
      row.lastChild.setAttribute('aria-label', tr('Test ') + tr(c.name));
      return row;
    }));
  }
  CHECKS.forEach((c, i) => {
    const row = box.children[i], busy = state.testing === c.kind, [level, words] = c.result(state) || ['', c.about];
    row.hidden = !shown.includes(c);
    row.dataset.level = busy ? 'busy' : level || 'none';
    text(row.querySelector('b'), tr(c.name));
    text(row.querySelector('p'), busy ? tr(c.busy) : tr(words));
    text(row.lastChild, busy ? tr('Testing') : tr('Test'));
    row.lastChild.disabled = !!state.testing;
  });
  text($('checks-note'), state.testing === 'line' || state.testing === 'wifi' ? tr('Downloads are on hold. They continue in a few seconds.')
    : tr(state.link.kind === 'wifi'
      ? 'Safe while downloading. The speed and Wi-Fi tests hold downloads for a few seconds, then let them continue.'
      : 'Safe while downloading. The speed test holds downloads for a few seconds, then lets them continue.'));
}

/** The one line that needs attention now, if any. */
function renderBanner() {
  const banner = $('banner'), { action: ending, seconds } = state.ending;
  const kind = ending ? 'ending' : state.session.guarded ? 'guarded' : '';
  banner.hidden = !kind;
  if (kind) {
    text($('banner-text'), ending ? tf(ending === 'idle' ? (seconds < 0 ? 'Nothing to do for 30 minutes. ByteHole is closing.' : 'Nothing to do for 30 minutes. ByteHole closes in {n} s.')
      : ending === 'sleep' ? 'Downloads are done. The PC will sleep in {n} s.' : 'Downloads are done. The PC will shut down in {n} s.', { n: seconds }) : tr('Your VPN is off, so everything is paused.'));
    text($('banner-act'), ending ? tr('Stay on') : tr('Settings'));
  }
  banner.dataset.kind = kind;
}
$('banner-act').addEventListener('click', () => {
  if ($('banner').dataset.kind === 'ending') send('stay-on');
  else { settingsTab = 'security'; openSettings(); }
});

/** Tells the service that somebody is here, now and then, and at once when that stops a countdown. */
let lastHere = 0, pointerAt = '';
function here() {
  const now = performance.now(), closing = state?.ending?.action === 'idle';
  if (now - lastHere < (closing ? 1000 : 60000)) return;
  lastHere = now;
  send('here');
}
for (const kind of ['pointerdown', 'keydown', 'wheel', 'focus']) addEventListener(kind, here, { capture: true, passive: true });
addEventListener('pointermove', (e) => {
  // The page moving under a resting pointer sends this too.
  const at = e.screenX + ',' + e.screenY, moved = pointerAt && at !== pointerAt;
  pointerAt = at;
  if (moved) here();
}, { passive: true });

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
  if (view === 'orbit' && selectedId) $('detail').hidden = false;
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
function pick(id, panel = true) {
  if (state.torrents.find((t) => t.id === id)?.phase === 'review') review.open(id);
  else select(id, panel);
}

/** Shows the details of the selected download, which the list can also have open without them. */
function showDetail(shown) {
  $('detail').hidden = !shown;
  layout();
}

function select(id, panel = true) {
  selectedId = id;
  scene.select(id);
  showDetail(id && panel);
  $('d-confirm').hidden = true;
  $('d-actions').hidden = false;
  send('focus', { id: id || '' });
  if (state) render();
}

function renderDetail() {
  const t = state.torrents.find((x) => x.id === selectedId);
  if (!t) return;
  text($('d-phase'), tr(t.phaseLabel));
  text($('d-name'), t.name);
  $('d-name').title = t.name;
  const finished = t.progress >= 1, left = secondsLeft(t), running = t.phase === 'downloading';
  $('d-bar').style.width = t.progress * 100 + '%';
  text($('d-percent'), percent(t));
  text($('d-left'), running && left > 0 && duration(left) ? duration(left) + ' ' + tr('left') : '');
  text($('d-size'), !t.size ? '' : finished ? size(t.size) : tf('{done} of {size}', { done: size(t.done), size: size(t.size) }));
  text($('d-finish'), finished ? (t.finishedAt ? tr('Finished') + ' ' + clockText(t.finishedAt) : '') : running && left > 0 && duration(left) ? tr('done ') + clockText(Date.now() + left * 1000) : '');
  // What matters while it downloads means nothing once it is here, so each has its own figures.
  figures($('d-tiles'), [
    !finished && [tr('Download'), running ? rateText(speedOf(t)) : '—'],
    !finished && [tr('Live speed'), running ? rateText(t.live) : '—'],
    [tr('Upload'), t.up > 0 ? rateText(t.up) : '—'],
    finished && [tr('Uploaded'), size(t.uploaded)],
    finished && [tr('Time spent'), duration(t.active) || '—'],
  ].filter(Boolean));
  figures($('d-stats'), [
    [tr('Peers'), tf('{n} connected, {n2} sending', { n: t.connected, n2: t.offering })],
    [tr('Seeds'), tf('{n} here, {n2} known', { n: t.seeds, n2: t.swarmSeeds })],
    !finished && [tr('Uploaded'), size(t.uploaded)],
    t.done > 0 && [tr('Share ratio'), (t.uploaded / t.done).toFixed(2)],
    !finished && [tr('Time spent'), duration(t.active) || '—'],
    t.wasted > 0 && [tr('Wasted data'), size(t.wasted)],
    (t.helping || t.matching) && [tr('Matching torrents'), t.helping ? tf('{n} helping', { n: t.helping }) : tr('checking ') + t.matching],
    t.merged > 0 && [tr('Came from them'), size(t.merged)],
  ].filter(Boolean));
  const verdict = t.error ? { level: 'blocked', headline: tr('Stopped by an error'), detail: t.error } : t.verdict;
  $('d-verdict').hidden = !verdict;
  if (verdict) {
    $('d-verdict').dataset.level = verdict.level;
    text($('d-headline'), tr(verdict.headline));
    text($('d-why'), chromeNotice(verdict.detail));
  }
  const alerts = state.threats.filter((a) => a.torrent === t.id);
  $('d-alert').hidden = !alerts.length;
  if (alerts.length) {
    text($('d-alert').firstChild, alerts.map((a) => tf(a.gone ? 'Defender removed {file} ({threat}).' : 'Defender blocked {file} ({threat}).', { file: a.file.split(/[\\/]/).pop(), threat: a.threat })).join(' '));
  }
  $('d-warning').hidden = !t.warning;
  text($('d-warning'), chromeNotice(t.warning || ''));
  const playable = t.plays && t.ready >= PLAY_FROM, watching = t.watch || t.progress >= 1;
  $('d-play').hidden = !t.plays;
  $('d-play').disabled = watching && !playable;
  text($('d-play'), playable ? tr('Play') : watching ? tf('Ready to play soon ({n}%)', { n: Math.floor(Math.max(0, t.ready) * 100) }) : tr('Watch while downloading'));
  text($('d-place').firstChild, tr('Folder'));
  text($('d-where'), t.saveDir);
  $('d-old').hidden = !t.oldCopy;
  text($('d-old').firstChild, t.oldCopy ? tf('Moved and checked. The old copy in {path} is no longer needed by ByteHole. Keep it if another torrent app still uses it.', { path: t.oldCopy }) : '');
  $('d-relocate').hidden = !t.outside;
  drawSpeeds(t);
  text($('d-toggle'), t.phase === 'paused' || t.phase === 'done' || t.phase === 'failed' ? tr('Resume') : tr('Pause'));

  $('d-files').hidden = !t.files.length || view === 'list';   // the list shows them under the download itself
  text($('d-files').children[0], tr('Files'));
  text($('d-files').children[1], tf('{n} of {total} files', { n: t.files.filter((f) => f.wanted).length, total: t.files.length }));
}

/** Pairs of a name and a value, drawn again only where they changed. */
function figures(dl, pairs) {
  while (dl.children.length > pairs.length) dl.lastChild.remove();
  while (dl.children.length < pairs.length) dl.append(make('div', '', '', make('dt'), make('dd')));
  pairs.forEach(([name, value], i) => { text(dl.children[i].children[0], name); text(dl.children[i].children[1], value); });
}

/** Enough of the file, from its start, for a player to open it and stay ahead. */
const PLAY_FROM = 0.03;

function play(t) {
  if (t.ready >= PLAY_FROM) return send('play', { id: t.id });
  toast(tr('Downloading it in order now. Play it as soon as the start is here.'));
  return send('watch', { id: t.id, on: 1 });
}

/** The download's speed over its whole life, with its true average as a line across. */
function drawSpeeds(t) {
  const canvas = $('d-speeds'), points = t.speeds;
  $('d-speeds-box').hidden = points.length < 3 || !points.some((v) => v > 0);
  if ($('d-speeds-box').hidden) return;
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
  text($('d-speeds-text'), tf('Average {avg}  ·  best {best}  ·  over {time}', { avg: rateText(mean), best: rateText(Math.max(...points)), time: duration(points.length * t.speedStep) }));
}

$('detail').addEventListener('click', (e) => {
  const button = e.target.closest('[data-op]'), op = button?.dataset.op, t = state && state.torrents.find((x) => x.id === selectedId);
  if (!op || !t) return;
  if (op === 'files') return chooseView('list');
  if (op === 'more') {
    e.stopPropagation();   // a click anywhere else closes the menu
    const box = button.getBoundingClientRect();
    return $('menu').hidden ? openMenu(t.id, box.right - 200, box.bottom + 6, true) : void ($('menu').hidden = true);
  }
  const confirming = op === 'remove';
  if (op === 'toggle') send(isStopped(t) ? 'resume' : 'pause', { id: t.id });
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
  downloads: [tr('Downloads'), 'M12 4v11m-4.5-4 4.5 4.5 4.5-4.5M5 20h14', [
    ['folder'],
    ['reviewAdds', tr('Let me choose files first'), tr('Shows what is inside before anything downloads, and warns about fakes.')],
    ['autoSort', tr('Sort finished downloads into folders'), tr('Videos, Music, Documents and so on, by what is inside.')],
    ['seedAfter', tr('Keep sharing when a download finishes'), tr('Uploading is what makes other peers send to you faster.')],
    ['notifyDone', tr('Tell me when a download finishes')],
    ['whenDone', tr('When everything is done'), tr('Applies once, with a minute to change your mind.'), { nothing: tr('Do nothing'), sleep: tr('Sleep'), shutdown: tr('Shut down') }],
    ['#', tr('Add torrents by themselves')],
    ['watchDir'],
    ['clipboard', tr('Catch magnet links I copy'), tr('Copy one anywhere and ByteHole picks it up.')],
    ['#', tr('Queue and disk')],
    ['activeDownloads', tr('Downloads at once'), tr('The rest wait their turn. Drag them in the list to change the order. 0 runs everything.'), 'number'],
    ['seedRatioPercent', tr('Stop sharing at this ratio, percent'), tr('100 means you gave back as much as you took. 0 never stops.'), 'number'],
    ['sequential', tr('Download everything in order'), tr('Slightly slower overall. You can also turn this on for one download with its Watch button.')],
    ['preallocate', tr('Reserve disk space up front'), tr('Keeps files in one piece on hard drives. New downloads only.')],
  ]],
  speed: [tr('Speed'), 'M4.5 18a9 9 0 1 1 15 0M12 14l4-5', [
    ['overdrive'],
    ['antivirusSkip', tr('Overdrive: no antivirus scan while writing'), tr('Faster on quick lines. Windows still scans a file when you open it. Applies the next time Overdrive is turned on.')],
    ['guardUplink', tr('Protect downloads from my own uploads'), tr('Trims uploads when they start to delay incoming data.')],
    ['swarmMerge', tr('Merge swarms when a download is slow'), tr('Searches your sites for other torrents with exactly the same files and downloads from them too. Every piece is checked against your own torrent. Private torrents are left alone.')],
    ['#', tr('Slow down for other things')],
    ['gentle', tr('Slow down so the PC stays usable'), '', { off: tr('Never'), using: tr("While I'm using it"), hours: tr('At set hours') }],
    ['gentleFrom', tr('Slow down from'), '', 'time', (s) => s.gentle === 'hours'],
    ['gentleTo', tr('Full speed again at'), '', 'time', (s) => s.gentle === 'hours'],
    ['gentleDownKb', tr('Download speed while slowed, KB/s'), tr('0 means no limit.'), 'number', (s) => s.gentle !== 'off'],
    ['gentleUpKb', tr('Upload speed while slowed, KB/s'), tr('0 means no limit.'), 'number', (s) => s.gentle !== 'off'],
    ['#', tr('Limits')],
    ['downLimitKb', tr('Download limit, KB/s'), tr('0 means no limit.'), 'number'],
    ['upLimitKb', tr('Upload limit, KB/s'), tr('0 lets ByteHole manage it.'), 'number'],
    ['maxConnections', tr('Connections at once'), tr('More peers means more sources. Weak routers may want 300 to 500.'), 'number'],
  ]],
  search: [tr('Search'), 'M10.5 4a6.5 6.5 0 1 0 0 13 6.5 6.5 0 0 0 0-13zM15.5 15.5 20 20', [
    ['#', tr('Limits for each site')],
    ['providerSeconds', tr('Give up on a site after'), tr('Seconds. The other sites carry on meanwhile.'), 'number'],
    ['providerCacheMinutes', tr('Remember pages for'), tr('Minutes. Searching again within that time does not ask the site twice. 0 always asks.'), 'number'],
    ['providerGapMs', tr('Pause between requests'), tr('Milliseconds. Some sites ask for more, and get it.'), 'number'],
  ]],
  security: [tr('Security'), 'M12 3.5 5 6v5.5c0 4.2 2.9 7.6 7 9 4.1-1.4 7-4.8 7-9V6zM9 12l2.2 2.2L15.2 10', [
    ['#', tr('ByteHole folder')],
    ['folderGuard', tr('Protect the ByteHole folder'), tr('While ByteHole runs, its files can be copied but not deleted, renamed or moved. Remove downloads here instead.')],
    ['fileLock', tr('Lock finished files'), tr('While ByteHole runs, no other program can change a finished download. Copies you make are free to edit.'), 'flag', (s) => s.folderGuard === 'true'],
    ['folderLock', tr('Let only ByteHole change the folder'), tr('You can open and copy everything in it, but other programs can\'t add, change or delete files there, even while ByteHole is closed.')],
    ['programBlock', tr('Block programs in the ByteHole folder'), tr('Windows refuses to run any program from there, even while ByteHole is closed. To use one you trust, copy it somewhere else first.')],
    ['internetMark', tr('Mark finished files as from the internet'), tr('Windows then warns you before it opens an unknown program, like it does for browser downloads.')],
    ['#', tr('Microsoft Defender')],
    ['defenderAlerts', tr('Tell me when Defender removes a file'), tr('Shows which download it was, and what you can do about it.')],
    ['defenderScan', tr('Scan finished downloads with Defender'), tr('Off by default. Large downloads can take a while.')],
    ['UNSCANNED'],
    ['#', tr('Extra protection')],
    ['SCRIPTS'],
    ['#', tr('Privacy')],
    ['vpnGuard', tr('Only download through my VPN'), tr('Ties torrents to the VPN. If it drops, everything stops until it is back.')],
    ['vpnName', tr('VPN adapter name'), tr('Leave empty to find it automatically.'), 'text', (s) => s.vpnGuard === 'true'],
    ['encryption', tr('Encryption'), tr('Requiring it hides torrents from your provider but loses peers that cannot encrypt.'), { allow: tr('Allow both'), require: tr('Require'), off: tr('Off') }],
  ]],
  connection: [tr('Connection'), 'M5 10a10 10 0 0 1 14 0M8 13.5a5.5 5.5 0 0 1 8 0M12 17.5v.01', [
    ['#', tr('Reaching peers')],
    ['listenPort', tr('Port for incoming peers'), tr('Forward this port in your router if automatic mapping fails.'), 'number'],
    ['portMapping', tr('Ask the router to open the port'), tr('UPnP and NAT-PMP.')],
    ['utp', tr('uTP connections'), tr('TCP is faster. Automatic adds uTP only when peers are scarce.'), { auto: tr('Automatic'), on: tr('Always'), off: tr('Never') }],
    ['#', tr('Finding peers')],
    ['dht', tr('DHT'), tr('Finds peers without a tracker.')],
    ['lsd', tr('Local peer discovery'), tr('Finds peers on your own network.')],
    ['extraTrackers', tr('Add public trackers to public torrents')],
  ]],
  assistant: [tr('Assistant'), 'M12 4l1.7 4.8 4.8 1.7-4.8 1.7L12 17l-1.7-4.8-4.8-1.7 4.8-1.7zM18.5 16v4M16.5 18h4', []],     // its rows come from assistant.js
  app: [tr('App'), 'M4 5h16v11H4zM9 20h6M12 16v4', [
    ['#', tr('This PC')],
    ['language', tr('System Language'), tr('The menus, search titles and torrent details use this language.'), LANGUAGE_CHOICES],
    ['startup'],
    ['default'],
    ['keepAwake', tr('Keep the PC awake while downloading')],
    ['closeToTray', tr('Keep running when I close the window'), tr('ByteHole stays in the hidden icons by the clock. Right-click it there to quit.')],
    ['idleClose', tr('Close when idle'), tr('After 30 minutes with nothing downloading and nobody using it, ByteHole turns Overdrive off, counts down and closes. Sharing, feeds and the phone remote stop until you open it again.')],
    ['topDock', tr('Dock to the top of the screen when minimized'), tr('A slim bar with the black hole and your downloads.')],
    ['dockShows', tr('The dock shows'), '', { cycle: tr('Each in turn'), overall: tr('Overall status') }, (s) => s.topDock === 'true'],
    ['#', tr('Updates')],
    ['updates'],
    ['#', tr('Phone')],
    ['phoneRemote'],
    ['#', tr('Setup')],
    ['wizard'],
  ]],
};

function field(title, hint) {
  const row = document.createElement('div');
  row.className = 'field';
  row.innerHTML = '<div><b></b><p></p></div>';
  row.querySelector('b').textContent = tr(title);
  row.querySelector('p').textContent = tr(hint || '');
  return row;
}
function set(key, value) {
  state.settings[key] = String(value);
  send('set', { key, value });
  if (key === 'language') { applyChrome(String(value)); renderSettings(true); discover.redraw('results'); }
  if (['folderGuard', 'gentle', 'vpnGuard', 'phoneRemote', 'topDock'].includes(key)) renderSettings(true);
  if (key === 'topDock') shell(value === true || value === 'true' ? 'autodock-on' : 'autodock-off');
  if (key === 'closeToTray') shell(value === true || value === 'true' ? 'tray-on' : 'tray-off');
}

function applyChrome(language) {
  setLanguage(language);
  document.querySelectorAll('#dock span').forEach((label) => {
    if (!label.dataset.label) label.dataset.label = label.textContent;
    label.textContent = tr(label.dataset.label);
  });
  document.querySelectorAll('#dock button[data-tip]').forEach((button) => {
    if (!button.dataset.tipEn) button.dataset.tipEn = button.dataset.tip;
    button.dataset.tip = tr(button.dataset.tipEn);
  });
  const omni = $('omni-input');
  omni.placeholder = tr('Search, ask, or paste a magnet link');
  omni.setAttribute('aria-label', omni.placeholder);
  text($('omni-go'), tr('Search'));
  text($('hint'), tr('Drop a torrent here, or search for something above'));
  text($('link-label'), tr('Connection'));
  document.querySelectorAll('.credit span').forEach((span) => text(span, tr('Made by')));
  text($('update-label'), tr('Update'));
  document.querySelectorAll('#list .columns span').forEach((cell) => {
    if (!cell.dataset.label) cell.dataset.label = cell.textContent;
    if (cell.dataset.label) cell.textContent = tr(cell.dataset.label);
  });
  document.querySelectorAll('#totals dt').forEach((cell) => {
    if (!cell.dataset.label) cell.dataset.label = cell.textContent;
    cell.textContent = tr(cell.dataset.label);
  });
  const detailButtons = {
    open: 'Open folder', first: 'Go first', relocate: 'Move to ByteHole folder', hunt: 'Find peers',
    'find-matching': 'Find matching torrents', recheck: 'Recheck', remove: 'Remove',
    defender: 'Open Windows Security', 'alert-dismiss': 'Dismiss',
    'remove-keep': 'Keep the files', 'remove-all': 'Delete the files too', 'remove-cancel': 'Cancel',
    'delete-old': 'Delete old copy',
  };
  for (const [op, label] of Object.entries(detailButtons)) {
    document.querySelectorAll(`#detail [data-op="${op}"]`).forEach((button) => { if (button.id !== 'd-play' && button.id !== 'd-toggle') text(button, tr(label)); });
  }
  document.querySelectorAll('#d-alert [data-op="recheck"]').forEach((button) => text(button, tr('Check files again')));
  $('d-more').title = tr('More options');
  $('d-more').setAttribute('aria-label', tr('More options'));
  const alertHelp = document.querySelector('#d-alert > p:nth-of-type(2)');
  if (alertHelp) text(alertHelp, tr('Leave it if you do not know the file. If you are sure it is safe, restore it in Windows Security, then check the files again. Checking without restoring downloads it again.'));
  text($('d-confirm').querySelector('span'), tr('Remove it from ByteHole?'));
  text($('r-cancel'), tr('Cancel'));
  const watchLabel = document.querySelector('#r-watch-row span');
  if (watchLabel) text(watchLabel, tr('Watch while it downloads'));
  const decide = document.querySelector('#review [data-close]');
  if (decide) decide.title = tr('Decide later');
  text($('wizard-back'), tr('Back'));
  text($('p-new'), tr('New folder'));
  text($('p-cancel'), tr('Cancel'));
  text($('p-use'), tr('Use this folder'));
  $('p-up').title = tr('One folder up');
  $('p-path').setAttribute('aria-label', tr('Folder'));
  $('p-name').placeholder = tr('Name of the new folder');
  $('p-name').setAttribute('aria-label', tr('Name of the new folder'));
  const create = document.querySelector('#p-new-row button');
  if (create) text(create, tr('Create'));
  $('lb-close').setAttribute('aria-label', tr('Close preview'));
  text($('lb-get'), tr('Get'));
  text($('updating-title'), tr('Updating ByteHole…'));
  const drop = document.querySelector('#drop p');
  if (drop) text(drop, tr('Release to feed the hole'));
  document.querySelectorAll('[data-strip][title]').forEach((button) => {
    if (!button.dataset.titleEn) button.dataset.titleEn = button.title;
    button.title = tr(button.dataset.titleEn);
  });
  const miniOpen = document.querySelector('#mini-bar [data-strip=open]');
  if (miniOpen && miniOpen.childNodes.length) {
    const last = miniOpen.childNodes[miniOpen.childNodes.length - 1];
    if (last.nodeType === Node.TEXT_NODE) last.textContent = tr('Open');
  }
  document.querySelectorAll('#settings-tabs button').forEach((tab) => {
    const name = TABS[tab.dataset.tab][0];
    tab.innerHTML = `<svg viewBox="0 0 24 24"><path d="${TABS[tab.dataset.tab][1]}"/></svg>${tr(name)}`;
  });
  drawOmni();
  if (!$('settings').hidden) renderSettings(true);
  if (!$('discover').hidden) discover.redraw(discover.isOpen('answers') ? 'answers' : discover.isOpen('feeds') ? 'feeds' : discover.isOpen('sources') ? 'sources' : 'results');
}

function settingRow([key, title, hint, kind, when]) {
  const s = state.settings;
  if (key === '#') return make('h3', '', tr(title));
  if (when && !when(s)) return null;
  let row;
  if (key === 'folder') {
    row = field(tr('Save downloads to'), s.downloadDir);
    row.querySelector('p').className = 'path';
    row.append(action(tr('Change'), chooseFolder));
  } else if (key === 'watchDir') {
    row = field(tr('Watch a folder'), s.watchDir || tr('Torrent files saved there start by themselves.'));
    if (s.watchDir) row.querySelector('p').className = 'path';
    row.append(make('span', 'pair', '', action(s.watchDir ? tr('Change') : tr('Choose'), chooseWatched),
      ...(s.watchDir ? [toggle(s.watchFolder === 'true', (on, button) => { button.classList.toggle('on', on); set('watchFolder', on); })] : [])));
  } else if (key === 'phoneRemote') {
    row = field(tr('Phone remote'), tr('Check progress and add torrents from your phone, wherever you are.'));
    row.append(toggle(s.phoneRemote === 'true', (on) => set('phoneRemote', on)));
    if (s.phoneRemote === 'true') return make('div', '', '', row, phoneCode());
  } else if (key === 'startup') {
    if (!window.bhShell) return null;
    row = field(tr('Start with Windows'), tr('Opens quietly in the hidden icons and picks up where it left off.'));
    row.append(toggle(shellStatus.startup, async (on) => { shellStatus = await shell(on ? 'startup-on' : 'startup-off') || shellStatus; renderSettings(true); }));
  } else if (key === 'default') {
    if (!window.bhShell) return null;
    row = field(tr('Open torrents and magnet links with ByteHole'), shellStatus.default ? tr('ByteHole is the default torrent app.') : tr('Windows may ask you to confirm the choice.'));
    if (!shellStatus.default) row.append(action(tr('Make default'), async () => { shellStatus = await shell('default') || shellStatus; renderSettings(true); }));
  } else if (key === 'overdrive') {
    row = field(tr('Overdrive'), tr('Tunes Windows itself: firewall, TCP, power plan, Wi-Fi power saving. Needs an administrator prompt, and one click undoes it.'));
    row.append(toggle(state.overdrive.on, () => send('overdrive')));
  } else if (key === 'SCRIPTS') {
    row = ruleRow(key, tr('Block scripts and installers too'), tr('Uses AppLocker, a Windows setting for the whole PC, with a rule only for the ByteHole folder. It misses some kinds of scripts. Needs an administrator prompt, and turning it off removes the rule.'),
      (on) => send('rule', { kind: key, on: on ? 1 : 0 }));
  } else if (key === 'UNSCANNED') {
    row = ruleRow(key, tr('Stop Defender checking the ByteHole folder'), tr('Not recommended. Defender would no longer remove files there, or warn you about dangerous ones. Needs an administrator prompt.'),
      (on) => { confirmUnscanned = on; if (!on) send('rule', { kind: key, on: 0 }); renderSettings(true); });
    if (confirmUnscanned) return make('div', '', '', row, make('div', 'warning confirm', '',
      make('p', '', tr('Malware in a download would go unnoticed until you copy it somewhere else. Keep the other protections on.')),
      make('span', 'pair', '', action(tr('Stop checking'), () => { confirmUnscanned = false; send('rule', { kind: key, on: 1 }); renderSettings(true); }),
        action(tr('Cancel'), () => { confirmUnscanned = false; renderSettings(true); }))));
  } else if (key === 'updates') {
    return updater.renderSettingsRow(field);
  } else if (key === 'wizard') {
    row = field(tr('Setup'), tr('Walk through the first-run choices again.'));
    row.append(action(tr('Run setup'), () => { $('settings').hidden = true; openWizard(); }));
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
    for (const [value, label] of Object.entries(kind)) choice.append(new Option(tr(label), value, false, s[key] === value));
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
  const row = field(title, busy ? tr('Waiting for Windows. Look for its administrator prompt.') : stale ? tf('In place for {folder}, not for your current folder.', { folder }) : hint);
  const button = toggle(folder !== null, turn);
  button.disabled = busy;
  row.append(stale && !busy ? make('span', 'pair', '', action(tr('Update'), () => send('rule', { kind, on: 1 })), button) : button);
  return row;
}

function phoneCode() {
  if (state.phoneWay === 'opening') return make('p', 'phone faint', tr('Opening your free Cloudflare Tunnel. The first time can take a minute.'));
  if (!state.phone) return make('p', 'phone faint', tr('Getting the address ready. This PC needs to be on your home network.'));
  const code = qrcode(0, 'M');
  code.addData(state.phone);
  code.make();
  const picture = make('img', 'qr');
  picture.alt = tr('Code to scan with your phone');
  picture.src = code.createDataURL(5, 3);
  return make('div', 'phone', '', picture, make('div', '', '',
    make('p', '', tr('Scan this with your phone camera.')),
    make('p', 'faint', tr(state.phoneWay === 'tunnel'
      ? 'Works on any Wi-Fi or mobile data. The address changes when ByteHole restarts, so scan the new code then. Anyone with this code can add and pause downloads.'
      : 'The Cloudflare Tunnel is not working right now, so this code only works on your home Wi-Fi. ByteHole keeps trying.')),
    action(tr('Make a new code'), async () => { await send('phone-new'); setTimeout(() => renderSettings(true), 700); })));
}

/** Rebuilds the page when asked to; between polls it only refreshes what can change behind the user's back. */
function renderSettings(rebuild) {
  const body = $('settings-body');
  const key = settingsTab + (settingsTab === 'assistant' ? assistant.settingsKey() : '') + (settingsTab === 'app' ? updater.settingsKey() : '') + state.settings.downloadDir + state.overdrive.on + shellStatus.default + shellStatus.startup + state.settings.watchDir + state.phone + state.phoneWay + state.settings.whenDone + state.settings.language + JSON.stringify(state.rules);
  if (!rebuild && (body.dataset.key === key || body.contains(document.activeElement) && document.activeElement.matches('input'))) return;
  const scrolled = body.scrollTop;
  body.dataset.key = key;
  body.replaceChildren(...(settingsTab === 'assistant' ? assistant.settingRows(field, () => renderSettings(true)) : TABS[settingsTab][2].map(settingRow).filter(Boolean)));
  if (settingsTab === 'search') {
    const sites = make('div');
    body.prepend(sites);
    providers.draw(sites);
  }
  body.scrollTop = scrolled;
  text($('settings-title'), tr(TABS[settingsTab][0]));
  document.querySelectorAll('#settings-tabs button').forEach((b) => b.classList.toggle('on', b.dataset.tab === settingsTab));
}

async function openSettings() {
  $('settings').hidden = false;
  renderSettings(true);
  shellStatus = await shell('status') || shellStatus;
  renderSettings(true);
}
$('settings-tabs').prepend(...Object.entries(TABS).map(([id, [name, icon]]) => {
  const tab = action('', () => {
    settingsTab = id;
    confirmUnscanned = false;
    renderSettings(true);
    $('settings-body').scrollTop = 0;
  });
  tab.dataset.tab = id;
  tab.innerHTML = `<svg viewBox="0 0 24 24"><path d="${icon}"/></svg>${tr(name)}`;
  return tab;
}));

// ---- First-run setup ----

const wizard = { default: true, startup: true, tray: true, overdrive: false };
const STEPS = [
  () => ['<div class="orb"></div>', `<h1>${tr('Welcome to ByteHole')}</h1>`, `<p class="lead">${tr('Every download is a planet. The hole eats it at the fastest speed your line and the swarm allow. Four quick choices and you are in.')}</p>`],
  () => [`<h1>${tr('Where should downloads land?')}</h1>`, `<p class="lead">${tr('Pick a drive with room to spare. An SSD keeps up with fast lines.')}</p>`,
    choice(tr('Download folder'), state.settings.downloadDir, action(tr('Change'), chooseFolder), 'path')],
  () => [`<h1>${tr('Make ByteHole your torrent app')}</h1>`, `<p class="lead">${tr('Double-click a torrent file or click a magnet link anywhere, and it lands here.')}</p>`,
    choice(tr('Open torrents and magnet links with ByteHole'), tr('Windows may ask you to confirm.'), wizardToggle('default'))],
  () => [`<h1>${tr('Always ready')}</h1>`, `<p class="lead">${tr('ByteHole can keep working after you close its window.')}</p>`,
    choice(tr('Start with Windows'), tr('Opens quietly and resumes your downloads.'), wizardToggle('startup')),
    choice(tr('Keep running when I close the window'), tr('It waits in the hidden icons by the clock. Right-click it there to quit.'), wizardToggle('tray'))],
  () => [`<h1>${tr('Go faster')}</h1>`, `<p class="lead">${tr('Overdrive tunes Windows for downloads: firewall, TCP, power plan and Wi-Fi power saving. Windows asks for administrator approval, and one click puts everything back.')}</p>`,
    choice(tr('Turn on Overdrive'), tr('You can do this later from the bolt in the dock.'), wizardToggle('overdrive'))],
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
  text($('wizard-next'), index === 0 ? tr('Begin') : index === STEPS.length - 1 ? tr('Finish') : tr('Next'));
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
    else toast(file.name + tr(' is not a torrent file.'));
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
  search: { button: tr('Search'), label: (words) => `Search for \u201c${words}\u201d`, icon: '<circle cx="11" cy="11" r="6.5"/><path d="m16 16 4.5 4.5"/>', run: (words) => discover.search(words) },
  ask: { button: tr('Ask'), label: (words) => `Ask \u201c${words}\u201d`, icon: '<path d="M12 4l1.7 4.8 4.8 1.7-4.8 1.7L12 17l-1.7-4.8-4.8-1.7 4.8-1.7z"/><path d="M18.5 16v4M16.5 18h4"/>',
    run: (words) => { if (assistant.isConnected()) $('omni-input').value = ''; assistant.ask(words); } },
};
function drawOmni() {
  const words = $('omni-input').value.trim(), picks = $('omni-picks'), magnet = /^magnet:/i.test(words);
  if (!omniPicked) omniChoice = isQuestion(words) || discover.isOpen('answers') && assistant.isConnected() ? 'ask' : 'search';
  text($('omni-go'), magnet ? tr('Add') : tr(omniChoice === 'ask' ? 'Ask' : 'Search'));
  picks.hidden = !words || magnet;
  if (picks.hidden) return;
  picks.replaceChildren(...[omniChoice, omniChoice === 'ask' ? 'search' : 'ask'].map((key, i) => {
    const row = make('button', i ? '' : 'on');
    row.type = 'button';
    row.innerHTML = `<svg viewBox="0 0 24 24" aria-hidden="true">${OMNI[key].icon}</svg>`;
    row.append(make('span', '', key === 'ask' ? tf('Ask “{words}”', { words }) : tf('Search for “{words}”', { words })), make('kbd', 'faint', i ? '\u2193' : 'Enter'));
    row.addEventListener('mousedown', (e) => e.preventDefault());
    row.addEventListener('click', () => { omniChoice = key; omniPicked = true; runOmni(); });
    return row;
  }));
}
function runOmni() {
  const words = $('omni-input').value.trim();
  if (!words) return discover.open(discover.isOpen('answers') ? 'answers' : 'results');
  if (addMagnets(words)) { $('omni-input').value = ''; $('omni-input').blur(); }
  else OMNI[omniChoice].run(words);
  omniPicked = false;
  drawOmni();
  $('omni-picks').hidden = true;
}
$('omni').addEventListener('submit', (e) => { e.preventDefault(); runOmni(); });
$('omni-input').addEventListener('input', () => { omniPicked = false; drawOmni(); });
$('omni-input').addEventListener('keydown', (e) => {
  if (e.key !== 'ArrowDown' && e.key !== 'ArrowUp' || $('omni-picks').hidden) return;
  e.preventDefault();
  omniChoice = omniChoice === 'ask' ? 'search' : 'ask';
  omniPicked = true;
  drawOmni();
});
$('omni-input').addEventListener('blur', () => { $('omni-picks').hidden = true; });
$('omni-input').addEventListener('focus', () => { if (discover.hasResults() && !discover.isOpen('answers')) discover.open('results'); });
$('file').addEventListener('change', (e) => { addFiles(e.target.files); e.target.value = ''; });
document.addEventListener('paste', (e) => {
  if (e.target.matches?.('input')) return;
  if (!addMagnets(e.clipboardData.getData('text'))) toast(tr('Copy a magnet link first, then paste it here. To search, use the box at the top.'));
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

/** The menu on a right-click, for a planet or a row in the list. The details panel has its own buttons for some of it. */
function openMenu(id, x, y, inPanel = false) {
  const t = state.torrents.find((item) => item.id === id), menu = $('menu');
  if (!t) return;
  const items = t.phase === 'review' ? [[tr('Choose files'), () => review.open(id)]] : [
    !inPanel && [isStopped(t) ? tr('Resume') : tr('Pause'), () => send(isStopped(t) ? 'resume' : 'pause', { id })],
    !inPanel && t.plays && [t.ready >= PLAY_FROM ? tr('Play') : tr('Watch while downloading'), () => play(t)],
    t.progress < 1 && [tr('Go first'), () => send('move', { id, place: 0 })],
    !inPanel && [tr('Open folder'), () => send('open', { id })],
    t.progress < 1 && [tr('Find more peers'), () => send('hunt', { id })],
    t.mergeable && t.phase === 'downloading' && [tr('Find matching torrents'), () => send('find-matching', { id })],
    [tr('Ask about this'), () => assistant.ask(tr('How is this download doing, and can it go faster?'), id)],
    [tr('Recheck'), () => send('recheck', { id })],
    !inPanel && [tr('Details'), () => select(id)],
  ];
  items.push([tr('Remove…'), () => { select(id); $('d-confirm').hidden = false; $('d-actions').hidden = true; }, 'danger']);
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
// The app's window is no place for web pages, so the user's browser opens it.
document.querySelectorAll('.credit').forEach((link) => link.addEventListener('click', (e) => { if (!demo) { e.preventDefault(); send('maker'); } }));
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
    if (panel.id === 'detail' && view !== 'list') select(null);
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
  const typing = e.target.matches?.(tr('input, select')) && e.target.offsetParent !== null;   // a field in a closed panel does not count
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
  else if (e.key === tr('Delete') && current) { showDetail(true); $('d-confirm').hidden = false; $('d-actions').hidden = true; }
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
