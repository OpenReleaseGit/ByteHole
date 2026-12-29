// What opens under the bar at the top: search results, answers, feeds, and the places that are searched.
import { $, action, make, size } from './util.js';
import { demoSearch, demoFeeds, demoPostDetails } from './demo.js';
import { currentLanguage, t, tf } from './i18n.js';

const GROUPS = { ALL: 'All', VIDEO: 'Video', AUDIO: 'Audio', GAME: 'Games', SOFTWARE: 'Software', SYSTEM: 'OS', BOOK: 'Books', DATA: 'Data', OTHER: 'Other' };
const CATEGORIES = [
  ['all', 'All categories'], ['movies', 'Movies'], ['tv', 'TV'], ['music', 'Music'],
  ['games', 'Games'], ['anime', 'Anime'], ['software', 'Software'], ['books', 'Books'],
];
const group = (r) => (GROUPS[r.type] ? r.type : 'OTHER');
// Each sort reads one value from a result. Results that do not say come last, whichever way the list runs.
const SORTS = {
  best: ['Relevance'],
  seeds: ['Most seeds', (r) => (r.seeds >= 0 ? r.seeds : null)],
  peers: ['Most peers', (r) => (r.peers >= 0 ? r.peers : null)],
  popular: ['Most downloads', (r) => (r.popularity > 0 ? r.popularity : null)],
  year: ['Newest', (r) => r.year || null],
  size: ['Largest', (r) => (r.size > 0 ? r.size : null)],
  name: ['Name', (r) => r.title.toLowerCase(), true],
};
const SIZES = [['ALL', 'Any size'], ['s1', 'Under 1 GB', 0, 1e9], ['s2', '1 to 5 GB', 1e9, 5e9], ['s3', '5 to 20 GB', 5e9, 20e9], ['s4', 'Over 20 GB', 20e9, Infinity]];
const ICONS = {
  VIDEO: '<rect x="3" y="5" width="18" height="14" rx="3"/><path d="m10 9 5 3-5 3z"/>',
  TV: '<rect x="3" y="6" width="18" height="13" rx="2.5"/><path d="M8 21h8M9 3l3 3 3-3"/>',
  AUDIO: '<path d="M9 18V6l11-2v12"/><circle cx="6.5" cy="18" r="2.5"/><circle cx="17.5" cy="16" r="2.5"/>',
  SAMPLE: '<path d="M4 12v0M8 8v8M12 5v14M16 9v6M20 12v0"/>',
  AUDIOBOOK: '<path d="M4 13a8 8 0 0 1 16 0"/><rect x="3" y="13" width="3.5" height="6" rx="1.5"/><rect x="17.5" y="13" width="3.5" height="6" rx="1.5"/>',
  GAME: '<rect x="3" y="8" width="18" height="10" rx="4"/><path d="M7 13h4M9 11v4"/><circle cx="15.5" cy="12" r=".9"/><circle cx="17.5" cy="14" r=".9"/>',
  BOOK: '<path d="M12 6c-2-1.5-5-2-9-2v14c4 0 7 .5 9 2 2-1.5 5-2 9-2V4c-4 0-7 .5-9 2zm0 0v14"/>',
  SYSTEM: '<circle cx="12" cy="12" r="9"/><circle cx="12" cy="12" r="2.5"/>',
  SOFTWARE: '<rect x="4" y="4" width="16" height="16" rx="3"/><path d="M4 9h16M8 6.5h.01M11 6.5h.01"/>',
  PLUGIN: '<path d="M4 7h10M18 7h2M4 12h4M12 12h8M4 17h12M20 17h0"/><circle cx="16" cy="7" r="2"/><circle cx="10" cy="12" r="2"/><circle cx="18" cy="17" r="2"/>',
  DATA: '<ellipse cx="12" cy="6" rx="8" ry="3"/><path d="M4 6v12c0 1.7 3.6 3 8 3s8-1.3 8-3V6M4 12c0 1.7 3.6 3 8 3s8-1.3 8-3"/>',
  OTHER: '<path d="M14 3H6v18h12V7zm0 0v4h4"/>',
};
const UI_SVG = {
  search: '<circle cx="11" cy="11" r="6.5"/><path d="m16 16 4.5 4.5"/>',
  magnet: '<path d="M6 4v7a6 6 0 0 0 12 0V4"/><path d="M6 4h3.5v7a2.5 2.5 0 0 0 5 0V4H18M6 8h3.5M14.5 8H18"/>',
  external: '<path d="M14 4h6v6M10 14 20 4M18 13v5a2 2 0 0 1-2 2H6a2 2 0 0 1-2-2V8a2 2 0 0 1 2-2h5"/>',
  check: '<path d="m5 12.5 4.5 4.5L19 7.5"/>',
  list: '<path d="M4 6h16M4 12h16M4 18h16"/>',
  grid: '<rect x="4" y="4" width="7" height="7" rx="1.5"/><rect x="13" y="4" width="7" height="7" rx="1.5"/><rect x="4" y="13" width="7" height="7" rx="1.5"/><rect x="13" y="13" width="7" height="7" rx="1.5"/>',
  chevron: '<path d="m6 9 6 6 6-6"/>',
};
const IDEAS = ['Linux Mint', 'Night of the Living Dead', 'Sherlock Holmes', 'Grateful Dead', 'Blender', 'Audacity'];
const PAGE_SIZE = 60;
const short = new Intl.NumberFormat('en', { notation: 'compact' });

function iconSvgFor(r) {
  if (r.type === 'SOFTWARE' && r.sub === 'Audio plugin') return ICONS.PLUGIN;
  if (r.type === 'AUDIO' && r.sub === 'Sample pack') return ICONS.SAMPLE;
  if (r.type === 'AUDIO' && r.sub === 'Audiobook') return ICONS.AUDIOBOOK;
  if (r.type === 'VIDEO' && r.sub === 'TV series') return ICONS.TV;
  return ICONS[r.type] || ICONS.OTHER;
}

