// The list of downloads: what each one is doing, how fast, and when it will be done, in words that need no legend.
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

/** The line that answers "when is it done?" */
function whenText(t, waiting) {
  const left = secondsLeft(t);
  switch (t.phase) {
    case 'downloading': return left > 0 && duration(left) ? `${duration(left)} left  ·  done ${clockText(Date.now() + left * 1000)}` : 'Waiting for data';
    case 'seeding': case 'done':
      return (t.finishedAt ? 'Finished ' + clockText(t.finishedAt) : 'Finished') + (t.active > 0 ? `  ·  took ${duration(t.active)}` : '');
    case 'queued': return `Waiting its turn  ·  ${waiting === 1 ? 'next' : waiting + ' in line'}`;
    default: return t.phaseLabel;
  }
}

function figures(t) {
  const finished = t.progress >= 1, sent = t.uploaded > 0 ? size(t.uploaded) : '0 MB';
  return finished
    ? [['Uploading', t.up > 0 ? rateText(t.up) : '—'], ['Uploaded', sent], ['Shared for', duration(t.shared) || '—']]
    : [['Download', t.live > 0 ? rateText(speedOf(t)) : '—'], ['Upload', t.up > 0 ? rateText(t.up) : '—'], ['Size', t.size ? `${size(t.done)} of ${size(t.size)}` : '—']];
}

export function createDownloads({ send, pick }) {
  const rows = $('list-rows');
  let dragged = null, torrents = [];

  /** One download. Dragging it changes its place in the queue. */
  function row(t) {
    const el = make('div', 'item'), [color, light] = planetOf(t.id);
    el.draggable = true;
    el.dataset.id = t.id;
    el.style.setProperty('--color', color);
    el.style.setProperty('--light', light);
    el.innerHTML = '<div class="head"><i class="planet"></i><b></b></div><div class="when"><strong></strong><span></span></div><div class="bar"><i></i></div>'
      + '<dl><div><dt></dt><dd></dd></div><div><dt></dt><dd></dd></div><div><dt></dt><dd></dd></div></dl>';
    el.firstChild.append(action('', (e) => {
      e.stopPropagation();
      send(isStopped(torrents.find((x) => x.id === t.id)) ? 'resume' : 'pause', { id: t.id });
    }, 'quick'));
    el.addEventListener('click', () => pick(t.id));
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

  $('pause-all').addEventListener('click', () => {
    const pause = torrents.some((t) => !isStopped(t));
    for (const t of torrents) if (t.phase !== 'review' && isStopped(t) !== pause) send(pause ? 'pause' : 'resume', { id: t.id });
  });

  return {
    dragging: () => !!dragged,
    render(state, selectedId) {
      torrents = state.torrents;
      if (dragged || $('list').hidden) return;
      const key = torrents.map((t) => t.id).join(), left = allDoneIn(state), totals = $('totals').querySelectorAll('dd');
      text(totals[0], rateText(state.session.true > 0 ? state.session.true : state.session.live));
      text(totals[1], rateText(state.session.up));
      text(totals[2], left > 0 && duration(left) ? 'in ' + duration(left) : '—');
      if (rows.dataset.key !== key) {
        rows.dataset.key = key;
        rows.replaceChildren(...torrents.map(row));
      }
      let waiting = 0;
      torrents.forEach((t, i) => {
        const el = rows.children[i], stopped = isStopped(t), quick = el.querySelector('.quick');
        el.classList.toggle('picked', t.id === selectedId);
        el.dataset.phase = t.phase;
        text(el.querySelector('b'), t.name);
        el.title = t.name;
        text(el.querySelector('strong'), t.phase === 'metadata' || t.phase === 'review' ? '' : percentText(t));
        text(el.querySelector('.when span'), whenText(t, t.phase === 'queued' ? ++waiting : 0));
        el.querySelector('.bar i').style.width = t.progress * 100 + '%';
        const cells = el.querySelectorAll('dl > div');
        figures(t).forEach(([name, value], n) => { text(cells[n].firstChild, name); text(cells[n].lastChild, value); });
        text(quick, stopped ? '▶' : '❚❚');
        quick.title = stopped ? 'Resume' : 'Pause';
      });
      $('pause-all').hidden = !torrents.length;
      text($('pause-all'), torrents.some((t) => !isStopped(t)) ? 'Pause all' : 'Resume all');
    },
  };
}
