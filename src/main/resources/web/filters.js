// Narrowing search results: the words that can be typed as filters, the same torrent found on several sites, and the panel of choices.
import { make } from './util.js';

const OPS = ['site', 'type', 'os', 'size', 'seeds', 'year', 'res', 'tag', 'file'];
const NAMES = { site: 'Site', type: 'Type', os: 'Platform', size: 'Size', seeds: 'Seeds', year: 'Year', res: 'Quality', tag: 'Tag', file: 'File' };
// Several of the same kind widen the choice ("os:windows os:macos" is either); everything else has to hold at once.
const EITHER = new Set(['site', 'type', 'os', 'res', 'tag']);
const RUNS = new Set(['SOFTWARE', 'GAME', 'SYSTEM']);
const KINDS = { VIDEO: ['video'], AUDIO: ['audio', 'music'], GAME: ['game', 'games'], SOFTWARE: ['software', 'app', 'apps'], SYSTEM: ['system', 'os'], BOOK: ['book', 'books'], DATA: ['data'], OTHER: ['other'] };
const OS = { win: 'windows', pc: 'windows', mac: 'macos', osx: 'macos', ps: 'playstation', ps4: 'playstation', ps5: 'playstation', nintendo: 'switch' };
const RES = { '4k': '2160p', uhd: '2160p', fhd: '1080p', hd: '720p' };
const UNIT = { k: 1e3, m: 1e6, g: 1e9, t: 1e12 };
const SIZES = [['Under 1 GB', '<1gb'], ['1 to 5 GB', '1gb..5gb'], ['5 to 20 GB', '5gb..20gb'], ['Over 20 GB', '>20gb']];
const SEEDS = [['1 or more', '>=1'], ['10 or more', '>=10'], ['100 or more', '>=100']];
export const HINT = '"exact words"  -word  site:name  type:video  os:windows  size:>1gb  seeds:>10  year:2020..2024  res:1080p  tag:flac  file:setup.exe';

export const subsOf = (r) => (r.subs?.length ? r.subs : r.sub ? [r.sub] : []);
export const tagsOf = (r) => r.tags || [];
export const sourcesOf = (r) => r.sources || (r.source ? [r.source] : []);
export const copiesOf = (r) => r.copies || [r];
const alwaysOnline = (r) => r.seeds < 0 && (r.source === 'Internet Archive' || r.source === 'Blender open films');
const seedsOf = (r) => (alwaysOnline(r) ? Infinity : r.seeds);
const osKey = (label) => label.toLowerCase().replace(/[^a-z0-9]/g, '');

function platformsOf(r) {
  if (!RUNS.has(r.type)) return [];
  return subsOf(r).flatMap((s) => {
    const key = osKey(s);
    return key === 'pc' ? ['windows'] : key === 'multios' ? ['windows', 'macos', 'linux'] : [key];
  });
}

function bytes(text) {
  const m = /^(\d+(?:\.\d+)?)(k|m|g|t)?b?$/.exec(text);
  return m ? Number(m[1]) * UNIT[m[2] || 'g'] : NaN;
}
const whole = (text) => (/^\d+$/.test(text) ? Number(text) : NaN);

/** What "10", ">10", "<=10", "5..10", "5.." and "..10" allow, or null when it cannot be read. */
function bounds(value, number, alone) {
  let m = /^(>=|<=|>|<)(.+)$/.exec(value);
  if (m) {
    const n = number(m[2]);
    if (Number.isNaN(n)) return null;
    return m[1][0] === '>' ? { min: n, minOut: m[1].length === 1 } : { max: n, maxOut: m[1].length === 1 };
  }
  m = /^(.*?)\.\.(.*)$/.exec(value);
  if (m) {
    const a = m[1] ? number(m[1]) : undefined, b = m[2] ? number(m[2]) : undefined;
    return Number.isNaN(a) || Number.isNaN(b) || a === undefined && b === undefined ? null : { min: a, max: b };
  }
  const n = number(value);
  return Number.isNaN(n) ? null : alone(n);
}
const within = (v, b) => (b.min === undefined || (b.minOut ? v > b.min : v >= b.min)) && (b.max === undefined || (b.maxOut ? v < b.max : v <= b.max));

/** The filter text in pieces. A piece that cannot be read is marked bad and narrows nothing. */
export function parseQuery(text) {
  return (text.match(/-?(?:[a-z]+:)?"[^"]*"?|\S+/gi) || []).map((raw) => {
    let rest = raw, not = false, key = '';
    if (rest.length > 1 && rest[0] === '-') { not = true; rest = rest.slice(1); }
    const colon = rest.indexOf(':');
    if (colon > 0 && OPS.includes(rest.slice(0, colon).toLowerCase())) { key = rest.slice(0, colon).toLowerCase(); rest = rest.slice(colon + 1); }
    const phrase = rest.startsWith('"');
    const value = rest.replace(/^"|"$/g, '').trim().toLowerCase();
    const t = { raw, not, key, value, phrase };
    if (key === 'size') t.bounds = bounds(value, bytes, (n) => ({ min: n * 0.9, max: n * 1.1 }));
    if (key === 'seeds') t.bounds = bounds(value, whole, (n) => ({ min: n }));
    if (key === 'year') t.bounds = bounds(value, whole, (n) => ({ min: n, max: n }));
    t.bad = ['size', 'seeds', 'year'].includes(key) && !t.bounds;
    return t;
  }).filter((t) => t.value);
}

