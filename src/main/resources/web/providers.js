// The sites that searches ask: switches, sign-in, health, and the user's own site files and search servers.
import { action, make, toggle } from './util.js';
import { demoProviders } from './demo.js';
import { t, tf } from './i18n.js';

const SERVERS = { prowlarr: [t('Prowlarr'), 'http://localhost:9696'], jackett: [t('Jackett'), 'http://localhost:9117'], torznab: [t('Torznab feed'), 'https://…/api'] };

export function createProviders({ send, demo }) {
  const open = new Set(), busy = new Set();
  // The site being added and the account for it, kept while the list is drawn again.
  const blank = { username: '', password: '', cookie: '', userAgent: '' };
  let address = '', account = { ...blank }, wants = false, making = false, signingIn = false, pluginUrl = '', installingPlugin = false;

  const read = async () => (demo ? demoProviders() : (await fetch('/api/providers')).json());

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

  /** Fills the container and keeps it up to date with what is clicked in it. */
  async function draw(container) {
    const state = await read().catch(() => null);
    if (!state) return container.replaceChildren(make('p', 'warning', t('The list of search sites could not be read.')));
    const again = () => container.isConnected && draw(container);
    const hasBrowserSignIn = !!state.browserSignIn;
    container.className = 'providers';
    container.replaceChildren(
      maker(again, hasBrowserSignIn),
      ...state.providers.map((p) => site(p, again, hasBrowserSignIn)),
      extras(state, again),
      ...pythonPlugins(state, again),
      make('h3', '', t('Search servers you run')), ...servers(state.servers, again));
  }

  function site(p, again, hasBrowserSignIn) {
    const [level, words] = health(p);
    const dot = make('span', 'seeds', '', make('i', 'dot'), words);
    dot.dataset.level = level;
    if (p.problem) dot.title = p.problem;
    const turn = toggle(p.on, async (on, button) => { button.classList.toggle('on', on); await send('provider-turn', { id: p.id, on: on ? 1 : 0 }); again(); });
    turn.setAttribute('aria-label', t('Search ') + p.name);
    turn.setAttribute('aria-checked', String(p.on));
    const run = async (op, body) => {
      busy.add(p.id);
      again();
      await send(op, { id: p.id }, body);
      busy.delete(p.id);
      again();
    };
    const buttons = make('span', 'pair');
    if (p.on || p.state !== 'UNTRIED') buttons.append(action(busy.has(p.id) ? t('Testing') : t('Test'), () => run('provider-test'), 'ghost'));
    buttons.querySelectorAll('button').forEach((b) => { b.disabled = busy.has(p.id); });
    const fields = p.fields.filter((f) => f.type !== 'info' || f.value);
    if (fields.length) buttons.append(action(p.login ? t('Sign in') : t('Options'), () => { open.has(p.id) ? open.delete(p.id) : open.add(p.id); again(); }, 'ghost' + (open.has(p.id) ? ' on' : '')));
    if (p.own) buttons.append(action(t('Remove'), () => run('provider-remove'), 'ghost'));
    const row = make('div', 'site', '', make('div', '', '', make('b', '', p.name), make('small', 'faint', t(p.about))), dot, buttons, turn);
    if (open.has(p.id)) row.append(form(p, fields, run, again, hasBrowserSignIn));
    return row;
  }

  function health(p) {
    if (busy.has(p.id)) return ['none', t('working')];
    if (p.state === 'SIGN_IN') return ['warn', p.problem ? t('sign-in refused') : t('needs sign-in')];
    if (!p.on) return ['none', t('off')];
    if (p.state === 'GOOD') return ['good', tf('{sec} s, {n} found', { sec: (p.millis / 1000).toFixed(1), n: p.found })];
    if (p.state === 'RESTING') return ['bad', t('resting until ') + new Date(p.restUntil).toLocaleTimeString([], { hour: 'numeric', minute: '2-digit' })];
    if (p.state === 'FAILING') return ['bad', t('not working')];
    return ['none', t('not tried yet')];
  }

  function form(p, fields, run, again, hasBrowserSignIn) {
    const inputs = {};
    const box = make('form', 'signin');
    for (const f of fields) {
      if (f.type === 'info') { box.append(make('p', 'faint', new DOMParser().parseFromString(f.value, 'text/html').body.textContent)); continue; }
      let input;
      if (f.type === 'select') {
        input = make('select');
        for (const [value, label] of f.options) input.append(new Option(label, value, false, value === f.value));
      } else {
        input = make('input');
        input.type = { checkbox: 'checkbox', password: 'password' }[f.type] || 'text';
        input.autocomplete = 'off';
        if (f.type === 'checkbox') input.checked = !!f.value && f.value !== 'false';
        else input.value = f.value;
        if (f.type === 'password' && f.saved) input.placeholder = t('Saved');
        if (f.name === 'user_agent' && !input.value) input.placeholder = t('Matches the browser the cookie came from');
      }
      inputs[f.name] = input;
      box.append(make('label', '', '', make('span', '', t(f.label)), input));
    }
    const submit = make('button', 'primary', p.login ? t('Sign in') : t('Save'));
    submit.disabled = busy.has(p.id);
    const buttons = make('span', 'pair', '', submit);
    if (p.login && hasBrowserSignIn) {
      const browserButton = action(busy.has(p.id) ? t('Waiting for browser…') : t('Sign in with browser'), async () => {
        busy.add(p.id);
        again();
        const result = await browserSignIn({ id: p.id });
        if (result.ok) open.delete(p.id);
        busy.delete(p.id);
        again();
      }, 'ghost');
      browserButton.disabled = busy.has(p.id);
      buttons.append(browserButton);
    }
    if (p.login && fields.some((f) => f.saved)) buttons.append(action(t('Sign out'), () => run('provider-signout'), 'ghost'));
    box.append(buttons);
    box.addEventListener('submit', (e) => {
      e.preventDefault();
      const values = {};
      for (const [name, input] of Object.entries(inputs)) values[name] = input.type === 'checkbox' ? String(input.checked) : input.value;
      open.delete(p.id);
      run('provider-save', JSON.stringify(values));
    });
    return box;
  }

  /** Adds a site from its address alone. */
  function maker(again, hasBrowserSignIn) {
    const busyNow = making || signingIn;
    const input = make('input'), add = make('button', 'primary', making ? t('Working it out…') : t('Add site'));
    input.placeholder = t('Address of a site, such as example.org');
    input.setAttribute('aria-label', t('Address of the site to add'));
    input.spellcheck = false;
    input.value = address;
    input.disabled = add.disabled = busyNow;
    input.addEventListener('input', () => { address = input.value; });
    const submitSite = async () => {
      if (!address.trim()) return;
      making = true;
      again();
      const added = await send('provider-make', {}, JSON.stringify({ address: address.trim(), ...(wants ? account : blank) }));
      if (added) { address = ''; account = { ...blank }; wants = false; }
      else if ((await read().catch(() => null))?.accountFor === address.trim()) wants = true;
      making = false;
      again();
    };
    const box = make('form', 'adder', '', input, add);
    box.addEventListener('submit', (e) => {
      e.preventDefault();
      submitSite();
    });
    const hint = make('p', 'faint', making ? t('Trying real searches on the site. This can take a minute.')
      : signingIn ? t('Finish signing in in the browser window, then close it to continue.')
      : t('ByteHole works out how to search it, and adds it only if a real search finds torrents.') + ' ');
    if (!busyNow) hint.append(action(wants ? t('It needs no account') : t('It needs an account'), () => { wants = !wants; again(); }, 'ghost'));
    return make('div', 'maker', '', box, ...(wants ? [accountForm(again, hasBrowserSignIn, submitSite, input)] : []), hint);
  }

  /** Where the account for a new site is filled in. */
  function accountForm(again, hasBrowserSignIn, submitSite, addressInput) {
    const busyNow = making || signingIn;
    const row = (name, label, type, placeholder = '') => {
      const input = make('input');
      Object.assign(input, { type, placeholder, value: account[name], disabled: busyNow, autocomplete: 'off' });
      input.addEventListener('input', () => { account[name] = input.value; });
      return make('label', '', '', make('span', '', label), input);
    };
    const parts = [
      row('username', t('User name'), 'text'),
      row('password', t('Password'), 'password'),
      row('cookie', t('Or a cookie'), 'password', t('For sites with a captcha or Cloudflare')),
      row('userAgent', t('User-Agent (optional)'), 'text', t('Matches the browser the cookie came from')),
    ];
    if (hasBrowserSignIn) {
      const signInButton = action(signingIn ? t('Waiting for browser…') : t('Sign in with browser'), async () => {
        if (!address.trim()) { addressInput.focus(); return; }
        signingIn = true;
        again();
        const result = await browserSignIn({ address: address.trim() });
        signingIn = false;
        if (result.ok) {
          account.cookie = result.cookie || account.cookie;
          account.userAgent = result.userAgent || account.userAgent;
          again();
          await submitSite();
          return;
        }
        again();
      }, 'ghost');
      signInButton.disabled = busyNow;
      parts.push(make('span', 'pair', '', signInButton));
    }
    parts.push(make('p', 'faint', hasBrowserSignIn
      ? t('Your sign-in is kept encrypted on this PC and sent only to that site. Use Sign in with browser for Cloudflare or captcha sites, or paste both Cookie and User-Agent from DevTools (F12 → Network).')
      : t('Your sign-in is kept encrypted on this PC and sent only to that site. For a cookie: sign in with your browser, press F12, open Network, reload, click the first line and copy both "Cookie:" and "User-Agent:" under the request headers.')));
    return make('div', 'signin', '', ...parts);
  }

  function extras(state, again) {
    const file = make('input');
    file.type = 'file';
    file.accept = '.yml,.yaml';
    file.hidden = true;
    file.addEventListener('change', async () => {
      if (file.files[0]) await send('provider-add', {}, await file.files[0].text());
      again();
    });
    const update = action(t('Check for new sites'), async () => { update.disabled = true; await send('providers-update'); again(); }, 'ghost');
    return make('div', 'row', '', make('p', 'faint', t('The included sites update by themselves once a day. If you have a site file (Jackett or Cardigann YAML), you can add it too.')),
      make('span', 'pair', '', update, action(t('Add a site file'), () => file.click(), 'ghost'), file));
  }

  function pythonPlugins(state, again) {
    const py = state.python || { available: false, bundled: false, version: '' };
    const list = state.plugins || [];
    const status = make('span', 'seeds', '', make('i', 'dot'),
      py.available ? (py.bundled ? tf('Bundled Python {version}', { version: py.version }) : tf('Python {version}', { version: py.version || '3' })) : t('Python runtime missing'));
    status.dataset.level = py.available ? 'good' : 'warn';
    const heading = make('div', 'row plugin-head', '', make('h3', '', t('Python search plugins (qBittorrent)')), status);

    const urlInput = make('input');
    urlInput.placeholder = t('Raw .py plugin URL (e.g. https://raw.githubusercontent.com/.../plugin.py)');
    urlInput.setAttribute('aria-label', t('qBittorrent Python plugin URL'));
    urlInput.spellcheck = false;
    urlInput.value = pluginUrl;
    urlInput.disabled = installingPlugin || !py.available;
    urlInput.addEventListener('input', () => { pluginUrl = urlInput.value; });

    const installBtn = make('button', 'primary', installingPlugin ? t('Installing…') : t('Install plugin'));
    installBtn.disabled = installingPlugin || !py.available;
    const urlForm = make('form', 'adder', '', urlInput, installBtn);
    urlForm.addEventListener('submit', async (e) => {
      e.preventDefault();
      if (!pluginUrl.trim()) return;
      installingPlugin = true;
      again();
      const ok = await send('plugin-install-url', {}, pluginUrl.trim());
      if (ok) pluginUrl = '';
      installingPlugin = false;
      again();
    });

    const fileInput = make('input');
    fileInput.type = 'file';
    fileInput.accept = '.py';
    fileInput.hidden = true;
    fileInput.addEventListener('change', async () => {
      const f = fileInput.files[0];
      if (!f) return;
      installingPlugin = true;
      again();
      await send('plugin-install-file', { name: f.name }, await f.text());
      installingPlugin = false;
      again();
    });

    const actions = make('span', 'pair');
    const uploadBtn = action(t('Upload .py file'), () => fileInput.click(), 'ghost');
    uploadBtn.disabled = installingPlugin || !py.available;
    actions.append(uploadBtn, fileInput);
    if (list.some((p) => p.sourceUrl)) {
      const updBtn = action(t('Check plugin updates'), async () => {
        updBtn.disabled = true;
        await send('plugins-update');
        again();
      }, 'ghost');
      updBtn.disabled = installingPlugin || !py.available;
      actions.append(updBtn);
    }

    const intro = make('div', 'row', '',
      make('p', 'faint', t('Compatible with standard qBittorrent Python search plugins (nova3). Install from a URL or upload a local .py file.')),
      actions);

    const rows = list.map((p) => {
      const pBusy = busy.has('py:' + p.id);
      const cats = (p.categories || []).filter((c) => c && c !== 'all').join(', ');
      const meta = [p.url?.replace(/^https?:\/\//, ''), cats ? tf('categories: {list}', { list: cats }) : t('all categories')].filter(Boolean).join('  ·  ');
      const turn = toggle(p.enabled, async (on, button) => {
        button.classList.toggle('on', on);
        await send('plugin-turn', { id: p.id, on: on ? 1 : 0 });
        again();
      });
      turn.setAttribute('aria-label', t('Enable plugin ') + p.name);
      turn.setAttribute('aria-checked', String(p.enabled));
      const testBtn = action(pBusy ? t('Testing…') : t('Test'), async () => {
        busy.add('py:' + p.id);
        again();
        await send('plugin-test', { id: p.id });
        busy.delete('py:' + p.id);
        again();
      }, 'ghost');
      testBtn.disabled = pBusy || !py.available;
      const removeBtn = action(t('Remove'), async () => {
        busy.add('py:' + p.id);
        again();
        await send('plugin-remove', { id: p.id });
        busy.delete('py:' + p.id);
        again();
      }, 'ghost');
      removeBtn.disabled = pBusy;
      const dot = make('span', 'seeds', '', make('i', 'dot'), p.enabled ? 'active' : 'off');
      dot.dataset.level = p.enabled ? 'good' : 'none';
      return make('div', 'site', '', make('div', '', '', make('b', '', p.name), make('small', 'faint', meta)), dot, make('span', 'pair', '', testBtn, removeBtn), turn);
    });

    return [heading, urlForm, intro, ...rows];
  }

  function servers(list, again) {
    const kind = make('select'), url = make('input'), key = make('input');
    for (const [value, [label]] of Object.entries(SERVERS)) kind.append(new Option(label, value));
    const hint = () => { url.placeholder = SERVERS[kind.value][1]; };
    kind.addEventListener('change', hint);
    hint();
    key.placeholder = t('API key');
    key.type = 'password';
    const add = make('form', 'adder', '', kind, url, key, make('button', 'primary', t('Add')));
    add.addEventListener('submit', async (e) => {
      e.preventDefault();
      add.querySelector('button').disabled = true;
      await send('source-add', { kind: kind.value, url: url.value || SERVERS[kind.value][1] }, key.value);
      again();
    });
    return [make('p', 'faint', t('Not needed. If you already run Prowlarr or Jackett, ByteHole can ask it too.')),
      ...list.map((s, n) => make('div', 'row feed', '', make('div', '', '', make('b', '', s.name), make('small', 'faint', s.url)),
        action(t('Remove'), async () => { await send('source-remove', { n }); again(); }, 'ghost'))), add];
  }

  return { draw };
}
