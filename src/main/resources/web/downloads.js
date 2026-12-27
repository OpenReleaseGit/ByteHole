// The list of downloads: what each one is doing, how fast, and when it will be done, in words that need no legend.
// Rows sort, filter, open to show their files, and take a right-click; several can be picked at once.
import { $, action, duration, make, rateText, size, text } from './util.js';
import { planetOf } from './scene.js';

export const isStopped = (t) => ['paused', 'done', 'failed'].includes(t.phase);
export const percentText = (t) => (t.progress >= 1 ? '100' : (Math.floor(t.progress * 1000) / 10).toFixed(1)) + '%';
export const speedOf = (t) => (t.true > 0 ? t.true : t.live);
export const secondsLeft = (t) => (t.eta > 0 ? t.eta : t.etaLive);

/** A clock time, with the day when it is not today. */
export function clockText(ms, now = Date.now()) {
  const at = new Date(ms), time = at.toLocaleTimeString([], { hour: 'numeric', minute: '2-digit' });
  if (at.toDateString() === new Date(now).toDateString()) return time;
  const near = Math.abs(ms - now) < 6 * 864e5;
  return at.toLocaleDateString([], near ? { weekday: 'short' } : { month: 'short', day: 'numeric' }) + ' ' + time;
}

/** How long until everything that is still downloading is done, or -1 when nobody can say. */
export function allDoneIn(state) {
  const left = state.torrents.filter((t) => ['downloading', 'queued'].includes(t.phase)).reduce((sum, t) => sum + t.size - t.done, 0);
  const speed = state.session.true > 0 ? state.session.true : state.session.live;
  return left > 0 && speed > 1000 ? left / speed : -1;
}

/** When it is done: the short answer, and the detail under it. */
function when(t, waiting) {
  const left = secondsLeft(t);
  switch (t.phase) {
    case 'downloading': return left > 0 && duration(left) ? [duration(left) + ' left', 'done ' + clockText(Date.now() + left * 1000)] : ['Waiting for data', ''];
    case 'seeding': case 'done':
      return ['Finished' + (t.finishedAt ? ' ' + clockText(t.finishedAt) : ''), t.active > 0 ? 'took ' + duration(t.active) : ''];
    case 'queued': return ['Waiting its turn', waiting === 1 ? 'next up' : waiting + ' in line'];
    case 'rebuilding': return [t.verdict?.headline || t.phaseLabel, ''];
    default: return [t.phaseLabel, ''];
  }
}

/** What a download needs from you: the words for it, what they explain, and the command it sends. Without a command it opens the details. */
export function needed(t, settings, threats) {
  if (threats.some((a) => a.torrent === t.id)) return ['Review alert', 'Defender stepped in on one of its files.', null];
  if (t.outside) return ['Move', `Saved in ${t.saveDir}. Moves it to ${settings.downloadDir} without downloading anything again.`, 'relocate'];
  if (t.oldCopy) return ['Delete old copy', `It was moved here. The old files are still in ${t.oldCopy}.`, null];
  if (t.phase === 'review') return ['Choose files', 'It starts once you choose what to download.', null];
  if (t.phase === 'failed') return ['Try again', t.error || 'It was stopped by an error.', 'resume'];
  return null;
}

/** The groups above the list, and which downloads belong to each. */
const CHIPS = [
  ['all', 'All', () => true],
  ['downloading', 'Downloading', (t) => ['downloading', 'metadata', 'queued', 'checking', 'rebuilding', 'review'].includes(t.phase)],
  ['seeding', 'Seeding', (t) => t.phase === 'seeding'],
  ['finished', 'Finished', (t) => t.phase === 'seeding' || t.phase === 'done'],
  ['paused', 'Paused', (t) => t.phase === 'paused'],
  ['failed', 'Failed', (t) => t.phase === 'failed'],
];

