// What opens under the bar at the top: search results, answers, feeds, and the places that are searched.
import { $, action, make, size } from './util.js';
import { demoSearch, demoFeeds } from './demo.js';

const GROUPS = { ALL: 'All', VIDEO: 'Video', AUDIO: 'Audio', GAME: 'Games', SOFTWARE: 'Software', SYSTEM: 'OS', BOOK: 'Books', DATA: 'Data', OTHER: 'Other' };
const CATEGORIES = [
  ['all', 'All categories'], ['movies', 'Movies'], ['tv', 'TV'], ['music', 'Music'],
  ['games', 'Games'], ['anime', 'Anime'], ['software', 'Software'], ['books', 'Books'],
];
const group = (r) => (GROUPS[r.type] ? r.type : 'OTHER');
const SORTS = {
  best: ['Best match'],
  seeds: ['Most seeds', (a, b) => b.seeds - a.seeds],
  peers: ['Most peers', (a, b) => b.peers - a.peers],
  popular: ['Most downloaded', (a, b) => b.popularity - a.popularity],
  size: ['Largest', (a, b) => b.size - a.size],
  year: ['Newest', (a, b) => b.year - a.year],
};
const ICONS = {
  VIDEO: '<rect x="3" y="5" width="18" height="14" rx="3"/><path d="m10 9 5 3-5 3z"/>',
  AUDIO: '<path d="M9 18V6l11-2v12"/><circle cx="6.5" cy="18" r="2.5"/><circle cx="17.5" cy="16" r="2.5"/>',
  GAME: '<rect x="3" y="8" width="18" height="10" rx="4"/><path d="M7 13h4M9 11v4"/><circle cx="15.5" cy="12" r=".9"/><circle cx="17.5" cy="14" r=".9"/>',
  BOOK: '<path d="M12 6c-2-1.5-5-2-9-2v14c4 0 7 .5 9 2 2-1.5 5-2 9-2V4c-4 0-7 .5-9 2zm0 0v14"/>',
  SYSTEM: '<circle cx="12" cy="12" r="9"/><circle cx="12" cy="12" r="2.5"/>',
  SOFTWARE: '<rect x="4" y="4" width="16" height="16" rx="3"/><path d="M4 9h16"/>',
  DATA: '<ellipse cx="12" cy="6" rx="8" ry="3"/><path d="M4 6v12c0 1.7 3.6 3 8 3s8-1.3 8-3V6M4 12c0 1.7 3.6 3 8 3s8-1.3 8-3"/>',
  OTHER: '<path d="M14 3H6v18h12V7zm0 0v4h4"/>',
};
const IDEAS = ['Linux Mint', 'Night of the Living Dead', 'Sherlock Holmes', 'Grateful Dead', 'Blender', 'Audacity'];
const short = new Intl.NumberFormat('en', { notation: 'compact' });

