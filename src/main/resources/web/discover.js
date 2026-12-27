// What opens under the bar at the top: search results, answers, feeds, and the places that are searched.
import { $, action, make, size } from './util.js';
import { demoSearch, demoFeeds, demoPostDetails, demoResultFiles } from './demo.js';
import { addToken, chipLabel, copiesOf, dropRaw, dropToken, filterPanel, hasToken, matches, mergeSame, parseQuery, sourcesOf, splitSearch, subsOf, tagsOf } from './filters.js';

const GROUPS = { ALL: 'All', VIDEO: 'Video', AUDIO: 'Audio', GAME: 'Games', SOFTWARE: 'Software', SYSTEM: 'OS', BOOK: 'Books', DATA: 'Data', OTHER: 'Other' };
const CATEGORIES = [
  ['all', 'All categories'], ['movies', 'Movies'], ['tv', 'TV'], ['music', 'Music'],
  ['games', 'Games'], ['anime', 'Anime'], ['software', 'Software'], ['books', 'Books'],
];
const group = (r) => (GROUPS[r.type] ? r.type : 'OTHER');
const SORTS = {
  best: ['Relevance'],
  seeds: ['Most seeds', (a, b) => (b.seeds ?? -1) - (a.seeds ?? -1)],
  peers: ['Most peers', (a, b) => (b.peers ?? -1) - (a.peers ?? -1)],
  popular: ['Most downloads', (a, b) => (b.popularity ?? -1) - (a.popularity ?? -1)],
  year: ['Newest', (a, b) => (b.year || 0) - (a.year || 0)],
  size: ['Largest', (a, b) => (b.size ?? -1) - (a.size ?? -1)],
  smallest: ['Smallest', (a, b) => {
    const as = a.size > 0 ? a.size : Number.MAX_SAFE_INTEGER;
    const bs = b.size > 0 ? b.size : Number.MAX_SAFE_INTEGER;
    return as - bs;
  }],
};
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
  chevron: '<path d="m6 9 6 6 6-6"/>',
  sliders: '<path d="M4 7h9M17 7h3M4 17h3M11 17h9"/><circle cx="15" cy="7" r="2"/><circle cx="9" cy="17" r="2"/>',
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

function escapeRegExp(s) {
  return s.replace(/[.*+?^${}()|[\]\\]/g, '\\$&');
}