/** What is typed in the search box, split into the words the sites are asked for and the filters that stay here. */
export function splitSearch(text) {
  const tokens = parseQuery(text);
  const words = tokens.filter((t) => !t.key && !t.not).map((t) => t.raw.replace(/"/g, '')).join(' ');
  const filters = tokens.filter((t) => t.key || t.not || t.phrase).map((t) => t.raw).join(' ');
  return words ? { words, filters } : { words: text.trim(), filters: '' };
}

function hay(r) {
  return `${r.title} ${r.label || ''} ${subsOf(r).join(' ')} ${tagsOf(r).join(' ')} ${sourcesOf(r).join(' ')} ${r.year || ''}`.toLowerCase();
}

function holds(r, t, ctx) {
  switch (t.key) {
    case 'site': return sourcesOf(r).some((s) => s.toLowerCase().includes(t.value));
    case 'type': return [...(KINDS[r.type] || KINDS.OTHER), (r.label || '').toLowerCase(), ...subsOf(r).map((s) => s.toLowerCase())].some((k) => k && (k === t.value || k.startsWith(t.value)));
    case 'os': return platformsOf(r).includes(OS[t.value] || osKey(t.value));
    case 'size': return r.size > 0 && within(r.size, t.bounds);
    case 'seeds': return within(seedsOf(r), t.bounds);
    case 'year': return r.year > 0 && within(r.year, t.bounds);
    case 'res': { const v = RES[t.value] || t.value; return tagsOf(r).some((x) => x.toLowerCase() === v) || r.title.toLowerCase().includes(v); }
    case 'tag': return tagsOf(r).some((x) => x.toLowerCase() === t.value);
    case 'file': return r.title.toLowerCase().includes(t.value) || copiesOf(r).some((c) => (ctx?.files?.get(c.n) || '').includes(t.value));
    default: return hay(r).includes(t.value);
  }
}

/** Whether a result passes every filter, leaving out those of one kind when the choices of that kind are being counted. */
export function matches(r, tokens, ctx, skip) {
  const either = {};
  for (const t of tokens) {
    if (t.bad || skip && t.key === skip) continue;
    const hit = holds(r, t, ctx);
    if (t.not) { if (hit) return false; }
    else if (EITHER.has(t.key)) either[t.key] = either[t.key] || hit;
    else if (!hit) return false;
  }
  return Object.values(either).every(Boolean);
}

/**
 * The same torrent from several sites becomes one row that lists them. Magnet links are the same torrent when their
 * fingerprint is; anything else when the name and the size agree.
 */
export function mergeSame(results) {
  const seen = new Map(), out = [];
  for (const r of results) {
    const key = r.key || (r.size > 0 ? r.title.toLowerCase().replace(/[^\p{L}\p{N}]+/gu, ' ').trim() + '|' + r.size : '');
    const first = key && seen.get(key);
    if (first) { first.copies.push(r); continue; }
    const row = { ...r, copies: [r] };
    if (key) seen.set(key, row);
    out.push(row);
  }
  for (const row of out) {
    if (row.copies.length < 2) continue;
    row.sources = [...new Set(row.copies.map((c) => c.source))];
    row.seeds = Math.max(...row.copies.map((c) => c.seeds));
    row.peers = Math.max(...row.copies.map((c) => c.peers));
    row.popularity = Math.max(...row.copies.map((c) => c.popularity ?? -1));
    row.subs = [...new Set(row.copies.flatMap(subsOf))];
    row.tags = [...new Set(row.copies.flatMap(tagsOf))];
  }
  return out;
}

const quoted = (value) => (/\s/.test(value) ? `"${value}"` : value);
const kept = (text, keep) => parseQuery(text).filter(keep).map((t) => t.raw).join(' ');
export const addToken = (text, key, value) => (text.trim() + ' ' + key + ':' + quoted(value)).trim();
export const dropToken = (text, key, value) => kept(text, (t) => t.not || t.key !== key || t.value !== value);
export const dropKey = (text, key) => kept(text, (t) => t.not || t.key !== key);
export const dropRaw = (text, raw) => kept(text, (t) => t.raw !== raw);
export const hasToken = (tokens, key, value) => tokens.some((t) => !t.not && t.key === key && t.value === value);

export function chipLabel(t) {
  if (t.bad) return `${NAMES[t.key]}: “${t.value}” is not understood`;
  if (!t.key) return t.not ? `Not “${t.value}”` : `“${t.value}”`;
  return `${t.not ? 'Not ' : ''}${NAMES[t.key]}: ${t.value}`;
}

/** The choices under the Filters button, each with how many results it would leave. */
export function filterPanel({ results, tokens, ctx, text, setText, merge, setMerge, merged }) {
  const left = (key) => results.filter((r) => matches(r, tokens, ctx, key));
  const group = (title, ...children) => {
    const box = make('fieldset', 'facet');
    box.append(make('legend', '', title), make('div', 'facet-body', '', ...children));
    return box;
  };
  const pill = (label, count, on, run, focus) => {
    const button = make('button', 'pill' + (on ? ' on' : ''), label);
    button.type = 'button';
    button.dataset.focus = focus;
    button.setAttribute('aria-pressed', String(on));
    button.append(make('span', '', String(count)));
    button.disabled = !count && !on;
    button.addEventListener('click', run);
    return button;
  };
  const many = (key, value) => setText(hasToken(tokens, key, value) ? dropToken(text, key, value) : addToken(text, key, value));
  const one = (key, value) => setText(hasToken(tokens, key, value) ? dropKey(text, key) : addToken(dropKey(text, key), key, value));
  const tally = (list, valuesOf) => {
    const counts = new Map();
    for (const r of list) for (const v of new Set(valuesOf(r))) counts.set(v, (counts.get(v) || 0) + 1);
    return [...counts].sort((a, b) => b[1] - a[1] || a[0].localeCompare(b[0]));
  };
  const out = [];

  const labels = {};
  const platforms = tally(left('os'), (r) => (RUNS.has(r.type) ? subsOf(r).filter((s) => !['Audio plugin', 'Multi-OS'].includes(s)).map((s) => { const key = s === 'PC' ? 'windows' : osKey(s); labels[key] = s === 'PC' ? 'Windows' : s; return key; }) : []));
  if (platforms.length) out.push(group('Platform', ...platforms.map(([key, n]) => pill(labels[key], n, hasToken(tokens, 'os', key), () => many('os', key), 'os:' + key))));

  const tags = tally(left('tag'), tagsOf).slice(0, 14);
  if (tags.length) out.push(group('Quality and format', ...tags.map(([tag, n]) => pill(tag, n, hasToken(tokens, 'tag', tag.toLowerCase()), () => many('tag', tag.toLowerCase()), 'tag:' + tag))));

  const bySize = left('size');
  out.push(group('Size', ...SIZES.map(([label, value]) => {
    const b = parseQuery('size:' + value)[0].bounds;
    return pill(label, bySize.filter((r) => r.size > 0 && within(r.size, b)).length, hasToken(tokens, 'size', value), () => one('size', value), 'size:' + value);
  })));

  const bySeeds = left('seeds');
  out.push(group('Seeds', ...SEEDS.map(([label, value]) => {
    const b = parseQuery('seeds:' + value)[0].bounds;
    return pill(label, bySeeds.filter((r) => within(seedsOf(r), b)).length, hasToken(tokens, 'seeds', value), () => one('seeds', value), 'seeds:' + value);
  })));

  const years = results.map((r) => r.year).filter((y) => y > 0);
  if (years.length) {
    const now = tokens.find((t) => t.key === 'year' && !t.not && t.bounds)?.bounds || {};
    const input = (label, value, floor, ceiling) => {
      const field = make('input');
      Object.assign(field, { type: 'number', inputMode: 'numeric', min: floor, max: ceiling, placeholder: String(label === 'From' ? floor : ceiling), value: value ?? '' });
      field.dataset.focus = 'year:' + label;
      field.setAttribute('aria-label', label + ' year');
      return field;
    };
    const lo = Math.min(...years), hi = Math.max(...years);
    const from = input('From', now.min, lo, hi), to = input('To', now.max, lo, hi);
    const apply = () => {
      const a = from.value.trim(), b = to.value.trim();
      setText(a || b ? addToken(dropKey(text, 'year'), 'year', a === b ? a : `${a}..${b}`) : dropKey(text, 'year'));
    };
    from.addEventListener('change', apply);
    to.addEventListener('change', apply);
    out.push(group('Year', make('label', 'year', '', make('span', '', 'From'), from), make('label', 'year', '', make('span', '', 'To'), to)));
  }

  const box = make('input');
  box.type = 'checkbox';
  box.checked = merge;
  box.dataset.focus = 'merge';
  box.addEventListener('change', () => setMerge(box.checked));
  out.push(group('The same torrent on several sites', make('label', 'check', '', box, make('span', '', merge && merged ? `Show it once (${merged} merged)` : 'Show it once'))));

  out.push(make('p', 'facet-hint faint', 'You can also type filters: ' + HINT));
  return out;
}
