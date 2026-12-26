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

/** What a download needs from you: the button, what it explains, and the command it sends. Without a command it opens the details. */
function needed(t, settings, alerts) {
  if (alerts.some((a) => a.torrent === t.id)) return ['Review alert', 'Defender stepped in on one of its files.', null];
  if (t.outside) return ['Move', `Saved in ${t.saveDir}. Moves it to ${settings.downloadDir} without downloading anything again.`, 'relocate'];
  if (t.oldCopy) return ['Delete old copy', `It was moved here. The old files are still in ${t.oldCopy}.`, null];
  if (t.phase === 'review') return ['Choose files', 'It starts once you choose what to download.', null];
  if (t.phase === 'failed') return ['Try again', t.error || 'It was stopped by an error.', 'resume'];
  return null;
}

export function createDownloads({ send, pick }) {
  const rows = $('list-rows');
  let dragged = null, torrents = [], settings = {}, alerts = [];

  /** One download. Dragging it changes its place in the queue. */
  function row(t) {
    const el = make('div', 'item'), [color, light] = planetOf(t.id);
    el.draggable = true;
    el.dataset.id = t.id;
    el.style.setProperty('--color', color);
    el.style.setProperty('--light', light);
    el.innerHTML = '<div class="name"><i class="planet"></i><b></b></div><div class="done"><strong></strong><div class="bar"><i></i></div></div>'
      + '<div class="when"><span></span><small></small></div><span></span><span></span><span class="extra"></span><span class="extra"></span><div class="act"></div>';
    el.append(action('', (e) => {
      e.stopPropagation();
      send(isStopped(torrents.find((x) => x.id === t.id)) ? 'resume' : 'pause', { id: t.id });
    }, 'quick'));
    el.querySelector('.act').append(action('', (e) => {
      e.stopPropagation();
      const need = needed(torrents.find((x) => x.id === t.id), settings, alerts);
      if (need?.[2]) send(need[2], { id: t.id });
      else pick(t.id);
    }));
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
      ({ torrents, settings, threats: alerts } = state);
      if (dragged || $('list').hidden) return;
      const key = torrents.map((t) => t.id).join(), left = allDoneIn(state), totals = $('totals').querySelectorAll('dd');
      text(totals[0], rateText(state.session.true > 0 ? state.session.true : state.session.live));
      text(totals[1], rateText(state.session.up));
      text(totals[2], left > 0 && duration(left) ? `in ${duration(left)}, ${clockText(Date.now() + left * 1000)}` : '—');
      text(totals[3], `${torrents.filter((t) => t.phase === 'downloading' || t.phase === 'metadata').length} of ${torrents.length} running`);
      if (rows.dataset.key !== key) {
        rows.dataset.key = key;
        rows.replaceChildren(...torrents.map(row));
      }
      $('list').classList.toggle('acting', torrents.some((t) => needed(t, settings, alerts)));
      let waiting = 0;
      torrents.forEach((t, i) => {
        const el = rows.children[i], stopped = isStopped(t), quick = el.querySelector('.quick');
        el.classList.toggle('picked', t.id === selectedId);
        el.dataset.phase = t.phase;
        text(el.querySelector('b'), t.name);
        el.title = t.name;
        const need = needed(t, settings, alerts), button = el.querySelector('.act button');
        button.hidden = !need;
        if (need) {
          text(button, need[0]);
          button.title = need[1];
        }
        text(el.querySelector('strong'), t.phase === 'metadata' || t.phase === 'review' ? '' : percentText(t));
        const [answer, detail] = when(t, t.phase === 'queued' ? ++waiting : 0), figures = el.querySelectorAll(':scope > span');
        text(el.querySelector('.when span'), answer);
        text(el.querySelector('.when small'), detail);
        el.querySelector('.bar i').style.width = t.progress * 100 + '%';
        text(figures[0], t.live > 0 ? rateText(speedOf(t)) : '—');
        text(figures[1], t.up > 0 ? rateText(t.up) : '—');
        text(figures[2], !t.size ? '—' : t.progress >= 1 ? size(t.size) : `${size(t.done)} of ${size(t.size)}`);
        text(figures[3], t.uploaded > 0 ? size(t.uploaded) : '—');
        text(quick, stopped ? '▶' : '❚❚');
        quick.title = stopped ? 'Resume' : 'Pause';
      });
      $('pause-all').hidden = !torrents.length;
      text($('pause-all'), torrents.some((t) => !isStopped(t)) ? 'Pause all' : 'Resume all');
    },
  };
}
