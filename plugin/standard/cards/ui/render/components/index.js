import { mountCard, updateCardBlock } from '../../../plugins/card/renderer.js';
import { normalizeAttachmentReferences } from '../../../plugins/card/components.js';
import { bindCardTextSize } from '../../core/text-size.js';
import { cardMediaPath, cardMediaRoot } from '../../core/card-media.js';
import { copyableText, sourceCopyButton, mountBlockCopies } from './source.js';
import { createCopyTargets } from './copy-targets.js';
import { applyCardPresentation } from '../../features/cards/card-presentation.js';

const letterFont = new URL('../../../skins/letter-paper/letter-hand.woff2', import.meta.url).href;
const fieldStylesheet = new URL('../../../css/text-field.css', import.meta.url).href;
const markdownStylesheet = new URL('../../../css/markdown.css', import.meta.url).href;
const formulaStylesheet = new URL('../../../vendor/katex/katex.min.css', import.meta.url).href;
const formulaFonts = new URL('fonts/', formulaStylesheet).href;
const typographyRoles = {
  'font-family': ['--font-ui', '--font-body', '--font-heading', '--font-mono'],
  'font-size': ['--type-size-body', '--type-size-heading', '--type-size-note', '--type-size-code'],
  'line-height': ['--type-leading-prose', '--type-leading-control']
};
const letterRules = 'linear-gradient(to right, transparent 8px, #d3d7cc 8px 9px, transparent 9px), ' +
  'repeating-linear-gradient(to bottom, transparent 0 31px, #e9eae4 31px 32px)';
const cardColors = {
  '--card-paper': '--bg', '--card-panel': '--panel', '--card-wash': '--panel-2',
  '--card-ink': '--text', '--card-muted': '--muted', '--card-accent': '--accent',
  '--card-border': '--border'
};
const textureFunctions = new Set([
  'linear-gradient', 'radial-gradient', 'conic-gradient',
  'repeating-linear-gradient', 'repeating-radial-gradient', 'repeating-conic-gradient',
  'rgb', 'rgba', 'hsl', 'hsla', 'hwb', 'lab', 'lch', 'oklab', 'oklch',
  'color', 'color-mix', 'calc', 'min', 'max', 'clamp'
]);

