const key = 'reduction.desktopTextSize';
const cssName = '--desktop-text-size';
const desktop = () => document.documentElement.classList.contains('desktop-client');
const currentSize = () => parseInt(getComputedStyle(document.documentElement).getPropertyValue(cssName), 10) || 15;

export function resizeText(event) {
  if (!desktop() || !event.ctrlKey || event.altKey || event.metaKey || event.isComposing) return;
  const increase = ['+', '='].includes(event.key) || event.code === 'NumpadAdd';
  const decrease = event.key === '-' || event.code === 'NumpadSubtract';
  if (!increase && !decrease) return;
  event.preventDefault();
  const size = Math.max(10, Math.min(32, currentSize() + (increase ? 1 : -1)));
  localStorage.setItem(key, String(size));
  document.documentElement.style.setProperty(cssName, size + 'px');
  for (const frame of document.querySelectorAll('iframe.card-html-frame')) {
    /** @type {HTMLIFrameElement} */ (frame).contentDocument?.documentElement.style.setProperty(cssName, size + 'px');
  }
}

export function restoreTextSize() {
  const saved = Number(localStorage.getItem(key));
  if (desktop() && Number.isInteger(saved) && saved >= 10 && saved <= 32) {
    document.documentElement.style.setProperty(cssName, saved + 'px');
  }
}

export function bindCardTextSize(doc) {
  if (!desktop()) return;
  doc.documentElement.style.setProperty(cssName, currentSize() + 'px');
  doc.addEventListener('keydown', resizeText, true);
}
