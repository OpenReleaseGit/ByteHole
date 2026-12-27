// The one pop-up menu: for a right-click, the menu key on the keyboard, or a "More" button.
import { $, action, make } from './util.js';

const menu = $('menu');
let returnTo = null;

/**
 * Fills the menu. An item is [label, run, style]; '-' draws a rule; anything falsy is left out.
 * When run returns { title, items }, those take the menu's place, which is how "Remove…" asks its question.
 */
function draw(items, title) {
  const nodes = title ? [make('p', 'menu-title', title)] : [];
  for (const item of items) {
    if (!item) continue;
    if (item === '-') {
      if (nodes.length && nodes.at(-1).tagName !== 'HR') nodes.push(make('hr'));
      continue;
    }
    const [label, run, style] = item;
    const button = action(label, () => {
      const next = run();
      if (!next?.items) return closeMenu();
      const box = menu.getBoundingClientRect();
      draw(next.items, next.title);
      place({ x: box.left, y: box.top });
      menu.querySelector('button')?.focus();
    }, style || '');
    button.setAttribute('role', 'menuitem');
    nodes.push(button);
  }
  if (nodes.at(-1)?.tagName === 'HR') nodes.pop();
  menu.replaceChildren(...nodes);
}

/** Puts the menu at a point, or under an element, and keeps all of it inside the window. */
function place(at) {
  const box = at instanceof Element ? at.getBoundingClientRect() : null;
  const x = box ? box.left : at.x, y = box ? box.bottom + 6 : at.y;
  menu.style.left = Math.max(8, Math.min(x, innerWidth - menu.offsetWidth - 8)) + 'px';
  const fits = y + menu.offsetHeight + 8 <= innerHeight;
  menu.style.top = Math.max(8, fits ? y : box ? box.top - menu.offsetHeight - 6 : innerHeight - menu.offsetHeight - 8) + 'px';
}

/** Opens the menu at { x, y } or under an element. With focus, the first item takes the keyboard. */
export function openMenu(items, at, { focus = false, title = '' } = {}) {
  returnTo = document.activeElement;
  draw(items, title);
  if (!menu.children.length) return;
  menu.hidden = false;
  place(at);
  if (focus) menu.querySelector('button')?.focus();
}

export function closeMenu(refocus = false) {
  if (menu.hidden) return;
  menu.hidden = true;
  if ((refocus || menu.contains(document.activeElement)) && returnTo?.isConnected) returnTo.focus();
  returnTo = null;
}

export const menuIsOpen = () => !menu.hidden;

menu.setAttribute('role', 'menu');
// A step that redraws the menu takes the clicked button out of the page; nothing outside should take that for a click elsewhere.
menu.addEventListener('click', (e) => e.stopPropagation());
menu.addEventListener('keydown', (e) => {
  const buttons = [...menu.querySelectorAll('button')], i = buttons.indexOf(document.activeElement);
  const to = { ArrowDown: i + 1, ArrowUp: i < 0 ? -1 : i - 1, Home: 0, End: -1 }[e.key];
  if (to !== undefined) {
    e.preventDefault();
    e.stopPropagation();
    buttons.at(to % buttons.length)?.focus();
  } else if (e.key === 'Tab') closeMenu(true);
  else if (e.key === 'Escape') {
    e.stopPropagation();
    closeMenu(true);
  } else if (e.key !== 'Enter' && e.key !== ' ') return;
  else e.stopPropagation();   // the keys that work a button must not also pause a download
});
