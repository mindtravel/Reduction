import {mountHtml} from './js/components/html/index.js';
import {htmlFields} from './js/features/cards/html-fields.js';

const channel = /** @type {WebViewHost} */ (window.chrome?.webview);
const root = document.documentElement;
const target = /** @type {HTMLElement} */ (document.querySelector('main'));
const catalog = globalThis.ReductionSkinCatalog;
const skins = new Map((catalog?.skins || []).map(skin => [skin.id, skin]));
let activeSkin = catalog?.fallback;
let current = 0;
let sizing;
let renderedDocument;

function state(value) {
  root.dataset.replyState = value;
  root.dataset.replyVersion = String(current);
  target.setAttribute('aria-busy', String(value === 'loading'));
}

function applySkin(selected) {
  const skin = skins.get(selected) || skins.get(catalog?.fallback);
  if (!skin || !['surface','ink','border'].every(key => /^#[0-9a-f]{6}$/i.test(skin.pet?.[key] || ''))) return false;
  // This is the installed package's existing pet palette, not another theme table.
  root.style.setProperty('--pet-reply-surface', skin.pet.surface);
  root.style.setProperty('--pet-reply-ink', skin.pet.ink);
  root.style.setProperty('--pet-reply-border', skin.pet.border);
  activeSkin = skin.id;
  // mountHtml's live theme binding preserves the existing iframe, selection and scroll.
  root.dataset.skin = skin.id;
  return true;
}

function fallback(version) {
  if (version !== current) return;
  sizing?.disconnect();
  state('fallback');
  channel.postMessage('fallback:' + version);
}

function linkifyReplyText(doc) {
  const walker = doc.createTreeWalker(doc.body, NodeFilter.SHOW_TEXT);
  const textNodes = [];
  while (walker.nextNode()) {
    const node = walker.currentNode;
    if (!node.parentElement.closest('a,pre,code,kbd,samp,textarea,button,style')) textNodes.push(node);
  }
  for (const node of textNodes) {
    const source = node.data;
    const replacement = doc.createDocumentFragment();
    let offset = 0;
    for (const match of source.matchAll(/https?:\/\/[^\s<>"'\x60，。！？；、]+/ig)) {
      let href = match[0].replace(/[.,;:!?]+$/, '');
      while (href.endsWith(')') && href.split(')').length > href.split('(').length) href = href.slice(0, -1);
      try { if (!new URL(href).hostname) continue; } catch { continue; }
      replacement.append(source.slice(offset, match.index));
      const link = doc.createElement('a');
      link.href = href; link.textContent = href; replacement.append(link);
      offset = match.index + href.length;
    }
    if (offset) { replacement.append(source.slice(offset)); node.replaceWith(replacement); }
  }
}

state('idle');
applySkin(activeSkin);
channel.addEventListener('message', async ({data}) => {
  if (!data || typeof data !== 'object' || Array.isArray(data)) return;
  const {version, words} = data;
  if (!Number.isSafeInteger(version) || version < 0) return;
  if (data.type === 'skin') {
    if (version === current && typeof data.skin === 'string') applySkin(data.skin);
    return;
  }
  if (version <= current || typeof words !== 'string') return;
  current = version;
  sizing?.disconnect();
  renderedDocument = undefined;
  state('loading');
  try {
    if (!applySkin(typeof data.skin === 'string' ? data.skin : activeSkin)) throw Error('Installed skin catalogue is unavailable');
    const response = await fetch('/bridge/importCard', {
      method: 'POST', headers: {'Content-Type': 'application/json', 'X-Reduction': '1'},
      body: JSON.stringify([words])
    });
    if (!response.ok) throw Error('Reply conversion failed');
    const {result} = await response.json();
    if (version !== current) return;
    if (typeof result !== 'string') throw Error('Reply conversion returned no document');
    const editor = htmlFields(result, value => {
      if (version !== current) return;
      const body = new DOMParser().parseFromString(value, 'text/html').body;
      const text = body.innerText;
      channel.postMessage('edited:' + version + ':' + btoa(unescape(encodeURIComponent(text))));
    }, () => {}, null);
    mountHtml(target, editor.html, doc => {
      if (version !== current) return;
      try {
        renderedDocument = doc;
        doc.body.style.padding = '0 3px';
        doc.body.style.display = 'flow-root';
        linkifyReplyText(doc);
        doc.querySelectorAll('[data-card-copy]').forEach(button => button.remove());
        editor.bind(doc);
        doc.addEventListener('click', event => {
          const link = event.target.closest('a');
          if (!link) return;
          event.preventDefault();
          const href = link.getAttribute('href') || '';
          if (version !== current || renderedDocument !== doc || !event.isTrusted) return;
          if (href.startsWith('#card=')) {
            try { channel.postMessage('card:' + version + ':' + decodeURIComponent(href.slice(6))); } catch {}
          } else if (/^https?:\/\//i.test(href)) {
            channel.postMessage('external:' + version + ':' + href);
          }
        });
        const measure = () => {
          if (version === current && renderedDocument === doc && root.dataset.replyState === 'shown') {
            const height = Math.ceil(doc.body.getBoundingClientRect().height);
            if (Number.isFinite(height) && height > 0) channel.postMessage('height:' + version + ':' + height);
          }
        };
        state('shown');
        sizing = new ResizeObserver(measure);
        sizing.observe(doc.body);
        doc.fonts?.ready.then(measure);
        measure();
      } catch {
        fallback(version);
      }
    });
  } catch {
    fallback(version);
  }
});
channel.postMessage('ready');
