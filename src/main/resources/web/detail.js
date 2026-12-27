// The panel for one download: what it is doing, the figures that matter in that state, and the one thing you most likely want to do.
import { $, action, duration, make, rateText, size, text } from './util.js';
import { clockText, isStopped, percentText, secondsLeft } from './downloads.js';

/** Enough of the file, from its start, for a player to open it and stay ahead. */
export const PLAY_FROM = 0.03;

const isFinished = (t) => t.phase === 'seeding' || t.phase === 'done' || t.progress >= 1;

/** The figures for a download, in groups, fitted to what it is doing: a finished one has no live speed worth a row. */
function figures(t) {
  const average = t.average > 0 && ['Average speed', rateText(t.average)];
  const matching = (t.helping || t.matching) && ['Matching torrents', t.helping ? t.helping + ' helping' : 'checking ' + t.matching];
  const borrowed = t.merged > 0 && ['Came from them', size(t.merged)];
  if (isFinished(t)) {
    const sharing = t.phase === 'seeding';
    return [
      ['Transfer', [['Size', size(t.size)], average, ['Uploaded', size(t.uploaded)], ['Ratio', t.size > 0 ? (t.uploaded / t.size).toFixed(2) : '—'],
        sharing && ['Uploading now', rateText(t.up)], borrowed]],
      sharing && ['Swarm', [['Peers', `${t.connected} connected`], ['Seeds', `${t.swarmSeeds} known`]]],
      ['Time', [['Finished', t.finishedAt ? clockText(t.finishedAt) : '—'], ['Took', duration(t.active) || '—'], t.shared > 0 && ['Shared for', duration(t.shared)]]],
    ];
  }
  if (t.phase === 'downloading' || t.phase === 'metadata') {
    const left = secondsLeft(t);
    return [
      ['Transfer', [['True speed', t.true > 0 ? rateText(t.true) : '—'], ['Live speed', rateText(t.live)], average, ['Uploading', rateText(t.up)],
        ['Uploaded', size(t.uploaded)], t.wasted > 1e6 && ['Wasted data', size(t.wasted)]]],
      ['Swarm', [['Peers', `${t.connected} connected, ${t.offering} sending`], ['Seeds', `${t.seeds} here, ${t.swarmSeeds} known`], matching, borrowed]],
      ['Time', [['Time left', duration(left) || '—'], ['Finishes', left > 0 && duration(left) ? clockText(Date.now() + left * 1000) : '—'], ['Time spent', duration(t.active) || '—']]],
    ];
  }
  return [
    ['Transfer', [['Downloaded', t.size ? `${size(t.done)} of ${size(t.size)}` : '—'], average, t.uploaded > 0 && ['Uploaded', size(t.uploaded)], borrowed]],
    t.swarmSeeds > 0 && ['Swarm', [['Seeds', `${t.swarmSeeds} known`]]],
    ['Time', [['Time spent', duration(t.active) || '—']]],
  ];
}

/** What needs saying about a download, most urgent first: [level, title, words, buttons as [label, command]]. */
function notes(t, state) {
  const alerts = state.threats.filter((a) => a.torrent === t.id), list = [];
  if (alerts.length) {
    list.push(['bad', 'Defender stepped in', alerts.map((a) => `Defender ${a.gone ? 'removed' : 'blocked'} ${a.file.split(/[\\/]/).pop()} (${a.threat}).`).join(' ')
      + ' Leave it if you do not know the file. If you are sure it is safe, restore it in Windows Security, then check the files again. Checking without restoring downloads it again.',
    [['Open Windows Security', 'defender'], ['Check files again', 'recheck'], ['Dismiss', 'alert-dismiss']]]);
  }
  if (t.warning) list.push(['bad', 'Take care with this one', t.warning, []]);
  if (t.error) list.push(['blocked', 'Stopped by an error', t.error, []]);
  else if (t.verdict) list.push([t.verdict.level, t.verdict.headline, t.verdict.detail, []]);
  if (t.outside) list.push(['warn', 'Saved outside the ByteHole folder', `It is in ${t.saveDir}. Moving it downloads nothing again.`, [['Move to ByteHole folder', 'relocate']]]);
  if (t.oldCopy) {
    list.push(['info', 'The old copy is still there', `Moved and checked. ByteHole no longer needs the copy in ${t.oldCopy}. Keep it if another torrent app still uses it.`,
      [['Delete old copy', 'delete-old']]]);
  }
  return list;
}