const svg = (path) => `<svg viewBox="0 0 24 24" aria-hidden="true">${path}</svg>`;
function kept(key, fallback) {
  try { return localStorage.getItem(key) || fallback; } catch { return fallback; }
}
function keep(key, value) {
  try { localStorage.setItem(key, value); } catch { /* only a preference */ }
}

function escapeRegExp(s) {
  return s.replace(/[.*+?^${}()|[\]\\]/g, '\\$&');
}

export function createDiscover({ send, toast, demo, providers, drawAnswers }) {
  const box = $('discover');
  const lightbox = $('lightbox');
  let tab = 'results', found = null, timer = 0, sort = 'best', reversed = false, sizeFilter = 'ALL', seededOnly = false, view = kept('results-view', 'list'), only = 'ALL', subOnly = 'ALL', category = 'all', sourceFilter = 'ALL', filterText = '', added = new Set();
  let visibleLimit = PAGE_SIZE, currentItems = [], currentTerms = [], moreObserver = null;
  let expanded = new Set(), detailsCache = new Map(), cards = new Map();
  let lbTrigger = null, lbResult = null, lbRowGet = null, lbPictures = [], lbAt = 0;
  let resultsRefs = null; // pinned toolbar & list references to avoid dropping filter focus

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

  /** Shows picture `step` further on, for posts with several. */
  function turnPicture(step) {
    if (lbPictures.length < 2) return;
    lbAt = (lbAt + step + lbPictures.length) % lbPictures.length;
    $('lb-img').src = lbPictures[lbAt];
    $('lb-count').textContent = `${lbAt + 1} / ${lbPictures.length}`;
  }

  function openLightbox(r, src, trigger, facts, rowGet, pictures = [src]) {
    if (!lightbox) return;
    lbTrigger = trigger;
    lbResult = r;
    lbRowGet = rowGet;
    lbPictures = pictures;
    lbAt = Math.max(0, pictures.indexOf(src));
    for (const id of ['lb-prev', 'lb-next', 'lb-count']) $(id).hidden = pictures.length < 2;
    $('lb-count').textContent = `${lbAt + 1} / ${pictures.length}`;
    $('lb-prev').setAttribute('aria-label', t('Previous picture'));
    $('lb-next').setAttribute('aria-label', t('Next picture'));
    const img = $('lb-img');
    img.src = src;
    img.alt = r.title;
    $('lb-title').textContent = r.title;
    $('lb-meta').textContent = facts.join('  ·  ');
    const btn = $('lb-get');
    const isAdded = added.has(r.n);
    btn.textContent = isAdded ? t('Added') : t('Get');
    btn.disabled = isAdded;
    lightbox.hidden = false;
    $('lb-close').focus();
  }

  if (lightbox) {
    lightbox.addEventListener('click', (e) => {
      if (e.target === lightbox || e.target.closest('#lb-close')) closeLightbox();
    });
    $('lb-prev').addEventListener('click', () => turnPicture(-1));
    $('lb-next').addEventListener('click', () => turnPicture(1));
    lightbox.addEventListener('keydown', (e) => {
      if (e.key === 'ArrowLeft') turnPicture(-1);
      else if (e.key === 'ArrowRight') turnPicture(1);
    });
    $('lb-get').addEventListener('click', async () => {
      const r = lbResult;
      if (!r || added.has(r.n)) return;
      const btn = $('lb-get');
      added.add(r.n);
      btn.disabled = true;
      btn.textContent = t('Added');
      if (lbRowGet?.isConnected) {
        lbRowGet.disabled = true;
        lbRowGet.textContent = t('Added');
      }
      if (await send('grab', { search: found.id, n: r.n })) return;
      added.delete(r.n);
      btn.disabled = false;
      btn.textContent = t('Get');
      if (lbRowGet?.isConnected) {
        lbRowGet.disabled = false;
        lbRowGet.textContent = t('Get');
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
    sizeFilter = 'ALL';
    seededOnly = false;
    filterText = '';
    visibleLimit = PAGE_SIZE;
    cards = new Map();
    added = new Set();
    expanded = new Set();
    detailsCache = new Map();
    closeLightbox(false);
    open('results');
    await send('search', { q: query, cat: category });
    poll();
  }

  async function poll() {
    clearTimeout(timer);
    const before = JSON.stringify(found);
    found = await read('search').catch(() => found);
    // Redrawing only on news keeps buttons stable and preserves filter focus & expanded cards.
    if (!box.hidden && tab === 'results' && JSON.stringify(found) !== before) {
      if (resultsRefs?.list?.isConnected && found?.query) updateResultsView();
      else draw();
    }
    if (found?.running || found?.translating) timer = setTimeout(poll, 500);
  }

  function header() {
    const tabs = make('div', 'tabs');
    tabs.setAttribute('role', 'tablist');
    for (const [key, label] of [['results', t('Results')], ['answers', t('Answers')], ['feeds', t('Feeds')], ['sources', t('Where to search')]]) {
      const btn = action(t(label), () => open(key), key === tab ? 'on' : '');
      btn.setAttribute('role', 'tab');
      btn.setAttribute('aria-selected', String(key === tab));
      tabs.append(btn);
    }
    const shut = action('×', close, 'x');
    shut.setAttribute('aria-label', t('Close search panel'));
    return make('header', '', '', tabs, shut);
  }

  async function draw() {
    if (moreObserver) { moreObserver.disconnect(); moreObserver = null; }
    resultsRefs = null;
    const shown = tab;
    if (tab === 'results') {
      const old = box.querySelector('.scroll'), scrolled = old?.scrollTop || 0;
      const frag = buildResultsPanel();
      if (tab !== shown) return;
      box.replaceChildren(header(), ...frag);
      const nextScroll = box.querySelector('.scroll');
      if (nextScroll) nextScroll.scrollTop = scrolled;
      return;
    }
    const body = make('div', 'scroll');
    if (tab === 'answers') drawAnswers(body);
    else if (tab === 'feeds') await drawFeeds(body);
    else await drawSources(body);
    if (tab !== shown) return;     // another tab was opened while this one was loading
    const old = box.querySelector('.scroll'), scrolled = old?.scrollTop || 0;
    body.classList.toggle('answers', tab === 'answers');
    box.replaceChildren(header(), body);
    body.scrollTop = tab === 'answers' ? body.scrollHeight : scrolled;
  }

  function buildScopeSelect() {
    const select = make('select', 'tool-select cat-select');
    select.setAttribute('aria-label', t('Search category scope'));
    for (const [key, label] of CATEGORIES) select.append(new Option(t(label), key, false, key === category));
    select.addEventListener('change', () => {
      category = select.value;
      if (found?.query) search(found.query, category);
      else draw();
    });
    return select;
  }

  function buildResultsPanel() {
    if (!found?.query) {
      const body = make('div', 'scroll');
      const scopeRow = make('div', 'empty-scope', '',
        make('span', 'faint', t('Search scope')),
        buildScopeSelect());
      body.append(
        scopeRow,
        make('p', 'faint', t('Search free films, music, books, Linux systems, open-source apps, or add your own sites and qBittorrent Python plugins under Where to search.')),
        make('div', 'filters', '', ...IDEAS.map((idea) => action(idea, () => { $('omni-input').value = idea; search(idea); }, 'pill')))
      );
      return [body];
    }

    const toolbar = make('div', 'results-toolbar');
    const topBar = make('div', 'toolbar-top');

    const statusWrap = make('div', 'toolbar-status');
    const countEl = make('span', 'results-count');
    const liveEl = make('span', 'stream-pill');
    liveEl.hidden = true;
    statusWrap.append(countEl, liveEl);

    const utilityWrap = make('div', 'toolbar-controls');
    const scopeSelect = buildScopeSelect();

    // Instant in-results filter input (kept mounted so focus never drops while typing or polling)
    const filterBox = make('div', 'filter-box');
    const filterIcon = document.createElementNS('http://www.w3.org/2000/svg', 'svg');
    filterIcon.setAttribute('viewBox', '0 0 24 24');
    filterIcon.setAttribute('aria-hidden', 'true');
    filterIcon.innerHTML = UI_SVG.search;
    const filterInput = make('input', 'filter-input');
    filterInput.type = 'search';
    filterInput.placeholder = t('Filter results…');
    filterInput.setAttribute('aria-label', t('Filter current results'));
    filterInput.value = filterText;
    const filterClear = action('×', () => {
      filterText = '';
      visibleLimit = PAGE_SIZE;
      filterInput.value = '';
      filterClear.hidden = true;
      updateResultsView();
      filterInput.focus();
    }, 'filter-clear');
    filterClear.setAttribute('aria-label', t('Clear result filter'));
    filterClear.hidden = !filterText;
    filterInput.addEventListener('input', () => {
      filterText = filterInput.value;
      visibleLimit = PAGE_SIZE;
      filterClear.hidden = !filterText;
      updateResultsView();
    });
    filterInput.addEventListener('keydown', (e) => {
      if (e.key === 'Escape' && filterText) {
        e.stopPropagation();
        filterText = '';
        visibleLimit = PAGE_SIZE;
        filterInput.value = '';
        filterClear.hidden = true;
        updateResultsView();
      }
    });
    filterBox.append(filterIcon, filterInput, filterClear);

    const order = make('select', 'tool-select sort-select');
    order.setAttribute('aria-label', t('Sort results'));
    for (const [key, [label]] of Object.entries(SORTS)) order.append(new Option(t(label), key, false, key === sort));
    order.addEventListener('change', () => sortBy(order.value, false));
    const flip = action('', () => sortBy(sort, !reversed), 'tool-icon sort-flip');
    flip.innerHTML = svg('<path d="M8 5v14M4.5 15.5 8 19l3.5-3.5M16 19V5M12.5 8.5 16 5l3.5 3.5"/>');
    flip.title = t('Reverse the order');
    flip.setAttribute('aria-label', flip.title);

    const views = make('div', 'view-switch');
    views.setAttribute('role', 'group');
    for (const [key, label] of [['list', 'List view'], ['grid', 'Picture view']]) {
      const btn = action('', () => {
        view = key;
        keep('results-view', key);
        for (const b of views.children) b.classList.toggle('on', b === btn);
        updateResultsView();
      }, view === key ? 'on' : '');
      btn.innerHTML = svg(UI_SVG[key]);
      btn.title = t(label);
      btn.setAttribute('aria-label', btn.title);
      views.append(btn);
    }
    const side = make('aside', 'results-side');
    side.setAttribute('aria-label', t('Filters'));
    const sideToggle = action(t('Filters'), () => side.classList.toggle('open'), 'ghost side-toggle');

    utilityWrap.append(sideToggle, filterBox, scopeSelect, order, flip, views);
    topBar.append(statusWrap, utilityWrap);
    toolbar.append(topBar);

    const scroll = make('div', 'scroll results-scroll');
    const alerts = make('div', 'results-alerts');
    const column = (key, label, className) => {
      const btn = action(label, () => sortBy(key, sort === key ? !reversed : false), 'col ' + className);
      btn.dataset.sort = key;
      return btn;
    };
    const colHead = make('div', 'results-head', '',
      column('name', 'Name', 'col-name'), column('year', 'Year', 'col-year'), column('popular', 'Downloads', 'col-pop'),
      column('size', 'Size', 'col-size'), column('seeds', 'Swarm', 'col-swarm'), make('span', 'col-act'));
    const list = make('div', 'results');
    const moreWrap = make('div', 'results-more');
    moreWrap.hidden = true;
    const empty = make('div', 'results-empty');
    empty.hidden = true;
    scroll.append(alerts, list, moreWrap, empty);

    if (typeof IntersectionObserver !== 'undefined') {
      moreObserver = new IntersectionObserver((entries) => {
        if (entries.some((e) => e.isIntersecting) && currentItems.length > visibleLimit) {
          appendMoreRows();
        }
      }, { root: scroll, rootMargin: '220px' });
      moreObserver.observe(moreWrap);
    }

    resultsRefs = { countEl, liveEl, side, order, flip, alerts, colHead, list, moreWrap, empty, filterInput, filterClear, scroll };
    updateResultsView();
    return [toolbar, make('div', 'results-page', '', side, make('div', 'results-main', '', colHead, scroll))];
  }

  function sortBy(key, backwards) {
    sort = key;
    reversed = backwards;
    visibleLimit = PAGE_SIZE;
    updateResultsView();
    if (resultsRefs) resultsRefs.scroll.scrollTop = 0;
  }

  function sorted(results) {
    const [, value, ascending] = SORTS[sort];
    if (!value) return reversed ? results.reverse() : results;
    const way = Boolean(ascending) !== reversed ? 1 : -1;
    return results.map((r) => [value(r), r]).sort(([a], [b]) => {
      if (a === null || b === null) return (a === null) - (b === null);
      return way * (typeof a === 'string' ? a.localeCompare(b, undefined, { numeric: true }) : a - b);
    }).map(([, r]) => r);
  }

  /** A result keeps its element while the list is redrawn around it, so open posts and loaded pictures stay as they are. */
  function cardFor(r, terms) {
    const sign = JSON.stringify([r, terms, currentLanguage()]);
    const had = cards.get(r.n);
    if (had?.sign === sign) return had.card;
    const card = resultCard(r, terms);
    cards.set(r.n, { sign, card });
    return card;
  }

  /** One titled group of choices at the side. Each choice is [key, label, count]. */
  function facet(title, choices, chosen, choose, className = '') {
    const box = make('div', 'facet ' + className, '', make('h3', '', t(title)));
    for (const [key, label, count] of choices) {
      const btn = action('', () => { choose(key); visibleLimit = PAGE_SIZE; updateResultsView(); }, key === chosen ? 'on' : '');
      btn.setAttribute('aria-pressed', String(key === chosen));
      btn.append(make('span', 'facet-name', label));
      if (count != null) btn.append(make('span', 'facet-count', count.toLocaleString()));
      box.append(btn);
    }
    return box;
  }

  function appendMoreRows() {
    if (!resultsRefs || currentItems.length <= visibleLimit) return;
    const { list, moreWrap } = resultsRefs;
    const start = visibleLimit;
    visibleLimit = Math.min(currentItems.length, visibleLimit + PAGE_SIZE);
    const frag = document.createDocumentFragment();
    for (let i = start; i < visibleLimit; i++) frag.append(cardFor(currentItems[i], currentTerms));
    list.append(frag);
    renderMoreFooter(moreWrap);
  }

  function renderMoreFooter(moreWrap) {
    const remaining = currentItems.length - visibleLimit;
    if (remaining <= 0) {
      moreWrap.hidden = true;
      moreWrap.replaceChildren();
      return;
    }
    moreWrap.hidden = false;
    const nextBatch = Math.min(PAGE_SIZE, remaining);
    const btn = action(tf('Show {n} more ({remaining} remaining)', { n: nextBatch, remaining: remaining.toLocaleString() }), () => appendMoreRows(), 'ghost');
    moreWrap.replaceChildren(btn);
  }

  function filterTerms() {
    return filterText.trim().toLowerCase().split(/\s+/).filter(Boolean);
  }

  function matchesFilter(r, terms) {
    if (!terms.length) return true;
    const hay = `${r.title} ${t(r.label || '')} ${t(r.sub || '')} ${r.label || ''} ${r.source || ''} ${r.year || ''}`.toLowerCase();
    return terms.every((term) => hay.includes(term));
  }

  function updateResultsView() {
    if (!resultsRefs || !found?.query) return;
    const { countEl, liveEl, side, order, flip, alerts, colHead, list, moreWrap, empty, filterInput, filterClear } = resultsRefs;

    const all = found.results || [];
    const terms = filterTerms();

    // Every group's counts follow the choices made in the other groups.
    const [, , least, most] = SIZES.find(([key]) => key === sizeFilter);
    const base = all.filter((r) => matchesFilter(r, terms) && (!seededOnly || r.seeds !== 0) && (sizeFilter === 'ALL' || r.size > least && r.size <= most));
    const allSources = [...new Set(all.map((r) => r.source).filter(Boolean))].sort();
    if (sourceFilter !== 'ALL' && !allSources.includes(sourceFilter)) sourceFilter = 'ALL';
    const inSource = (r) => sourceFilter === 'ALL' || r.source === sourceFilter;
    const inType = (r) => only === 'ALL' || group(r) === only;
    const bySource = base.filter(inSource), primary = bySource.filter(inType);
    const tally = (rows, of) => rows.reduce((counts, r) => { const key = of(r); if (key) counts[key] = (counts[key] || 0) + 1; return counts; }, {});
    const counts = tally(bySource, group), subCounts = only === 'ALL' ? {} : tally(primary, (r) => r.sub);
    const sourceCounts = tally(base.filter(inType), (r) => r.source);
    const subKeys = Object.keys(subCounts).sort((a, b) => subCounts[b] - subCounts[a] || a.localeCompare(b));
    if (!subCounts[subOnly]) subOnly = 'ALL';
    const results = sorted(primary.filter((r) => subOnly === 'ALL' || r.sub === subOnly));

    // Live count & streaming provider status
    const filtered = results.length !== all.length;
    countEl.textContent = !all.length && found.running
      ? tf('Searching “{query}”', { query: found.query })
      : filtered
        ? tf('{shown} of {total} results', { shown: results.length.toLocaleString(), total: all.length.toLocaleString() })
        : tf(all.length === 1 ? '{n} result' : '{n} results', { n: all.length.toLocaleString() });

    if (found.running) {
      liveEl.hidden = false;
      const waitText = found.waiting?.length ? t('Waiting: ') + found.waiting.join(', ') : t('Streaming results…');
      liveEl.replaceChildren(make('i', 'dot'), make('span', '', waitText));
    } else {
      liveEl.hidden = true;
    }

    const types = [['ALL', t('All'), bySource.length]];
    for (const [key, label] of Object.entries(GROUPS)) {
      if (key === 'ALL' || !counts[key] && key !== only) continue;
      types.push([key, t(label), counts[key] || 0]);
      if (key === only && subKeys.length > 1) for (const sub of subKeys) types.push(['sub:' + sub, t(sub), subCounts[sub]]);
    }
    const typeFacet = facet('Type', types, subOnly === 'ALL' ? only : 'sub:' + subOnly, (key) => {
      if (key.startsWith('sub:')) subOnly = subOnly === key.slice(4) ? 'ALL' : key.slice(4);
      else { only = key; subOnly = 'ALL'; }
    });
    types.forEach(([key], i) => typeFacet.children[i + 1].classList.toggle('sub', key.startsWith('sub:')));
    const seeded = make('input');
    seeded.type = 'checkbox';
    seeded.checked = seededOnly;
    seeded.addEventListener('change', () => { seededOnly = seeded.checked; visibleLimit = PAGE_SIZE; updateResultsView(); });
    const parts = [typeFacet, facet('Size', SIZES.map(([key, label]) => [key, t(label)]), sizeFilter, (key) => { sizeFilter = key; }),
      make('label', 'facet-check', '', seeded, make('span', '', t('Hide results without seeds')))];
    if (allSources.length > 1) {
      parts.push(facet('Source', [['ALL', t('All sources')], ...allSources.map((s) => [s, s, sourceCounts[s] || 0])], sourceFilter, (key) => { sourceFilter = key; }));
    }
    const narrowed = only !== 'ALL' || sourceFilter !== 'ALL' || sizeFilter !== 'ALL' || seededOnly || terms.length > 0;
    if (narrowed) parts.push(action('Reset filters', resetFilters, 'ghost'));
    const sideScroll = side.scrollTop;
    side.replaceChildren(...parts);
    side.scrollTop = sideScroll;
    side.classList.toggle('bare', !all.length);
    order.value = sort;
    flip.classList.toggle('on', reversed);
    list.classList.toggle('grid', view === 'grid');
    for (const col of colHead.querySelectorAll('.col')) {
      const on = col.dataset.sort === sort;
      col.classList.toggle('on', on);
      col.dataset.way = !on ? '' : Boolean(SORTS[sort][2]) !== reversed ? 'up' : 'down';
    }

    // Warnings / provider problems
    alerts.replaceChildren(...(found.problems || []).map((problem) => make('p', 'warning', problem)));
    alerts.hidden = !alerts.childElementCount;

    // Incremental batch rendering for 500+ results without DOM jank
    currentItems = results;
    currentTerms = terms;
    colHead.hidden = !results.length || view === 'grid';
    const renderCount = Math.min(results.length, visibleLimit);
    const frag = document.createDocumentFragment();
    for (let i = 0; i < renderCount; i++) frag.append(cardFor(results[i], terms));
    list.replaceChildren(frag);
    renderMoreFooter(moreWrap);

    // Loading / Empty states
    empty.replaceChildren();
    if (!results.length && found.running) {
      empty.hidden = false;
      const skel = make('div', 'skeletons');
      for (let i = 0; i < 5; i++) skel.append(make('div', 'skel-row'));
      empty.append(skel);
    } else if (!results.length) {
      empty.hidden = false;
      if (all.length > 0) {
        empty.append(
          make('p', 'empty-title', t('No results match your active filters')),
          make('p', 'faint', tf(all.length === 1 ? 'There is {n} total result for “{query}”.' : 'There are {n} total results for “{query}”.', { n: all.length.toLocaleString(), query: found.query })),
          action('Reset filters', resetFilters, 'ghost')
        );
      } else {
        empty.append(
          make('p', 'empty-title', tf('Nothing found for “{query}”', { query: found.query })),
          make('p', 'faint', t('Try another category scope, fewer words, or enable more providers under Where to search.'))
        );
      }
    } else {
      empty.hidden = true;
    }
  }

  function resetFilters() {
    only = subOnly = sourceFilter = sizeFilter = 'ALL';
    seededOnly = false;
    filterText = '';
    visibleLimit = PAGE_SIZE;
    if (resultsRefs) {
      resultsRefs.filterInput.value = '';
      resultsRefs.filterClear.hidden = true;
    }
    updateResultsView();
  }

  async function copyMagnet(r, btn) {
    try {
      let uri = '';
      if (demo) {
        uri = `magnet:?xt=urn:btih:${String(r.n).padStart(40, '0')}&dn=${encodeURIComponent(r.title)}`;
      } else {
        const reply = await fetch(`/api/result-magnet?search=${encodeURIComponent(found.id)}&n=${encodeURIComponent(r.n)}`);
        if (!reply.ok) { toast('That magnet link is no longer available.'); return; }
        uri = await reply.text();
      }
      if (navigator.clipboard?.writeText) await navigator.clipboard.writeText(uri);
      if (btn?.classList?.contains('icon-act')) {
        btn.classList.add('copied');
        btn.innerHTML = `<svg viewBox="0 0 24 24" aria-hidden="true">${UI_SVG.check}</svg>`;
        setTimeout(() => {
          if (!btn.isConnected) return;
          btn.classList.remove('copied');
          btn.innerHTML = `<svg viewBox="0 0 24 24" aria-hidden="true">${UI_SVG.magnet}</svg>`;
        }, 1800);
      }
      toast('Magnet link copied.');
    } catch {
      toast('Could not copy magnet link.');
    }
  }

  async function openSourcePage(r) {
    if (demo) { toast('Opened original post in browser.'); return; }
    if (!await send('open-result', { search: found.id, n: r.n })) toast('Could not open that source page.');
  }

  async function loadPostDetails(r, panel, shown) {
    const key = `${found.id}:${r.n}:${currentLanguage()}`;
    if (detailsCache.has(key)) {
      renderPostPanel(r, panel, detailsCache.get(key), shown);
      return;
    }
    // Loading state
    panel.replaceChildren(make('div', 'post-loading', '',
      make('div', 'skel-line wide'),
      make('div', 'skel-line'),
      make('div', 'skel-line short')));

    let data;
    try {
      if (demo) {
        data = demoPostDetails(r);
      } else {
        const reply = await fetch(`/api/result-details?search=${encodeURIComponent(found.id)}&n=${encodeURIComponent(r.n)}`);
        data = await reply.json();
      }
    } catch {
      data = { note: t('Could not load post details right now. You can open the original post in your browser.') };
    }
    detailsCache.set(key, data);
    if (panel.isConnected && expanded.has(r.n)) {
      renderPostPanel(r, panel, data, shown);
    }
  }

  function renderPostPanel(r, panel, d, shown) {
    panel.replaceChildren();

    // Forum header bar (breadcrumb, author/date, quick links)
    const head = make('div', 'post-head');
    const bylineWrap = make('div', 'post-byline');
    if (d.categoryPath) {
      bylineWrap.append(make('div', 'post-crumb', d.categoryPath));
    }
    const metaParts = [];
    if (d.author) metaParts.push(t('Posted by ') + d.author);
    if (d.posted) metaParts.push(d.posted);
    if (!metaParts.length && r.source) metaParts.push(r.source);
    bylineWrap.append(make('div', 'post-author', metaParts.join('  ·  ')));

    const headLinks = make('div', 'post-links');
    if (r.magnet) {
      headLinks.append(action(t('Copy magnet'), (e) => { e.stopPropagation(); copyMagnet(r, null); }, 'post-link'));
    }
    if (r.page || d.sourceUrl) {
      headLinks.append(action(t('Open original post') + ' ↗', (e) => { e.stopPropagation(); openSourcePage(r); }, 'post-link'));
    }
    head.append(bylineWrap, headLinks);
    panel.append(head);

    if (d.untranslated) {
      panel.append(make('p', 'post-untranslated', '', make('span', '', t('Some of this post could not be translated.')), action('Try again', (e) => {
        e.stopPropagation();
        detailsCache.delete(`${found.id}:${r.n}:${currentLanguage()}`);
        loadPostDetails(r, panel, shown);
      }, 'post-link')));
    }

    // The post's own pictures. ByteHole fetches them, so the page never contacts the sites that host them.
    const pictures = demo ? d.imageUrls || [] : Array.from({ length: d.images || 0 }, (x, i) => `/api/post-image?search=${encodeURIComponent(found.id)}&n=${encodeURIComponent(r.n)}&i=${i}`);
    if (pictures.length) {
      const strip = make('div', 'post-pics');
      const usable = [];
      const drop = (btn, src) => {
        btn.remove();
        usable.splice(usable.indexOf(src), 1);
        if (!usable.length) strip.remove();
      };
      for (const src of pictures) {
        usable.push(src);
        const img = make('img');
        const btn = make('button', 'post-pic', '', img);
        btn.type = 'button';
        btn.setAttribute('aria-label', t('Click to view larger'));
        img.alt = '';
        img.decoding = 'async';
        img.addEventListener('load', () => (img.naturalWidth < 60 || img.naturalHeight < 40 ? drop(btn, src) : btn.classList.add('loaded')));
        img.addEventListener('error', () => drop(btn, src));
        img.src = src;
        btn.addEventListener('click', (e) => { e.stopPropagation(); openLightbox(r, src, btn, shown.facts, shown.get, usable); });
        strip.append(btn);
      }
      panel.append(strip);
    }

    // Structured forum specs grid (Version, Developer, Format, System Requirements, etc.)
    const fields = Array.isArray(d.fields) ? d.fields : [];
    if (fields.length) {
      const dl = make('dl', 'post-specs');
      for (const f of fields) {
        const k = Array.isArray(f) ? f[0] : f.k;
        const v = Array.isArray(f) ? f[1] : f.v;
        if (!k || !v) continue;
        dl.append(make('div', 'post-spec', '', make('dt', '', k), make('dd', '', v)));
      }
      if (dl.childElementCount) panel.append(dl);
    }

    // Readable multi-paragraph post body (selectable text!)
    if (d.summary) {
      const body = make('div', 'post-body');
      for (const para of d.summary.split(/\n{2,}/)) {
        const trimmed = para.trim();
        if (trimmed) body.append(make('p', '', trimmed));
      }
      panel.append(body);
    }

    // Collapsible forum spoilers (e.g. Tracklist, Included Expansions, Installation Notes)
    const spoilers = Array.isArray(d.spoilers) ? d.spoilers : [];
    if (spoilers.length) {
      const wrap = make('div', 'post-spoilers');
      for (const sp of spoilers) {
        if (!sp?.body) continue;
        const det = document.createElement('details');
        det.className = 'post-spoiler';
        const sum = document.createElement('summary');
        sum.textContent = sp.title || t('Details');
        const content = make('div', 'post-spoiler-body', sp.body);
        det.append(sum, content);
        wrap.append(det);
      }
      if (wrap.childElementCount) panel.append(wrap);
    }

    // File list (when available, e.g. Internet Archive items)
    const files = Array.isArray(d.files) ? d.files : [];
    if (files.length) {
      const det = document.createElement('details');
      det.className = 'post-spoiler';
      const sum = document.createElement('summary');
      sum.textContent = tf('Files ({n})', { n: files.length });
      const ul = make('ul', 'post-files');
      for (const f of files) {
        const name = make('span', 'post-file-name', f.name);
        if (f.original) name.title = f.original;
        ul.append(make('li', '', '',
          name,
          make('span', 'post-file-size', f.size > 0 ? size(f.size) : '')));
      }
      det.append(sum, ul);
      panel.append(det);
    }

    // Fallback note when remote post had no inline body
    if (!d.summary && !fields.length && !spoilers.length && !files.length) {
      panel.append(make('p', 'post-note', d.note || t('No additional forum post details were found for this result.')));
    }
  }

  function resultCard(r, filterWords) {
    const typeKey = group(r);
    const alwaysOnline = r.seeds < 0 && (r.source === 'Internet Archive' || r.source === 'Blender open films');
    const level = alwaysOnline ? 'good'
      : r.seeds < 0 ? 'none'
      : r.seeds === 0 ? 'bad'
      : r.seeds < 5 ? 'warn'
      : 'good';
    const seedLabel = alwaysOnline ? t('Always online')
      : r.seeds < 0 ? t('Unlisted')
      : r.seeds === 0 ? t('No seeds')
      : tf(r.seeds === 1 ? '{n} seed' : '{n} seeds', { n: r.seeds.toLocaleString() });
    const peerLabel = r.peers >= 0 && r.seeds >= 0 ? tf(r.peers === 1 ? '{n} peer' : '{n} peers', { n: r.peers.toLocaleString() }) : '';

    // Calm, unformatted plain-text metadata facts for clean visual hierarchy
    const typeText = t(r.label || GROUPS[typeKey]);
    const downloads = r.popularity > 0 && tf('{n} downloads', { n: short.format(r.popularity) });
    const plainFacts = [typeText, r.source, r.license && t(r.license)].filter(Boolean);
    const lightboxFacts = [typeText, r.size > 0 && size(r.size), r.year > 0 && String(r.year), downloads, r.license && t(r.license), r.source].filter(Boolean);

    // Primary CTA
    const get = action(added.has(r.n) ? t('Added') : t('Get'), async (e) => {
      e.stopPropagation();
      added.add(r.n);
      get.disabled = true;
      get.textContent = t('Added');
      if (await send('grab', { search: found.id, n: r.n })) return;
      added.delete(r.n);
      get.disabled = false;
      get.textContent = t('Get');
      toast('That result is gone. Search again.');
    }, 'primary row-get');
    get.disabled = added.has(r.n);

    // Subtle neutral icon or lazy expandable artwork thumbnail
    const thumbUrl = demo ? r.thumbUrl : (r.thumb && found.id != null && r.n != null ? `/api/thumb?search=${encodeURIComponent(found.id)}&n=${encodeURIComponent(r.n)}` : '');
    const svgMarkup = `<svg viewBox="0 0 24 24" aria-hidden="true">${iconSvgFor(r)}</svg>`;
    let icon;
    if (thumbUrl) {
      icon = make('button', 'kind thumb');
      icon.type = 'button';
      icon.tabIndex = -1;
      icon.setAttribute('aria-label', t('Preview artwork for ') + r.title);
      icon.innerHTML = svgMarkup;
      const img = document.createElement('img');
      img.loading = 'lazy';
      img.decoding = 'async';
      img.alt = '';
      img.addEventListener('load', () => {
        if (img.naturalWidth < 24 || img.naturalHeight < 24) { img.remove(); return; }
        icon.classList.add('loaded');
        icon.tabIndex = 0;
        icon.title = t('Click to view larger');
        icon.addEventListener('click', (e) => {
          e.stopPropagation();
          openLightbox(r, img.src, icon, lightboxFacts, get);
        });
      });
      img.addEventListener('error', () => img.remove());
      img.src = thumbUrl;
      icon.append(img);
    } else {
      icon = make('span', 'kind');
      icon.innerHTML = svgMarkup;
    }

    const isOpen = expanded.has(r.n), shown = { facts: lightboxFacts, get };

    // Clickable title button (semantic, keyboard-accessible expand toggle) + plain unformatted subtitle
    const titleBtn = make('button', 'found-title', '', ...marked(r.title, filterWords));
    titleBtn.type = 'button';
    titleBtn.title = r.title;
    titleBtn.setAttribute('aria-expanded', String(isOpen));

    const meta = make('div', 'found-meta-plain', plainFacts.join('  ·  '));
    const main = make('div', 'found-main', '', titleBtn, meta);

    // Calm plain tabular size cell
    const sizeCell = make('div', 'found-size', r.size > 0 ? size(r.size) : '—');
    if (r.size <= 0) sizeCell.classList.add('faint');

    const yearCell = make('div', 'found-year', r.year > 0 ? String(r.year) : '');
    const popCell = make('div', 'found-pop', r.popularity > 0 ? short.format(r.popularity) : '');
    if (downloads) popCell.title = downloads;

    // Swarm health cell
    const seedsLine = make('span', 'seeds', '', make('i', 'dot'), seedLabel);
    seedsLine.dataset.level = level;
    const swarm = make('div', 'found-swarm', '', seedsLine);
    if (peerLabel) swarm.append(make('span', 'peers', peerLabel));

    // Actions cell (expand chevron + optional copy magnet + open source page + Get)
    const actions = make('div', 'found-actions');
    const chev = make('span', 'expand-chevron');
    chev.setAttribute('aria-hidden', 'true');
    chev.innerHTML = `<svg viewBox="0 0 24 24">${UI_SVG.chevron}</svg>`;

    if (r.magnet) {
      const mag = make('button', 'icon-act');
      mag.type = 'button';
      mag.title = t('Copy magnet link');
      mag.setAttribute('aria-label', t('Copy magnet link for ') + r.title);
      mag.innerHTML = `<svg viewBox="0 0 24 24" aria-hidden="true">${UI_SVG.magnet}</svg>`;
      mag.addEventListener('click', (e) => { e.stopPropagation(); copyMagnet(r, mag); });
      actions.append(mag);
    }
    if (r.page) {
      const ext = make('button', 'icon-act');
      ext.type = 'button';
      ext.title = t('Open source page');
      ext.setAttribute('aria-label', t('Open source page for ') + r.title);
      ext.innerHTML = `<svg viewBox="0 0 24 24" aria-hidden="true">${UI_SVG.external}</svg>`;
      ext.addEventListener('click', (e) => { e.stopPropagation(); openSourcePage(r); });
      actions.append(ext);
    }
    actions.append(get, chev);

    const row = make('div', 'found', '', icon, main, yearCell, popCell, sizeCell, swarm, actions);
    const panel = make('div', 'post-panel');
    panel.hidden = !isOpen;

    const card = make('article', 'result-card' + (isOpen ? ' expanded' : ''), '', row, panel);

    function toggleExpand() {
      const nowOpen = !expanded.has(r.n);
      if (nowOpen) {
        expanded.add(r.n);
        card.classList.add('expanded');
        titleBtn.setAttribute('aria-expanded', 'true');
        panel.hidden = false;
        loadPostDetails(r, panel, shown);
        if (view === 'grid') card.scrollIntoView({ block: 'nearest' });
      } else {
        expanded.delete(r.n);
        card.classList.remove('expanded');
        titleBtn.setAttribute('aria-expanded', 'false');
        panel.hidden = true;
      }
    }

    titleBtn.addEventListener('click', (e) => {
      e.stopPropagation();
      toggleExpand();
    });
    row.addEventListener('click', (e) => {
      if (e.target.closest('button, a')) return;
      toggleExpand();
    });

    if (isOpen) loadPostDetails(r, panel, shown);
    return card;
  }

  /** The title in pieces, with the searched and filtered words highlighted. */
  function marked(title, extraWords = []) {
    const words = [
      ...found.query.split(/[^\p{L}\p{N}]+/u).filter((w) => w.length > 1),
      ...extraWords.filter((w) => w.length > 1),
    ];
    const unique = [...new Set(words.map((w) => w.toLowerCase()))];
    if (!unique.length) return [title];
    const pattern = new RegExp('(' + unique.map(escapeRegExp).join('|') + ')', 'giu');
    return title.split(pattern).map((part, i) => (i % 2 ? make('mark', '', part) : part));
  }

  async function drawFeeds(body) {
    const url = make('input'), words = make('input');
    url.placeholder = t('Address of an RSS feed');
    words.placeholder = t('Words to grab, such as: linux 1080p -beta');
    const form = make('form', 'adder', '', url, words, make('button', 'primary', t('Follow')));
    form.addEventListener('submit', async (e) => {
      e.preventDefault();
      if (!url.value.trim()) return;
      form.querySelector('button').disabled = true;
      await send('feed-add', { url: url.value, words: words.value });
      draw();
    });
    body.append(make('p', 'faint', t('New items whose title has all your words download by themselves. A minus keeps a word out. Leave the words empty to only look.')), form);
    const feeds = await read('feeds').catch(() => []);
    feeds.forEach((feed, n) => {
      body.append(make('div', 'row feed', '', make('div', '', '', make('b', '', feed.url.replace(/^https?:\/\//, '')), make('small', 'faint', feed.words ? t('Grabs: ') + feed.words : t('Only looking'))),
        action(t('Unfollow'), async () => { await send('feed-remove', { n }); draw(); }, 'ghost')));
      if (feed.problem) body.append(make('p', 'warning', feed.problem));
      for (const item of feed.items) {
        body.append(make('div', 'found feed-item', '', make('div', '', '', make('b', '', item.title), make('small', 'faint', item.size > 0 ? size(item.size) : '')),
          make('span', 'seeds', item.seeds >= 0 ? item.seeds + ' seeds' : ''),
          action(t('Get'), (e) => { e.target.disabled = true; e.target.textContent = t('Added'); send('feed-grab', { url: feed.url, item: item.id }); }, 'primary')));
      }
    });
  }

  async function drawSources(body) {
    const wrap = make('div');
    body.append(wrap);
    await providers.draw(wrap);
  }

  return { search, open, close, closeLightbox, toggle: (which) => (box.hidden || tab !== which ? open(which) : close()), isOpen: (which) => !box.hidden && tab === which, redraw: (which) => { if (!box.hidden && tab === which) draw(); }, hasResults: () => !!found?.query };
}
