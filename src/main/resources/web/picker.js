// The folder picker: drives and usual places on the left, the folders of the current place on the right.
import { $, action, make, size, text } from './util.js';
import { t, tf } from './i18n.js';

/** Where downloads end up inside a chosen folder. The service applies the same rule. */
export function byteHoleIn(path) {
  if (/[\\/]bytehole[\\/]?$/i.test(path)) return path;
  const mark = path.includes('\\') ? '\\' : '/';
  return (path.endsWith(mark) ? path : path + mark) + 'ByteHole';
}

export function createPicker({ send, demo }) {
  let use = null, here = '', forDownloads = true;

  async function show(path) {
    const query = new URLSearchParams({ path });
    const next = demo ? demoFolders(path) : await fetch('/api/folders?' + query).then((r) => r.json()).catch(() => null);
    if (!next) return;
    here = next.path;
    $('p-path').value = here;
    $('p-up').disabled = !next.parent;
    $('p-up').onclick = () => show(next.parent);
    const place = (item, icon) => {
      const button = action('', () => show(item.path), 'place' + (item.path === here ? ' on' : ''));
      button.append(make('span', '', icon + '  ' + item.name));
      if (item.total) {
        const bar = make('div', 'bar', '', make('i'));
        bar.firstChild.style.width = 100 - item.free / item.total * 100 + '%';
        button.append(bar, make('small', 'faint', size(item.free) + t(' free')));
      }
      return button;
    };
    $('p-places').replaceChildren(make('h3', '', t('Drives')), ...next.drives.map((d) => place(d, '⛁')), make('h3', '', t('Places')), ...next.places.map((p) => place(p, '★')));
    $('p-folders').replaceChildren(...next.folders.map((f) => action(f.name, () => show(f.path), 'folder')),
      ...(next.folders.length ? [] : [make('p', 'faint nothing', next.problem || t('No folders in here. You can use this one.'))]));
    $('p-folders').scrollTop = 0;
    text($('p-result'), forDownloads ? tf('Everything is saved in {path}', { path: byteHoleIn(here) }) : t('Torrent files saved here start by themselves'));
    closeNew();
  }

  function closeNew() {
    $('p-new-row').hidden = true;
    $('p-new').hidden = false;
    $('p-name').value = '';
  }

  $('p-path').addEventListener('change', () => show($('p-path').value));
  $('p-new').addEventListener('click', () => { $('p-new').hidden = true; $('p-new-row').hidden = false; $('p-name').focus(); });
  $('p-new-row').addEventListener('submit', async (e) => {
    e.preventDefault();
    const name = $('p-name').value.trim(), mark = here.includes('\\') ? '\\' : '/';
    if (await send('folder-new', { path: here, name })) show((here.endsWith(mark) ? here : here + mark) + name);
  });
  $('p-cancel').addEventListener('click', () => { $('picker').hidden = true; });
  $('p-use').addEventListener('click', () => { $('picker').hidden = true; use(here); });

  return {
    /** Asks for a folder, starting at {@code path}, and hands the choice to {@code done}. */
    open(path, downloads, done) {
      use = done;
      forDownloads = downloads;
      text($('p-title'), downloads ? t('Where should downloads go?') : t('Which folder should ByteHole watch?'));
      $('picker').hidden = false;
      show(path);
    },
  };
}

function demoFolders(path) {
  const names = path.startsWith('D:') ? ['Backups', 'Downloads', 'Games', 'Movies', 'Music', 'Photos', 'Projects'] : ['Desktop', 'Documents', 'Downloads', 'Music', 'Videos'];
  const base = path.endsWith('\\') ? path : path + '\\';
  return { path, parent: /^.:\\?$/.test(path) ? null : path.replace(/\\[^\\]*$/, '').replace(/^(.:)$/, '$1\\'), folders: names.map((name) => ({ name, path: base + name })),
    places: [t('Downloads'), t('Desktop'), t('Documents'), t('Videos')].map((name) => ({ name, path: 'C:\\Users\\you\\' + name })),
    drives: [{ name: t('Windows-SSD (C:)'), path: 'C:\\', free: 99e9, total: 1021e9 }, { name: t('Local Disk (D:)'), path: 'D:\\', free: 3.2e12, total: 4e12 }] };
}
