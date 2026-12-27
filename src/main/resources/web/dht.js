// The search index ByteHole builds from the DHT: its part of the search settings, and the card that asks once whether to build it.
import { $, action, make, size, text, toggle } from './util.js';

const count = (n) => Math.round(n).toLocaleString('en-US');
const LIMITS = { dhtIndexMb: [64, 8192], dhtFetchPerMinute: [5, 240] };
/** From here on the index counts as full: room is made at the limit, and it fills up to it again soon after. */
const FULL = 0.9;

export function createDht({ send, demo, getState }) {
  // The demo has no service to remember a choice, so the page remembers it.
  const local = {};
  const now = () => ({ ...getState().dht, ...local });
  let panelEl = null, cardEl = null, parts = null, confirming = false;

  function choose(on) {
    if (demo) Object.assign(local, { on, asked: true, running: on, paused: false, reason: '' });
    send('dht-choose', { on: on ? 1 : 0 });
    render(getState());
  }

  function clear() {
    if (demo) Object.assign(local, { torrents: 0, files: 0, bytes: 0, queued: 0, perMinute: 0 });
    confirming = false;
    send('dht-clear');
    render(getState());
    parts.clear.focus();
  }

  function keep(key, input) {
    const [least, most] = LIMITS[key], value = Math.min(most, Math.max(least, Math.round(Number(input.value)) || least));
    input.value = value;
    getState().settings[key] = String(value);
    if (demo && key === 'dhtIndexMb') local.capBytes = value * 1e6;
    send('set', { key, value });
    render(getState());
  }

  /** A row of the settings page: a title and a hint on the left, the control on the right. The title labels the control. */
  function row(id, title, hint, control) {
    const label = make(control.tagName === 'INPUT' ? 'label' : 'b', '', title);
    label.id = id + '-label';
    if (control.tagName === 'INPUT') label.htmlFor = control.id = id;
    else control.setAttribute('aria-labelledby', label.id);
    const words = make('p', '', hint);
    words.id = id + '-hint';
    control.setAttribute('aria-describedby', words.id);
    return make('div', 'field', '', make('div', '', '', label, words), control);
  }

  function number(key) {
    const input = make('input');
    input.type = 'number';
    input.inputMode = 'numeric';
    [input.min, input.max] = LIMITS[key];
    input.addEventListener('change', () => keep(key, input));
    return input;
  }

  function figure(label) {
    const value = make('dd', '', '0');
    return [make('div', '', '', make('dt', 'faint', label), value), value];
  }

  function build() {
    const title = make('h3', '', 'DHT index');
    title.id = 'dht-title';
    const onOff = toggle(false, (on) => choose(on));
    const [torrentsBox, torrents] = figure('Torrents indexed'), [filesBox, files] = figure('Files'),
      [rateBox, perMinute] = figure('Found per minute'), [queueBox, queued] = figure('Waiting to be read');
    const status = make('p', 'dht-status', '', make('i', 'dot'), make('span'));
    status.setAttribute('role', 'status');
    const note = make('p', 'dht-note faint');
    const used = make('span'), bar = make('div', 'bar', '', make('i'));
    bar.setAttribute('role', 'progressbar');
    bar.setAttribute('aria-label', 'Disk space the index uses');
    bar.setAttribute('aria-valuemin', '0');
    bar.setAttribute('aria-valuemax', '100');
    const disk = make('div', 'dht-disk', '', make('div', '', '', make('span', 'faint', 'Disk space'), used), bar);
    const live = make('div', 'dht-live', '', status, make('dl', 'dht-figures', '', torrentsBox, filesBox, rateBox, queueBox), disk, note);

    const mb = number('dhtIndexMb'), rate = number('dhtFetchPerMinute');
    const clearButton = action('Clear index', () => { confirming = true; render(getState()); parts.stay.focus(); });
    const sure = make('p');
    const stay = action('Keep it', () => { confirming = false; render(getState()); clearButton.focus(); }, 'ghost');
    const confirm = make('div', 'confirm dht-confirm', '', sure, make('div', 'pair', '', action('Clear index', clear), stay));
    confirm.setAttribute('role', 'group');
    confirm.setAttribute('aria-label', 'Clear the index');

    const rows = {
      mb: row('dht-mb', 'Disk space for the index, MB', 'From 64 to 8192. When it is full, the least seen torrents make room for new ones.', mb),
      rate: row('dht-rate', 'Torrents to read per minute', 'From 5 to 240. Lower is easier on your connection.', rate),
      clear: row('dht-clear', 'Clear the index', 'Forgets every torrent found so far.', clearButton),
    };
    parts = { onOff, live, status, note, torrents, files, perMinute, queued, used, bar, mb, rate, clear: clearButton, sure, stay, confirm, rows };
    panelEl = make('section', 'dht', '', title,
      row('dht-on', 'Build a search index from the DHT network',
        'While ByteHole runs, it listens to the network torrents use to find each other and keeps the names and file lists it hears of. It downloads nothing. What it finds shows up in your searches as DHT index.', onOff),
      live, rows.mb, rows.rate, rows.clear, confirm);
    panelEl.setAttribute('aria-labelledby', title.id);
  }

  /** What to say about the index now: a level for the dot, a few words, and a sentence of explanation. */
  function words(d) {
    if (!d.on) return ['off', 'Off', d.torrents ? `Nothing is sent or listened to. The ${count(d.torrents)} torrents found so far are kept, but not searched, until you turn it back on.` : 'Nothing is sent or listened to.'];
    if (d.paused) return ['warn', 'Paused', d.reason];
    if (!d.running) return ['warn', 'Starting', 'Joining the DHT network.'];
    if (!d.torrents) return ['ok', 'Warming up', 'Nothing found yet. The index fills up over hours while ByteHole runs, so the first results take a while.'];
    if (d.bytes >= d.capBytes * FULL) return ['warn', 'Full', 'The index has reached its disk space. The oldest, least seen torrents are dropped to make room. Raise the limit to keep more.'];
    return ['ok', 'Running', 'Listening to the DHT network and reading names and file lists.'];
  }

  function drawPanel(d, settings) {
    const p = parts, [level, label, more] = words(d), share = d.capBytes ? Math.min(1, d.bytes / d.capBytes) : 0;
    p.onOff.classList.toggle('on', d.on);
    p.onOff.setAttribute('aria-checked', String(d.on));
    panelEl.dataset.state = label.toLowerCase().replace(' ', '-');
    p.status.dataset.level = level;
    text(p.status.lastChild, label);
    text(p.note, more);
    text(p.torrents, count(d.torrents));
    text(p.files, count(d.files));
    text(p.perMinute, count(d.perMinute));
    text(p.queued, count(d.queued));
    text(p.used, `${size(d.bytes)} of ${size(d.capBytes)}`);
    p.bar.firstChild.style.width = (share * 100).toFixed(1) + '%';
    p.bar.classList.toggle('full', share >= FULL);
    p.bar.setAttribute('aria-valuenow', String(Math.round(share * 100)));
    p.bar.setAttribute('aria-valuetext', p.used.textContent);

    for (const [input, key] of [[p.mb, 'dhtIndexMb'], [p.rate, 'dhtFetchPerMinute']]) {
      if (document.activeElement !== input && input.value !== settings[key]) input.value = settings[key] ?? '';
    }
    p.rows.mb.hidden = p.rows.rate.hidden = !d.on;
    if (!d.torrents) confirming = false;
    p.rows.clear.hidden = !d.torrents || confirming;
    p.confirm.hidden = !confirming;
    text(p.sure, `Forget all ${count(d.torrents)} torrents? They only come back as they are found again.`);
  }

  function buildCard() {
    const title = make('h2', '', 'Build your own search index?');
    title.id = 'dht-card-title';
    cardEl = make('section', 'glass', '', make('p', 'faint', 'Search'), title,
      make('p', '', 'ByteHole can build its own search index by listening to the DHT network, the one torrents use to find each other.'),
      make('p', 'dht-cost'),
      make('p', 'faint', 'You can turn it off any time in Settings, under Search.'),
      make('footer', 'pair', '', action('Not now', () => choose(false), 'ghost'), action('Turn it on', () => choose(true), 'primary')));
    cardEl.id = 'dht-card';
    cardEl.setAttribute('aria-labelledby', title.id);
    cardEl.hidden = true;
    document.body.append(cardEl);
  }

  /** Shown once, and never on top of the first-run setup or a question from the assistant. */
  function drawCard(d, settings) {
    const show = !d.asked && settings.setupDone === 'true' && $('wizard').hidden && $('asks').hidden;
    if (!cardEl && show) buildCard();
    if (!cardEl) return;
    cardEl.hidden = !show;
    if (show) text(cardEl.querySelector('.dht-cost'), `It uses a little bandwidth and up to ${size(d.capBytes)} of disk. It only reads names and file lists, and downloads nothing.`);
  }

  function render(state) {
    if (!state?.dht) return;
    const d = now();
    if (panelEl?.isConnected) drawPanel(d, state.settings);
    drawCard(d, state.settings);
  }

  return {
    /** The part for the search settings. Always the same element: it is kept up to date in place, so typing in it is never interrupted. */
    panel() {
      if (!panelEl) build();
      drawPanel(now(), getState().settings);
      return panelEl;
    },
    /** The card that asks once whether to build the index. It shows itself while that is still open, and hides for good after. */
    card() {
      if (!cardEl) buildCard();
      drawCard(now(), getState().settings);
      return cardEl;
    },
    render,
  };
}
