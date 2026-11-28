import {mountHtml} from './js/components/html/index.js';

const channel = window.chrome.webview;
let current = 0;
let sizing;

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
    for (const match of source.matchAll(/https?:\/\/[^\s<>"'`，。！？；、]+/ig)) {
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

channel.addEventListener('message', async ({data}) => {
  const {version, words} = data;
  if (!Number.isSafeInteger(version) || version <= current || typeof words !== 'string') return;
  current = version;
  sizing?.disconnect();
  try {
    const response = await fetch('/bridge/importCard', {
      method: 'POST', headers: {'Content-Type': 'application/json', 'X-Reduction': '1'},
      body: JSON.stringify([words])
    });
    if (!response.ok) throw Error();
    const {result} = await response.json();
    if (version !== current) return;
    if (typeof result !== 'string') throw Error();
    mountHtml(document.querySelector('main'), result, doc => {
      if (version !== current) return;
      doc.body.style.padding = '0 3px';
      doc.body.style.display = 'flow-root';
      doc.documentElement.style.colorScheme = 'dark';
      linkifyReplyText(doc);
      doc.querySelectorAll('[data-card-copy]').forEach(button => button.remove());
      doc.addEventListener('click', event => {
        const link = event.target.closest('a');
        if (!link) return;
        event.preventDefault();
        const href = link.getAttribute('href') || '';
        if (version !== current || !event.isTrusted) return;
        if (href.startsWith('#card=')) {
          try { channel.postMessage('card:' + version + ':' + decodeURIComponent(href.slice(6))); } catch {}
        } else if (/^https?:\/\//i.test(href)) {
          channel.postMessage('external:' + version + ':' + href);
        }
      });
      const measure = () => {
        if (version === current) channel.postMessage('height:' + version + ':' + Math.ceil(doc.body.getBoundingClientRect().height));
      };
      sizing = new ResizeObserver(measure);
      sizing.observe(doc.body);
      measure();
    });
  } catch {
    if (version === current) channel.postMessage('fallback:' + version);
  }
});
channel.postMessage('ready');
