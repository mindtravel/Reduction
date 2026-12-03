import { drawChart } from './chart-table.js';
import { layoutTextTables } from './text-tables.js';
import { prepareStaticMedia, isEmbeddedPoster } from './static-media.js';
import {attachmentId as resourceId, attachmentIdExpression} from './resource-address.js';

const SOURCE = 'pre[data-card-source]';

export function attachmentId(address) {
  // Component ownership still accepts authored media: IDs only, never a host URL.
  const reference = /^media:(.*)$/.exec(address);
  return reference && attachmentIdExpression.test(reference[1]) ? resourceId(address) : undefined;
}

/** Attachment assets encode the existing PersonalStore ID after the opaque `a_` prefix. */
export function assetStoreId(assetId) {
  return /^a_[A-Za-z0-9._-]{1,200}$/.test(assetId ?? '') ? assetId.slice(2) : undefined;
}

const resourceElements = 'img,audio,video,source,a';
const inertElements = 'template,script,style,title,textarea,noscript,iframe,noembed,noframes,plaintext,xmp,select';

function resourceAddress(node) {
  if (node.closest(inertElements)) return null;
  return node.getAttribute('data-asset') || node.getAttribute('data-attachment') ||
    node.getAttribute(node.localName === 'a' ? 'href' : 'src');
}

function normalizeResource(node) {
  if (!node.matches?.(resourceElements)) return;
  if (node.hasAttribute('data-asset')) return;
  const attr = node.localName === 'a' ? 'href' : 'src';
  const raw = node.getAttribute(attr);
  const reference = resourceAddress(node);
  if (!attachmentId(reference)) return;
  node.dataset.attachment = reference;
  if (attachmentId(raw)) node.removeAttribute(attr);
}

/** Preserve authored CARD addresses across sanitization without resolving them against the page URL. */
export function normalizeAttachmentReferences(root) {
  for (const node of root.querySelectorAll(resourceElements)) normalizeResource(node);
}

export function attachmentReferences(source) {
  if (!source?.includes('media:') && !source?.includes('data-asset') && !source?.includes('&')) return [];
  const doc = new DOMParser().parseFromString(source, 'text/html');
  const ids = new Set();
  for (const node of doc.querySelectorAll(resourceElements)) {
    const asset = node.getAttribute('data-asset');
    if (asset) {
      const storeId = assetStoreId(asset);
      if (storeId) ids.add(storeId);
      continue;
    }
    const id = attachmentId(resourceAddress(node));
    if (id) ids.add(id);
  }
  return [...ids];
}

function keepEmbeddedPoster(node, attr) {
  if (node.localName === 'video' && attr.attrName === 'poster' && isEmbeddedPoster(attr.attrValue)) attr.forceKeepAttr = true;
}

export function sanitizeCard(html, wholeDocument, purifier) {
  // DOMPurify normally drops data URLs on poster. Only allow the same embedded raster form used by static output.
  const keepPoster = /poster\s*=/i.test(html) && purifier.addHook && purifier.removeHook;
  const media = (html.includes('media:') || html.includes('data-asset') || html.includes('&')) &&
    purifier.addHook && purifier.removeHook;
  if (media) purifier.addHook('beforeSanitizeAttributes', normalizeResource);
  if (keepPoster) purifier.addHook('uponSanitizeAttribute', keepEmbeddedPoster);
  let fragment;
  try {
    fragment = purifier.sanitize(html, {
      ADD_TAGS: ['card-private', 'card-date'],
      FORBID_ATTR: ['data-card-live-theme', 'data-card-color-scheme', 'data-card-skin-style'],
      WHOLE_DOCUMENT: wholeDocument,
      RETURN_DOM: true,
      USE_PROFILES: { html: true, svg: true },
      FORBID_TAGS: ['meta', 'base', 'link', 'iframe', 'form', 'foreignObject', 'style']
    });
  } finally {
    if (keepPoster) purifier.removeHook('uponSanitizeAttribute', keepEmbeddedPoster);
    if (media) purifier.removeHook('beforeSanitizeAttributes', normalizeResource);
  }
  for (const el of [fragment, ...fragment.querySelectorAll('[style],[bgcolor],[background],[color],[text],[link],[vlink],[alink],[face]')]) {
    // Keep explicit column and image sizes while the host owns the document theme.
    const logo = el.tagName === 'IMG' && el.style?.filter === 'invert(1)';
    const width = el.matches('img,table,colgroup,col,th,td') ? el.style?.width : '';
    for (const attr of ['style','bgcolor','background','color','text','link','vlink','alink','face']) el.removeAttribute(attr);
    if (width && /^\d+(?:\.\d+)?(?:%|px|em|rem)$/.test(width)) el.style.width = width;
    if (logo) el.classList.add('card-monochrome-logo');
  }
  return fragment;
}

