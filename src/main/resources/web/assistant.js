// The assistant's panel: what it noticed, what it did, the buttons it leaves to the user, and its page in Settings.
import { $, action, make, text, toggle } from './util.js';
import { demoTalk } from './demo.js';

const IDEAS = ["What's slowing my downloads?", 'Finish this one first', 'Keep my games lag-free', 'Is this download safe?', 'Find me the newest Ubuntu'];
const VOICES = { bella: 'Bella, American', sarah: 'Sarah, American', nicole: 'Nicole, soft American', sky: 'Sky, American', adam: 'Adam, American', michael: 'Michael, American',
  emma: 'Emma, British', isabella: 'Isabella, British', george: 'George, British', lewis: 'Lewis, British' };

export function createAssistant({ send, set, demo, select, openSettings, moved }) {
  const panel = $('assistant'), feed = $('a-feed'), input = $('a-input');
  let state = null, version = -1, seen = null, talk = { notes: [] }, loading = false;

  const isOpen = () => !panel.hidden;

  function open() {
    panel.hidden = false;
    version = -1;
    moved(true);
    if (state) render(state);
    input.focus();
  }
  function close() {
    panel.hidden = true;
    moved(false);
  }

  /** Opens the panel and asks. With a torrent, the assistant knows which one is meant. */
  function ask(question, id) {
    if (!isOpen()) open();
    send('ask', id ? { id } : {}, question);
  }

  function render(next) {
    state = next;
    const a = next.assistant;
    seen ??= a.last;
    if (isOpen()) seen = a.last;
    const button = document.querySelector('[data-act=assistant]');
    button.classList.toggle('unread', a.last > seen);
    button.classList.toggle('busy', !!a.thinking);
    if (!isOpen()) return;
    text($('a-thinking'), a.thinking ? a.thinking + '…' : '');
    $('a-plan').hidden = !a.connected;
    $('a-join').hidden = a.connected;
    text($('a-join-text'), a.waiting ? 'Finish signing in in your browser.' : a.problem || 'Connect ChatGPT and it looks into problems, fixes what it safely can, and answers your questions.');
    text($('a-connect'), a.waiting ? 'Cancel' : 'Continue with ChatGPT');
    $('a-welcome').hidden = !a.connected || next.settings.aiWelcomed === 'true';
    $('a-form').hidden = !a.connected;
    $('a-plan').classList.toggle('full', a.limit);
    text($('a-plan-text'), a.limit ? 'Usage limit reached' : 'Using ChatGPT plan');
    if (a.version !== version && !loading) load(a.version);
  }

  async function load(wanted) {
    loading = true;
    try {
      talk = demo ? demoTalk(state) : await (await fetch('/api/assistant')).json();
      version = wanted;
      draw();
    } catch {
      // The next state asks again.
    } finally {
      loading = false;
    }
  }

  function draw() {
    const low = feed.scrollHeight - feed.scrollTop - feed.clientHeight < 60;
    if (!talk.notes.length) {
      feed.replaceChildren(make('p', 'faint', 'All quiet. ByteHole keeps an eye on speed, stalls, peers, Wi-Fi, your drive, your VPN and odd-looking files. If something goes wrong, you will read about it here.'),
        ...(state.assistant.connected ? [make('div', 'ideas', '', ...IDEAS.map((idea) => action(idea, () => ask(idea), 'ghost')))] : []));
      return;
    }
    feed.replaceChildren(...talk.notes.map(bubble));
    if (low || talk.notes.at(-1).from === 'you') feed.scrollTop = feed.scrollHeight;
  }

  function bubble(n) {
    const box = make('article', 'note ' + n.from, '', make('p', '', n.text));
    if (n.did.length) box.append(make('ul', 'did', '', ...n.did.map((line) => make('li', '', line))));
    for (const card of n.cards) {
      const answer = card.state === 'open' ? [action('Not now', () => send('decide', { card: card.id, yes: 0 }), 'ghost'), action('Do it', () => send('decide', { card: card.id, yes: 1 }), 'primary')]
        : [make('span', 'faint', card.state === 'done' ? 'Done' : 'Skipped')];
      box.append(make('div', 'offer', '', make('div', '', '', make('b', '', card.label), ...(card.why ? [make('small', 'faint', card.why)] : [])), make('span', 'pair', '', ...answer)));
    }
    const about = n.from !== 'you' && state.torrents.find((t) => t.id === n.torrent);
    const time = make('time', 'faint', new Date(n.at).toLocaleTimeString([], { hour: 'numeric', minute: '2-digit' }));
    box.append(make('footer', '', '', time, ...(about ? [action('Show download', () => { close(); select(about.id); }, 'plain')] : [])));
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

    rows.push(make('h3', '', 'When something goes wrong'), flag('aiWatch', 'Watch my downloads for problems', 'ByteHole\'s own rules do the watching. ChatGPT is only asked when one of them finds a fault.'));
    if (s.aiWatch === 'true' || a.connected) {
      rows.push(flag('aiActs', 'Let it fix safe things by itself', 'Finding peers, the queue, pausing, and connection settings it tests and undoes. Off, it asks you each time. It always asks before removing anything or changing Windows.'));
    }

    rows.push(make('h3', '', 'Voice'));
    const about = { fetching: `Getting the voice, ${Math.round(a.voiceProgress * 100)}%`, failed: 'The voice could not be downloaded. Turn it off and on to try again.', broken: 'The voice does not run on this PC. Turn it off and on to fetch it again.', ready: 'Runs on this PC. Nothing you hear leaves it.' }[a.voice]
      || 'A natural voice that runs on this PC. Downloads about 140 MB the first time.';
    rows.push(flag('voice', 'Speak to me', about));
    if (s.voice === 'true') {
      const row = pick('voiceName', 'Voice', '', Object.entries(VOICES), s.voiceName);
      const hear = action('Listen', () => send('voice-test'));
      hear.disabled = a.voice !== 'ready';
      row.append(make('span', 'pair', '', row.querySelector('select'), hear));
      rows.push(row);
    }
    return rows;
  }

  /** Changes whenever the Assistant tab would look different. */
  const settingsKey = () => { const a = state.assistant; return [a.connected, a.waiting, a.problem, a.email, a.models.length, a.voice, Math.round(a.voiceProgress * 100)].join('|'); };

  $('a-form').addEventListener('submit', (e) => {
    e.preventDefault();
    const question = input.value.trim();
    if (!question) return;
    input.value = '';
    ask(question);
  });
  $('a-connect').addEventListener('click', () => send(state.assistant.waiting ? 'chatgpt-cancel' : 'chatgpt-connect'));
  $('a-usage').addEventListener('click', () => send('chatgpt-usage'));
  $('a-got-it').addEventListener('click', () => set('aiWelcomed', true));
  $('a-settings').addEventListener('click', openSettings);

  return { render, open, close, isOpen, ask, settingRows, settingsKey };
}