export function createDiscover({ send, toast, demo, providers, drawAnswers }) {
  const box = $('discover');
  const lightbox = $('lightbox');
  let tab = 'results', found = null, timer = 0, sort = 'best', only = 'ALL', subOnly = 'ALL', category = 'all', sourceFilter = 'ALL', filterText = '', added = new Set();
  let visibleLimit = PAGE_SIZE, currentItems = [], currentTerms = [], moreObserver = null;
  let expanded = new Set(), detailsCache = new Map();
  let panelOpen = false, merge = true, fileLists = new Map(), fileNames = new Map();
  let lbTrigger = null, lbResult = null, lbRowGet = null;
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

  /** Filters typed with the search ("blender os:linux size:<1gb") stay here; the sites are asked for the words alone. */
  async function search(text, cat = category) {
    const { words: query, filters } = splitSearch(text);
    category = cat || 'all';
    found = { query, category, running: true, results: [], problems: [], waiting: [] };
    only = 'ALL';
    subOnly = 'ALL';
    sourceFilter = 'ALL';
    filterText = filters;
    fileLists = new Map();
    fileNames = new Map();
    visibleLimit = PAGE_SIZE;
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
    if (found?.running) timer = setTimeout(poll, 500);
  }

  function header() {
    const tabs = make('div', 'tabs');
    tabs.setAttribute('role', 'tablist');
    for (const [key, label] of [['results', 'Results'], ['answers', 'Answers'], ['feeds', 'Feeds'], ['sources', 'Where to search']]) {
      const btn = action(label, () => open(key), key === tab ? 'on' : '');
      btn.setAttribute('role', 'tab');
      btn.setAttribute('aria-selected', String(key === tab));
      tabs.append(btn);
    }
    const shut = action('×', close, 'x');
    shut.setAttribute('aria-label', 'Close search panel');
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
    select.setAttribute('aria-label', 'Search category scope');
    for (const [key, label] of CATEGORIES) select.append(new Option(label, key, false, key === category));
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
        make('span', 'faint', 'Search scope'),
        buildScopeSelect());
      body.append(
        scopeRow,
        make('p', 'faint', 'Search free films, music, books, Linux systems, open-source apps, or add your own sites and qBittorrent Python plugins under Where to search.'),
        make('div', 'filters', '', ...IDEAS.map((idea) => action(idea, () => { $('omni-input').value = idea; search(idea); }, 'pill')))
      );
      return [body];
    }

    const toolbar = make('div', 'results-toolbar');
    const topBar = make('div', 'toolbar-top');

    const statusWrap = make('div', 'toolbar-status');
    const countEl = make('span', 'results-count');
    countEl.setAttribute('role', 'status');
    const liveEl = make('span', 'stream-pill');
    liveEl.hidden = true;
    statusWrap.append(countEl, liveEl);

    const utilityWrap = make('div', 'toolbar-controls');
    const scopeSelect = buildScopeSelect();

    // Kept mounted, so typing in it is never interrupted by results arriving.
    const filterBox = make('div', 'filter-box');
    const filterIcon = document.createElementNS('http://www.w3.org/2000/svg', 'svg');
    filterIcon.setAttribute('viewBox', '0 0 24 24');
    filterIcon.setAttribute('aria-hidden', 'true');
    filterIcon.innerHTML = UI_SVG.search;
    const filterInput = make('input', 'filter-input');
    filterInput.type = 'search';
    filterInput.placeholder = 'Filter: words, -not, size:>1gb';
    filterInput.setAttribute('aria-label', 'Filter these results. Words, -word, size:>1gb, seeds:>10, os:windows and more.');
    filterInput.spellcheck = false;
    filterInput.value = filterText;
    const setText = (value, focus) => {
      filterText = value;
      visibleLimit = PAGE_SIZE;
      if (filterInput.value !== value) filterInput.value = value;
      filterClear.hidden = !value;
      updateResultsView();
      if (focus) filterInput.focus();
    };
    const filterClear = action('×', () => setText('', true), 'filter-clear');
    filterClear.setAttribute('aria-label', 'Clear result filter');
    filterClear.hidden = !filterText;
    filterInput.addEventListener('input', () => setText(filterInput.value));
    filterInput.addEventListener('keydown', (e) => {
      if (e.key === 'Escape' && filterText) {
        e.stopPropagation();
        setText('');
      }
    });
    filterBox.append(filterIcon, filterInput, filterClear);

    const filterBtn = make('button', 'tool-btn');
    filterBtn.type = 'button';
    filterBtn.setAttribute('aria-controls', 'filter-panel');
    filterBtn.innerHTML = `<svg viewBox="0 0 24 24" aria-hidden="true">${UI_SVG.sliders}</svg><span>Filters</span><b hidden></b>`;
    filterBtn.addEventListener('click', () => { panelOpen = !panelOpen; updateResultsView(); });

    const order = make('select', 'tool-select sort-select');
    order.setAttribute('aria-label', 'Sort results');
    for (const [key, [label]] of Object.entries(SORTS)) order.append(new Option(label, key, false, key === sort));
    order.addEventListener('change', () => {
      sort = order.value;
      visibleLimit = PAGE_SIZE;
      updateResultsView();
    });

    utilityWrap.append(filterBox, filterBtn, scopeSelect, order);
    topBar.append(statusWrap, utilityWrap);

    const filterRow = make('div', 'toolbar-filters');
    const subRow = make('div', 'filters sub');
    subRow.hidden = true;
    const panel = make('div', 'filter-panel');
    panel.id = 'filter-panel';
    panel.hidden = true;
    const chips = make('div', 'filter-chips');
    chips.hidden = true;

    toolbar.append(topBar, filterRow, subRow, panel, chips);

    const scroll = make('div', 'scroll results-scroll');
    const alerts = make('div', 'results-alerts');
    const colHead = make('div', 'results-head', '',
      make('span', '', 'Result — click any row for details and files'),
      make('span', 'col-size', 'Size'),
      make('span', 'col-swarm', 'Swarm'),
      make('span', 'col-act', 'Actions'));
    const list = make('div', 'results');
    const moreWrap = make('div', 'results-more');
    moreWrap.hidden = true;
    const empty = make('div', 'results-empty');
    empty.hidden = true;
    scroll.append(alerts, colHead, list, moreWrap, empty);

    if (typeof IntersectionObserver !== 'undefined') {
      moreObserver = new IntersectionObserver((entries) => {
        if (entries.some((e) => e.isIntersecting) && currentItems.length > visibleLimit) {
          appendMoreRows();
        }
      }, { root: scroll, rootMargin: '220px' });
      moreObserver.observe(moreWrap);
    }

    resultsRefs = { countEl, liveEl, filterRow, subRow, alerts, colHead, list, moreWrap, empty, panel, chips, filterBtn, setText, scroll };
    updateResultsView();
    return [toolbar, scroll];
  }

  function appendMoreRows() {
    if (!resultsRefs || currentItems.length <= visibleLimit) return;
    const { list, moreWrap } = resultsRefs;
    const start = visibleLimit;
    visibleLimit = Math.min(currentItems.length, visibleLimit + PAGE_SIZE);
    const frag = document.createDocumentFragment();
    for (let i = start; i < visibleLimit; i++) frag.append(resultCard(currentItems[i], currentTerms));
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
    const btn = action(`Show ${nextBatch} more (${remaining.toLocaleString()} remaining)`, () => appendMoreRows(), 'ghost');
    moreWrap.replaceChildren(btn);
  }

  function resetFilters() {
    only = 'ALL';
    subOnly = 'ALL';
    sourceFilter = 'ALL';
    resultsRefs.setText('');
  }

  function updateResultsView() {
    if (!resultsRefs || !found?.query) return;
    const { countEl, liveEl, filterRow, subRow, alerts, colHead, list, moreWrap, empty, panel, chips, filterBtn, setText } = resultsRefs;

    const raw = found.results || [];
    const all = merge ? mergeSame(raw) : raw;
    const merged = raw.length - all.length;
    const tokens = parseQuery(filterText);
    const ctx = { files: fileNames };
    const terms = tokens.filter((t) => !t.key && !t.not).flatMap((t) => t.value.split(/\s+/));

    const byText = tokens.length ? all.filter((r) => matches(r, tokens, ctx)) : all;
    const sourceCounts = {};
    for (const r of byText) for (const s of sourcesOf(r)) sourceCounts[s] = (sourceCounts[s] || 0) + 1;
    const allSources = [...new Set(raw.map((r) => r.source).filter(Boolean))].sort();
    if (sourceFilter !== 'ALL' && !allSources.includes(sourceFilter)) sourceFilter = 'ALL';

    const bySource = sourceFilter === 'ALL' ? byText : byText.filter((r) => sourcesOf(r).includes(sourceFilter));
    const counts = { ALL: bySource.length };
    for (const r of bySource) counts[group(r)] = (counts[group(r)] || 0) + 1;
    if (only !== 'ALL' && !counts[only]) { only = 'ALL'; subOnly = 'ALL'; }

    const primary = only === 'ALL' ? bySource : bySource.filter((r) => group(r) === only);
    // A result that runs on several systems is counted under each of them.
    const subCounts = {};
    if (only !== 'ALL') {
      for (const r of primary) for (const sub of subsOf(r)) subCounts[sub] = (subCounts[sub] || 0) + 1;
    }
    const subKeys = Object.keys(subCounts).sort((a, b) => subCounts[b] - subCounts[a] || a.localeCompare(b));
    if (subKeys.length < 2 || !subCounts[subOnly]) subOnly = 'ALL';

    const results = subOnly === 'ALL' ? primary.slice() : primary.filter((r) => subsOf(r).includes(subOnly));
    if (SORTS[sort]?.[1]) results.sort(SORTS[sort][1]);

    const filtered = results.length !== all.length;
    countEl.textContent = (!all.length && found.running
      ? `Searching “${found.query}”`
      : filtered
        ? `${results.length.toLocaleString()} of ${all.length.toLocaleString()} results`
        : `${all.length.toLocaleString()} ${all.length === 1 ? 'result' : 'results'}`)
      + (merged ? `  ·  ${merged} on more than one site` : '');

    if (found.running) {
      liveEl.hidden = false;
      const waitText = found.waiting?.length ? 'Waiting: ' + found.waiting.join(', ') : 'Streaming results…';
      liveEl.replaceChildren(make('i', 'dot'), make('span', '', waitText));
    } else {
      liveEl.hidden = true;
    }

    filterRow.replaceChildren();
    if (all.length > 0) {
      const catPills = make('div', 'filters');
      catPills.setAttribute('role', 'group');
      catPills.setAttribute('aria-label', 'Filter by content type');
      for (const [key, label] of Object.entries(GROUPS)) {
        if (key !== 'ALL' && !counts[key]) continue;
        const pill = action(label, () => { only = key; subOnly = 'ALL'; visibleLimit = PAGE_SIZE; updateResultsView(); }, 'pill' + (key === only ? ' on' : ''));
        pill.dataset.type = key;
        pill.append(make('span', '', String(counts[key] || 0)));
        catPills.append(pill);
      }
      filterRow.append(catPills);

      if (allSources.length >= 2) {
        const srcWrap = make('div', 'source-filter');
        if (allSources.length <= 5) {
          srcWrap.setAttribute('role', 'group');
          srcWrap.setAttribute('aria-label', 'Filter by source');
          const allBtn = action('All sources', () => { sourceFilter = 'ALL'; visibleLimit = PAGE_SIZE; updateResultsView(); }, 'src-pill' + (sourceFilter === 'ALL' ? ' on' : ''));
          srcWrap.append(allBtn);
          for (const s of allSources) {
            const btn = action(s, () => { sourceFilter = sourceFilter === s ? 'ALL' : s; visibleLimit = PAGE_SIZE; updateResultsView(); }, 'src-pill' + (sourceFilter === s ? ' on' : ''));
            btn.append(make('span', '', String(sourceCounts[s] || 0)));
            srcWrap.append(btn);
          }
        } else {
          const src = make('select', 'tool-select');
          src.setAttribute('aria-label', 'Filter by source');
          src.append(new Option(`All sources (${allSources.length})`, 'ALL', false, sourceFilter === 'ALL'));
          for (const s of allSources) src.append(new Option(`${s} (${sourceCounts[s] || 0})`, s, false, s === sourceFilter));
          src.addEventListener('change', () => { sourceFilter = src.value; visibleLimit = PAGE_SIZE; updateResultsView(); });
          srcWrap.append(src);
        }
        filterRow.append(srcWrap);
      }
      filterRow.hidden = false;
    } else {
      filterRow.hidden = true;
    }

    subRow.replaceChildren();
    if (only !== 'ALL' && subKeys.length >= 2) {
      subRow.hidden = false;
      const allSub = action('All ' + GROUPS[only].toLowerCase(), () => { subOnly = 'ALL'; visibleLimit = PAGE_SIZE; updateResultsView(); }, 'pill' + (subOnly === 'ALL' ? ' on' : ''));
      allSub.append(make('span', '', String(primary.length)));
      subRow.append(allSub);
      for (const key of subKeys) {
        const pill = action(key, () => { subOnly = key; visibleLimit = PAGE_SIZE; updateResultsView(); }, 'pill' + (key === subOnly ? ' on' : ''));
        pill.append(make('span', '', String(subCounts[key])));
        subRow.append(pill);
      }
    } else {
      subRow.hidden = true;
    }

    // The Filters button, its panel and the chips that say what is narrowing the list.
    const active = tokens.length + (only !== 'ALL') + (subOnly !== 'ALL') + (sourceFilter !== 'ALL');
    const badge = filterBtn.querySelector('b');
    badge.hidden = !active;
    badge.textContent = String(active);
    filterBtn.classList.toggle('on', panelOpen);
    filterBtn.setAttribute('aria-expanded', String(panelOpen));
    filterBtn.setAttribute('aria-label', active ? `Filters, ${active} in use` : 'Filters');
    panel.hidden = !panelOpen || !all.length;
    const focused = panel.contains(document.activeElement) ? document.activeElement : null;
    if (!panel.hidden && focused?.tagName !== 'INPUT') {
      const scoped = all.filter((r) => (sourceFilter === 'ALL' || sourcesOf(r).includes(sourceFilter)) && (only === 'ALL' || group(r) === only) && (subOnly === 'ALL' || subsOf(r).includes(subOnly)));
      panel.replaceChildren(...filterPanel({ results: scoped, tokens, ctx, text: filterText, setText, merge, merged,
        setMerge: (on) => { merge = on; visibleLimit = PAGE_SIZE; updateResultsView(); } }));
      if (focused?.dataset.focus) [...panel.querySelectorAll('[data-focus]')].find((el) => el.dataset.focus === focused.dataset.focus)?.focus();
    }

    const chosen = [];
    if (only !== 'ALL') chosen.push([GROUPS[only], () => { only = 'ALL'; subOnly = 'ALL'; updateResultsView(); }]);
    if (subOnly !== 'ALL') chosen.push([subOnly, () => { subOnly = 'ALL'; updateResultsView(); }]);
    if (sourceFilter !== 'ALL') chosen.push([sourceFilter, () => { sourceFilter = 'ALL'; updateResultsView(); }]);
    for (const t of tokens) if (t.key || t.not || t.phrase) chosen.push([chipLabel(t), () => setText(dropRaw(filterText, t.raw)), t.bad]);
    chips.hidden = !chosen.length;
    chips.replaceChildren(...chosen.map(([label, drop, bad]) => {
      const chip = make('button', 'fchip' + (bad ? ' bad' : ''), '', make('span', '', label), make('i', '', '×'));
      chip.type = 'button';
      chip.setAttribute('aria-label', 'Remove filter: ' + label);
      chip.addEventListener('click', () => { visibleLimit = PAGE_SIZE; drop(); });
      return chip;
    }), ...(chosen.length > 1 ? [action('Clear all', resetFilters, 'plain fchip-clear')] : []));

    alerts.replaceChildren(...(found.problems || []).map((problem) => make('p', 'warning', problem)));
    alerts.hidden = !alerts.childElementCount;

    // Drawn in batches, so that hundreds of results do not stall the page.
    currentItems = results;
    currentTerms = terms;
    colHead.hidden = !results.length;
    const renderCount = Math.min(results.length, visibleLimit);
    const frag = document.createDocumentFragment();
    for (let i = 0; i < renderCount; i++) frag.append(resultCard(results[i], terms));
    list.replaceChildren(frag);
    renderMoreFooter(moreWrap);

    empty.replaceChildren();
    if (!results.length && found.running) {
      empty.hidden = false;
      const skel = make('div', 'skeletons');
      for (let i = 0; i < 5; i++) skel.append(make('div', 'skel-row'));
      empty.append(skel);
    } else if (!results.length) {
      empty.hidden = false;
      if (all.length > 0 && active) {
        empty.append(
          make('p', 'empty-title', 'No results match your filters'),
          make('p', 'faint', `There ${all.length === 1 ? 'is' : 'are'} ${all.length.toLocaleString()} ${all.length === 1 ? 'result' : 'results'} for “${found.query}”. Remove a filter above, or all of them.`),
          action('Clear all filters', resetFilters, 'ghost')
        );
      } else {
        empty.append(
          make('p', 'empty-title', `Nothing found for “${found.query}”`),
          make('p', 'faint', 'Try another category scope, fewer words, or enable more providers under Where to search.')
        );
      }
    } else {
      empty.hidden = true;
    }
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

  async function loadPostDetails(r, panel) {
    const key = `${found.id}:${r.n}`;
    if (detailsCache.has(key)) {
      renderPostPanel(r, panel, detailsCache.get(key));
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
      data = { note: 'Could not load post details right now. You can open the original post in your browser.' };
    }
    detailsCache.set(key, data);
    if (panel.isConnected && expanded.has(r.n)) {
      renderPostPanel(r, panel, data);
    }
  }

  function renderPostPanel(r, panel, d) {
    panel.replaceChildren();

    // Forum header bar (breadcrumb, author/date, quick links)
    const head = make('div', 'post-head');
    const bylineWrap = make('div', 'post-byline');
    if (d.categoryPath) {
      bylineWrap.append(make('div', 'post-crumb', d.categoryPath));
    }
    const metaParts = [];
    if (d.author) metaParts.push('Posted by ' + d.author);
    if (d.posted) metaParts.push(d.posted);
    if (!metaParts.length && r.source) metaParts.push(r.source);
    bylineWrap.append(make('div', 'post-author', metaParts.join('  ·  ')));

    const headLinks = make('div', 'post-links');
    if (r.magnet) {
      headLinks.append(action('Copy magnet', (e) => { e.stopPropagation(); copyMagnet(r, null); }, 'post-link'));
    }
    if (r.page || d.sourceUrl) {
      headLinks.append(action('Open original post ↗', (e) => { e.stopPropagation(); openSourcePage(r); }, 'post-link'));
    }
    head.append(bylineWrap, headLinks);
    panel.append(head);

    const others = copiesOf(r).filter((c) => c.n !== r.n);
    if (others.length) {
      const row = make('div', 'post-also', '', make('span', 'faint', 'Also on'));
      for (const c of others) {
        const get = action(`${c.source}${c.seeds >= 0 ? '  ·  ' + c.seeds.toLocaleString() + (c.seeds === 1 ? ' seed' : ' seeds') : ''}`, async (e) => {
          e.stopPropagation();
          get.disabled = true;
          if (!await send('grab', { search: found.id, n: c.n })) { get.disabled = false; toast('That result is gone. Search again.'); }
        }, 'ghost');
        get.title = 'Get it from ' + c.source;
        row.append(get);
      }
      panel.append(row);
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
        sum.textContent = sp.title || 'Details';
        const content = make('div', 'post-spoiler-body', sp.body);
        det.append(sum, content);
        wrap.append(det);
      }
      if (wrap.childElementCount) panel.append(wrap);
    }

    if (!d.summary && !fields.length && !spoilers.length) {
      panel.append(make('p', 'post-note', d.note || 'The site says nothing more about this result.'));
    }

    panel.append(filesBlock(r, Array.isArray(d.files) ? d.files : []));
  }

  async function readFiles(r) {
    try {
      if (demo) return demoResultFiles(r);
      return await (await fetch(`/api/result-files?search=${encodeURIComponent(found.id)}&n=${encodeURIComponent(r.n)}`)).json();
    } catch {
      return { files: [], more: 0, total: 0, note: 'The file list could not be read right now.' };
    }
  }

  /** What is inside a result. Sites with an account count every fetch, so there the list is read only when asked for. */
  function filesBlock(r, given) {
    const key = `${found.id}:${r.n}`;
    const det = document.createElement('details');
    det.className = 'post-spoiler files-block';
    det.open = true;
    const sum = document.createElement('summary');
    sum.textContent = 'Files';
    const body = make('div', 'files-body');
    det.append(sum, body);

    const show = (listing) => {
      const files = listing.files || [];
      if (!files.length) {
        body.replaceChildren(make('p', 'post-note', listing.note || 'This result does not say what is inside.'), action('Try again', load, 'ghost'));
        return;
      }
      fileNames.set(r.n, files.map((f) => f.name.toLowerCase()).join('\n'));
      const total = listing.total > 0 ? listing.total : files.reduce((sum, f) => sum + Math.max(0, f.size), 0);
      const count = files.length + (listing.more || 0);
      sum.textContent = `Files (${count.toLocaleString()}${total > 0 ? '  ·  ' + size(total) : ''})`;
      const ul = make('ul', 'post-files');
      const fill = (word) => {
        const rows = word ? files.filter((f) => f.name.toLowerCase().includes(word)) : files;
        ul.replaceChildren(...rows.slice(0, 400).map((f) => {
          const cut = f.name.lastIndexOf('/') + 1;
          return make('li', '', '', make('span', 'post-file-name', '', make('i', '', f.name.slice(0, cut)), f.name.slice(cut)),
            make('span', 'post-file-size', f.size > 0 ? size(f.size) : ''));
        }));
        if (!rows.length) ul.append(make('li', 'faint', 'No file has that in its name.'));
        if (rows.length > 400) ul.append(make('li', 'faint', `${(rows.length - 400).toLocaleString()} more. Type part of a name to narrow the list.`));
      };
      fill('');
      const parts = [ul];
      if (files.length > 12) {
        const find = make('input', 'files-find');
        find.type = 'search';
        find.placeholder = 'Find a file';
        find.setAttribute('aria-label', 'Find a file in ' + r.title);
        find.addEventListener('input', () => fill(find.value.trim().toLowerCase()));
        find.addEventListener('click', (e) => e.stopPropagation());
        parts.unshift(find);
      }
      if (listing.more) parts.push(make('p', 'faint', `${listing.more.toLocaleString()} more files are not listed.`));
      body.replaceChildren(...parts);
    };

    async function load() {
      body.replaceChildren(make('div', 'post-loading', '', make('div', 'skel-line wide'), make('div', 'skel-line'), make('div', 'skel-line short')));
      if (!fileLists.has(key)) fileLists.set(key, readFiles(r));
      const listing = await fileLists.get(key);
      if (!listing.files?.length) fileLists.delete(key);
      if (body.isConnected) show(listing);
    }

    if (given.length) show({ files: given, more: 0, total: 0, note: '' });
    else if (fileLists.has(key) || !r.account) load();
    else {
      body.append(make('p', 'post-note', `${r.source} counts what is fetched with your account, so the list is read when you ask for it.`),
        action('Show files', load, 'ghost'));
    }
    return det;
  }

  function resultCard(r, filterWords) {
    const typeKey = group(r);
    const alwaysOnline = r.seeds < 0 && (r.source === 'Internet Archive' || r.source === 'Blender open films');
    const level = alwaysOnline ? 'good'
      : r.seeds < 0 ? 'none'
      : r.seeds === 0 ? 'bad'
      : r.seeds < 5 ? 'warn'
      : 'good';
    const seedLabel = alwaysOnline ? 'Always online'
      : r.seeds < 0 ? 'Unlisted'
      : r.seeds === 0 ? 'No seeds'
      : r.seeds.toLocaleString() + (r.seeds === 1 ? ' seed' : ' seeds');
    const peerLabel = r.peers >= 0 && r.seeds >= 0 ? `${r.peers.toLocaleString()} ${r.peers === 1 ? 'peer' : 'peers'}` : '';

    // Calm, unformatted plain-text metadata facts for clean visual hierarchy
    const typeText = r.label || (typeKey !== 'OTHER' ? GROUPS[typeKey] : 'Other');
    const from = sourcesOf(r);
    const plainFacts = [
      typeText,
      from.length > 2 ? `${from[0]} and ${from.length - 1} more sites` : from.join(' and '),
      r.year > 0 && String(r.year),
      r.popularity > 0 && short.format(r.popularity) + ' downloads',
      r.license,
    ].filter(Boolean);
    const lightboxFacts = [typeText, r.size > 0 && size(r.size), r.year > 0 && String(r.year), r.popularity > 0 && short.format(r.popularity) + ' downloads', r.license, r.source].filter(Boolean);

    // Primary CTA
    const get = action(added.has(r.n) ? 'Added' : 'Get', async (e) => {
      e.stopPropagation();
      added.add(r.n);
      get.disabled = true;
      get.textContent = 'Added';
      if (await send('grab', { search: found.id, n: r.n })) return;
      added.delete(r.n);
      get.disabled = false;
      get.textContent = 'Get';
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
      icon.setAttribute('aria-label', 'Preview artwork for ' + r.title);
      icon.innerHTML = svgMarkup;
      const img = document.createElement('img');
      img.loading = 'lazy';
      img.decoding = 'async';
      img.alt = '';
      img.addEventListener('load', () => {
        if (img.naturalWidth < 24 || img.naturalHeight < 24) { img.remove(); return; }
        icon.classList.add('loaded');
        icon.tabIndex = 0;
        icon.title = 'Click to view larger';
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

    const isOpen = expanded.has(r.n);

    // Clickable title button (semantic, keyboard-accessible expand toggle) + plain unformatted subtitle
    const titleBtn = make('button', 'found-title', '', ...marked(r.title, filterWords));
    titleBtn.type = 'button';
    titleBtn.title = r.title;
    titleBtn.setAttribute('aria-expanded', String(isOpen));

    const meta = make('div', 'found-meta-plain', plainFacts.join('  ·  '));
    if (from.length > 1) meta.title = 'Found on ' + from.join(', ');
    const main = make('div', 'found-main', '', titleBtn, meta);
    const tags = tagsOf(r).slice(0, 4);
    if (tags.length) {
      const now = parseQuery(filterText);
      main.append(make('div', 'found-tags', '', ...tags.map((tag) => {
        const value = tag.toLowerCase(), on = hasToken(now, 'tag', value);
        const chip = action(tag, (e) => {
          e.stopPropagation();
          resultsRefs?.setText(on ? dropToken(filterText, 'tag', value) : addToken(filterText, 'tag', value));
        }, 'tagchip' + (on ? ' on' : ''));
        chip.setAttribute('aria-pressed', String(on));
        chip.title = on ? 'Stop filtering by ' + tag : 'Show only ' + tag;
        return chip;
      })));
    }

    // Calm plain tabular size cell
    const sizeCell = make('div', 'found-size', r.size > 0 ? size(r.size) : '—');
    if (r.size <= 0) sizeCell.classList.add('faint');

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
      mag.title = 'Copy magnet link';
      mag.setAttribute('aria-label', 'Copy magnet link for ' + r.title);
      mag.innerHTML = `<svg viewBox="0 0 24 24" aria-hidden="true">${UI_SVG.magnet}</svg>`;
      mag.addEventListener('click', (e) => { e.stopPropagation(); copyMagnet(r, mag); });
      actions.append(mag);
    }
    if (r.page) {
      const ext = make('button', 'icon-act');
      ext.type = 'button';
      ext.title = 'Open source page';
      ext.setAttribute('aria-label', 'Open source page for ' + r.title);
      ext.innerHTML = `<svg viewBox="0 0 24 24" aria-hidden="true">${UI_SVG.external}</svg>`;
      ext.addEventListener('click', (e) => { e.stopPropagation(); openSourcePage(r); });
      actions.append(ext);
    }
    actions.append(get, chev);

    const row = make('div', 'found', '', icon, main, sizeCell, swarm, actions);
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
        loadPostDetails(r, panel);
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

    if (isOpen) loadPostDetails(r, panel);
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
        body.append(make('div', 'found feed-item', '', make('div', '', '', make('b', '', item.title), make('small', 'faint', item.size > 0 ? size(item.size) : '')),
          make('span', 'seeds', item.seeds >= 0 ? item.seeds + ' seeds' : ''),
          action('Get', (e) => { e.target.disabled = true; e.target.textContent = 'Added'; send('feed-grab', { url: feed.url, item: item.id }); }, 'primary')));
      }
    });
  }

  async function drawSources(body) {
    const wrap = make('div');
    body.append(wrap);
    await providers.draw(wrap);
  }

  function openFilters() {
    panelOpen = true;
    open('results');
    resultsRefs?.filterBtn.focus();
  }

  return { search, open, close, closeLightbox, openFilters, toggle: (which) => (box.hidden || tab !== which ? open(which) : close()), isOpen: (which) => !box.hidden && tab === which, redraw: (which) => { if (!box.hidden && tab === which) draw(); }, hasResults: () => !!found?.query };
}
