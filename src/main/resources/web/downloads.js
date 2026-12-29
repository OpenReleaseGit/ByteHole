// The list of downloads: what each one is doing, how fast, and when it will be done, in words that need no legend.
import { $, action, duration, make, rateText, size, text } from './util.js';
import { planetOf } from './scene.js';
import { t as tr, tf } from './i18n.js';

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
    case 'downloading': return left > 0 && duration(left) ? [duration(left) + ' ' + tr('left'), tr('done ') + clockText(Date.now() + left * 1000)] : [tr('Waiting for data'), ''];
    case 'seeding': case 'done':
      return [tr('Finished') + (t.finishedAt ? ' ' + clockText(t.finishedAt) : ''), t.active > 0 ? tr('took ') + duration(t.active) : ''];
    case 'queued': return [tr('Waiting its turn'), waiting === 1 ? tr('next up') : waiting + tr(' in line')];
    case 'rebuilding': return [tr(t.verdict?.headline || t.phaseLabel), ''];
    default: return [tr(t.phaseLabel), ''];
  }
}

/** What a download needs from you: the button, what it explains, and the command it sends. Without a command it opens the details. */
function needed(t, settings, threats) {
  if (threats.some((a) => a.torrent === t.id)) return [tr('Review alert'), tr('Defender stepped in on one of its files.'), null];
  if (t.outside) return [tr('Move'), tf('Saved in {from}. Moves it to {to} without downloading anything again.', { from: t.saveDir, to: settings.downloadDir }), 'relocate'];
  if (t.oldCopy) return [tr('Delete old copy'), tf('It was moved here. The old files are still in {path}.', { path: t.oldCopy }), null];
  if (t.phase === 'review') return [tr('Choose files'), tr('It starts once you choose what to download.'), null];
  if (t.phase === 'failed') return [tr('Try again'), t.error || tr('It was stopped by an error.'), 'resume'];
  return null;
}

