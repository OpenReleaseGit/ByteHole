// The assistant: the answers under the search bar, the buttons it leaves to the user, and its page in Settings.
import { $, action, make, toggle } from './util.js';
import { demoTalk } from './demo.js';

const IDEAS = ["What's slowing my downloads?", 'Find me the best copy of LibreOffice', 'Finish this one first', 'Keep my games lag-free', 'Is this download safe?'];
const PAUSES = [['short', 'Short'], ['normal', 'Normal'], ['long', 'Long']];
const SAYS = [['both', 'Alerts and answers'], ['alerts', 'Alerts only'], ['answers', 'Answers only']];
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
export function createAssistant({ send, set, demo, select, show, redraw, browse }) {
  let state = null, version = -1, talk = { notes: [], steps: [], draft: '' }, loading = false, seen = '';

  // The box to reply in is made once, so that what is being typed survives every redraw of the answers above it.
  const input = make('textarea');
  input.rows = 1;
  input.maxLength = 2000;
  input.placeholder = 'Reply, or ask something else';
  input.setAttribute('aria-label', 'Message to the assistant');
  const go = action('Send', () => (state?.assistant.thinking ? send('assistant-stop') : reply()), 'primary');
  const fresh = action('New chat', () => { send('assistant-clear'); input.focus(); }, 'plain');
  fresh.title = 'Forget this conversation and start over';
  const form = make('footer', 'reply', '', input, make('span', 'pair', '', fresh, go));
  const fit = () => { input.style.height = 'auto'; input.style.height = Math.min(input.scrollHeight, 132) + 'px'; };
  input.addEventListener('input', () => { fit(); tune(); });
  input.addEventListener('keydown', (e) => {
    e.stopPropagation();
    if (e.key === 'Enter' && !e.shiftKey && !e.isComposing) { e.preventDefault(); reply(); }
  });

  function reply() {
    const words = input.value.trim();
    if (!words || state?.assistant.thinking) return;
    input.value = '';
    fit();
    ask(words);
  }

  /** The button sends, or stops the answer that is being written. */
  function tune() {
    const busy = !!state?.assistant.thinking;
    go.textContent = busy ? 'Stop' : 'Send';
    go.className = busy ? 'ghost' : 'primary';
    go.disabled = !busy && !input.value.trim();
    fresh.hidden = !talk.notes.length;
  }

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
      const before = JSON.stringify(talk);
      talk = demo ? demoTalk(state) : await (await fetch('/api/assistant')).json();
      version = wanted;
      if (JSON.stringify(talk) !== before) redraw();
    } catch {
      // The next state asks again.
    } finally {
      loading = false;
    }
  }

  const choice = (card) => make('span', 'pair', '', action('Not now', () => send('decide', { card: card.id, yes: 0 }), 'ghost'), action('Do it', () => send('decide', { card: card.id, yes: 1 }), 'primary'));

  /** What the assistant may not decide alone, one at a time, in the corner. */
  function drawAsks(asks) {
    const box = $('asks'), next = asks[0], key = next ? next.id + '/' + asks.length : '';
    box.hidden = !next;
    if (box.dataset.key === key) return;
    box.dataset.key = key;
    if (next) box.replaceChildren(make('p', 'faint', next.text), make('b', '', next.label), ...(next.why && next.why !== next.text ? [make('p', '', next.why)] : []),
      make('footer', 'row', '', make('span', 'faint', asks.length > 1 ? `${asks.length - 1} more` : ''), choice(next)));
  }

  // ---- The answers under the bar ----

  function draw(body) {
    const a = state.assistant;
    if (!a.connected) {
      body.append(make('div', 'account', '', make('div', '', '', make('b', '', 'Use your ChatGPT plan'),
        make('p', a.problem && !a.waiting ? 'problem' : 'faint', a.waiting ? 'Finish signing in in your browser.' : a.problem || 'Connect ChatGPT to ask about your downloads and have problems fixed for you.')),
        action(a.waiting ? 'Cancel' : 'Continue with ChatGPT', () => send(a.waiting ? 'chatgpt-cancel' : 'chatgpt-connect'), a.waiting ? 'ghost' : 'primary')));
      return null;
    }
    if (state.settings.aiWelcomed !== 'true') {
      body.append(make('div', 'account on', '', make('div', '', '', make('b', '', "You're using your ChatGPT plan"),
        make('p', 'faint', "Questions and fixes count toward your plan. You can manage that in ChatGPT's settings.")), action('Got it', () => { set('aiWelcomed', true); redraw(); }, 'primary')));
    }
    if (!talk.notes.length && !a.thinking) {
      body.append(make('p', 'faint', 'Ask about your downloads, or have it find the best copy of something: it searches, reads what the results hold, and ranks them. You can reply to every answer.'),
        make('div', 'filters', '', ...IDEAS.map((idea) => action(idea, () => ask(idea), 'pill'))));
    }
    body.append(...talk.notes.map(bubble));
    if (a.thinking) body.append(working(a.thinking));
    body.append(make('p', 'row plan' + (a.limit ? ' full' : ''), '', make('span', 'faint', a.limit ? 'Usage limit reached' : 'Using ChatGPT plan'),
      action('Manage usage', () => send('chatgpt-usage'), 'plain')));
    tune();
    return form;
  }

  /** The answer in the making: what has been looked at so far, and the words as they are written. */
  function working(thinking) {
    const box = make('article', 'note ai working');
    box.setAttribute('aria-live', 'polite');
    if (talk.steps?.length) box.append(make('ul', 'did', '', ...talk.steps.map((line) => make('li', '', line))));
    box.append(talk.draft ? make('p', 'draft', talk.draft) : make('p', 'faint searching', thinking + '\u2026'));
    return box;
  }

  /** A ranked shortlist: what each one is, the facts that count, why, what to be careful about, and a button that gets it. */
  function shortlist(picks) {
    const list = make('ol', 'picks');
    picks.forEach((pick, i) => {
      const words = make('div', '', '', make('b', '', pick.name || pick.title), make('small', 'faint', pick.facts));
      if (pick.name && pick.name !== pick.title) words.append(make('small', 'faint title', pick.title));
      if (pick.why) words.append(make('p', '', pick.why));
      if (pick.risks) words.append(make('p', 'risk', pick.risks));
      const get = pick.state === 'open' ? action('Get', () => send('decide', { card: pick.id, yes: 1 }), i ? 'ghost' : 'primary') : make('span', 'faint', pick.state === 'done' ? 'Added' : 'Skipped');
      if (pick.state === 'open') get.setAttribute('aria-label', 'Get ' + pick.title);
      list.append(make('li', i ? '' : 'best', '', make('i', '', String(i + 1)), words, get));
    });
    return list;
  }

  function bubble(n) {
    const box = make('article', 'note ' + n.from, '', make('p', '', n.text));
    if (n.did.length) box.append(make('ul', 'did', '', ...n.did.map((line) => make('li', '', line))));
    for (const card of n.cards) {
      box.append(make('div', 'offer', '', make('div', '', '', make('b', '', card.label), ...(card.why ? [make('small', 'faint', card.why)] : [])),
        card.state === 'open' ? choice(card) : make('span', 'faint', card.state === 'done' ? 'Done' : 'Skipped')));
    }
    if (n.picks?.length) box.append(shortlist(n.picks));
    if (n.search) box.append(action(`See every result for \u201c${n.search}\u201d`, () => browse(n.search), 'plain'));
    const about = n.from !== 'you' && state.torrents.find((t) => t.id === n.torrent);
    if (about) box.append(action('Show download', () => select(about.id), 'plain'));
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
      for (const [value, label] of options) list.append(new Option(label, value, false, value === chosen));
      list.addEventListener('change', () => set(key, list.value));
      row.append(list);
      return row;
    };

    rows.push(make('h3', '', 'ChatGPT'));
    const account = make('div', 'account' + (a.connected ? ' on' : ''));
    if (a.connected) {
      account.append(make('div', '', '', make('b', '', 'Using ChatGPT plan'), make('p', 'faint', a.email || 'Connected')),
        make('span', 'pair', '', action('Manage usage', () => send('chatgpt-usage'), 'ghost'), action('Disconnect', async () => { await send('chatgpt-disconnect'); redraw(); }, 'ghost')));
    } else {
      account.append(make('div', '', '', make('b', '', 'Use your ChatGPT plan'),
        make('p', a.problem && !a.waiting ? 'problem' : 'faint', a.waiting ? 'Finish signing in in your browser.' : a.problem || 'Sign in with OpenAI in your browser. No key to copy, and ByteHole charges nothing.')),
        action(a.waiting ? 'Cancel' : 'Continue with ChatGPT', () => send(a.waiting ? 'chatgpt-cancel' : 'chatgpt-connect'), a.waiting ? 'ghost' : 'primary'));
    }
    rows.push(account, make('p', 'fine', 'When it is asked for help, OpenAI receives the names, files and speeds of your downloads, your settings, and basics about this PC and its connection. It never gets file contents, folder paths, or anyone\'s address.'));
    if (a.connected && a.models.length > 1) {
      rows.push(pick('aiModel', 'Model', 'Larger models think harder and use more of your plan.', [['', 'Recommended'], ...a.models.map((m) => [m.id, m.name])], s.aiModel));
    }

    if (a.connected) rows.push(flag('aiWeb', 'Let it look things up on the web', 'For facts such as the newest version of a program, when you ask it to find something. Uses ChatGPT\'s own web search, where your plan has it.'));

    rows.push(make('h3', '', 'When something goes wrong'), flag('aiWatch', 'Watch my downloads for problems', 'ByteHole\'s own rules do the watching. ChatGPT is only asked when one of them finds a fault.'));
    if (s.aiWatch === 'true' || a.connected) {
      rows.push(flag('aiActs', 'Let it fix safe things by itself', 'Finding peers, the queue, pausing, and connection settings it tests and undoes. Off, it asks you each time. It always asks before removing anything or changing Windows.'));
    }

    rows.push(make('h3', '', 'Voice'));
    const about = { fetching: `Getting the voice, ${Math.round(a.voiceProgress * 100)}%`, failed: 'The voice could not be downloaded. Turn it off and on to try again.', broken: 'The voice does not run on this PC. Turn it off and on to fetch it again.', ready: 'Runs on this PC. Nothing you hear leaves it.' }[a.voice]
      || 'A natural voice that runs on this PC. Downloads about 150 MB the first time.';
    rows.push(flag('voice', 'Speak to me', about));
    if (s.voice === 'true') {
      const row = pick('voiceName', 'Voice', 'Listen plays the voice as it is set below.', Object.entries(VOICES), s.voiceName);
      const hear = action('Listen', () => send('voice-test'));
      hear.disabled = a.voice !== 'ready';
      row.append(make('span', 'pair', '', row.querySelector('select'), hear));
      const slide = (key, title, hint, min, max, step, worded) => {
        const line = field(title, hint), bar = make('input'), shown = make('output', '', worded(Number(s[key])));
        Object.assign(bar, { type: 'range', min, max, step, value: s[key] });
        bar.setAttribute('aria-label', title);
        bar.addEventListener('input', () => { shown.textContent = worded(Number(bar.value)); });
        bar.addEventListener('change', () => set(key, bar.value));
        line.append(make('span', 'pair slide', '', bar, shown));
        return line;
      };
      rows.push(row,
        slide('voiceSpeed', 'Speed', 'How fast it talks.', 70, 160, 5, (n) => (n / 100).toFixed(2).replace(/0$/, '') + '\u00d7'),
        pick('voicePause', 'Pause between sentences', 'Short keeps it moving. Long leaves time to take it in.', PAUSES, s.voicePause),
        slide('voiceVolume', 'Volume', '', 10, 100, 5, (n) => n + '%'),
        pick('voiceSays', 'What it says aloud', 'Alerts are what it tells you by itself. Answers are replies to what you ask; long ones are cut to their opening.', SAYS, s.voiceSays));
    }
    return rows;
  }

  /** Changes whenever the Assistant tab would look different. */
  const settingsKey = () => { const a = state.assistant; return [a.connected, a.waiting, a.problem, a.email, a.models.length, a.voice, Math.round(a.voiceProgress * 100)].join('|'); };

  return { render, ask, draw, isConnected, settingRows, settingsKey };
}
