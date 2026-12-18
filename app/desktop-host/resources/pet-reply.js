import {mountHtml} from './js/components/html/index.js';
import {htmlFields} from './js/features/cards/html-fields.js';
import {renderReplyCardLinks, styleCardLink} from './js/features/cards/card-link-text.js';

const channel = /** @type {WebViewHost} */ (window.chrome?.webview);
const root = document.documentElement;
const target = /** @type {HTMLElement} */ (document.querySelector('main'));
const catalog = globalThis.ReductionSkinCatalog;
const skins = new Map((catalog?.skins || []).map(skin => [skin.id, skin]));
let activeSkin = catalog?.fallback;
let current = 0;
let conversion;
let sizing;
let renderedDocument;
const reader = /** @type {HTMLElement} */ (document.getElementById('reader'));
const content = /** @type {HTMLElement} */ (document.getElementById('readerContent'));
const back = /** @type {HTMLElement} */ (document.getElementById('readerBack'));
const title = /** @type {HTMLElement} */ (document.getElementById('readerTitle'));
let reading;
function returnToReply() {
  const old = reading;
  reading = undefined;
  old?.request.abort();
  old?.observer?.disconnect();
  reader.hidden = true;
  target.inert = false;
  content.replaceChildren();
  root.dataset.reader = 'reply';
  if (old?.version === current) {
    old.link.focus({preventScroll:true});
    old.measure();
  }
}
back.onclick = returnToReply;
/** @type {HTMLElement} */ (document.getElementById('readerOpen')).onclick = event => {
  if (event.isTrusted && reading) channel.postMessage('card:' + current + ':' + reading.id);
};
function escapeReader(event) {
  if (event.key !== 'Escape' || !reading) return;
  event.preventDefault();
  returnToReply();
}
document.addEventListener('keydown', escapeReader);

async function openPreview(id, link, measure, keyboard) {
  if (reading || !id) return;
  const version = current;
  const request = new AbortController();
  const entry = {version, id, request, link, measure, observer: /** @type {ResizeObserver | undefined} */ (undefined)};
  reading = entry;
  root.dataset.reader = 'loading';
  channel.postMessage('reading:' + version + ':card');
  const fail = () => {
    if (reading !== entry) return;
    returnToReply();
    channel.postMessage('card:' + version + ':' + id);
  };
  const timeout = setTimeout(fail, 5000);
  request.signal.addEventListener('abort',()=>clearTimeout(timeout),{once:true});
  try {
    const response = await fetch('/bridge/cardEditorSnapshot', {
      method: 'POST',
      headers: {'Content-Type': 'application/json', 'X-Reduction': '1'},
      body: JSON.stringify([id]),
      signal: request.signal
    });
    if (!response.ok) throw Error('Card unavailable');
    const snapshot = JSON.parse((await response.json()).result);
    if (reading !== entry) return;
    if (snapshot?.cardId !== id || typeof snapshot.content !== 'string' || !snapshot.content) return fail();
    title.textContent = snapshot.path?.split('/').pop() || link.textContent;
    reader.hidden = false;
    target.inert = true;
    mountHtml(content, snapshot.content, doc => {
      if (reading !== entry) return;
      clearTimeout(timeout);
      doc.body.style.padding = '0 10px 6px';
      doc.body.style.display = 'flow-root';
      doc.addEventListener('keydown', escapeReader);
      bindLinks(doc, version, () => reading === entry, null);
      root.dataset.reader = 'card';
      const focusOptions = {preventScroll: true, focusVisible: keyboard};
      back.focus(focusOptions);
      const resize = () => {
        if (reading !== entry) return;
        const header = title.parentElement?.offsetHeight ?? 0;
        const height = Math.ceil(doc.body.getBoundingClientRect().height + header);
        if (height > 0) channel.postMessage('height:' + version + ':' + height);
      };
      entry.observer = new ResizeObserver(resize);
      entry.observer.observe(doc.body);
      resize();
    }, snapshot.path, {readCopy:null});
  } catch { fail(); }
}

