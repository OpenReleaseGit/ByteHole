// The assistant: the answers under the search bar, the buttons it leaves to the user, and its page in Settings.
import { $, action, make, toggle } from './util.js';
import { demoTalk } from './demo.js';
import { t, tf } from './i18n.js';

const IDEAS = ["What's slowing my downloads?", 'Finish this one first', 'Keep my games lag-free', 'Is this download safe?', 'Find me the newest Ubuntu'];
const VOICES = { clara: 'Clara, calm', mia: 'Mia, bright', grace: 'Grace, clear', ruby: 'Ruby, crisp', lily: 'Lily, gentle',
  leo: 'Leo, lively', marcus: 'Marcus, deep', james: 'James, confident', noah: 'Noah, soft', henry: 'Henry, warm' };

/** Whether words typed in the bar are meant for the assistant. Titles such as "How I Met Your Mother" are not. */
export function isQuestion(words) {
  const said = words.trim().toLowerCase().replaceAll('\u2019', "'");
  if (said.endsWith('?') || /^(i (need|want) \S+ |please |hey |help )\S/.test(said)) return true;
  return said.split(/\s+/).length > 2
    && /^(what|why|how|when|which|is|are|can|could|should|will|do|does|did|pause|resume|stop|start|finish|make|keep|move|put|slow|speed|find|get|check|tell|show|turn|limit|test|follow)('s|'re)?\b/.test(said)
    && /\b(me|my|this one|that one|this download|this file|downloads?|torrents?|speed|slow|slower|slowing|fast|faster|wi-?fi|vpn|peers|seeds|first|tonight|safe|lag|everything|internet)\b/.test(said.replace(/^\S+\s/, ''));
}

