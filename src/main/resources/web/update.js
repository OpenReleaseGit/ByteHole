// In-app updater UI: quiet home-page update chip, live download progress, active-download confirmation, and Settings card.
import { $, action, make, size, text } from './util.js';
import { t, tf } from './i18n.js';

export function createUpdater({ toast, demo, onStateChange }) {
  let status = demo
    ? { can: true, version: '2.12.0', state: 'idle', done: 0, error: '', checked: Date.now(), problem: '', holding: 0,
        latest: { version: '2.13.0', size: 96e6, notes: t('qBittorrent Python search plugins and in-app updates.'), source: 'github-release', publishedAt: '' } }
    : null;
  let checking = false, wantInstall = false, confirmHolding = 0, restarting = false, timer = 0;

  const chip = $('update-chip');
  const card = $('update-card');
  const veil = $('updating-veil');

  const isDownloading = (s) => s?.state === 'downloading';
  const isReady = (s) => s?.state === 'ready';
  const isRestarting = (s) => restarting || s?.state === 'restarting';

  async function post(op, query = {}) {
    if (demo) return null;
    const qs = new URLSearchParams(query).toString();
    const url = '/api/update-' + op + (qs ? '?' + qs : '');
    const reply = await fetch(url, { method: 'POST', headers: { 'X-ByteHole': '1' } }).catch(() => null);
    if (!reply) return { error: t('Could not reach ByteHole.') };
    const data = await reply.json().catch(() => ({}));
    if (!reply.ok && !data.error) data.error = t('Update request failed.');
    return data;
  }

  async function refresh() {
    if (demo) { render(); return; }
    try {
      const reply = await fetch('/api/update');
      if (!reply.ok) return;
      const next = await reply.json();
      const wasDownloading = isDownloading(status);
      status = next;
      render();
      onStateChange?.();
      if (wasDownloading && isReady(status) && wantInstall) {
        wantInstall = false;
        await triggerInstall(false);
      }
    } catch {
      // Service is restarting or busy.
    } finally {
      schedule();
    }
  }

  function schedule() {
    clearTimeout(timer);
    if (isRestarting(status) || demo) return;
    timer = setTimeout(refresh, isDownloading(status) ? 900 : 30000);
  }

  async function look() {
    if (demo || isRestarting(status)) return;
    const next = await post('look');
    if (next && !next.error) {
      status = next;
      render();
      onStateChange?.();
    }
    schedule();
  }

  async function checkNow() {
    if (checking || isRestarting(status)) return;
    checking = true;
    render();
    onStateChange?.();
    if (demo) {
      checking = false;
      toast(t('ByteHole is up to date (demo).'));
      render();
      onStateChange?.();
      return;
    }
    const next = await post('check');
    checking = false;
    if (next?.error) {
      toast(next.error);
      await refresh();
    } else if (next) {
      status = next;
      if (status.latest?.version) toast(tf('Update v{version} is available.', { version: status.latest.version }));
      else toast(tf('ByteHole v{version} is up to date.', { version: status.version }));
      render();
      onStateChange?.();
    }
    schedule();
  }

  async function startDownload() {
    if (isRestarting(status)) return;
    if (demo) {
      status = { ...status, state: 'downloading', done: 43e6 };
      render();
      setTimeout(() => { status = { ...status, state: 'ready', done: status.latest.size }; render(); }, 1200);
      return;
    }
    wantInstall = true;
    confirmHolding = 0;
    const next = await post('download');
    if (next?.error) {
      wantInstall = false;
      toast(next.error);
      await refresh();
      return;
    }
    if (next) {
      status = next;
      render();
      onStateChange?.();
      if (isReady(status)) {
        wantInstall = false;
        await triggerInstall(false);
      }
    }
    schedule();
  }

  async function triggerInstall(force) {
    if (isRestarting(status)) return;
    if (demo) {
      restarting = true;
      render();
      setTimeout(() => { restarting = false; render(); }, 2000);
      return;
    }
    const res = await post('restart', force ? { force: '1' } : {});
    if (res?.error) {
      toast(res.error);
      return;
    }
    if (res?.restarting) {
      restarting = true;
      confirmHolding = 0;
      card.hidden = true;
      render();
      return;
    }
    if (res?.holding > 0) {
      confirmHolding = res.holding;
      card.hidden = false;
      render();
    }
  }

  function percent() {
    const total = status?.latest?.size || 0;
    if (isReady(status)) return 100;
    if (total <= 0) return 0;
    return Math.max(0, Math.min(100, Math.round(((status?.done || 0) / total) * 100)));
  }

  function render() {
    if (!chip || !card || !veil) return;
    const targetVer = status?.latest?.version || '';
    if (isRestarting(status)) {
      text($('updating-title'), t('Updating ByteHole…'));
      text($('updating-detail'), targetVer
        ? tf('Installing v{version}. ByteHole will reopen automatically.', { version: targetVer })
        : t('Installing the update. ByteHole will reopen automatically.'));
      veil.hidden = false;
    } else {
      veil.hidden = true;
    }

    const show = !!(status && status.can && (targetVer || isDownloading(status) || isReady(status)));
    chip.hidden = !show;
    if (!show) {
      card.hidden = true;
      return;
    }

    const pct = percent();
    chip.dataset.state = isDownloading(status) ? 'downloading' : isReady(status) ? 'ready' : 'available';
    chip.style.setProperty('--pct', pct + '%');
    const label = isDownloading(status)
      ? tf('Updating {n}%', { n: pct })
      : isReady(status)
        ? tf('Install v{version}', { version: targetVer })
        : tf('Update to v{version}', { version: targetVer });
    text($('update-label'), label);
    chip.setAttribute('aria-expanded', String(!card.hidden));

    if (!card.hidden) renderCard();
  }

  function renderCard() {
    const latest = status.latest || {};
    const targetVer = latest.version || '';
    const pct = percent();
    const parts = [];
    const heading = isDownloading(status)
      ? tf('Downloading v{version}…', { version: targetVer })
      : isReady(status)
        ? tf('ByteHole v{version} is ready', { version: targetVer })
        : tf('ByteHole v{version} is available', { version: targetVer });
    parts.push(make('h3', '', heading));

    const sourceLabel = latest.source === 'main' ? t('Main branch build') : t('GitHub Release');
    parts.push(make('p', 'faint', tf('Installed v{from} → v{to}  ·  {source}', { from: status.version, to: targetVer, source: sourceLabel })));

    if (isDownloading(status)) {
      const bar = make('div', 'bar', '', make('i'));
      bar.firstChild.style.width = pct + '%';
      const detail = latest.size > 0
        ? tf('{n}%  ·  {done} of {size}', { n: pct, done: size(status.done || 0), size: size(latest.size) })
        : size(status.done || 0);
      parts.push(bar, make('p', 'faint', detail));
    }

    if (latest.notes) {
      parts.push(make('pre', 'update-notes', latest.notes));
    }

    if (status.error) {
      parts.push(make('p', 'warning', status.error));
    }

    if (confirmHolding > 0) {
      const warn = make('div', 'warning confirm', '',
        make('p', '', tf(confirmHolding === 1 ? '{n} active download is running. ByteHole will save progress and resume after restarting.' : '{n} active downloads are running. ByteHole will save progress and resume after restarting.', { n: confirmHolding })),
        make('span', 'pair', '',
          action(t('Update now'), () => triggerInstall(true), 'primary'),
          action(t('Wait'), () => { confirmHolding = 0; card.hidden = true; render(); }, 'ghost')));
      parts.push(warn);
    } else if (!isDownloading(status)) {
      const buttons = make('span', 'pair');
      if (isReady(status)) {
        buttons.append(action(t('Restart & update'), () => triggerInstall(false), 'primary'));
      } else {
        buttons.append(action(t('Download & install'), () => startDownload(), 'primary'));
      }
      buttons.append(action(t('Later'), () => { card.hidden = true; render(); }, 'ghost'));
      parts.push(buttons);
    }

    card.replaceChildren(...parts);
  }

  function settingsKey() {
    if (!status) return 'none' + checking;
    return [status.can, status.version, status.latest?.version || '', status.state, percent(), status.error, status.problem, status.checked, checking].join('|');
  }

  function renderSettingsRow(field) {
    const version = status?.version ? `v${status.version}` : t('Unknown version');
    const targetVer = status?.latest?.version || '';
    let hint = version;
    if (checking) hint = tf('{version}  ·  Checking GitHub for updates…', { version });
    else if (isDownloading(status)) hint = tf('{version}  ·  Downloading v{next} ({n}%)', { version, next: targetVer, n: percent() });
    else if (isReady(status)) hint = tf('{version}  ·  v{next} downloaded and ready to install', { version, next: targetVer });
    else if (targetVer) hint = tf('{version}  ·  v{next} is available', { version, next: targetVer });
    else if (status?.error) hint = `${version}  ·  ${t(status.error)}`;
    else if (status?.problem) hint = `${version}  ·  ${t(status.problem)}`;
    else if (status?.checked) hint = tf('{version}  ·  Up to date (checked {time})', { version, time: new Date(status.checked).toLocaleTimeString([], { hour: 'numeric', minute: '2-digit' }) });

    const row = field(t('Updates'), hint);
    const buttons = make('span', 'pair');
    if (status?.can) {
      if (isReady(status)) {
        buttons.append(action(tf('Install v{version}', { version: targetVer }), () => triggerInstall(false), 'primary'));
      } else if (targetVer && !isDownloading(status)) {
        buttons.append(action(tf('Update to v{version}', { version: targetVer }), () => startDownload(), 'primary'));
      }
      const checkBtn = action(checking ? t('Checking…') : t('Check now'), () => checkNow(), 'ghost');
      checkBtn.disabled = checking || isDownloading(status);
      buttons.append(checkBtn);
    }
    row.append(buttons);
    return row;
  }

  chip?.addEventListener('click', () => {
    card.hidden = !card.hidden;
    render();
  });

  addEventListener('focus', () => look());

  refresh().then(() => look());

  return {
    closeCard: () => { if (card && !card.hidden) { card.hidden = true; render(); } },
    isCardOpen: () => !!(card && !card.hidden),
    settingsKey,
    renderSettingsRow,
    checkNow,
  };
}