function bindLinks(doc, version, active, measure) {
  doc.addEventListener('click', event => {
    const link = event.target.closest('a');
    if (!link) return;
    event.preventDefault();
    if (!event.isTrusted || version !== current || !active()) return;
    const href = link.getAttribute('href') || '';
    if (href.startsWith('#card=')) {
      let id;
      try { id = decodeURIComponent(href.slice(6)); } catch { return; }
      if (measure) openPreview(id, link, measure, event.detail === 0);
      else channel.postMessage('card:' + version + ':' + id);
    } else if (/^https?:\/\//i.test(href)) {
      channel.postMessage('external:' + version + ':' + href);
    }
  });
}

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
  const dismiss = data.type === 'dismiss';
  if (version <= current || (!dismiss && typeof words !== 'string')) return;
  current = version;
  conversion?.abort();
  returnToReply();
  sizing?.disconnect();
  renderedDocument = undefined;
  target.replaceChildren();
  if (dismiss) {
    root.dataset.reader = 'closed';
    state('idle');
    return;
  }
  conversion = new AbortController();
  state('loading');
  try {
    if (!applySkin(typeof data.skin === 'string' ? data.skin : activeSkin)) throw Error('Installed skin catalogue is unavailable');
    const response = await fetch('/bridge/importCard', {
      method: 'POST', headers: {'Content-Type': 'application/json', 'X-Reduction': '1'},
      body: JSON.stringify([words]), signal: conversion.signal
    });
    if (!response.ok) throw Error('Reply conversion failed');
    const {result} = await response.json();
    if (version !== current) return;
    if (typeof result !== 'string') throw Error('Reply conversion returned no document');
    const editor = htmlFields(result, value => {
      if (version !== current) return;
      const body = new DOMParser().parseFromString(value, 'text/html').body;
      body.querySelectorAll('.reply-card-links').forEach(row => row.remove());
      const text = body.innerText;
      channel.postMessage('edited:' + version + ':' + btoa(unescape(encodeURIComponent(text))));
    }, () => {}, null);
    mountHtml(target, editor.html, doc => {
      if (version !== current) return;
      try {
        renderedDocument = doc;
        doc.body.style.padding = '3px 6px';
        doc.addEventListener('keydown', escapeReader);
        doc.querySelectorAll('a[href^="#card="]').forEach(link =>{
          link.style.display = 'inline-block';
          link.style.maxWidth = '100%';
          link.style.verticalAlign = 'top';
          styleCardLink(link);
        });
        doc.body.style.display = 'flow-root';
        linkifyReplyText(doc);
        doc.querySelectorAll('[data-card-copy]').forEach(button => button.remove());
        renderReplyCardLinks(doc.body, data.cards, data.undos, async undo => {
          try {
            const response = await fetch('/bridge/undoCard', {method: 'POST',
              headers: {'Content-Type': 'application/json', 'X-Reduction': '1'},
              body: JSON.stringify([JSON.stringify(undo.batchId ? {batchId: undo.batchId}
                : {cardId: undo.cardId, beforeRevision: undo.beforeRevision, operationId: crypto.randomUUID()})])});
            if (!response.ok) return {status: 'unavailable'};
            const {result} = await response.json();
            return JSON.parse(result);
          } catch { return {status: 'unavailable'}; }
        });
        editor.bind(doc);
        const measure = () => {
          if (reader.hidden && version === current && renderedDocument === doc && root.dataset.replyState === 'shown') {
            const height = Math.ceil(doc.body.getBoundingClientRect().height);
            if (Number.isFinite(height) && height > 0) channel.postMessage('height:' + version + ':' + height);
          }
        };
        bindLinks(doc, version, () => renderedDocument === doc && reader.hidden, data.previewCards ? measure : null);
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
