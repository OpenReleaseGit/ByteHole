// Finding things to download: search results, feeds, and the places that are searched.
import { $, action, make, size } from './util.js';
import { demoSearch, demoFeeds } from './demo.js';

const KINDS = { prowlarr: ['Prowlarr', 'http://localhost:9696'], jackett: ['Jackett', 'http://localhost:9117'], torznab: ['Torznab feed', 'https://…/api'] };

export function createDiscover({ send, toast, demo }) {
  const box = $('discover');
  let tab = 'results', found = null, timer = 0, sort = 'seeds';

  const read = async (what) => (demo ? (what === 'search' ? demoSearch() : demoFeeds()) : (await fetch('/api/' + what)).json());

  function open(which) {
    tab = which;
    box.hidden = false;
    draw();
  }
  function close() { box.hidden = true; }

  async function search(query) {
    found = { query, running: true, results: [], problems: [], sources: found?.sources || [] };
    open('results');
    await send('search', { q: query });
    poll();
  }
  async function poll() {
    clearTimeout(timer);
    found = await read('search').catch(() => found);
    if (!box.hidden && tab === 'results') draw();
    if (found?.running) timer = setTimeout(poll, 500);
  }

  function header() {
    const tabs = make('div', 'tabs');
    for (const [key, label] of [['results', 'Results'], ['feeds', 'Feeds'], ['sources', 'Where to search']]) {
      tabs.append(action(label, () => open(key), key === tab ? 'on' : ''));
    }
    const shut = action('×', close, 'x');
    return make('header', '', '', tabs, shut);
  }

  async function draw() {
    const body = make('div', 'scroll');
    if (tab === 'results') drawResults(body);
    else if (tab === 'feeds') await drawFeeds(body);
    else await drawSources(body);
    const scrolled = box.querySelector('.scroll')?.scrollTop || 0;
    box.replaceChildren(header(), body);
    body.scrollTop = scrolled;
  }

  function drawResults(body) {
    if (!found?.query) {
      body.append(make('p', 'faint', 'Type what you are looking for in the box above. ByteHole searches the free library of the Internet Archive, and any sources you add under Where to search.'));
      return;
    }
    const results = [...found.results.entries()];
    if (sort === 'size') results.sort((a, b) => b[1].size - a[1].size);
    const order = make('span', 'pair', '', ...[['seeds', 'Most seeds'], ['size', 'Largest']].map(([key, label]) =>
      action(label, () => { sort = key; draw(); }, 'ghost' + (sort === key ? ' on' : ''))));
    body.append(make('div', 'row', '', make('span', 'faint', found.running ? `Searching for “${found.query}”…` : `${results.length} results for “${found.query}”`), order));
    for (const problem of found.problems) body.append(make('p', 'warning', problem));
    for (const [n, r] of results) {
      const health = r.seeds < 0 ? ['good', 'always online'] : r.seeds === 0 ? ['bad', 'no seeds'] : [r.seeds < 5 ? 'warn' : 'good', r.seeds + (r.seeds === 1 ? ' seed' : ' seeds')];
      const seeds = make('span', 'seeds', '', make('i', 'dot'), health[1]);
      seeds.dataset.level = health[0];
      body.append(make('div', 'found', '',
        make('div', '', '', make('b', '', r.title), make('small', 'faint', '', [r.size > 0 ? size(r.size) : 'size unknown', r.source].join('  ·  '))),
        seeds,
        action('Get', async (e) => {
          e.target.disabled = true;
          e.target.textContent = 'Added';
          if (!await send('grab', { search: found.id, n })) toast('That result is gone. Search again.');
        }, 'primary')));
    }
    if (!found.running && !results.length) body.append(make('p', 'faint', 'Nothing found. Try fewer words, or add another place to search.'));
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
    const { sources } = await read('search').catch(() => ({ sources: [] }));
    body.append(make('div', 'row feed', '', make('div', '', '', make('b', '', 'Internet Archive'), make('small', 'faint', 'Free films, music, books and software. Always included.'))));
    sources.forEach((source, n) => body.append(make('div', 'row feed', '', make('div', '', '', make('b', '', source.name), make('small', 'faint', source.url)),
      action('Remove', async () => { await send('source-remove', { n }); draw(); }, 'ghost'))));
    body.append(make('p', 'faint', 'Prowlarr and Jackett are free programs that search many torrent sites at once. If you run one, add it here with the API key from its settings page.'), form);
  }

  return { search, open, close, toggle: (which) => (box.hidden || tab !== which ? open(which) : close()), hasResults: () => !!found?.query };
}