/** `show` opens the answers under the bar, `redraw` renews them when they are open. */
export function createAssistant({ send, set, demo, select, show, redraw }) {
  let state = null, version = -1, talk = { notes: [] }, loading = false, seen = '';

  const isConnected = () => !!state?.assistant.connected;

  /** Asks, and opens the answers. With a torrent, the assistant knows which one is meant. */
  function ask(question, id) {
    show();
    if (isConnected()) send('ask', id ? { id } : {}, question);
  }

  function render(next) {
    state = next;
    const a = next.assistant;
    $('omni').classList.toggle('busy', !!a.thinking);
    drawAsks(a.asks);
    if (a.version !== version && !loading) load(a.version);
    const now = [a.thinking, a.connected, a.waiting, a.problem, a.limit, next.settings.aiWelcomed].join('|');
    if (now !== seen) { seen = now; redraw(); }
  }

  async function load(wanted) {
    loading = true;
    try {
      const before = JSON.stringify(talk.notes);
      talk = demo ? demoTalk(state) : await (await fetch('/api/assistant')).json();
      version = wanted;
      if (JSON.stringify(talk.notes) !== before) redraw();
    } catch {
      // The next state asks again.
    } finally {
      loading = false;
    }
  }

  const choice = (card) => make('span', 'pair', '', action(t('Not now'), () => send('decide', { card: card.id, yes: 0 }), 'ghost'), action(t('Do it'), () => send('decide', { card: card.id, yes: 1 }), 'primary'));

  /** What the assistant may not decide alone, one at a time, in the corner. */
  function drawAsks(asks) {
    const box = $('asks'), next = asks[0], key = next ? next.id + '/' + asks.length : '';
    box.hidden = !next;
    if (box.dataset.key === key) return;
    box.dataset.key = key;
    if (next) box.replaceChildren(make('p', 'faint', next.text), make('b', '', next.label), ...(next.why && next.why !== next.text ? [make('p', '', next.why)] : []),
      make('footer', 'row', '', make('span', 'faint', asks.length > 1 ? tf('{n} more', { n: asks.length - 1 }) : ''), choice(next)));
  }

  // ---- The answers under the bar ----

  function draw(body) {
    const a = state.assistant;
    if (!a.connected) {
      body.append(make('div', 'account', '', make('div', '', '', make('b', '', t('Use your ChatGPT plan')),
        make('p', a.problem && !a.waiting ? 'problem' : 'faint', a.waiting ? t('Finish signing in in your browser.') : a.problem || t('Connect ChatGPT to ask about your downloads and have problems fixed for you.'))),
        action(a.waiting ? t('Cancel') : t('Continue with ChatGPT'), () => send(a.waiting ? 'chatgpt-cancel' : 'chatgpt-connect'), a.waiting ? 'ghost' : 'primary')));
      return;
    }
    if (state.settings.aiWelcomed !== 'true') {
      body.append(make('div', 'account on', '', make('div', '', '', make('b', '', t("You're using your ChatGPT plan")),
        make('p', 'faint', t("Questions and fixes count toward your plan. You can manage that in ChatGPT's settings."))), action(t('Got it'), () => { set('aiWelcomed', true); redraw(); }, 'primary')));
    }
    if (!talk.notes.length && !a.thinking) {
      body.append(make('p', 'faint', t('Ask about your downloads, or tell it what you need. Problems are looked after by themselves.')),
        make('div', 'filters', '', ...IDEAS.map((idea) => action(t(idea), () => ask(t(idea)), 'pill'))));
    }
    body.append(...talk.notes.map(bubble));
    if (a.thinking) body.append(make('p', 'faint searching', a.thinking + '\u2026'));
    body.append(make('p', 'row plan' + (a.limit ? ' full' : ''), '', make('span', 'faint', a.limit ? t('Usage limit reached') : t('Using ChatGPT plan')),
      make('span', 'pair', '', ...(talk.notes.length ? [action(t('Clear'), () => send('assistant-clear'), 'plain')] : []), action(t('Manage usage'), () => send('chatgpt-usage'), 'plain'))));
  }

  function bubble(n) {
    const box = make('article', 'note ' + n.from, '', make('p', '', n.text));
    if (n.did.length) box.append(make('ul', 'did', '', ...n.did.map((line) => make('li', '', line))));
    for (const card of n.cards) {
      box.append(make('div', 'offer', '', make('div', '', '', make('b', '', card.label), ...(card.why ? [make('small', 'faint', card.why)] : [])),
        card.state === 'open' ? choice(card) : make('span', 'faint', card.state === 'done' ? t('Done') : t('Skipped'))));
    }
    const about = n.from !== 'you' && state.torrents.find((t) => t.id === n.torrent);
    if (about) box.append(action(t('Show download'), () => select(about.id), 'plain'));
    return box;
  }

  // ---- Its page in Settings ----

  /** The rows of the Assistant tab. `field` is the page's own row maker, `redraw` rebuilds the page. */
  function settingRows(field, redraw) {
    const a = state.assistant, s = state.settings, rows = [];
    const flag = (key, title, hint) => {
      const row = field(title, hint);
      row.append(toggle(s[key] === 'true', (on, button) => { button.classList.toggle('on', on); set(key, on); redraw(); }));
      return row;
    };
    const pick = (key, title, hint, options, chosen) => {
      const row = field(title, hint), list = make('select');
      for (const [value, label] of options) list.append(new Option(t(label), value, false, value === chosen));
      list.addEventListener('change', () => set(key, list.value));
      row.append(list);
      return row;
    };

    rows.push(make('h3', '', t('ChatGPT')));
    const account = make('div', 'account' + (a.connected ? ' on' : ''));
    if (a.connected) {
      account.append(make('div', '', '', make('b', '', t('Using ChatGPT plan')), make('p', 'faint', a.email || t('Connected'))),
        make('span', 'pair', '', action(t('Manage usage'), () => send('chatgpt-usage'), 'ghost'), action(t('Disconnect'), async () => { await send('chatgpt-disconnect'); redraw(); }, 'ghost')));
    } else {
      account.append(make('div', '', '', make('b', '', t('Use your ChatGPT plan')),
        make('p', a.problem && !a.waiting ? 'problem' : 'faint', a.waiting ? t('Finish signing in in your browser.') : a.problem || t('Sign in with OpenAI in your browser. No key to copy, and ByteHole charges nothing.'))),
        action(a.waiting ? t('Cancel') : t('Continue with ChatGPT'), () => send(a.waiting ? 'chatgpt-cancel' : 'chatgpt-connect'), a.waiting ? 'ghost' : 'primary'));
    }
    rows.push(account, make('p', 'fine', t('When it is asked for help, OpenAI receives the names, files and speeds of your downloads, your settings, and basics about this PC and its connection. It never gets file contents, folder paths, or anyone\'s address.')));
    if (a.connected && a.models.length > 1) {
      rows.push(pick('aiModel', t('Model'), t('Larger models think harder and use more of your plan.'), [['', t('Recommended')], ...a.models.map((m) => [m.id, m.name])], s.aiModel));
    }

    rows.push(make('h3', '', t('When something goes wrong')), flag('aiWatch', t('Watch my downloads for problems'), t('ByteHole\'s own rules do the watching. ChatGPT is only asked when one of them finds a fault.')));
    if (s.aiWatch === 'true' || a.connected) {
      rows.push(flag('aiActs', t('Let it fix safe things by itself'), t('Finding peers, the queue, pausing, and connection settings it tests and undoes. Off, it asks you each time. It always asks before removing anything or changing Windows.')));
    }

    rows.push(make('h3', '', t('Voice')));
    const about = { fetching: tf('Getting the voice, {n}%', { n: Math.round(a.voiceProgress * 100) }), failed: t('The voice could not be downloaded. Turn it off and on to try again.'), broken: t('The voice does not run on this PC. Turn it off and on to fetch it again.'), ready: t('Runs on this PC. Nothing you hear leaves it.') }[a.voice]
      || t('A natural voice that runs on this PC. Downloads about 150 MB the first time.');
    rows.push(flag('voice', t('Speak to me'), about));
    if (s.voice === 'true') {
      const row = pick('voiceName', t('Voice'), '', Object.entries(VOICES), s.voiceName);
      const hear = action(t('Listen'), () => send('voice-test'));
      hear.disabled = a.voice !== 'ready';
      row.append(make('span', 'pair', '', row.querySelector('select'), hear));
      rows.push(row);
    }
    rows.push(flag('banter', t('Funny remarks'), t('A joke now and then about what you download, or when it is quiet. With ChatGPT connected it makes up its own, at most one every 20 minutes. For a joke it is not told the names of adult downloads.')));
    return rows;
  }

  /** Changes whenever the Assistant tab would look different. */
  const settingsKey = () => { const a = state.assistant; return [a.connected, a.waiting, a.problem, a.email, a.models.length, a.voice, Math.round(a.voiceProgress * 100)].join('|'); };

  return { render, ask, draw, isConnected, settingRows, settingsKey };
}
