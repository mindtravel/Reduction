import { sanitizeCard, renderCardContents } from './components.js';
import { drawChart } from './chart-table.js';
import { cardStyles } from './styles.js';

const mounted = new WeakMap();

/** Redraw only the edited block. Keep its enclosing frame, media players and scroll position. */
export function updateCardBlock(block, html) {
  const options = mounted.get(block.ownerDocument);
  if (!options) throw Error('组件未挂载到 CARD 渲染器');
  block.innerHTML = sanitizeCard(html, false, options.DOMPurify).innerHTML;
  renderCardContents(block, options);
  const table = block.closest('table[data-chart]');
  if (table) drawChart(table);
}

function prepareHead(doc, options) {
  const sheets = options.stylesheets ?? [];
  const styleSources = [...(options.styleSources ?? []), ...sheets];
  const media = (options.mediaSources ?? []).join(' ');
  const fonts = (options.fontSources ?? []).join(' ') || "'none'";
  const meta = doc.createElement('meta');
  meta.httpEquiv = 'Content-Security-Policy';
  meta.content = "default-src 'none'; style-src 'unsafe-inline' " + styleSources.join(' ') +
    '; img-src data: blob: ' + media + '; media-src data: blob: ' + media + '; font-src ' + fonts +
    "; base-uri 'none'; form-action 'none'";
  const style = doc.createElement('style');
  style.textContent = cardStyles + (options.extraCss ?? '');
  const links = sheets.map(href => {
    const link = doc.createElement('link');
    link.rel = 'stylesheet';
    link.href = href;
    return link;
  });
  return [meta, style, ...links];
}

/** Mount a CARD document in a sandbox. The host supplies its attachment resolver and optional UI hooks. */
export function mountCard(target, source, options = {}) {
  const owner = target.ownerDocument;
  const purifier = options.DOMPurify ?? owner.defaultView.DOMPurify;
  if (!purifier?.sanitize) throw Error('CARD 渲染器需要 DOMPurify');
  const context = {...options, DOMPurify:purifier};
  const frame = owner.createElement('iframe');
  frame.title = options.renderMarkdown ? 'Markdown 阅读版' : 'HTML 卡片';
  frame.className = 'card-html-frame';
  frame.setAttribute('sandbox', 'allow-same-origin');
  const markdown = options.renderMarkdown?.(source);
  const shell = options.renderMarkdown
    ? owner.implementation.createHTMLDocument('').documentElement : sanitizeCard(source, true, purifier);
  // Publish the body and bind its interactions in the same turn. Loading the
  // original images in srcdoc would expose inert text until the last image loads.
  const body = shell.querySelector('body');
  if (options.renderMarkdown) body.className = 'markdown';
  else body.replaceWith(shell.ownerDocument.createElement('body'));
  shell.querySelector('head').prepend(...prepareHead(shell.ownerDocument, options));
  frame.onload = () => {
    const doc = frame.contentDocument;
    if (!doc || !frame.isConnected) return;
    frame.onload = null;
    if (options.renderMarkdown) doc.body.innerHTML = markdown;
    else doc.body.replaceWith(doc.importNode(body, true));
    mounted.set(doc, context);
    options.prepare?.(doc, frame);
    renderCardContents(doc, context);
    options.ready?.(doc);
  };
  frame.srcdoc = '<!doctype html>\n' + shell.outerHTML;
  target.replaceChildren(frame);
  return frame;
}