/** The columns that sort: what to compare, and whether the first click puts the smallest first. */
const SORTS = {
  name: [(t) => t.name.toLowerCase(), true],
  progress: [(t) => t.progress, false],
  // Soonest first: what finished longest ago, then what is nearly there, then what nobody can time.
  when: [(t) => (t.phase === 'seeding' || t.phase === 'done' ? (t.finishedAt || 0) - 1e15 : t.phase === 'downloading' && secondsLeft(t) > 0 ? secondsLeft(t) : 1e12), true],
  down: [(t) => (t.live > 0 ? speedOf(t) : 0), false],
  up: [(t) => t.up, false],
  size: [(t) => t.size, false],
  uploaded: [(t) => t.uploaded, false],
};

/** More rows than this in one file list are cut off, with a note: a torrent can hold tens of thousands of files. */
const MOST_FILES = 400;
/** How often an open file list asks again, so its progress moves. */
const FILES_EVERY = 2000;

const leaf = (path) => path.split(/[\\/]/).pop();

/** The files as folders inside folders. A single folder that holds everything is left out: it only repeats the torrent's name. */
function tree(files) {
  const root = { name: '', path: '', folders: new Map(), files: [] };
  for (const f of files) {
    const parts = f.name.split(/[\\/]/).filter(Boolean);
    let at = root;
    for (const part of parts.slice(0, -1)) {
      if (!at.folders.has(part)) at.folders.set(part, { name: part, path: at.path + part + '/', folders: new Map(), files: [] });
      at = at.folders.get(part);
    }
    at.files.push(f);
  }
  return root.folders.size === 1 && !root.files.length ? [...root.folders.values()][0] : root;
}
const under = (folder) => [...folder.files, ...[...folder.folders.values()].flatMap(under)];

