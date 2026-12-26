// What opens under the bar at the top: search results, answers, feeds, and the places that are searched.
import { $, action, make, size, toggle } from './util.js';
import { demoSearch, demoFeeds } from './demo.js';

const KINDS = { prowlarr: ['Prowlarr', 'http://localhost:9696'], jackett: ['Jackett', 'http://localhost:9117'], torznab: ['Torznab feed', 'https://…/api'] };

const GROUPS = { ALL: 'All', VIDEO: 'Video', AUDIO: 'Audio', BOOK: 'Books', APPS: 'Software', DATA: 'Data', OTHER: 'Other' };
const group = (r) => (r.type === 'SYSTEM' || r.type === 'SOFTWARE' ? 'APPS' : r.type);
const SORTS = {
  best: ['Best match'], seeds: ['Most seeds', (a, b) => b.seeds - a.seeds], popular: ['Most downloaded', (a, b) => b.popularity - a.popularity],
  size: ['Largest', (a, b) => b.size - a.size], year: ['Newest', (a, b) => b.year - a.year],
};
const ICONS = {
  VIDEO: '<rect x="3" y="5" width="18" height="14" rx="3"/><path d="m10 9 5 3-5 3z"/>',
  AUDIO: '<path d="M9 18V6l11-2v12"/><circle cx="6.5" cy="18" r="2.5"/><circle cx="17.5" cy="16" r="2.5"/>',
  BOOK: '<path d="M12 6c-2-1.5-5-2-9-2v14c4 0 7 .5 9 2 2-1.5 5-2 9-2V4c-4 0-7 .5-9 2zm0 0v14"/>',
  SYSTEM: '<circle cx="12" cy="12" r="9"/><circle cx="12" cy="12" r="2.5"/>',
  SOFTWARE: '<rect x="4" y="4" width="16" height="16" rx="3"/><path d="M4 9h16"/>',
  DATA: '<ellipse cx="12" cy="6" rx="8" ry="3"/><path d="M4 6v12c0 1.7 3.6 3 8 3s8-1.3 8-3V6M4 12c0 1.7 3.6 3 8 3s8-1.3 8-3"/>',
  OTHER: '<path d="M14 3H6v18h12V7zm0 0v4h4"/>',
};
const NOTES = {
  ARCHIVE: 'Films, music, books and software', FOSS: 'Linux systems and open-source apps',
  ACADEMIC: 'Datasets, courses and papers', FILMS: 'Creative Commons films from Blender',
};
const IDEAS = ['Linux Mint', 'Night of the Living Dead', 'Sherlock Holmes', 'Grateful Dead', 'Blender', 'Audacity'];
const short = new Intl.NumberFormat('en', { notation: 'compact' });