export function createDownloads({ send, pick, open, close, details }) {
  const rows = $('list-rows');
  let dragged = null, openId = null, torrents = [], settings = {}, threats = [];

  /** One download. Dragging it changes its place in the queue. */
  function row(t) {
    const el = make('div', 'item'), [color, light] = planetOf(t.id);
    el.draggable = true;
    el.dataset.id = t.id;
    el.style.setProperty('--color', color);
    el.style.setProperty('--light', light);
    el.innerHTML = '<div class="name"><svg class="fold" viewBox="0 0 24 24"><path d="m9 6 6 6-6 6"/></svg><i class="planet"></i><b></b></div><div class="done"><strong></strong><div class="bar"><i></i></div></div>'
      + '<div class="when"><span></span><small></small></div><span></span><span></span><span class="extra"></span><span class="extra"></span><div class="act"></div>';
    el.append(action('', (e) => {
      e.stopPropagation();
      send(isStopped(torrents.find((x) => x.id === t.id)) ? 'resume' : 'pause', { id: t.id });
    }, 'quick'));
    el.querySelector('.act').append(action('', (e) => {
      e.stopPropagation();
      const need = needed(torrents.find((x) => x.id === t.id), settings, threats);
      if (need?.[2]) send(need[2], { id: t.id });
      else pick(t.id);
    }));
    el.addEventListener('click', () => (openId === t.id ? close() : open(t.id)));
    el.addEventListener('dragstart', (e) => { dragged = el; el.classList.add('dragged'); e.dataTransfer.effectAllowed = 'move'; });
    el.addEventListener('dragover', (e) => {
      if (!dragged || dragged === el) return;
      e.preventDefault();
      const box = el.getBoundingClientRect();
      el[e.clientY < box.top + box.height / 2 ? 'before' : 'after'](dragged);
    });
    el.addEventListener('dragend', () => {
      el.classList.remove('dragged');
      const place = [...rows.children].indexOf(el);
      dragged = null;
      rows.dataset.key = '';
      send('move', { id: t.id, place });
    });
    return el;
  }

  /** The files of the download that is open, under its row. */
  function drawFiles(el, t) {
    let box = el.querySelector('.files');
    if (t.id !== openId || !t.files.length) return box?.remove();
    const key = t.files.length + ':' + t.files.at(-1).name;
    if (!box || box.dataset.key !== key) {
      box?.remove();
      box = make('div', 'files', '', make('header', '', '', make('span'), action('Details', details, 'ghost')), make('div', 'parts', '', ...t.files.map((f) => part(t, f))));
      box.dataset.key = key;
      box.addEventListener('click', (e) => e.stopPropagation());
      // Dragging is for the row; in here it would get in the way of scrolling.
      box.addEventListener('pointerenter', () => { el.draggable = false; });
      box.addEventListener('pointerleave', () => { el.draggable = true; });
      el.append(box);
      el.scrollIntoView({ block: 'nearest' });
    }
    text(box.querySelector('header span'), tf('{n} of {total} files', { n: t.files.filter((f) => f.wanted).length, total: t.files.length }));
    box.querySelector('header button').hidden = !$('detail').hidden;
    const lines = box.querySelector('.parts').children;
    t.files.forEach((f, i) => {
      const line = lines[i], check = line.querySelector('input'), share = f.size ? f.done / f.size : 0;
      if (document.activeElement !== check) check.checked = f.wanted;
      line.classList.toggle('skipped', !f.wanted);
      line.querySelector('.bar i').style.width = share * 100 + '%';
      text(line.children[3], Math.floor(share * 100) + '%');
      text(line.children[4], size(f.size));
    });
  }

  /** One file, with the folder it is in. A folder that holds the whole torrent says nothing new. */
  function part(t, f) {
    const path = f.name.split(/[\\/]/), name = path.pop(), check = make('input');
    if (path[0] === t.name) path.shift();
    check.type = 'checkbox';
    check.addEventListener('change', () => send('want', { id: t.id, index: f.index, on: check.checked ? 1 : 0 }));
    const line = make('label', 'part' + (f.suspect ? ' suspect' : ''), '', check, make('span', '', '', make('b', '', name), make('small', '', path.join(' / '))), make('div', 'bar', '', make('i')), make('em'), make('em'));
    line.title = f.name;
    return line;
  }

  $('pause-all').addEventListener('click', () => {
    const pause = torrents.some((t) => !isStopped(t));
    for (const t of torrents) if (t.phase !== 'review' && isStopped(t) !== pause) send(pause ? 'pause' : 'resume', { id: t.id });
  });

  return {
    dragging: () => !!dragged,
    render(state, selectedId) {
      ({ torrents, settings, threats } = state);
      openId = selectedId;
      if (dragged || $('list').hidden) return;
      const key = torrents.map((t) => t.id).join(), left = allDoneIn(state), totals = $('totals').querySelectorAll('dd');
      text(totals[0], rateText(state.session.true > 0 ? state.session.true : state.session.live));
      text(totals[1], rateText(state.session.up));
      text(totals[2], left > 0 && duration(left) ? tf('in {time}, {clock}', { time: duration(left), clock: clockText(Date.now() + left * 1000) }) : '—');
      text(totals[3], tf('{n} of {total} running', { n: torrents.filter((t) => t.phase === 'downloading' || t.phase === 'metadata').length, total: torrents.length }));
      if (rows.dataset.key !== key) {
        rows.dataset.key = key;
        rows.replaceChildren(...torrents.map(row));
      }
      $('list').classList.toggle('acting', torrents.some((t) => needed(t, settings, threats)));
      let waiting = 0;
      torrents.forEach((t, i) => {
        const el = rows.children[i], stopped = isStopped(t), quick = el.querySelector('.quick');
        el.classList.toggle('picked', t.id === selectedId);
        el.dataset.phase = t.phase;
        text(el.querySelector('.name b'), t.name);
        el.querySelector('.name').title = t.name;
        drawFiles(el, t);
        const need = needed(t, settings, threats), button = el.querySelector('.act button');
        button.hidden = !need;
        if (need) {
          text(button, need[0]);
          button.title = need[1];
        }
        text(el.querySelector('strong'), t.phase === 'metadata' || t.phase === 'review' ? '' : percentText(t));
        const [answer, detail] = when(t, t.phase === 'queued' ? ++waiting : 0), figures = el.querySelectorAll(':scope > span');
        text(el.querySelector('.when span'), answer);
        text(el.querySelector('.when small'), detail);
        el.querySelector('.done .bar i').style.width = t.progress * 100 + '%';
        text(figures[0], t.live > 0 ? rateText(speedOf(t)) : '—');
        text(figures[1], t.up > 0 ? rateText(t.up) : '—');
        text(figures[2], !t.size ? '—' : t.progress >= 1 ? size(t.size) : tf('{done} of {size}', { done: size(t.done), size: size(t.size) }));
        text(figures[3], t.uploaded > 0 ? size(t.uploaded) : '—');
        text(quick, stopped ? '▶' : '❚❚');
        quick.title = stopped ? tr('Resume') : tr('Pause');
      });
      $('pause-all').hidden = !torrents.length;
      text($('pause-all'), torrents.some((t) => !isStopped(t)) ? tr('Pause all') : tr('Resume all'));
    },
  };
}