export function createDiscover({ send, toast, demo, providers, drawAnswers, askBest }) {
  const box = $('discover');
  const lightbox = $('lightbox');
  let tab = 'results', found = null, timer = 0, sort = 'best', only = 'ALL', subOnly = 'ALL', category = 'all', sourceFilter = 'ALL', added = new Set();
  let lbTrigger = null, lbResult = null, lbRowGet = null;

  const read = async (what) => (demo ? (what === 'search' ? demoSearch() : demoFeeds()) : (await fetch('/api/' + what)).json());

  function open(which) {
    tab = which;
    box.hidden = false;
    draw();
  }
  function close() {
    closeLightbox(false);
    box.hidden = true;
  }

  function closeLightbox(restoreFocus = true) {
    if (!lightbox || lightbox.hidden) return;
    lightbox.hidden = true;
    $('lb-img').removeAttribute('src');
    const prev = lbTrigger;
    lbTrigger = null;
    lbResult = null;
    lbRowGet = null;
    if (restoreFocus && prev?.isConnected) prev.focus();
  }

  function openLightbox(r, src, trigger, facts, rowGet) {
    if (!lightbox) return;
    lbTrigger = trigger;
    lbResult = r;
    lbRowGet = rowGet;
    const img = $('lb-img');
    img.src = src;
    img.alt = r.title;
    $('lb-title').textContent = r.title;
    $('lb-meta').textContent = facts.join('  ·  ');
    const btn = $('lb-get');
    const isAdded = added.has(r.n);
    btn.textContent = isAdded ? 'Added' : 'Get';
    btn.disabled = isAdded;
    lightbox.hidden = false;
    $('lb-close').focus();
  }

  if (lightbox) {
    lightbox.addEventListener('click', (e) => {
      if (e.target === lightbox || e.target.closest('#lb-close')) closeLightbox();
    });
    $('lb-get').addEventListener('click', async () => {
      const r = lbResult;
      if (!r || added.has(r.n)) return;
      const btn = $('lb-get');
      added.add(r.n);
      btn.disabled = true;
      btn.textContent = 'Added';
      if (lbRowGet?.isConnected) {
        lbRowGet.disabled = true;
        lbRowGet.textContent = 'Added';
      }
      if (await send('grab', { search: found.id, n: r.n })) return;
      added.delete(r.n);
      btn.disabled = false;
      btn.textContent = 'Get';
      if (lbRowGet?.isConnected) {
        lbRowGet.disabled = false;
        lbRowGet.textContent = 'Get';
      }
      toast('That result is gone. Search again.');
    });
  }

  async function search(query, cat = category) {
    category = cat || 'all';
    found = { query, category, running: true, results: [], problems: [], waiting: [] };
    only = 'ALL';
    subOnly = 'ALL';
    sourceFilter = 'ALL';
    added = new Set();
    closeLightbox(false);
    open('results');
    await send('search', { q: query, cat: category });
    poll();
  }
  async function poll() {
    clearTimeout(timer);
    const before = JSON.stringify(found);
    found = await read('search').catch(() => found);
    // Redrawing only on news keeps a button in place while it is being clicked.
    if (!box.hidden && tab === 'results' && JSON.stringify(found) !== before) draw();
    if (found?.running) timer = setTimeout(poll, 500);
  }

  function header() {
    const tabs = make('div', 'tabs');
    for (const [key, label] of [['results', 'Results'], ['answers', 'Answers'], ['feeds', 'Feeds'], ['sources', 'Where to search']]) {
      tabs.append(action(label, () => open(key), key === tab ? 'on' : ''));
    }
    const shut = action('×', close, 'x');
    return make('header', '', '', tabs, shut);
  }

  async function draw() {
    const body = make('div', 'scroll');
    const shown = tab;
    // The Answers tab brings the box to reply in, which stays below the answers as they scroll.
    let foot = null;
    if (tab === 'results') drawResults(body);
    else if (tab === 'answers') foot = drawAnswers(body);
    else if (tab === 'feeds') await drawFeeds(body);
    else await drawSources(body);
    if (tab !== shown) return;     // another tab was opened while this one was loading
    const old = box.querySelector('.scroll'), scrolled = old?.scrollTop || 0;
    body.classList.toggle('answers', tab === 'answers');
    const held = foot?.contains(document.activeElement) ? document.activeElement : null;
    box.replaceChildren(header(), body, ...(foot ? [foot] : []));
    held?.focus();
    body.scrollTop = tab === 'answers' ? body.scrollHeight : scrolled;
  }

  function categoryBar() {
    const bar = make('div', 'filters cat-bar');
    bar.setAttribute('role', 'group');
    bar.setAttribute('aria-label', 'Search category');
    for (const [key, label] of CATEGORIES) {
      bar.append(action(label, () => {
        category = key;
        if (found?.query) search(found.query, key);
        else draw();
      }, 'pill' + (key === category ? ' on' : '')));
    }
    return bar;
  }

  function drawResults(body) {
    body.append(categoryBar());
    if (!found?.query) {
      body.append(make('p', 'faint', 'Search free films, music, books, Linux systems, open-source apps, or add your own sites and qBittorrent Python plugins under Where to search.'),
        make('div', 'filters', '', ...IDEAS.map((idea) => action(idea, () => { $('omni-input').value = idea; search(idea); }, 'pill'))));
      return;
    }
    const sources = [...new Set(found.results.map((r) => r.source).filter(Boolean))].sort();
    if (sourceFilter !== 'ALL' && !sources.includes(sourceFilter)) sourceFilter = 'ALL';
    const bySource = found.results.filter((r) => sourceFilter === 'ALL' || r.source === sourceFilter);
    const counts = { ALL: bySource.length };
    for (const r of bySource) counts[group(r)] = (counts[group(r)] || 0) + 1;
    if (!counts[only]) { only = 'ALL'; subOnly = 'ALL'; }
    const primary = bySource.filter((r) => only === 'ALL' || group(r) === only);
    const subCounts = {};
    if (only !== 'ALL') {
      for (const r of primary) if (r.sub) subCounts[r.sub] = (subCounts[r.sub] || 0) + 1;
    }
    const subKeys = Object.keys(subCounts).sort((a, b) => subCounts[b] - subCounts[a] || a.localeCompare(b));
    if (subKeys.length < 2 || !subCounts[subOnly]) subOnly = 'ALL';
    const results = subOnly === 'ALL' ? primary.slice() : primary.filter((r) => r.sub === subOnly);
    if (SORTS[sort][1]) results.sort(SORTS[sort][1]);

    const controls = make('div', 'pair search-controls');
    if (sources.length > 1) {
      const src = make('select');
      src.setAttribute('aria-label', 'Filter by source');
      src.append(new Option(`All sources (${sources.length})`, 'ALL', false, sourceFilter === 'ALL'));
      for (const s of sources) src.append(new Option(s, s, false, s === sourceFilter));
      src.addEventListener('change', () => { sourceFilter = src.value; draw(); });
      controls.append(src);
    }
    const order = make('select');
    order.setAttribute('aria-label', 'Sort results');
    for (const [key, [label]] of Object.entries(SORTS)) order.append(new Option(label, key, false, key === sort));
    order.addEventListener('change', () => { sort = order.value; draw(); });
    controls.append(order);
    if (found.results.length > 1 && askBest) {
      const best = action('Ask AI to pick the best', () => askBest(found.query), 'ghost best');
      best.title = 'The assistant searches, reads what the best results hold, and gives you a ranked shortlist';
      controls.append(best);
    }

    const filters = make('div', 'filters', '', ...Object.entries(GROUPS).filter(([key]) => counts[key]).map(([key, label]) => {
      const pill = action(label, () => { only = key; subOnly = 'ALL'; draw(); }, 'pill' + (key === only ? ' on' : ''));
      pill.append(make('span', '', String(counts[key])));
      return pill;
    }));
    if (found.results.length) body.append(make('div', 'row search-bar', '', filters, controls));
    if (only !== 'ALL' && subKeys.length >= 2) {
      const subBar = make('div', 'filters sub');
      const allSub = action('All', () => { subOnly = 'ALL'; draw(); }, 'pill' + (subOnly === 'ALL' ? ' on' : ''));
      allSub.append(make('span', '', String(primary.length)));
      subBar.append(allSub);
      for (const key of subKeys) {
        const pill = action(key, () => { subOnly = key; draw(); }, 'pill' + (key === subOnly ? ' on' : ''));
        pill.append(make('span', '', String(subCounts[key])));
        subBar.append(pill);
      }
      body.append(subBar);
    }
    if (found.running) body.append(make('p', 'faint searching', found.waiting?.length ? 'Still searching ' + found.waiting.join(', ') : `Searching for “${found.query}”`));
    for (const problem of found.problems) body.append(make('p', 'warning', problem));
    const list = make('div', 'results');
    for (const r of results) list.append(result(r));
    body.append(list);
    if (!found.running && !results.length) body.append(make('p', 'faint', `Nothing found for “${found.query}”. Try another category, fewer words, or add another place to search.`));
  }

  function result(r) {
    const health = r.seeds < 0 ? ['none', r.source === 'Internet Archive' || r.source === 'Blender open films' ? 'always online' : 'seeds not listed']
      : r.seeds === 0 ? ['bad', 'no seeds'] : [r.seeds < 5 ? 'warn' : 'good', r.seeds.toLocaleString() + (r.seeds === 1 ? ' seed' : ' seeds')];
    if (health[1] === 'always online') health[0] = 'good';
    const peerNote = r.peers >= 0 && r.seeds >= 0 ? ` · ${r.peers.toLocaleString()} ${r.peers === 1 ? 'peer' : 'peers'}` : '';
    const seeds = make('span', 'seeds', '', make('i', 'dot'), health[1] + peerNote);
    seeds.dataset.level = health[0];
    const facts = [r.label, r.size > 0 && size(r.size), r.year > 0 && String(r.year), r.popularity > 0 && short.format(r.popularity) + ' downloads', r.license, r.source].filter(Boolean);
    const title = make('b', '', '', ...marked(r.title));
    title.title = r.title;
    const get = action(added.has(r.n) ? 'Added' : 'Get', async () => {
      added.add(r.n);
      get.disabled = true;
      get.textContent = 'Added';
      if (await send('grab', { search: found.id, n: r.n })) return;
      added.delete(r.n);
      get.disabled = false;
      get.textContent = 'Get';
      toast('That result is gone. Search again.');
    }, 'primary');
    get.disabled = added.has(r.n);

    const thumbUrl = demo ? r.thumbUrl : (r.thumb && found.id != null && r.n != null ? `/api/thumb?search=${encodeURIComponent(found.id)}&n=${encodeURIComponent(r.n)}` : '');
    let icon;
    if (thumbUrl) {
      icon = make('button', 'kind thumb');
      icon.type = 'button';
      icon.tabIndex = -1;
      icon.setAttribute('aria-label', 'Preview image for ' + r.title);
      icon.innerHTML = `<svg viewBox="0 0 24 24" aria-hidden="true">${ICONS[r.type] || ICONS.OTHER}</svg>`;
      const img = document.createElement('img');
      img.loading = 'lazy';
      img.decoding = 'async';
      img.alt = '';
      img.addEventListener('load', () => {
        if (img.naturalWidth < 24 || img.naturalHeight < 24) { img.remove(); return; }
        icon.classList.add('loaded');
        icon.tabIndex = 0;
        icon.title = 'Click to view larger';
        icon.addEventListener('click', () => openLightbox(r, img.src, icon, facts, get));
      });
      img.addEventListener('error', () => img.remove());
      img.src = thumbUrl;
      icon.append(img);
    } else {
      icon = make('span', 'kind');
      icon.innerHTML = `<svg viewBox="0 0 24 24" aria-hidden="true">${ICONS[r.type] || ICONS.OTHER}</svg>`;
    }
    return make('div', 'found', '', icon, make('div', '', '', title, make('small', 'faint', facts.join('  ·  '))), seeds, get);
  }

  /** The title in pieces, with the words that were searched for marked. */
  function marked(title) {
    const words = found.query.split(/[^\p{L}\p{N}]+/u).filter((w) => w.length > 1);
    if (!words.length) return [title];
    return title.split(new RegExp('(' + words.join('|') + ')', 'giu')).map((part, i) => (i % 2 ? make('mark', '', part) : part));
  }

  async function drawFeeds(body) {
    const url = make('input'), words = make('input');
    url.placeholder = 'Address of an RSS feed';
    words.placeholder = 'Words to grab, such as: linux 1080p -beta';
    const form = make('form', 'adder', '', url, words, make('button', 'primary', 'Follow'));
    form.addEventListener('submit', async (e) => {
      e.preventDefault();
      if (!url.value.trim()) return;
      form.querySelector('button').disabled = true;
      await send('feed-add', { url: url.value, words: words.value });
      draw();
    });
    body.append(make('p', 'faint', 'New items whose title has all your words download by themselves. A minus keeps a word out. Leave the words empty to only look.'), form);
    const feeds = await read('feeds').catch(() => []);
    feeds.forEach((feed, n) => {
      body.append(make('div', 'row feed', '', make('div', '', '', make('b', '', feed.url.replace(/^https?:\/\//, '')), make('small', 'faint', feed.words ? 'Grabs: ' + feed.words : 'Only looking')),
        action('Unfollow', async () => { await send('feed-remove', { n }); draw(); }, 'ghost')));
      if (feed.problem) body.append(make('p', 'warning', feed.problem));
      for (const item of feed.items) {
        body.append(make('div', 'found', '', make('div', '', '', make('b', '', item.title), make('small', 'faint', item.size > 0 ? size(item.size) : '')),
          make('span', 'seeds', item.seeds >= 0 ? item.seeds + ' seeds' : ''),
          action('Get', (e) => { e.target.disabled = true; e.target.textContent = 'Added'; send('feed-grab', { url: feed.url, item: item.id }); }, 'primary')));
      }
    });
  }

  async function drawSources(body) {
    const box = make('div');
    body.append(box);
    await providers.draw(box);
  }

  return { search, open, close, closeLightbox, toggle: (which) => (box.hidden || tab !== which ? open(which) : close()), isOpen: (which) => !box.hidden && tab === which, redraw: (which) => { if (!box.hidden && tab === which) draw(); }, hasResults: () => !!found?.query };
}