export function createDiscover({ send, toast, demo, drawAnswers }) {
  const box = $('discover');
  let tab = 'results', found = null, timer = 0, sort = 'best', only = 'ALL', added = new Set();

  const read = async (what) => (demo ? (what === 'search' ? demoSearch() : demoFeeds()) : (await fetch('/api/' + what)).json());

  function open(which) {
    tab = which;
    box.hidden = false;
    draw();
  }
  function close() { box.hidden = true; }

  async function search(query) {
    found = { query, running: true, results: [], problems: [], waiting: [] };
    only = 'ALL';
    added = new Set();
    open('results');
    await send('search', { q: query });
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
    if (tab === 'results') drawResults(body);
    else if (tab === 'answers') drawAnswers(body);
    else if (tab === 'feeds') await drawFeeds(body);
    else await drawSources(body);
    if (tab !== shown) return;     // another tab was opened while this one was loading
    const old = box.querySelector('.scroll'), scrolled = old?.scrollTop || 0;
    body.classList.toggle('answers', tab === 'answers');
    box.replaceChildren(header(), body);
    body.scrollTop = tab === 'answers' ? body.scrollHeight : scrolled;
  }

  function drawResults(body) {
    if (!found?.query) {
      body.append(make('p', 'faint', 'Search free films, music, books, Linux systems, open-source apps and research data, all at once. You can add your own sources under Where to search.'),
        make('div', 'filters', '', ...IDEAS.map((idea) => action(idea, () => { $('omni-input').value = idea; search(idea); }, 'pill'))));
      return;
    }
    const counts = { ALL: found.results.length };
    for (const r of found.results) counts[group(r)] = (counts[group(r)] || 0) + 1;
    if (!counts[only]) only = 'ALL';
    const results = found.results.filter((r) => only === 'ALL' || group(r) === only);
    if (SORTS[sort][1]) results.sort(SORTS[sort][1]);

    const order = make('select');
    order.setAttribute('aria-label', 'Sort results');
    for (const [key, [label]] of Object.entries(SORTS)) order.append(new Option(label, key, false, key === sort));
    order.addEventListener('change', () => { sort = order.value; draw(); });
    const filters = make('div', 'filters', '', ...Object.entries(GROUPS).filter(([key]) => counts[key]).map(([key, label]) => {
      const pill = action(label, () => { only = key; draw(); }, 'pill' + (key === only ? ' on' : ''));
      pill.append(make('span', '', String(counts[key])));
      return pill;
    }));
    if (results.length) body.append(make('div', 'row', '', filters, order));
    if (found.running) body.append(make('p', 'faint searching', found.waiting?.length ? 'Still searching ' + found.waiting.join(', ') : `Searching for “${found.query}”`));
    for (const problem of found.problems) body.append(make('p', 'warning', problem));
    const list = make('div', 'results');
    for (const r of results) list.append(result(r));
    body.append(list);
    if (!found.running && !results.length) body.append(make('p', 'faint', `Nothing found for “${found.query}”. Try fewer words, or add another place to search.`));
  }

  function result(r) {
    const health = r.seeds < 0 ? ['none', r.source === 'Internet Archive' || r.source === 'Blender open films' ? 'always online' : 'seeds not listed']
      : r.seeds === 0 ? ['bad', 'no seeds'] : [r.seeds < 5 ? 'warn' : 'good', r.seeds.toLocaleString() + (r.seeds === 1 ? ' seed' : ' seeds')];
    if (health[1] === 'always online') health[0] = 'good';
    const seeds = make('span', 'seeds', '', make('i', 'dot'), health[1]);
    seeds.dataset.level = health[0];
    const icon = make('span', 'kind');
    icon.innerHTML = `<svg viewBox="0 0 24 24" aria-hidden="true">${ICONS[r.type] || ICONS.OTHER}</svg>`;
    const facts = [r.size > 0 && size(r.size), r.year > 0 && String(r.year), r.popularity > 0 && short.format(r.popularity) + ' downloads', r.license, r.source].filter(Boolean);
    const title = make('b', '', '', ...marked(r.title));
    title.title = r.title;
    const get = action(added.has(r.n) ? 'Added' : 'Get', async () => {
      added.add(r.n);
      get.disabled = true;
      get.textContent = 'Added';
      if (await send('grab', { search: found.id, n: r.n })) return;
      added.delete(r.n);
      toast('That result is gone. Search again.');
    }, 'primary');
    get.disabled = added.has(r.n);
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
    const kind = make('select'), url = make('input'), key = make('input');
    for (const [value, [label]] of Object.entries(KINDS)) kind.append(new Option(label, value));
    const hint = () => { url.placeholder = KINDS[kind.value][1]; };
    kind.addEventListener('change', hint);
    hint();
    key.placeholder = 'API key';
    key.type = 'password';
    const form = make('form', 'adder', '', kind, url, key, make('button', 'primary', 'Add'));
    form.addEventListener('submit', async (e) => {
      e.preventDefault();
      form.querySelector('button').disabled = true;
      await send('source-add', { kind: kind.value, url: url.value || KINDS[kind.value][1] }, key.value);
      draw();
    });
    const { sources, builtIn } = await read('search').catch(() => ({ sources: [], builtIn: [] }));
    body.append(make('h3', '', 'Free and legal, built in'));
    for (const source of builtIn) {
      const turn = toggle(source.on, (on, button) => { button.classList.toggle('on', on); send('source-turn', { kind: source.kind, on: on ? 1 : 0 }); });
      turn.setAttribute('aria-label', 'Search ' + source.name);
      body.append(make('div', 'row feed', '', make('div', '', '', make('b', '', source.name), make('small', 'faint', NOTES[source.kind] || '')), turn));
    }
    body.append(make('h3', '', 'Your own'));
    sources.forEach((source, n) => body.append(make('div', 'row feed', '', make('div', '', '', make('b', '', source.name), make('small', 'faint', source.url)),
      action('Remove', async () => { await send('source-remove', { n }); draw(); }, 'ghost'))));
    body.append(make('p', 'faint', 'Prowlarr and Jackett are free programs that search many torrent sites at once. If you run one, add it here with the API key from its settings page.'), form);
  }

  return { search, open, close, toggle: (which) => (box.hidden || tab !== which ? open(which) : close()), isOpen: (which) => !box.hidden && tab === which, redraw: (which) => { if (!box.hidden && tab === which) draw(); }, hasResults: () => !!found?.query };
}
