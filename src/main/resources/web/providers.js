// The sites that searches ask, as a grouped list. A row opens to show how the site is doing, test it, sign in to it and edit it.
import { action, make, toggle } from './util.js';
import { demoProviders } from './demo.js';

const SERVERS = { prowlarr: ['Prowlarr', 'http://localhost:9696'], jackett: ['Jackett', 'http://localhost:9117'], torznab: ['Torznab feed', 'https://…/api'] };
const GROUPS = [['own', 'Added by you'], ['included', 'Included'], ['python', 'Python plugins'], ['servers', 'Search servers']];
const EMPTY = {
  own: 'No sites of your own yet. Type the address of a site above and press Add site, or add a site file.',
  included: 'No included sites yet. Check for new sites to fetch them.',
  python: 'No plugins yet. Paste the address of a .py plugin above, or upload one.',
  servers: 'No search servers, and none are needed. If you already run Prowlarr or Jackett, add it above and ByteHole asks it too.',
};
const ACCOUNT = [
  ['username', 'User name', 'text', ''],
  ['password', 'Password', 'password', ''],
  ['cookie', 'Or a cookie', 'password', 'For sites with a captcha or Cloudflare'],
  ['userAgent', 'User-Agent (optional)', 'text', 'Matches the browser the cookie came from'],
];
const ADDRESS = /^(https?:\/\/)?(localhost|[a-z0-9-]+(\.[a-z0-9-]+)+)(:\d{1,5})?([/?#]\S*)?$/i;
const TYPED = 'input:not([type=checkbox]):not([type=file]), textarea, select';

const wait = (ms) => new Promise((done) => setTimeout(done, ms));
const clock = (ms) => new Date(ms).toLocaleTimeString([], { hour: 'numeric', minute: '2-digit' });
const leaf = (key, build) => ({ key, build });

function when(at) {
  if (!at) return 'Never';
  const minutes = Math.round((Date.now() - at) / 60000), then = new Date(at);
  if (minutes < 1) return 'Just now';
  if (minutes < 60) return `${minutes} min ago, at ${clock(at)}`;
  if (then.toDateString() === new Date().toDateString()) return 'Today at ' + clock(at);
  return `${then.toLocaleDateString([], { month: 'short', day: 'numeric' })} at ${clock(at)}`;
}

function heading(level, ...children) {
  const el = make('div', 'sites-title', '', ...children);
  el.setAttribute('role', 'heading');
  el.setAttribute('aria-level', String(level));
  return el;
}
const part = (title, ...children) => make('section', 'sites-part', '', heading(4, title), ...children);
const field = (label, input, ...more) => make('label', 'sites-field', '', make('span', '', label), input, ...more);

function facts(rows) {
  const list = make('dl', 'sites-facts');
  for (const [label, value, className] of rows) list.append(make('dt', '', label), make('dd', className || '', value));
  return list;
}

function press(label, run, className, k) {
  const button = action(label, run, className);
  button.dataset.k = k;
  return button;
}

function picker(accept, label, run) {
  const file = make('input');
  Object.assign(file, { type: 'file', accept, hidden: true, tabIndex: -1 });
  file.setAttribute('aria-label', label);
  file.addEventListener('change', () => { if (file.files[0]) run(file.files[0]); });
  return file;
}

export function createProviders({ send, demo }) {
  const openRows = new Set(), shut = new Set(), openYaml = new Set(), confirming = new Set();
  const busy = new Map(), drafts = new Map(), notes = new Map(), defs = new Map();
  const views = new Set(), mounted = new WeakMap();
  const demoState = demo ? demoProviders() : null, demoEdits = new Map();
  let data = null, failed = false, starting = null, filter = '', wants = false, held = null;

  async function read() {
    if (demo) return demoState;
    const reply = await fetch('/api/providers');
    if (!reply.ok) throw new Error('providers');
    return reply.json();
  }

  async function load() {
    try {
      const s = await read();
      if (!Array.isArray(s?.providers)) throw new Error('providers');
      data = { ...s, servers: s.servers || [], plugins: s.plugins || [], python: s.python || { available: false, bundled: false, version: '' } };
      failed = false;
    } catch {
      failed = true;
    }
  }
  const start = () => starting ||= load().finally(() => { starting = null; });
  async function reload(...force) {
    await load();
    paint(...force);
  }

  async function post(op, query = {}, body) {
    if (demo) return (await pretend(op, query, body)) !== false;
    return send(op, query, body);
  }

  /** In the demo nothing is sent, so the list is changed here to show what each button leads to. */
  async function pretend(op, q, body) {
    const s = demoState, p = s.providers.find((x) => x.id === q.id), plugin = s.plugins.find((x) => x.id === q.id);
    if (/test|redetect|make|update|install/.test(op)) await wait(900);
    if (op === 'provider-turn' && p) p.on = !!q.on;
    if (op === 'plugin-turn' && plugin) plugin.enabled = !!q.on;
    if (op === 'provider-remove') s.providers = s.providers.filter((x) => x !== p);
    if (op === 'plugin-remove') s.plugins = s.plugins.filter((x) => x !== plugin);
    if (op === 'source-remove') s.servers.splice(q.n, 1);
    if (op === 'source-add') s.servers.push({ name: SERVERS[q.kind][0], url: q.url });
    if ((op === 'provider-test' || op === 'provider-redetect') && p) Object.assign(p, { state: 'GOOD', at: Date.now(), millis: 710, found: 21, problem: null });
    if (op === 'provider-edit' && p) {
      if (q.name) p.name = q.name;
      if (q.address) demoEdits.set(p.id, { ...demoEdits.get(p.id), address: q.address });
    }
    if (op === 'provider-define' && p) {
      if (!new RegExp(`^id:\\s*${p.id}\\s*$`, 'm').test(body)) return false;
      demoEdits.set(p.id, { ...demoEdits.get(p.id), yaml: body });
    }
    if (op === 'provider-make') {
      const { address } = JSON.parse(body), id = address.replace(/^https?:\/\//, '').replace(/[^a-z0-9]+/gi, '-').toLowerCase();
      s.providers.push({ id, name: address.replace(/^https?:\/\//, ''), about: 'A site you added', on: true, own: true, login: false, state: 'GOOD', millis: 880, found: 12, at: Date.now(), problem: null, restUntil: 0, fields: [] });
      demoEdits.set(id, { address });
    }
    return true;
  }

  function demoDefinition(id) {
    const p = demoState.providers.find((x) => x.id === id), edits = demoEdits.get(id) || {};
    if (!p) return null;
    const address = edits.address || `https://${id}.example.org`;
    return { id, name: p.name, address, own: p.own, yaml: edits.yaml || [
      `id: ${id}`, `name: ${p.name}`, `description: ${p.about}`, 'language: en-US', `type: ${p.login ? 'private' : 'public'}`,
      'links:', `  - ${address.replace(/\/$/, '')}/`, 'search:', '  paths:', '    - path: /search', '  inputs:', '    q: "{{ .Keywords }}"',
      '  rows:', '    selector: table.results > tbody > tr', '  fields:', '    title:', '      selector: a.title',
      '    download:', '      selector: a[href^="magnet:"]', '      attribute: href', '    size:', '      selector: td.size',
      '    seeders:', '      selector: td.seeds', ''].join('\n') };
  }

  async function browserSignIn(payload) {
    if (demo) return { ok: false, cookie: '', userAgent: '', message: '' };
    const reply = await fetch('/api/provider-browser-signin', {
      method: 'POST',
      headers: { 'X-ByteHole': '1' },
      body: JSON.stringify(payload),
    }).catch(() => null);
    if (!reply) return { ok: false, cookie: '', userAgent: '', message: '' };
    return reply.json().catch(() => ({ ok: reply.ok, cookie: '', userAgent: '', message: '' }));
  }

  /** The definition of a site, fetched the first time a row that shows it is drawn. */
  function definition(id) {
    if (!defs.has(id)) {
      defs.set(id, { loading: true });
      (async () => {
        let def = null;
        try {
          if (demo) {
            await wait(200);
            def = demoDefinition(id);
          } else {
            const reply = await fetch('/api/provider-definition?id=' + encodeURIComponent(id));
            if (reply.ok) def = await reply.json();
          }
        } catch {
          def = null;
        }
        defs.set(id, def || { failed: true });
        paint();
      })();
    }
    return defs.get(id);
  }

  /** Ties an input to text that outlives the element, so a redraw never loses what was typed. */
  function bind(input, key, initial = '') {
    input.dataset.k = key;
    if (input.type === 'checkbox') {
      input.checked = drafts.has(key) ? drafts.get(key) === 'true' : !!initial && initial !== 'false';
      input.addEventListener('change', () => drafts.set(key, String(input.checked)));
    } else {
      input.value = drafts.has(key) ? drafts.get(key) : initial;
      input.addEventListener('input', () => drafts.set(key, input.value));
    }
    return input;
  }

  function note(key) {
    const said = notes.get(key);
    if (!said) return [];
    const line = make('p', 'sites-msg ' + (said.ok ? 'good' : 'bad'), said.text);
    line.setAttribute('role', 'status');
    return [line];
  }

  // ---- Drawing ----

  /** Fills the container and keeps it up to date with what is clicked in it. */
  async function draw(container) {
    let view = mounted.get(container);
    if (!view) {
      view = mount(container);
      mounted.set(container, view);
      views.add(view);
    }
    paint();
    if (data) {
      carryFocus(view);
      load().then(() => paint());
    } else {
      await start();
      paint();
    }
  }

  function mount(container) {
    const view = { container, stale: false, born: Date.now(), seen: false };
    const input = make('input');
    Object.assign(input, { type: 'search', placeholder: 'Filter sites', spellcheck: false, autocomplete: 'off', value: filter });
    input.dataset.k = 'filter';
    input.addEventListener('input', () => {
      filter = input.value;
      if (filter.trim()) shut.clear();
      paint();
    });
    view.filter = input;
    view.summary = make('p', 'sites-summary faint');
    view.summary.setAttribute('role', 'status');
    view.list = make('div', 'sites-list');
    container.className = 'providers';
    container.replaceChildren(make('div', 'sites-top', '', make('label', 'sites-filter', '', make('span', 'sr', 'Filter sites'), input), view.summary), view.list);
    container.addEventListener('focusin', (e) => { held = e.target.matches(TYPED) && e.target.dataset.k ? { view, k: e.target.dataset.k } : null; });
    container.addEventListener('focusout', (e) => {
      if (e.target.isConnected) held = null;
      setTimeout(() => { if (view.stale) paint(); });
    });
    return view;
  }

  /** When the page replaces the container while something in it was being typed, typing carries on in the new one. */
  function carryFocus(view) {
    if (!held || held.view === view || held.view.container.isConnected || !view.container.isConnected) return;
    if (document.activeElement && document.activeElement !== document.body) return;
    const to = [...view.container.querySelectorAll('[data-k]')].find((el) => el.dataset.k === held.k);
    held = null;
    to?.focus({ preventScroll: true });
  }

  function paint(...force) {
    for (const view of views) {
      view.seen ||= view.container.isConnected;
      if (!view.container.isConnected && (view.seen || Date.now() - view.born > 10000)) { views.delete(view); continue; }
      view.stale = false;
      if (view.filter.value !== filter && document.activeElement !== view.filter) view.filter.value = filter;
      view.summary.textContent = summary();
      view.list.setAttribute('aria-busy', String(!data && !failed));
      sync(view.list, tree(), force, view);
    }
  }

  /**
   * Makes the children of `parent` match `items`, by key. An item with children keeps its element and is matched inside;
   * any other item is built afresh, unless something is being typed in it, in which case it is left alone until focus moves on.
   */
  function sync(parent, items, force, view) {
    const old = new Map([...parent.children].map((el) => [el.dataset.key, el]));
    let cursor = parent.firstElementChild;
    for (const item of items) {
      const was = old.get(item.key), active = document.activeElement, holds = !!was && was.contains(active);
      let el = was, mark = null;
      if (item.children) {
        el ||= make(item.tag || 'div');
        el.className = item.className;
      } else if (holds && active.matches(TYPED) && !force.some((f) => item.key === f || item.key.startsWith(f + '/'))) {
        view.stale = true;
      } else {
        el = item.build();
        if (holds) mark = { k: active.dataset.k, start: active.selectionStart, end: active.selectionEnd, top: active.scrollTop };
      }
      el.dataset.key = item.key;
      if (el === cursor) cursor = cursor.nextElementSibling;
      else if (el === was && holds) {
        while (cursor && cursor !== el) { const next = cursor.nextElementSibling; cursor.remove(); cursor = next; }
        cursor = el.nextElementSibling;
      } else parent.insertBefore(el, cursor);
      if (item.children) sync(el, item.children, force, view);
      if (mark) refocus(el, mark);
    }
    while (cursor) { const next = cursor.nextElementSibling; cursor.remove(); cursor = next; }
  }

  function refocus(el, mark) {
    const to = [...el.querySelectorAll('[data-k]')].find((x) => x.dataset.k === mark.k && !x.disabled) || el.querySelector('button:not(:disabled), input:not(:disabled), textarea');
    if (!to) return;
    to.focus({ preventScroll: true });
    if (to.matches(TYPED) && mark.start != null) {
      try { to.setSelectionRange(mark.start, mark.end); } catch { /* not a text box */ }
      to.scrollTop = mark.top;
    }
  }

  function summary() {
    if (!data) return failed ? '' : 'Reading the sites…';
    const on = data.providers.filter((p) => p.on).length + data.plugins.filter((p) => p.enabled).length;
    const attention = data.providers.filter((p) => p.state === 'SIGN_IN' || p.on && (p.state === 'FAILING' || p.state === 'RESTING')).length;
    return `${on} on` + (attention ? ` · ${attention} ${attention === 1 ? 'needs' : 'need'} attention` : '');
  }

  function tree() {
    if (!data) return [leaf('state', failed ? failure : skeleton)];
    const q = filter.trim().toLowerCase();
    const hit = (...texts) => !q || texts.some((t) => t && String(t).toLowerCase().includes(q));
    const siteHit = (p) => hit(p.name, p.about, p.id, defs.get(p.id)?.address);
    const own = data.providers.filter((p) => p.own), included = data.providers.filter((p) => !p.own);
    const groups = {
      own: { all: own.length, rows: own.filter(siteHit).map(siteRow) },
      included: { all: included.length, rows: included.filter(siteHit).map(siteRow) },
      python: { all: data.plugins.length, rows: data.plugins.filter((p) => hit(p.name, p.url, p.sourceUrl)).map(pluginRow), tools: leaf('tools:python', pythonTools) },
      servers: { all: data.servers.length, rows: data.servers.map((s, n) => [s, n]).filter(([s]) => hit(s.name, s.url)).map(([s, n]) => serverRow(s, n)), tools: leaf('tools:servers', serverTools) },
    };
    const items = [leaf('maker', maker)];
    let shown = 0;
    for (const [id, title] of GROUPS) {
      const { all, rows, tools } = groups[id], isOpen = !shut.has(id);
      shown += rows.length;
      if (q && !rows.length) continue;
      items.push({ key: 'group:' + id, tag: 'section', className: 'sites-group', children: [
        leaf('head:' + id, () => groupHead(id, title, q ? `${rows.length} of ${all}` : String(all), isOpen)),
        ...(isOpen ? [...(tools && !q ? [tools] : []), ...(rows.length ? rows : [leaf('empty:' + id, () => make('p', 'sites-empty', EMPTY[id]))])] : []),
      ] });
    }
    if (q && !shown) items.push(leaf('nothing', nothing));
    return items;
  }

  function skeleton() {
    const box = make('div', 'sites-wait', '', make('span', 'sr', 'Reading the list of search sites'));
    for (let n = 0; n < 5; n++) box.append(make('i'));
    return box;
  }

  function failure() {
    return make('div', 'sites-failure', '', make('p', 'warning', 'The list of search sites could not be read.'),
      press('Try again', async () => { failed = false; paint(); await start(); paint(); }, 'ghost', 'retry'));
  }

  function nothing() {
    return make('div', 'sites-empty sites-actions', '', make('span', '', `Nothing matches "${filter.trim()}".`),
      press('Clear the filter', () => {
        filter = '';
        paint();
        for (const view of views) if (view.container.isConnected) view.filter.focus();
      }, 'plain', 'clear'));
  }

  function groupHead(id, title, count, isOpen) {
    const fold = press('', () => { isOpen ? shut.add(id) : shut.delete(id); paint(); }, 'sites-fold', 'fold');
    fold.append(make('i', 'chev'), make('span', '', title), make('span', 'badge', count));
    fold.setAttribute('aria-expanded', String(isOpen));
    const side = make('div', 'sites-actions');
    if (id === 'own') {
      const file = picker('.yml,.yaml', 'A site file', async (chosen) => { await post('provider-add', {}, await chosen.text()); reload(); });
      side.append(press('Add a site file', () => file.click(), 'ghost', 'file'), file);
      side.title = 'A Jackett or Cardigann YAML file';
    } else if (id === 'included') {
      const checking = busy.has('head:included');
      const update = press(checking ? 'Checking…' : 'Check for new sites', async () => {
        busy.set('head:included', 'update');
        paint();
        await post('providers-update');
        busy.delete('head:included');
        reload();
      }, 'ghost', 'update');
      update.disabled = checking;
      update.title = 'The included sites also update by themselves once a day';
      side.append(update);
    } else if (id === 'python') {
      const py = data.python;
      const runtime = make('span', 'seeds', '', make('i', 'dot'), py.available ? (py.bundled ? `Bundled Python ${py.version}` : `Python ${py.version || '3'}`) : 'Python runtime missing');
      runtime.dataset.level = py.available ? 'good' : 'warn';
      side.append(runtime);
    }
    return make('div', 'sites-group-head', '', heading(3, fold), side);
  }

  // ---- Rows ----

  function head(key, isOpen, { level, name, about, words, tip }, turn) {
    const open = press('', () => { isOpen ? openRows.delete(key) : openRows.add(key); paint(key); }, 'sites-open', 'open');
    open.setAttribute('aria-expanded', String(isOpen));
    open.append(make('span', 'sites-name', '', make('i', 'dot'), make('b', '', name)), make('small', 'sites-about', about), make('span', 'sites-status', words));
    if (tip) open.title = tip;
    const box = make('div', 'sites-head', '', open);
    box.dataset.level = level;
    if (turn) box.append(turn);
    box.append(make('i', 'chev'));
    return box;
  }

  function flip(on, label, change) {
    const turn = toggle(on, async (now, button) => {
      button.classList.toggle('on', now);
      button.setAttribute('aria-checked', String(now));
      await change(now);
    });
    turn.dataset.k = 'turn';
    turn.setAttribute('aria-label', label);
    turn.setAttribute('aria-checked', String(on));
    return turn;
  }

  /** A Remove button that asks once, in place, before it does anything. */
  function removal(key, question, run, off) {
    if (!confirming.has(key)) {
      const ask = press('Remove', () => { confirming.add(key); paint(key); }, 'ghost', 'remove');
      ask.disabled = off;
      return [ask];
    }
    const yes = press('Remove', run, 'ghost sites-danger', 'remove-yes');
    yes.disabled = off;
    return [make('span', 'sites-ask', question), yes, press('Keep', () => { confirming.delete(key); paint(key); }, 'ghost', 'remove')];
  }

  function health(p) {
    if (busy.has('row:' + p.id)) return ['none', 'working'];
    if (p.state === 'SIGN_IN') return ['warn', p.problem ? 'sign-in refused' : 'needs sign-in'];
    if (!p.on) return ['none', 'off'];
    if (p.state === 'GOOD') return ['good', `${(p.millis / 1000).toFixed(1)} s, ${p.found} found`];
    if (p.state === 'RESTING') return ['bad', 'resting until ' + clock(p.restUntil)];
    if (p.state === 'FAILING') return ['bad', 'not working'];
    return ['none', 'not tried yet'];
  }

  function inWords(p) {
    const state = {
      GOOD: 'Working',
      FAILING: 'Not working',
      RESTING: `Resting until ${clock(p.restUntil)} after repeated problems`,
      SIGN_IN: p.problem ? 'The sign-in was refused' : 'Needs you to sign in',
    }[p.state] || 'Not tried yet';
    return p.on ? state : state + ', and switched off';
  }

  function siteRow(p) {
    const key = 'row:' + p.id, isOpen = openRows.has(key);
    const fields = (p.fields || []).filter((f) => f.type !== 'info' || f.value);
    const [level, words] = health(p);
    const turn = () => flip(p.on, 'Search ' + p.name, async (on) => { await post('provider-turn', { id: p.id, on: on ? 1 : 0 }); reload(key); });
    return { key, className: 'sites-row' + (isOpen ? ' open' : ''), children: [
      leaf(key + '/head', () => head(key, isOpen, { level, name: p.name, about: p.about, words, tip: p.problem }, turn())),
      ...(isOpen ? [{ key: key + '/panel', className: 'sites-panel', children: [
        leaf(key + '/status', () => statusPart(p, key)),
        ...(fields.length ? [leaf(key + '/account', () => accountPart(p, key, fields))] : []),
        leaf(key + '/details', () => detailsPart(p, key)),
        leaf(key + '/definition', () => definitionPart(p, key)),
        ...(p.own ? [leaf(key + '/own', () => ownPart(p, key))] : []),
      ] }] : []),
    ] };
  }

  function statusPart(p, key) {
    const doing = busy.get(key);
    const rows = [['State', inWords(p)]];
    if (p.problem) rows.push(['Problem', p.problem[0].toUpperCase() + p.problem.slice(1), 'sites-problem']);
    rows.push(['Last tried', when(p.at)]);
    if (p.at || p.state === 'GOOD') rows.push(['Took', (p.millis / 1000).toFixed(1) + ' s'], ['Found', `${p.found} ${p.found === 1 ? 'result' : 'results'}`]);
    if (p.about) rows.push(['About', p.about]);
    const box = part('Status', facts(rows));
    if (!p.on && p.state === 'UNTRIED') {
      box.append(make('p', 'faint sites-hint', 'Turn this site on to test it.'));
      return box;
    }
    const words = bind(make('input'), 'words:' + p.id);
    Object.assign(words, { placeholder: 'linux', spellcheck: false, autocomplete: 'off' });
    const go = make('button', 'ghost', doing === 'test' ? 'Testing…' : 'Test');
    go.dataset.k = 'test';
    go.disabled = !!doing;
    const form = make('form', 'sites-line', '', field('Test with your own words', words), go);
    form.addEventListener('submit', async (e) => {
      e.preventDefault();
      if (busy.has(key)) return;
      const typed = words.value.trim();
      notes.delete(key + '/status');
      busy.set(key, 'test');
      paint(key);
      const ok = await post('provider-test', typed ? { id: p.id, words: typed } : { id: p.id });
      busy.delete(key);
      notes.set(key + '/status', { ok, text: ok ? `A search for "${typed || 'linux'}" worked.` : `A search for "${typed || 'linux'}" did not work.` });
      reload(key);
    });
    box.append(form, ...note(key + '/status'));
    return box;
  }

  function accountPart(p, key, fields) {
    const doing = busy.get(key), inputs = {};
    const grid = make('div', 'sites-fields');
    for (const f of fields) {
      if (f.type === 'info') { grid.append(make('p', 'faint sites-hint', new DOMParser().parseFromString(f.value, 'text/html').body.textContent)); continue; }
      const k = `field:${p.id}:${f.name}`;
      let input;
      if (f.type === 'select') {
        input = make('select');
        for (const [value, label] of f.options) input.append(new Option(label, value, false, value === f.value));
        bind(input, k, f.value);
      } else {
        input = make('input');
        input.type = { checkbox: 'checkbox', password: 'password' }[f.type] || 'text';
        input.autocomplete = 'off';
        bind(input, k, f.value);
        if (f.type === 'password' && f.saved) input.placeholder = 'Saved';
        if (f.name === 'user_agent' && !input.value) input.placeholder = 'Matches the browser the cookie came from';
      }
      inputs[f.name] = input;
      grid.append(f.type === 'checkbox' ? make('label', 'sites-tick', '', input, make('span', '', f.label)) : field(f.label, input));
    }
    const submit = make('button', 'primary', doing === 'save' ? 'Saving…' : p.login ? 'Sign in' : 'Save');
    submit.dataset.k = 'save';
    submit.disabled = !!doing;
    const buttons = make('div', 'sites-actions', '', submit);
    const run = async (kind, work) => {
      busy.set(key, kind);
      paint(key);
      const ok = await work();
      busy.delete(key);
      if (ok) for (const f of fields) drafts.delete(`field:${p.id}:${f.name}`);
      reload(key);
    };
    if (p.login && data.browserSignIn) {
      const browser = press(doing === 'browser' ? 'Waiting for browser…' : 'Sign in with browser', () => run('browser', async () => (await browserSignIn({ id: p.id })).ok), 'ghost', 'browser');
      browser.disabled = !!doing;
      buttons.append(browser);
    }
    if (p.login && fields.some((f) => f.saved)) {
      const out = press('Sign out', () => run('signout', () => post('provider-signout', { id: p.id })), 'ghost', 'signout');
      out.disabled = !!doing;
      buttons.append(out);
    }
    const form = make('form', 'sites-form', '', grid, buttons);
    form.addEventListener('submit', (e) => {
      e.preventDefault();
      if (busy.has(key)) return;
      const values = {};
      for (const [name, input] of Object.entries(inputs)) values[name] = input.type === 'checkbox' ? String(input.checked) : input.value;
      run('save', () => post('provider-save', { id: p.id }, JSON.stringify(values)));
    });
    return part(p.login ? 'Account' : 'Options', form);
  }

  function detailsPart(p, key) {
    const def = definition(p.id);
    if (def.loading) return part('Details', make('p', 'faint sites-hint', 'Reading the details…'));
    if (def.failed) {
      return part('Details', make('p', 'sites-msg bad', 'The details of this site could not be read.'),
        make('div', 'sites-actions', '', press('Try again', () => { defs.delete(p.id); paint(key); }, 'ghost', 'retry')));
    }
    if (!def.own) {
      return part('Details', facts([['Name', def.name], ['Address', def.address]]),
        make('p', 'faint sites-hint', 'Included sites update by themselves, so they cannot be changed here.'));
    }
    const doing = busy.get(key);
    const name = bind(make('input'), 'name:' + p.id, def.name), address = bind(make('input'), 'address:' + p.id, def.address);
    Object.assign(name, { autocomplete: 'off' });
    Object.assign(address, { autocomplete: 'off', spellcheck: false, inputMode: 'url' });
    const nameProblem = make('small', 'sites-msg bad'), addressProblem = make('small', 'sites-msg bad');
    const save = make('button', 'ghost', doing === 'edit' ? 'Saving…' : 'Save');
    save.dataset.k = 'save';
    const check = () => {
      const n = name.value.trim(), a = address.value.trim();
      const found = [
        [name, nameProblem, !n ? 'Give the site a name.' : n.length > 60 ? 'Keep the name to 60 characters or fewer.' : ''],
        [address, addressProblem, !a ? 'Give the address of the site.' : !ADDRESS.test(a) ? 'That does not look like an address. Try example.org or https://example.org.' : ''],
      ];
      for (const [input, line, problem] of found) {
        line.textContent = problem;
        line.hidden = !problem;
        input.setAttribute('aria-invalid', String(!!problem));
      }
      save.disabled = !!doing || found.some(([, , problem]) => problem) || n === def.name && a === def.address;
    };
    check();
    const form = make('form', 'sites-form', '', make('div', 'sites-fields', '', field('Name', name, nameProblem), field('Address', address, addressProblem)),
      make('div', 'sites-actions', '', save, ...note(key + '/details')));
    form.addEventListener('input', () => { notes.delete(key + '/details'); check(); });
    form.addEventListener('submit', async (e) => {
      e.preventDefault();
      check();
      if (save.disabled) return;
      const n = name.value.trim(), a = address.value.trim();
      busy.set(key, 'edit');
      paint(key);
      const ok = await post('provider-edit', { id: p.id, name: n === def.name ? '' : n, address: a === def.address ? '' : a });
      busy.delete(key);
      if (ok) {
        drafts.delete('name:' + p.id);
        drafts.delete('address:' + p.id);
        defs.delete(p.id);
      }
      notes.set(key + '/details', { ok, text: ok ? 'Saved.' : 'That could not be saved, so nothing was changed.' });
      reload(key);
    });
    return part('Details', form);
  }

  function definitionPart(p, key) {
    const isOpen = openYaml.has(p.id), doing = busy.get(key);
    const fold = press('', () => { isOpen ? openYaml.delete(p.id) : openYaml.add(p.id); paint(key + '/definition'); }, 'sites-fold', 'fold');
    fold.append(make('i', 'chev'), make('span', '', 'Site definition'));
    fold.setAttribute('aria-expanded', String(isOpen));
    const box = make('section', 'sites-part', '', heading(4, fold));
    if (!isOpen) return box;
    const def = definition(p.id);
    if (def.loading || def.failed) {
      box.append(make('p', def.failed ? 'sites-msg bad' : 'faint sites-hint', def.failed ? 'The definition could not be read.' : 'Reading the definition…'));
      return box;
    }
    const area = bind(make('textarea', 'sites-yaml'), 'yaml:' + p.id, def.yaml);
    Object.assign(area, { spellcheck: false, wrap: 'off', readOnly: !def.own });
    area.setAttribute('aria-label', `Definition of ${p.name}, as YAML`);
    box.append(area);
    if (!def.own) {
      box.append(make('p', 'faint sites-hint', 'Read-only. This is how ByteHole searches the site.'));
      return box;
    }
    const save = press(doing === 'define' ? 'Saving…' : 'Save definition', async () => {
      busy.set(key, 'define');
      paint(key);
      const ok = await post('provider-define', { id: p.id }, area.value);
      busy.delete(key);
      if (ok) {
        drafts.delete('yaml:' + p.id);
        defs.delete(p.id);
      }
      notes.set(key + '/definition', { ok, text: ok ? 'Definition saved.'
        : `ByteHole refused this definition, so nothing was changed. It has to be a valid site definition, and its id has to stay "${p.id}".` });
      reload(key);
    }, 'ghost', 'define');
    const revert = press('Revert', () => {
      drafts.delete('yaml:' + p.id);
      notes.delete(key + '/definition');
      paint(key + '/definition');
    }, 'ghost', 'revert');
    const check = () => { save.disabled = revert.disabled = !!doing || area.value === def.yaml; };
    check();
    area.addEventListener('input', check);
    box.append(make('div', 'sites-actions', '', save, revert), ...note(key + '/definition'));
    return box;
  }

  function ownPart(p, key) {
    const doing = busy.get(key);
    const again = press(doing === 'redetect' ? 'Working it out…' : 'Detect again', async () => {
      busy.set(key, 'redetect');
      paint(key);
      const ok = await post('provider-redetect', { id: p.id });
      busy.delete(key);
      if (ok) {
        drafts.delete('yaml:' + p.id);
        defs.delete(p.id);
      }
      notes.set(key + '/own', { ok, text: ok ? 'Worked out again from its address.' : 'It could not be worked out again, so nothing was changed.' });
      reload(key);
    }, 'ghost', 'redetect');
    again.disabled = !!doing;
    const remove = removal(key, `Remove ${p.name}?`, async () => {
      busy.set(key, 'remove');
      paint(key);
      const ok = await post('provider-remove', { id: p.id });
      busy.delete(key);
      confirming.delete(key);
      if (ok) {
        openRows.delete(key);
        defs.delete(p.id);
      }
      reload(key);
    }, !!doing);
    return part('Detect again or remove',
      make('p', 'faint sites-hint', doing === 'redetect' ? 'Trying real searches on the site again. This can take a minute.'
        : 'Detect again works out how to search the site afresh from its address, for when the site has changed.'),
      make('div', 'sites-actions', '', again, ...remove), ...note(key + '/own'));
  }

  function pluginRow(p) {
    const key = 'py:' + p.id, isOpen = openRows.has(key), doing = busy.get(key);
    const turn = () => flip(p.enabled, 'Enable plugin ' + p.name, async (on) => { await post('plugin-turn', { id: p.id, on: on ? 1 : 0 }); reload(key); });
    const run = async (kind, op) => {
      busy.set(key, kind);
      paint(key);
      const ok = await post(op, { id: p.id });
      busy.delete(key);
      confirming.delete(key);
      if (kind === 'test') notes.set(key + '/about', { ok, text: ok ? 'The plugin answered a search.' : 'The plugin did not answer a search.' });
      reload(key);
    };
    return { key, className: 'sites-row' + (isOpen ? ' open' : ''), children: [
      leaf(key + '/head', () => head(key, isOpen, { level: p.enabled ? 'good' : 'none', name: p.name, about: (p.url || '').replace(/^https?:\/\//, ''), words: doing ? 'working' : p.enabled ? 'on' : 'off' }, turn())),
      ...(isOpen ? [{ key: key + '/panel', className: 'sites-panel', children: [leaf(key + '/about', () => {
        const categories = (p.categories || []).filter((c) => c && c !== 'all').join(', ');
        const rows = [['Address', p.url || 'Not given'], ['Categories', categories || 'All']];
        if (p.sourceUrl) rows.splice(1, 0, ['Installed from', p.sourceUrl]);
        const test = press(doing === 'test' ? 'Testing…' : 'Test', () => run('test', 'plugin-test'), 'ghost', 'test');
        test.disabled = !!doing || !data.python.available;
        return part('Plugin', facts(rows),
          make('div', 'sites-actions', '', test, ...removal(key, `Remove ${p.name}?`, () => run('remove', 'plugin-remove'), !!doing)), ...note(key + '/about'));
      })] }] : []),
    ] };
  }

  function serverRow(s, n) {
    const key = `server:${n}:${s.url}`, isOpen = openRows.has(key), doing = busy.get(key);
    return { key, className: 'sites-row' + (isOpen ? ' open' : ''), children: [
      leaf(key + '/head', () => head(key, isOpen, { level: 'good', name: s.name, about: (s.url || '').replace(/^https?:\/\//, ''), words: doing ? 'working' : 'in use' })),
      ...(isOpen ? [{ key: key + '/panel', className: 'sites-panel', children: [leaf(key + '/about', () => part('Search server', facts([['Name', s.name], ['Address', s.url]]),
        make('div', 'sites-actions', '', ...removal(key, `Remove ${s.name}?`, async () => {
          busy.set(key, 'remove');
          paint(key);
          await post('source-remove', { n });
          busy.delete(key);
          confirming.delete(key);
          openRows.delete(key);
          reload(key);
        }, !!doing))))] }] : []),
    ] };
  }

  // ---- Adding ----

  /** Adds a site from its address alone. */
  function maker() {
    const doing = busy.get('maker');
    const address = bind(make('input'), 'new:address');
    Object.assign(address, { placeholder: 'Address of a site, such as example.org', spellcheck: false, autocomplete: 'off', readOnly: !!doing });
    address.setAttribute('aria-label', 'Address of the site to add');
    const add = make('button', 'primary', doing === 'make' ? 'Working it out…' : 'Add site');
    add.dataset.k = 'add';
    add.disabled = !!doing;
    const form = make('form', 'sites-line', '', address, add);
    form.addEventListener('submit', (e) => {
      e.preventDefault();
      addSite();
    });
    const more = press(wants ? 'It needs no account' : 'It needs an account', () => { wants = !wants; paint('maker'); }, 'plain', 'wants');
    more.setAttribute('aria-expanded', String(wants));
    more.disabled = !!doing;
    const hint = make('p', 'faint sites-hint', doing === 'make' ? 'Trying real searches on the site. This can take a minute.'
      : doing === 'browser' ? 'Finish signing in in the browser window, then close it to continue.'
      : 'ByteHole works out how to search it, and adds it only if a real search finds torrents.');
    return make('section', 'sites-add', '', heading(3, 'Add a site'), form, make('div', 'sites-actions', '', hint, more), ...(wants ? [accountBox(address)] : []));
  }

  async function addSite() {
    const address = (drafts.get('new:address') || '').trim();
    if (!address || busy.has('maker')) return;
    const account = Object.fromEntries(ACCOUNT.map(([name]) => [name, wants ? drafts.get('new:' + name) || '' : '']));
    busy.set('maker', 'make');
    paint('maker');
    const added = await post('provider-make', {}, JSON.stringify({ address, ...account }));
    busy.delete('maker');
    if (added) {
      for (const name of ['address', ...ACCOUNT.map(([name]) => name)]) drafts.delete('new:' + name);
      wants = false;
    }
    await load();
    if (!added && data?.accountFor === address) wants = true;
    paint('maker');
  }

  /** Where the account for a new site is filled in. */
  function accountBox(addressInput) {
    const doing = busy.get('maker'), canBrowse = !!data.browserSignIn;
    const grid = make('div', 'sites-fields');
    for (const [name, label, type, placeholder] of ACCOUNT) {
      const input = bind(make('input'), 'new:' + name);
      Object.assign(input, { type, placeholder, autocomplete: 'off', readOnly: !!doing });
      grid.append(field(label, input));
    }
    const box = make('div', 'sites-form sites-account', '', grid);
    if (canBrowse) {
      const browser = press(doing === 'browser' ? 'Waiting for browser…' : 'Sign in with browser', async () => {
        const address = (drafts.get('new:address') || '').trim();
        if (!address) { addressInput.focus(); return; }
        busy.set('maker', 'browser');
        paint('maker');
        const result = await browserSignIn({ address });
        busy.delete('maker');
        if (result.ok) {
          if (result.cookie) drafts.set('new:cookie', result.cookie);
          if (result.userAgent) drafts.set('new:userAgent', result.userAgent);
          paint('maker');
          return addSite();
        }
        paint('maker');
      }, 'ghost', 'browser');
      browser.disabled = !!doing;
      box.append(make('div', 'sites-actions', '', browser));
    }
    box.append(make('p', 'faint sites-hint', canBrowse
      ? 'Your sign-in is kept encrypted on this PC and sent only to that site. Use Sign in with browser for Cloudflare or captcha sites, or paste both Cookie and User-Agent from DevTools (F12 → Network).'
      : 'Your sign-in is kept encrypted on this PC and sent only to that site. For a cookie: sign in with your browser, press F12, open Network, reload, click the first line and copy both "Cookie:" and "User-Agent:" under the request headers.'));
    return box;
  }

  function pythonTools() {
    const py = data.python, doing = busy.get('tools:python'), off = !!doing || !py.available;
    const url = bind(make('input'), 'python:url');
    Object.assign(url, { placeholder: 'https://raw.githubusercontent.com/…/plugin.py', spellcheck: false, autocomplete: 'off', readOnly: !!doing, disabled: !py.available });
    url.setAttribute('aria-label', 'Address of a qBittorrent Python plugin, a .py file');
    const install = make('button', 'ghost', doing === 'install' ? 'Installing…' : 'Install plugin');
    install.dataset.k = 'install';
    install.disabled = off;
    const run = async (kind, work) => {
      busy.set('tools:python', kind);
      paint('tools:python');
      const ok = await work();
      busy.delete('tools:python');
      if (ok && kind === 'install') drafts.delete('python:url');
      reload('tools:python');
    };
    const form = make('form', 'sites-line', '', url, install);
    form.addEventListener('submit', (e) => {
      e.preventDefault();
      const address = url.value.trim();
      if (address && !busy.has('tools:python')) run('install', () => post('plugin-install-url', {}, address));
    });
    const file = picker('.py', 'A Python plugin file', (chosen) => run('upload', async () => post('plugin-install-file', { name: chosen.name }, await chosen.text())));
    const upload = press(doing === 'upload' ? 'Installing…' : 'Upload .py file', () => file.click(), 'ghost', 'upload');
    upload.disabled = off;
    const actions = make('div', 'sites-actions', '', upload, file);
    if (data.plugins.some((p) => p.sourceUrl)) {
      const update = press(doing === 'update' ? 'Checking…' : 'Check plugin updates', () => run('update', () => post('plugins-update')), 'ghost', 'update');
      update.disabled = off;
      actions.append(update);
    }
    return make('div', 'sites-tools', '', make('p', 'faint sites-hint', py.available
      ? 'Works with standard qBittorrent search plugins (nova3). Paste the address of a .py file, or upload one.'
      : 'Plugins need Python, which was not found on this PC.'), form, actions);
  }

  function serverTools() {
    const doing = busy.get('tools:servers');
    const kind = make('select');
    for (const [value, [label]] of Object.entries(SERVERS)) kind.append(new Option(label, value));
    bind(kind, 'server:kind', 'prowlarr');
    kind.setAttribute('aria-label', 'Kind of search server');
    const url = bind(make('input'), 'server:url'), secret = bind(make('input'), 'server:key');
    Object.assign(url, { spellcheck: false, autocomplete: 'off', placeholder: SERVERS[kind.value][1] });
    url.setAttribute('aria-label', 'Address of the search server');
    Object.assign(secret, { type: 'password', placeholder: 'API key', autocomplete: 'off' });
    secret.setAttribute('aria-label', 'API key of the search server');
    kind.addEventListener('change', () => { url.placeholder = SERVERS[kind.value][1]; });
    const add = make('button', 'ghost', doing ? 'Adding…' : 'Add');
    add.dataset.k = 'add';
    add.disabled = !!doing;
    const form = make('form', 'sites-line', '', kind, url, secret, add);
    form.addEventListener('submit', async (e) => {
      e.preventDefault();
      if (busy.has('tools:servers')) return;
      busy.set('tools:servers', 'add');
      paint('tools:servers');
      const ok = await post('source-add', { kind: kind.value, url: url.value.trim() || SERVERS[kind.value][1] }, secret.value);
      busy.delete('tools:servers');
      if (ok) for (const k of ['url', 'key']) drafts.delete('server:' + k);
      reload('tools:servers');
    });
    return make('div', 'sites-tools', '', make('p', 'faint sites-hint', 'Not needed. If you already run Prowlarr or Jackett, ByteHole can ask it too.'), form);
  }

  return { draw };
}