export function createDetail({ send, play, chooseFiles, more }) {
  let current = null, main = null, second = null;

  /** The main button and the one beside it: [label, what it does, whether it is switched off]. */
  function buttons(t) {
    const id = t.id, stopped = isStopped(t), finished = isFinished(t);
    const open = ['Open folder', () => send('open', { id })];
    const toggle = finished ? [t.phase === 'seeding' ? 'Stop sharing' : 'Share again', () => send(t.phase === 'seeding' ? 'pause' : 'resume', { id })]
      : [stopped ? 'Resume' : 'Pause', () => send(stopped ? 'resume' : 'pause', { id })];
    if (t.phase === 'review') return [['Choose files', () => chooseFiles(id)], null];
    if (t.phase === 'failed') return [['Try again', () => send('resume', { id })], open];
    if (t.plays) {
      const playable = t.ready >= PLAY_FROM, watching = t.watch || finished;
      return [[playable ? 'Play' : watching ? `Ready to play soon (${Math.floor(Math.max(0, t.ready) * 100)}%)` : 'Watch while downloading', () => play(t), watching && !playable],
        finished ? open : toggle];
    }
    return finished ? [open, toggle] : [toggle, open];
  }

  /** The download's speed over its whole life, with its true average as a line across. */
  function drawSpeeds(t) {
    const canvas = $('d-speeds'), points = t.speeds;
    // A flat line at nothing says nothing.
    const worth = points.length >= 3 && Math.max(...points) > 0;
    $('d-speeds-box').hidden = !worth;
    if (!worth) return;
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

  function render(state, t) {
    current = t || null;
    if (!t) return;
    text($('d-phase'), t.phaseLabel);
    $('d-phase').dataset.phase = t.phase;
    text($('d-name'), t.name);
    $('d-bar').style.width = t.progress * 100 + '%';
    text($('d-percent'), t.phase === 'metadata' || t.phase === 'review' ? '—' : percentText(t));
    text($('d-size'), !t.size ? '' : isFinished(t) ? size(t.size) : `${size(t.done)} of ${size(t.size)}`);

    [main, second] = buttons(t);
    text($('d-main'), main[0]);
    $('d-main').disabled = !!main[2];
    // A long label takes the row to itself, and the other two share the next one.
    $('d-actions').classList.toggle('stacked', main[0].length > 14);
    $('d-second').hidden = !second;
    if (second) text($('d-second'), second[0]);

    // Callouts are rebuilt only when what they say changes, so a button in one is not swapped out under the pointer.
    const said = notes(t, state), box = $('d-notes'), key = JSON.stringify(said);
    box.hidden = !said.length;
    if (box.dataset.key !== key) {
      box.dataset.key = key;
      box.replaceChildren(...said.map(([level, title, words, acts]) => {
        const body = make('div', '', '', make('b', '', title), make('p', '', words));
        if (acts.length) body.append(make('span', 'pair', '', ...acts.map(([label, op]) => action(label, () => send(op, { id: t.id })))));
        const note = make('div', 'callout', '', make('i', 'dot'), body);
        note.dataset.level = level;
        if (level === 'bad' || level === 'blocked') note.setAttribute('role', 'alert');
        return note;
      }));
    }

    const groups = figures(t).filter(Boolean).map(([title, rows]) => [title, rows.filter(Boolean)]), shape = groups.map(([title, rows]) => title + rows.map((r) => r[0])).join('|');
    const list = $('d-figures');
    if (list.dataset.key !== shape) {
      list.dataset.key = shape;
      list.replaceChildren(...groups.map(([title, rows]) => make('section', '', '', make('h3', '', title),
        make('dl', '', '', ...rows.map(([name]) => make('div', '', '', make('dt', '', name), make('dd')))))));
    }
    groups.forEach(([, rows], g) => rows.forEach(([, value], i) => text(list.children[g].querySelectorAll('dd')[i], value)));

    drawSpeeds(t);
    text($('d-where'), 'Saved in ' + t.saveDir);
  }

  $('d-main').addEventListener('click', () => current && main?.[1]());
  $('d-second').addEventListener('click', () => current && second?.[1]());
  $('d-more').addEventListener('click', () => current && more(current, $('d-more')));

  return { render };
}
