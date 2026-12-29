// The question before a download starts: which files, and is there room for them.
import { $, make, size, text } from './util.js';
import { t as tr, tf } from './i18n.js';

export function createReview({ send, demo }) {
  let current = null, latest = null, files = '';
  const chosen = new Map();         // file number to whether it is ticked
  const postponed = new Set(), answered = new Set();

  const torrent = () => latest?.torrents.find((t) => t.id === current && t.phase === 'review');

  function render(state) {
    latest = state;
    if (!torrent()) {
      current = $('wizard').hidden ? state.torrents.find((t) => t.phase === 'review' && !postponed.has(t.id) && !answered.has(t.id))?.id ?? null : null;
      files = '';
      chosen.clear();
    }
    $('review').hidden = !current;
    if (current) draw(torrent());
  }

  function draw(t) {
    const known = t.files.length > 0;
    text($('r-name'), t.name);
    $('r-warning').hidden = !t.warning;
    text($('r-warning'), tr(t.warning || ''));
    $('r-tools').hidden = !known;
    $('r-watch-row').hidden = !t.plays;
    const key = t.id + t.files.length;
    if (files !== key) {
      files = key;
      for (const f of t.files) chosen.set(f.index, !f.suspect);
      $('r-files').replaceChildren(...(known ? t.files.map(row) : [make('p', 'faint waiting', tr('Getting the file list from people who have it. This usually takes a few seconds.'))]));
    }
    total(t);
  }

  function row(f) {
    const box = make('input'), name = make('span', '', f.name);
    box.type = 'checkbox';
    box.checked = chosen.get(f.index);
    box.addEventListener('change', () => { chosen.set(f.index, box.checked); total(torrent()); });
    name.title = f.name;
    return make('label', 'file' + (f.suspect ? ' suspect' : ''), '', box, name, make('em', '', size(f.size)));
  }

  function total(t) {
    if (!t) return;
    const picked = t.files.filter((f) => chosen.get(f.index)), bytes = picked.reduce((sum, f) => sum + f.size, 0), free = latest.session.free;
    const all = $('r-all'), known = t.files.length > 0, tight = known && free >= 0 && bytes > free;
    all.checked = picked.length === t.files.length;
    all.indeterminate = picked.length > 0 && !all.checked;
    text($('r-count'), tf('{n} of {total} files', { n: picked.length, total: t.files.length }));
    text($('r-space'), free < 0 ? '' : tight ? tf('Will not fit: {free} free', { free: size(free) }) : tf('{free} free', { free: size(free) }));
    $('r-space').classList.toggle('danger', tight);
    $('r-go').disabled = known && !picked.length;
    text($('r-go'), known ? tf('Download {size}', { size: size(bytes) }) : tr('Download everything'));
  }

  function later() {
    if (current) postponed.add(current);
    current = null;
    $('review').hidden = true;
  }

  $('r-all').addEventListener('change', (e) => {
    for (const index of chosen.keys()) chosen.set(index, e.target.checked);
    for (const box of $('r-files').querySelectorAll('input')) box.checked = e.target.checked;
    total(torrent());
  });
  $('r-go').addEventListener('click', () => {
    const t = torrent();
    if (!t) return;
    const picked = t.files.filter((f) => chosen.get(f.index)).map((f) => f.index);
    send('accept', { id: t.id, watch: t.plays && $('r-watch').checked ? 1 : 0 }, t.files.length ? picked.join('\n') : 'all');
    done(t.id);
  });
  $('r-cancel').addEventListener('click', () => {
    if (current) send('remove', { id: current, files: 0 });
    done(current);
  });
  function done(id) {
    answered.add(id);
    if (demo) latest.torrents = latest.torrents.filter((t) => t.id !== id);
    $('r-watch').checked = false;
    current = null;
    $('review').hidden = true;
  }

  return {
    render, later,
    /** Shows the question again for a torrent that was put off. */
    open(id) { postponed.delete(id); answered.delete(id); current = id; files = ''; chosen.clear(); if (latest) render(latest); },
  };
}