/** Wraps the read-only source block in a header that names the file and offers one copy. */
function mountSource(root, sourceAction) {
  const doc = root.ownerDocument || root;
  const scope = root.matches?.(SOURCE) ? [root] : [...root.querySelectorAll(SOURCE)];
  for (const pre of scope) {
    if (pre.previousElementSibling?.classList.contains('card-source-head')) continue;
    pre.classList.add('card-source-code');
    pre.setAttribute('contenteditable', 'false');
    pre.setAttribute('spellcheck', 'false');
    pre.setAttribute('tabindex', '0');
    const head = doc.createElement('div');
    head.className = 'card-source-head';
    head.setAttribute('contenteditable', 'false');
    const name = doc.createElement('span');
    name.className = 'card-source-path';
    const path = pre.getAttribute('data-card-source') || '源码';
    const language = pre.getAttribute('data-language') || '';
    name.textContent = language ? path + ' · ' + language : path;
    head.append(name);
    if (sourceAction) head.append(sourceAction(pre, path));
    pre.before(head);
  }
}

export function renderCardContents(root, options = {}) {
  for (const link of root.querySelectorAll('a[data-path]')) {
    link.href = '#';
    link.title = link.dataset.path;
    if (!link.textContent.trim()) link.textContent = link.dataset.path;
  }
  for (const node of root.querySelectorAll('img[data-attachment],audio[data-attachment],video[data-attachment],source[data-attachment],a[data-attachment]')) {
    if (node.hasAttribute('data-asset')) continue;
    const id = attachmentId(node.dataset.attachment);
    if (!id) continue;
    const url = options.resolveAttachment?.(id);
    if (!url) continue;
    if (node.localName === 'a') {
      node.href = url;
      if (!node.closest('[data-pdf-group]') && !node.download) {
        const source = node.closest('figcaption')?.parentElement.querySelector(':scope > pre[data-card-source]');
        node.download = source?.dataset.cardSource.split(/[\\/]/).pop() || node.textContent.trim();
      }
    } else node.src = url;
  }
  for (const node of root.querySelectorAll('img[data-asset],audio[data-asset],video[data-asset],source[data-asset],a[data-asset]')) {
    const id = node.dataset.asset;
    const asset = options.assets?.[id];
    let url;
    if (asset) {
      if (asset.state === 'missing') {
        node.dataset.assetState = 'missing';
        node.title = '资产缺失';
        continue;
      }
      url = asset.kind === 'workspace-ref'
        ? (asset.link ?? options.resolveWorkspace?.(asset))
        : options.resolveAttachment?.(asset.storeId);
    } else {
      const storeId = assetStoreId(id);
      if (storeId) url = options.resolveAttachment?.(storeId);
    }
    if (!url) {
      // No workspace implementation means availability is unknown, never a fabricated path.
      node.dataset.assetState = 'unknown';
      node.title = '在当前电脑的工作区';
      continue;
    }
    node.removeAttribute('data-asset-state');
    if (node.localName === 'a') {
      node.href = url;
      if (!node.closest('[data-pdf-group]') && !node.download) {
        const source = node.closest('figcaption')?.parentElement.querySelector(':scope > pre[data-card-source]');
        node.download = source?.dataset.cardSource.split(/[\\/]/).pop() || node.textContent.trim();
      }
    } else node.src = url;
  }
  mountSource(root, options.sourceAction);
  if (root.body) options.decorateBlocks?.(root);
  root.querySelectorAll('table[data-chart]').forEach(drawChart);
  layoutTextTables(root, options.scrollTables ?? true);
  if (options.staticMedia) prepareStaticMedia(root);
}