function cardPaperImage(value) {
  // Only literal CSS gradients from the host skin can cross into the card.
  // Filter before validation so no document can introduce an image resource.
  if (!value || /[^a-z0-9#.,%+/()\s-]/i.test(value)) return '';
  return [...value.matchAll(/([\w-]+)\(/g)].every(([, name]) => textureFunctions.has(name.toLowerCase())) &&
    CSS.supports('background-image', value) ? value : '';
}

function setCardStyle(card, property, value) {
  if (value) card.style.setProperty(property, value);
  else card.style.removeProperty(property);
}

function bindSectionIndex(doc) {
  const frame = doc.defaultView.frameElement;
  if (!frame?.closest('#cardPage, #cardWorkspace')) return () => {};
  const hostDoc = frame.ownerDocument;
  const host = hostDoc.createElement('div');
  host.className = 'card-section-index';
  const shadow = host.attachShadow({mode:'open'});
  const style = hostDoc.createElement('style');
  style.textContent =
    ':host{position:absolute;inset:8px 14px auto auto;z-index:3;color:var(--text);font:14px/1.4 var(--font-ui)}' +
    '@media print{:host{display:none}}' +
    'details{max-width:min(17rem,72vw);background:var(--panel);border:1px solid var(--border);border-radius:6px}' +
    'summary{padding:7px 10px;cursor:pointer;white-space:nowrap}' +
    'nav{display:grid;gap:2px;max-height:40vh;overflow:auto;padding:0 4px 4px}' +
    'button{padding:7px 8px;border:0;background:transparent;color:inherit;text-align:start;font:inherit;cursor:pointer}' +
    'button:hover{background:var(--panel-2)}' +
    'button:focus-visible,summary:focus-visible{outline:2px solid var(--accent);outline-offset:-2px}';
  const details = hostDoc.createElement('details');
  const summary = hostDoc.createElement('summary');
  summary.textContent = '章节目录';
  const list = hostDoc.createElement('nav');
  list.setAttribute('aria-label', summary.textContent);
  details.append(summary, list);
  shadow.append(style, details);

  function jump(anchor) {
    for (let p = anchor.parentElement; p; p = p.parentElement) {
      if (p.tagName === 'DETAILS' && p.querySelector(':scope > summary') !== anchor) p.open = true;
    }
    const scroll = doc.scrollingElement;
    scroll?.scrollTo({top:scroll.scrollTop + anchor.getBoundingClientRect().top - 16, behavior:'instant'});
    details.open = false;
    summary.focus({preventScroll:true});
  }

  let previous = [];
  function refresh() {
    const entries = Array.from(doc.body.querySelectorAll('h2,h3,summary,caption'), node =>
      ({node, label:copyableText(node).trim()})).filter(entry => entry.label);
    if (entries.length < 2 || !frame.isConnected) {
      host.remove();
      return;
    }
    if (entries.length !== previous.length || entries.some((entry,i) =>
      entry.node !== previous[i].node || entry.label !== previous[i].label)) {
      list.replaceChildren(...entries.map(({node,label}) => {
        const button = hostDoc.createElement('button');
        button.type = 'button';
        button.textContent = label;
        button.onclick = () => jump(node);
        return button;
      }));
      previous = entries;
    }
    if (!host.isConnected) frame.after(host);
  }

  const observer = new MutationObserver(refresh);
  function activate(active) {
    observer.disconnect();
    if (active) {
      refresh();
      observer.observe(doc.body,{childList:true,subtree:true,characterData:true});
    } else host.remove();
  }
  doc.defaultView.addEventListener('pagehide', () => activate(false), {once:true});
  return activate;
}


function watchScrollTitle(doc) {
  const root = doc.documentElement;
  let heading;
  function refresh() {
    const first = doc.body.firstElementChild;
    const next = first?.localName === 'h1' ? first : null;
    if (heading !== next) {
      heading = next;
      observer.disconnect();
      observer.observe(doc.body, {childList: true});
      if (heading) observer.observe(heading, {subtree: true, childList: true, characterData: true});
    }
    const content = heading?.cloneNode(true);
    content?.querySelectorAll('[data-card-copy], [aria-hidden="true"]').forEach(node => node.remove());
    root.toggleAttribute('data-vertical-title', /^\p{Script=Han}{2,7}$/u.test(content?.textContent.trim() || ''));
  }
  const observer = new MutationObserver(refresh);
  refresh();
  return () => {
    observer.disconnect();
    root.removeAttribute('data-vertical-title');
  };
}

function bindCardTheme(doc) {
  const card = doc.documentElement;
  if (card.dataset.cardTemplate === 'wechat') return;
  const localRoot = document.documentElement;
  // The full-card presentation lives one iframe below the app. Standalone export
  // and native render documents have no app root and keep their fixed appearance.
  const appRoot = localRoot.dataset.skin ? localRoot : window.frameElement?.ownerDocument.documentElement;
  if (!appRoot?.dataset.skin) return;

  const host = appRoot.ownerDocument.defaultView;
  // Host-owned controls reuse the application's stylesheet, including controls mounted by PDF readers.
  const fields = doc.createElement('link');
  fields.rel = 'stylesheet';
  fields.href = fieldStylesheet;
  doc.head.append(fields);
  const packageStyles = host.ReductionCardSkinStyles ?? {};
  const skinStylesheet = doc.createElement('style');
  skinStylesheet.setAttribute('data-card-skin-style', '');
  doc.head.append(skinStylesheet);
  let showSectionIndex;
  let unwatchScrollTitle;

  const apply = () => {
    const skin = appRoot.dataset.skin;
    const scroll = doc.scrollingElement;
    const x = scroll?.scrollLeft ?? 0;
    const y = scroll?.scrollTop ?? 0;
    const style = host.getComputedStyle(appRoot);
    const read = key => style.getPropertyValue(key).trim();
    card.dataset.cardLiveTheme = skin;
    const scheme = style.colorScheme === 'light' ? 'light' : 'dark';
    card.dataset.cardColorScheme = scheme;
    setCardStyle(card, '--card-scheme', scheme);
    for (const token of host.ReductionFieldTokens) setCardStyle(card, token, read(token));
    for (const [attribute, token] of Object.entries(cardColors)) {
      const value = read(token);
      setCardStyle(card, attribute, CSS.supports('color', value) ? value : '');
    }
    for (const [property, roles] of Object.entries(typographyRoles)) {
      for (const role of roles) {
        const value = read(role);
        setCardStyle(card, role, CSS.supports(property, value) ? value : '');
      }
    }
    const texture = read('--card-paper-image') || (skin === 'letter-paper' ? letterRules : '');
    const size = read('--card-paper-size');
    setCardStyle(card, '--card-paper-image', cardPaperImage(texture));
    setCardStyle(card, '--card-paper-size', CSS.supports('background-size', size) ? size : '');
    // Package CSS is generated alongside the catalogue. Never read CSS from CARD source.
    const css = Object.hasOwn(packageStyles, skin) ? packageStyles[skin] : '';
    if (skinStylesheet.textContent !== css) skinStylesheet.textContent = css;
    if (skin === 'study-rivers') {
      unwatchScrollTitle ??= watchScrollTitle(doc);
    } else if (unwatchScrollTitle) {
      unwatchScrollTitle();
      unwatchScrollTitle = undefined;
    }
    if (skin === 'study-section') {
      showSectionIndex ??= bindSectionIndex(doc);
      showSectionIndex(true);
    } else showSectionIndex?.(false);
    if (scroll) {
      scroll.scrollLeft = x;
      scroll.scrollTop = y;
    }
  };

  doc.defaultView.addEventListener('pagehide', () => unwatchScrollTitle?.(), {once:true});
  apply();
  const observer = new MutationObserver(apply);
  observer.observe(appRoot, {attributes: true, attributeFilter: ['data-skin']});
  doc.defaultView.addEventListener('pagehide', () => observer.disconnect(), {once: true});
}

export const updateHtmlBlock = updateCardBlock;

export function mountHtml(target, html, ready, cardName = '', {scrollTables = true, readCopy = () => ({card:cardName, source:html}), markdown = false} = {}) {
  const sheets = markdown ? [markdownStylesheet, formulaStylesheet] : [];
  const copyTargets = readCopy ? createCopyTargets(html, markdown ? 'markdown' : 'html') : null;
  return mountCard(target, markdown ? html : copyTargets?.annotateHtml() ?? html, {
    DOMPurify: window.DOMPurify, scrollTables, ready,
    resolveAttachment: id => location.origin + cardMediaPath('media:' + id),
    mediaSources: [location.origin + cardMediaRoot], stylesheets: sheets, styleSources: [fieldStylesheet],
    fontSources: markdown ? [letterFont, formulaFonts] : [letterFont],
    extraCss: '@font-face {font-family:"Reduction Letter Hand";src:url("' + letterFont + '") format("woff2");font-style:normal;font-weight:400;font-display:swap;}',
    renderMarkdown: markdown ? text => window.ReductionMarkdown.render(text, {prepare:normalizeAttachmentReferences, copyTargets}) : undefined,
    sourceAction: readCopy ? (pre, path) => sourceCopyButton(pre, path, readCopy) : undefined,
    decorateBlocks: readCopy ? root => mountBlockCopies(root, readCopy) : undefined,
    prepare(doc, frame) {
      copyTargets?.bind(doc);
      bindCardTextSize(doc);
      if(target.closest('#cardPage')){
        const app=target.closest('.app');
        const width=()=>{doc.documentElement.dataset.readerWidth=app?.classList.contains('panes-cards')?'wide':'normal';};
        width();
        const observer=new MutationObserver(()=>{if(frame.isConnected)width();else observer.disconnect();});
        if(app)observer.observe(app,{attributes:true,attributeFilter:['class']});
        doc.defaultView.addEventListener('pagehide',()=>observer.disconnect(),{once:true});
      }
      applyCardPresentation(doc, cardName);
      bindCardTheme(doc);
    }
  });
}