export function createDownloads({ send, pick, demoFiles }) {
  const rows = $('list-rows');
  let dragged = null, torrents = [], settings = {}, threats = [], shown = [], selected = null;
  let chip = 'all', words = '', sort = { key: '', up: true }, anchor = null;
  const picked = new Set();
  const open = new Map();   // download id to its open file list: { files, asked, closed, words, key }

  const ordered = () => !sort.key && chip === 'all' && !words;

  function visible() {
    const belongs = CHIPS.find(([id]) => id === chip)[2], needle = words.toLowerCase();
    const list = torrents.filter((t) => belongs(t) && (!needle || t.name.toLowerCase().includes(needle)));
    if (!sort.key) return list;
    const [value] = SORTS[sort.key], way = sort.up ? 1 : -1;
    return list.map((t, i) => [value(t), i, t]).sort((a, b) => (a[0] < b[0] ? -way : a[0] > b[0] ? way : a[1] - b[1])).map((entry) => entry[2]);
  }

  // ---- The file list under a row ----

  async function loadFiles(id) {
    const state = open.get(id);
    if (!state || state.asking) return;
    state.asking = true;
    state.asked = Date.now();
    try {
      const t = torrents.find((x) => x.id === id);
      const files = demoFiles ? demoFiles(t) : (await (await fetch('/api/files?id=' + encodeURIComponent(id))).json()).files;
      if (open.get(id) !== state) return;
      state.files = files;
      state.failed = false;
      // A big torrent opens with its folders shut, so the list starts as a short overview.
      if (state.first && files.length) {
        state.first = false;
        if (files.length > 40) (function shut(folder) { for (const inner of folder.folders.values()) { state.closed.add(inner.path); shut(inner); } })(tree(files));
      }
    } catch {
      state.failed = !state.files;
    } finally {
      state.asking = false;
    }
    drawFiles(id);
  }

  function want(id, files, on) {
    for (const f of files) f.wanted = on;
    if (files.length === 1) send('want', { id, index: files[0].index, on: on ? 1 : 0 });
    else if (files.length) send('want-many', { id, on: on ? 1 : 0 }, files.map((f) => f.index).join('\n'));
    drawFiles(id);
  }

  function fileRow(id, f, depth, label) {
    const box = make('input'), bar = make('i'), row = make('label', 'node' + (f.suspect ? ' suspect' : ''), '', make('i', 'gap'), box,
      make('span', 'fname', label), make('div', 'bar', '', bar), make('em'));
    box.type = 'checkbox';
    box.addEventListener('change', () => want(id, [f], box.checked));
    row.style.setProperty('--depth', depth);
    row.title = f.name;
    row.dataset.file = f.index;
    return row;
  }

  function folderRow(id, folder, depth, state) {
    const all = under(folder), shut = state.closed.has(folder.path);
    const twist = action('', () => {
      state.closed[shut ? 'delete' : 'add'](folder.path);
      state.key = '';
      drawFiles(id);
    }, 'twist');
    twist.setAttribute('aria-expanded', String(!shut));
    twist.setAttribute('aria-label', (shut ? 'Open ' : 'Close ') + folder.name);
    const box = make('input');
    box.type = 'checkbox';
    box.setAttribute('aria-label', 'Download everything in ' + folder.name);
    box.addEventListener('change', () => want(id, all, box.checked));
    const row = make('div', 'node branch', '', twist, box, make('span', 'fname', folder.name), make('em'));
    row.style.setProperty('--depth', depth);
    row.dataset.folder = folder.path;
    return row;
  }

  /** Builds the rows of one file list, or only brings their ticks and progress up to date when the rows are the same. */
  function drawFiles(id) {
    const state = open.get(id), panel = rows.querySelector(`.entry[data-id="${CSS.escape(id)}"] .files`);
    if (!state || !panel) return;
    const t = torrents.find((x) => x.id === id), files = state.files;
    if (!files || !files.length) {
      panel.replaceChildren(make('p', 'faint waiting', state.failed ? 'The file list could not be read. It is asked for again in a moment.'
        : files ? 'Getting the file list from people who have it. This usually takes a few seconds.' : 'Reading the file list…'));
      state.key = '';
      return;
    }
    const matching = () => (state.words ? state.files.filter((f) => f.name.toLowerCase().includes(state.words.toLowerCase())) : state.files);
    const needle = state.words.toLowerCase(), found = matching();
    if (!panel.querySelector('.files-head')) {
      const head = make('div', 'files-head', '', make('span', 'faint'));
      if (files.length > 1) head.append(action('Select all', () => want(id, matching(), true), 'plain'), action('Skip all', () => want(id, matching(), false), 'plain'));
      if (files.length > 8) {
        const seek = make('input');
        seek.type = 'search';
        seek.placeholder = 'Filter files';
        seek.setAttribute('aria-label', 'Filter the files of ' + t.name);
        seek.addEventListener('input', () => { state.words = seek.value.trim(); drawFiles(id); });
        head.append(seek);
      }
      panel.replaceChildren(head);
      state.key = '';
    }
    const key = files.length + '|' + needle + '|' + [...state.closed].join('|');
    if (state.key !== key) {
      state.key = key;
      const nodes = [], root = tree(files);
      if (needle) for (const f of found.slice(0, MOST_FILES)) nodes.push(fileRow(id, f, 0, f.name.slice(root.path.length)));
      else {
        (function walk(folder, depth) {
          for (const inner of folder.folders.values()) {
            if (nodes.length >= MOST_FILES) return;
            nodes.push(folderRow(id, inner, depth, state));
            if (!state.closed.has(inner.path)) walk(inner, depth + 1);
          }
          for (const f of folder.files) {
            if (nodes.length >= MOST_FILES) return;
            nodes.push(fileRow(id, f, depth, leaf(f.name)));
          }
        })(root, 0);
      }
      const body = make('div', 'tree', '', ...nodes);
      if (!nodes.length) body.append(make('p', 'faint waiting', 'No file has that in its name.'));
      else if (nodes.length >= MOST_FILES) body.append(make('p', 'faint more', `Only the first ${MOST_FILES} rows are shown. Close a folder, or type part of a name above.`));
      // The filter box keeps the keyboard while the rows under it change.
      const old = panel.querySelector('.tree');
      if (old) old.replaceWith(body);
      else panel.append(body);
    }
    const byIndex = new Map(files.map((f) => [f.index, f])), root = tree(files), folders = new Map();
    (function index(folder) { for (const inner of folder.folders.values()) { folders.set(inner.path, inner); index(inner); } })(root);
    for (const row of panel.querySelectorAll('.node')) {
      const box = row.querySelector('input'), note = row.querySelector('em');
      if (row.dataset.file !== undefined) {
        const f = byIndex.get(Number(row.dataset.file));
        if (!f) continue;
        if (document.activeElement !== box) box.checked = f.wanted;
        row.classList.toggle('skipped', !f.wanted);
        row.querySelector('.bar i').style.width = (f.size ? Math.min(1, f.done / f.size) * 100 : 0) + '%';
        text(note, !f.size ? '' : f.done >= f.size ? size(f.size) : `${Math.floor(f.done / f.size * 100)}% of ${size(f.size)}`);
      } else {
        const all = under(folders.get(row.dataset.folder) || { files: [], folders: new Map() }), taken = all.filter((f) => f.wanted);
        box.checked = taken.length === all.length && all.length > 0;
        box.indeterminate = taken.length > 0 && taken.length < all.length;
        text(note, `${all.length} ${all.length === 1 ? 'file' : 'files'}  ·  ${size(all.reduce((sum, f) => sum + f.size, 0))}`);
      }
    }
    const taken = files.filter((f) => f.wanted), skipped = files.length - taken.length;
    text(panel.querySelector('.files-head span'), `${files.length} ${files.length === 1 ? 'file' : 'files'}  ·  ${size(taken.reduce((sum, f) => sum + f.size, 0))} to download`
      + (skipped ? `  ·  ${skipped} skipped` : '') + (needle ? `  ·  ${found.length} shown` : ''));
  }

  function toggleFiles(id, on = !open.has(id)) {
    if (on === open.has(id)) return;
    if (on) open.set(id, { files: null, asked: 0, closed: new Set(), words: '', key: '', first: true });
    else open.delete(id);
    rows.dataset.key = '';
    draw();
    if (on) loadFiles(id);
  }

  // ---- Rows ----

  /** One download: its row, and under it the file list when that is open. Dragging it changes its place in the queue. */
  function entry(t) {
    const el = make('div', 'entry'), item = make('div', 'item'), [color, light] = planetOf(t.id);
    el.dataset.id = item.dataset.id = t.id;
    item.tabIndex = 0;
    item.setAttribute('role', 'row');
    item.style.setProperty('--color', color);
    item.style.setProperty('--light', light);
    item.innerHTML = '<div class="name"><button type="button" class="twist"></button><i class="planet"></i><b></b><button type="button" class="need" hidden></button></div>'
      + '<div class="done"><strong></strong><div class="bar"><i></i></div></div>'
      + '<div class="when"><span></span><small></small></div><span></span><span></span><span class="extra"></span><span class="extra"></span>';
    item.querySelector('.twist').addEventListener('click', (e) => { e.stopPropagation(); toggleFiles(t.id); });
    item.querySelector('.need').addEventListener('click', (e) => {
      e.stopPropagation();
      const need = needed(torrents.find((x) => x.id === t.id), settings, threats);
      if (need?.[2]) send(need[2], { id: t.id });
      else pick(t.id);
    });
    item.addEventListener('click', (e) => choose(t.id, e));
    item.addEventListener('keydown', (e) => {
      if (e.target !== item) return;
      if (e.key === 'Enter') { e.preventDefault(); choose(t.id, e); }
      else if (e.key === 'ArrowRight' || e.key === 'ArrowLeft') { e.preventDefault(); toggleFiles(t.id, e.key === 'ArrowRight'); }
    });
    item.addEventListener('dragstart', (e) => { dragged = el; el.classList.add('dragged'); e.dataTransfer.effectAllowed = 'move'; });
    el.addEventListener('dragover', (e) => {
      if (!dragged || dragged === el) return;
      e.preventDefault();
      const box = item.getBoundingClientRect();
      el[e.clientY < box.top + box.height / 2 ? 'before' : 'after'](dragged);
    });
    item.addEventListener('dragend', () => {
      el.classList.remove('dragged');
      const place = [...rows.children].indexOf(el);
      dragged = null;
      rows.dataset.key = '';
      send('move', { id: t.id, place });
    });
    el.append(item);
    if (open.has(t.id)) {
      const panel = make('div', 'files');
      panel.setAttribute('role', 'group');
      panel.setAttribute('aria-label', 'Files of ' + t.name);
      el.append(panel);
    }
    return el;
  }

  /** A click on a row. Ctrl adds it to the picked ones, Shift picks everything from the last one to here. */
  function choose(id, e) {
    if (e.shiftKey && shown.length) {
      const ids = shown.map((t) => t.id), from = Math.max(0, ids.indexOf(anchor ?? selected ?? id)), to = ids.indexOf(id);
      picked.clear();
      for (const one of ids.slice(Math.min(from, to), Math.max(from, to) + 1)) picked.add(one);
      getSelection()?.removeAllRanges();
    } else if (e.ctrlKey || e.metaKey) {
      if (!picked.size && selected && selected !== id) picked.add(selected);
      picked[picked.has(id) ? 'delete' : 'add'](id);
      anchor = id;
    } else {
      picked.clear();
      anchor = id;
      pick(id);
    }
    draw();
  }

  function drawTools() {
    const chips = $('list-chips');
    if (!chips.children.length) {
      chips.append(...CHIPS.map(([id, label]) => {
        const button = action('', () => { chip = id; draw(); }, 'pill');
        button.dataset.chip = id;
        button.append(label, make('span'));
        return button;
      }));
    }
    for (const button of chips.children) {
      const [id, , belongs] = CHIPS.find(([one]) => one === button.dataset.chip), count = torrents.filter(belongs).length;
      button.classList.toggle('on', id === chip);
      button.setAttribute('aria-pressed', String(id === chip));
      // An empty group is only worth a button while it is the one being looked at.
      button.hidden = id !== 'all' && id !== chip && !count;
      text(button.querySelector('span'), String(count));
    }
    const many = picked.size > 0;
    $('list-tools').hidden = many || !torrents.length;
    $('list-bulk').hidden = !many;
    if (many) text($('list-bulk').querySelector('b'), `${picked.size} selected`);
    for (const head of document.querySelectorAll('#list .columns [data-sort]')) {
      const on = head.dataset.sort === sort.key;
      head.classList.toggle('on', on);
      head.setAttribute('aria-sort', !on ? 'none' : sort.up ? 'ascending' : 'descending');
      head.firstElementChild.dataset.way = !on ? '' : sort.up ? 'up' : 'down';
    }
  }

  function draw() {
    for (const id of [...picked]) if (!torrents.some((t) => t.id === id)) picked.delete(id);
    for (const id of [...open.keys()]) if (!torrents.some((t) => t.id === id)) open.delete(id);
    shown = visible();
    drawTools();
    const key = shown.map((t) => t.id + (open.has(t.id) ? '+' : '')).join();
    if (rows.dataset.key !== key) {
      const focused = document.activeElement?.closest?.('.item')?.dataset.id;
      rows.dataset.key = key;
      rows.replaceChildren(...shown.map(entry));
      for (const id of open.keys()) drawFiles(id);
      if (focused) rows.querySelector(`.item[data-id="${CSS.escape(focused)}"]`)?.focus();
    }
    const empty = $('list-empty');
    empty.hidden = shown.length > 0;
    if (!shown.length) {
      text(empty.querySelector('p'), !torrents.length ? 'Nothing here yet. Drop a torrent in, or search above.'
        : words ? `No download has \u201c${words}\u201d in its name${chip === 'all' ? '' : ' in this group'}.` : 'No downloads in this group right now.');
      empty.querySelector('button').hidden = !torrents.length;
    }
    let waiting = 0;
    const line = new Map(torrents.filter((t) => t.phase === 'queued').map((t) => [t.id, ++waiting]));
    shown.forEach((t, i) => {
      const el = rows.children[i], item = el.firstChild, expanded = open.has(t.id), twist = item.querySelector('.twist');
      item.draggable = ordered();
      item.classList.toggle('picked', t.id === selected || picked.has(t.id));
      item.classList.toggle('many', picked.has(t.id));
      item.setAttribute('aria-selected', String(t.id === selected || picked.has(t.id)));
      item.dataset.phase = t.phase;
      text(item.querySelector('b'), t.name);
      item.querySelector('b').title = t.name;
      twist.disabled = t.phase === 'review';
      twist.setAttribute('aria-expanded', String(expanded));
      twist.setAttribute('aria-label', (expanded ? 'Hide the files of ' : 'Show the files of ') + t.name);
      const need = needed(t, settings, threats), badge = item.querySelector('.need');
      badge.hidden = !need;
      if (need) {
        text(badge, need[0]);
        badge.title = need[1];
      }
      text(item.querySelector('strong'), t.phase === 'metadata' || t.phase === 'review' ? '' : percentText(t));
      const [answer, detail] = when(t, line.get(t.id) || 0), figures = item.querySelectorAll(':scope > span');
      text(item.querySelector('.when span'), answer);
      text(item.querySelector('.when small'), detail);
      item.querySelector('.bar i').style.width = t.progress * 100 + '%';
      text(figures[0], t.live > 0 ? rateText(speedOf(t)) : '—');
      text(figures[1], t.up > 0 ? rateText(t.up) : '—');
      text(figures[2], !t.size ? '—' : t.progress >= 1 ? size(t.size) : `${size(t.done)} of ${size(t.size)}`);
      text(figures[3], t.uploaded > 0 ? size(t.uploaded) : '—');
    });
    $('pause-all').hidden = !torrents.length;
    text($('pause-all'), torrents.some((t) => !isStopped(t)) ? 'Pause all' : 'Resume all');
  }

  $('pause-all').addEventListener('click', () => {
    const pause = torrents.some((t) => !isStopped(t));
    for (const t of torrents) if (t.phase !== 'review' && isStopped(t) !== pause) send(pause ? 'pause' : 'resume', { id: t.id });
  });
  $('list-filter').addEventListener('input', (e) => { words = e.target.value.trim(); draw(); });
  $('list-empty').querySelector('button').addEventListener('click', () => {
    chip = 'all';
    words = $('list-filter').value = '';
    draw();
  });
  for (const head of document.querySelectorAll('#list .columns [data-sort]')) {
    head.firstElementChild.addEventListener('click', () => {
      const key = head.dataset.sort, first = SORTS[key][1];
      // First click sorts, the second turns it around, the third goes back to the queue's own order.
      sort = sort.key !== key ? { key, up: first } : sort.up === first ? { key, up: !first } : { key: '', up: true };
      draw();
    });
  }

  return {
    dragging: () => !!dragged,
    /** The downloads in the order the list shows them. */
    order: () => (shown.length || !torrents.length ? shown : torrents).map((t) => t.id),
    picked: () => [...picked],
    clearPicked() { if (picked.size) { picked.clear(); draw(); } },
    pickAll() { for (const t of shown) picked.add(t.id); draw(); },
    filesOpen: (id) => open.has(id),
    toggleFiles,
    /** Opens a download's files and brings the row into view. */
    showFiles(id) {
      if (!shown.some((t) => t.id === id)) { chip = 'all'; words = $('list-filter').value = ''; }
      toggleFiles(id, true);
      rows.querySelector(`.entry[data-id="${CSS.escape(id)}"]`)?.scrollIntoView({ block: 'nearest' });
    },
    render(state, selectedId) {
      ({ torrents, settings, threats } = state);
      selected = selectedId;
      if (dragged || $('list').hidden) return;
      const left = allDoneIn(state), totals = $('totals').querySelectorAll('dd');
      text(totals[0], rateText(state.session.true > 0 ? state.session.true : state.session.live));
      text(totals[1], rateText(state.session.up));
      text(totals[2], left > 0 && duration(left) ? `in ${duration(left)}, ${clockText(Date.now() + left * 1000)}` : '—');
      text(totals[3], `${torrents.filter((t) => t.phase === 'downloading' || t.phase === 'metadata').length} of ${torrents.length} running`);
      draw();
      for (const [id, list] of open) if (Date.now() - list.asked >= FILES_EVERY) loadFiles(id);
    },
  };
}
