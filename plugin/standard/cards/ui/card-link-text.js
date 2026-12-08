const labelPunctuation = /[\\[\]*_~\x60<>&!]/g;
const escapedPunctuation = /\\([!-/:-@\[-`{-~])/g;

export function cardLinkMarkdown(label, id) {
  const target = encodeURIComponent(id).replace(/[!'()*]/g, char =>
    '%' + char.charCodeAt(0).toString(16).toUpperCase());
  return '[' + label.replace(labelPunctuation, '\\$&') + '](#card=' + target + ')';
}

// User-authored text stays literal. Only an inline link to a local card becomes a DOM anchor.

function decodedCardId(href) {
  try {
    return decodeURIComponent(href.slice('#card='.length));
  } catch {
    return href.slice('#card='.length);
  }
}

function cardTitle(titleFor, id) {
  try {
    return titleFor(id) || '';
  } catch {
    return '';
  }
}

/** Turns every known local card reference in [root] into the same anchor. */
export function formatCardLinks(root, titleFor = () => '') {
  if (!root) return;
  const doc = root.ownerDocument;
  for (const anchor of root.querySelectorAll('a[href^="#card="]')) {
    const href = anchor.getAttribute('href') || '';
    const label = anchor.textContent.trim();
    if (!label || label === href || /^\[?#card=/.test(label)) {
      const title = cardTitle(titleFor, decodedCardId(href));
      if (!title) {
        anchor.replaceWith(doc.createTextNode(anchor.textContent));
        continue;
      }
      anchor.textContent = title;
    }
    anchor.classList.add('card-link');
    anchor.dataset.cardId = decodedCardId(href);
  }

  const textNodes = [];
  const walker = doc.createTreeWalker(root, NodeFilter.SHOW_TEXT);
  while (walker.nextNode()) {
    const node = walker.currentNode;
    if (!node.nodeValue.includes('#card=') ||
        node.parentElement?.closest('a,code,pre,script,style,textarea,input')) continue;
    if (/\[#card=[^\]\s]+\]/.test(node.nodeValue)) textNodes.push(node);
  }
  for (const node of textNodes) {
    const text = node.nodeValue;
    const fragment = doc.createDocumentFragment();
    let start = 0;
    for (const match of text.matchAll(/\[#card=([^\]\s]+)\]/g)) {
      if (match.index > start) fragment.append(text.slice(start, match.index));
      let rawId = match[1];
      try { rawId = decodeURIComponent(match[1]); } catch { }
      const title = cardTitle(titleFor, rawId);
      if (!title) {
        fragment.append(match[0]);
        start = match.index + match[0].length;
        continue;
      }
      const anchor = doc.createElement('a');
      anchor.className = 'card-link';
      anchor.dataset.cardId = rawId;
      anchor.setAttribute('href', '#card=' + match[1]);
      anchor.textContent = title;
      fragment.append(anchor);
      start = match.index + match[0].length;
    }
    if (start < text.length) fragment.append(text.slice(start));
    node.parentNode?.replaceChild(fragment, node);
  }
}

export function appendCardLinkText(element, text, formatText = value => value) {
  const tokens = /\\[^\r\n]|\x60+|!?\[((?:\\[^\r\n]|[^\[\]\\\r\n])+)\]\((#card=[^()\s<>"\\]+)\)/g;
  const lastBackticks = new Map();
  for (const run of text.matchAll(/\x60+/g)) lastBackticks.set(run[0].length, run.index);
  let start = 0;
  let codeTicks = 0;
  for (const match of text.matchAll(tokens)) {
    if (match[0][0] === '`') {
      if (!codeTicks && match.index < lastBackticks.get(match[0].length)) codeTicks = match[0].length;
      else if (codeTicks === match[0].length) codeTicks = 0;
      continue;
    }
    const [, label, href] = match;
    if (codeTicks || !href || match[0][0] === '!') continue;
    let id;
    try {
      id = decodeURIComponent(href.slice('#card='.length));
      if (!id.trim() || id.length > 256 || /[\x00-\x1f\x7f-\x9f]/.test(id)) continue;
    } catch {
      continue;
    }
    if (start < match.index) element.append(formatText(text.slice(start, match.index)));
    const link = element.ownerDocument.createElement('a');
    link.setAttribute('href', href);
    link.dataset.cardId = id;
    link.textContent = formatText(label.replace(escapedPunctuation, '$1'));
    element.append(link);
    start = match.index + match[0].length;
  }
  if (start < text.length) element.append(formatText(text.slice(start)));
}
