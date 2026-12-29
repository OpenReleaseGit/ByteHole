// Small helpers shared by the page's parts.
import { t } from './i18n.js';

export const $ = (id) => document.getElementById(id);

export function rate(bytesPerSecond) {
  const v = Math.max(0, bytesPerSecond);
  if (v >= 1e9) return [(v / 1e9).toFixed(2), 'GB/s'];
  if (v >= 1e6) return [(v / 1e6).toFixed(v >= 1e8 ? 0 : 1), 'MB/s'];
  if (v >= 1e3) return [(v / 1e3).toFixed(0), 'KB/s'];
  return ['0', 'KB/s'];
}
export const rateText = (v) => rate(v).join(' ');
export function size(bytes) {
  if (bytes >= 1e12) return (bytes / 1e12).toFixed(2) + ' TB';
  if (bytes >= 1e9) return (bytes / 1e9).toFixed(bytes >= 1e10 ? 1 : 2) + ' GB';
  if (bytes >= 1e6) return (bytes / 1e6).toFixed(0) + ' MB';
  return Math.max(0, bytes / 1e3).toFixed(0) + ' KB';
}
export function duration(seconds) {
  if (!(seconds >= 0) || seconds > 8640000) return '';
  if (seconds < 60) return Math.ceil(seconds) + 's';
  if (seconds < 3600) return Math.round(seconds / 60) + 'm';
  if (seconds < 86400) return Math.floor(seconds / 3600) + 'h ' + Math.round(seconds % 3600 / 60) + 'm';
  return Math.floor(seconds / 86400) + 'd ' + Math.round(seconds % 86400 / 3600) + 'h';
}
export function text(el, value) {
  if (el.textContent !== value) el.textContent = value;
}

/** An element with a class, text and children, for lists built from data. Text is never read as HTML. */
export function make(tag, className = '', content = '', ...children) {
  const el = document.createElement(tag);
  if (className) el.className = className;
  if (content) el.textContent = content;
  el.append(...children);
  return el;
}
export function action(label, run, className = '') {
  const button = make('button', className, t(label));
  button.type = 'button';
  button.addEventListener('click', run);
  return button;
}
export function toggle(on, change) {
  const button = make('button', 'switch' + (on ? ' on' : ''));
  button.type = 'button';
  button.setAttribute('role', 'switch');
  button.addEventListener('click', () => change(!button.classList.contains('on'), button));
  return button;
}
