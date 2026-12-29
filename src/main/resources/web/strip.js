// The window's other shapes: the small floating hole, the dock at the top of the screen, and the dock tucked away to
// just its black hole. The Windows shell resizes the window; this decides what is drawn in it.
import { $, duration, rateText, text } from './util.js';
import { allDoneIn, isStopped, percentText, secondsLeft, speedOf } from './downloads.js';
import { t as tr, tf } from './i18n.js';

const TURN = 5000;   // how long each download is shown before the next one
const VIEWS = { mini: 'mini', dock: 'bare', tuck: 'bare' };
const CLASSES = { mini: 'mini', dock: 'strip', tuck: 'tucked' };

export function createStrip({ send, shell, scene, fullView, set }) {
  let shape = 'full', state = null, shown = '', turnedAt = 0;

  /** Draws the page for a window that has just taken this shape. */
  function wear(next) {
    const back = shape !== 'full' && next === 'full';
    shape = next;
    document.body.classList.remove('falling', ...Object.values(CLASSES));
    if (CLASSES[next]) document.body.classList.add(CLASSES[next]);
    scene.setView(VIEWS[next] || fullView());
    if (back) scene.burst();
    if (state) render(state);
  }

  /** Asks for a shape. In the app the shell changes the window first and then calls `shape`. */
  async function become(next) {
    if (await shell('shape:' + next) === null) wear(next);
  }

  /** The planets fall into the hole, the window closes in around it, and what is left flies to the top of the screen. */
  function dock() {
    if (shape !== 'full') return;
    const at = scene.center(), box = $('space').getBoundingClientRect(), x = box.left + at.x, y = box.top + at.y, r = window.devicePixelRatio || 1;
    document.body.classList.add('falling');
    scene.fall();
    if (window.bhShell) shell(`dock:${Math.round(x * r)},${Math.round(y * r)}`);
    else setTimeout(() => wear('dock'), 650);
  }

  /** What the bar says about everything together: a headline, the figures, and how far along it all is. */
  function overall(s) {
    const busy = s.torrents.filter((t) => t.phase === 'downloading' || t.phase === 'metadata');
    const open = s.torrents.filter((t) => t.progress < 1 && t.size > 0), left = duration(allDoneIn(s));
    const total = open.reduce((sum, t) => sum + t.size, 0), done = open.reduce((sum, t) => sum + t.done, 0);
    if (s.session.guarded) return [tr('Your VPN is off, so everything is paused'), '', total ? done / total : 0];
    if (!s.torrents.length) return [tr('Nothing downloading'), '', 0];
    if (!open.length && !busy.length) return [tr('All downloads finished'), s.session.up > 0 ? '↑ ' + rateText(s.session.up) : '', 1];
    if (!busy.length) return [tr('Paused'), '', total ? done / total : 0];
    const speed = s.session.true > 0 ? s.session.true : s.session.live;
    return [tf('{n} downloading', { n: busy.length }), [rateText(speed), left && left + ' ' + tr('left')].filter(Boolean).join('  ·  '), total ? done / total : 0];
  }
  function one(t) {
    const left = duration(secondsLeft(t));
    return [t.name, t.phase === 'downloading' ? [percentText(t), rateText(speedOf(t)), left && left + ' ' + tr('left')].filter(Boolean).join('  ·  ') : tr(t.phaseLabel), t.progress];
  }

  function render(next) {
    state = next;
    const stopped = !state.torrents.some((x) => !isStopped(x));
    for (const pause of document.querySelectorAll('[data-strip=pause]')) {
      pause.title = stopped ? tr('Resume all') : tr('Pause all');
      pause.querySelector('path').setAttribute('d', stopped ? 'M8 5v14l11-7z' : 'M9 6v12M15 6v12');
    }
    if (shape !== 'dock') return;
    const cycling = state.settings.dockShows === 'cycle' && !state.session.guarded;
    const turns = cycling ? ['', ...state.torrents.filter((t) => t.phase === 'downloading' || t.phase === 'metadata').map((t) => t.id)] : [''];
    const now = performance.now();
    if (!turns.includes(shown) || now - turnedAt > TURN && turns.length > 1) {
      shown = turns[(turns.indexOf(shown) + 1) % turns.length];
      turnedAt = now;
      const box = $('strip-text');
      box.classList.remove('next');
      void box.offsetWidth;
      box.classList.add('next');
    }
    const t = state.torrents.find((x) => x.id === shown), [title, stat, progress] = t ? one(t) : overall(state);
    const box = $('strip-text');
    text(box.querySelector('b'), title);
    text(box.querySelector('span'), stat);
    box.querySelector('.bar i').style.width = progress * 100 + '%';
    const shows = document.querySelector('[data-strip=shows]');
    shows.classList.toggle('on', state.settings.dockShows === 'cycle');
    shows.title = state.settings.dockShows === 'cycle' ? tr('Showing each download in turn. Click for overall status only.') : tr('Showing overall status. Click to show each download in turn.');
  }

  const BUTTONS = {
    shows: () => { set('dockShows', state.settings.dockShows === 'cycle' ? 'overall' : 'cycle'); shown = ''; render(state); },
    pause: () => {
      const pause = state.torrents.some((t) => !isStopped(t));
      for (const t of state.torrents) if (t.phase !== 'review' && isStopped(t) !== pause) send(pause ? 'pause' : 'resume', { id: t.id });
    },
    tuck: () => become('tuck'),
    dock: () => become('dock'),
    open: () => become('full'),
    close: () => shell('hide'),
  };
  $('mini-bar').addEventListener('click', (e) => BUTTONS[e.target.closest('button')?.dataset.strip]?.());
  // Anywhere else on the bar opens the window. The tucked hole opens the bar again.
  document.addEventListener('click', (e) => {
    if (shape !== 'dock' && shape !== 'tuck') return;
    e.stopPropagation();
    if (shape === 'tuck') return become('dock');
    (BUTTONS[e.target.closest('button')?.dataset.strip] || BUTTONS.open)();
  }, true);

  return { dock, become, render, shape: wear, current: () => shape };
}
