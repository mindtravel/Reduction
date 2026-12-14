const escapedPunctuation = /\\([!-/:-@\[-`{-~])/g;

// A card target is navigation, not text. Canonical `[name](#card=id)` links keep their
// name; a bare `#card=id` token has no name and disappears. This runs on rendered text
// only: a person's literal `[#card=…]`, code and fenced code are never touched.
const bareTarget = /(?<![\][])[ \t]*[（(]?[ \t]*(?<!\[)(?<!\]\()#card=[^\s()（）<>"，。；;、\[\]]+[ \t]*[）)]?/g;

// User-authored text stays literal. Only an inline link to a local card becomes a DOM anchor.

function decodedCardId(href) {
  try {
    return decodeURIComponent(href.slice('#card='.length));
  } catch {
    return href.slice('#card='.length);
  }
}

function validCardId(id) {
  return Boolean(id.trim()) && id.length <= 256 && !/[\x00-\x1f\x7f-\x9f]/.test(id);
}

function joinsWords(left, right) {
  return Boolean(left && right && !/\s/.test(left) && !/\s/.test(right) &&
    !/[，。；：！？、,.!?;:)\]}）】》」』]/.test(right) &&
    !/[([{（【《「『]/.test(left));
}

/** Removes bare targets from plain text outside code spans. */
export function stripBareCardTargets(text) {
  return text.replace(bareTarget, '');
}

export function styleCardLink(link) {
  link.style.color = 'inherit'; link.style.textDecoration = 'underline';
  link.style.textUnderlineOffset = '0.22em'; link.style.textDecorationColor = 'color-mix(in srgb,currentColor 38%,transparent)';
}
/** The one renderer for the card links listed under a reply in chat and the pet bubble. */
export function renderReplyCardLinks(container, cards) {
  if (!container) return null;
  container.querySelectorAll(':scope > .reply-card-links').forEach(row => row.remove());
  if (!Array.isArray(cards) || !cards.length) return null;
  const document = container.ownerDocument, row = document.createElement('div');
  row.className = 'reply-card-links'; row.contentEditable = 'false'; row.dataset.replyCardLinks = '';
  row.style.cssText = 'display:flex;flex-wrap:wrap;gap:4px 12px;margin-top:8px;font-size:0.9em;line-height:1.5;';
  const seen = new Set();
  for (const card of cards) {
    if (!card || typeof card.href !== 'string' || !card.href.startsWith('#card=')) continue;
    if (seen.has(card.href)) continue;
    seen.add(card.href);
    const id = decodedCardId(card.href);
    if (!validCardId(id)) continue;
    const link = document.createElement('a');
    link.setAttribute('href', card.href); link.className = 'card-link'; link.dataset.cardId = id;
    link.textContent = typeof card.title === 'string' && card.title.trim() ? card.title : id;
    styleCardLink(link); row.append(link);
  }
  if (!row.children.length) return null;
  container.append(row); return row;
}

/** Marks canonical local-card links; literal text and malformed input stay untouched. */
export function formatCardLinks(root) {
  if (!root) return;
  for (const anchor of root.querySelectorAll('a[href^="#card="]')) {
    const id = decodedCardId(anchor.getAttribute('href') || '');
    if (!id) continue;
    anchor.classList.add('card-link');
    anchor.dataset.cardId = id;
  }
  const document = root.ownerDocument;
  if (!document?.createTreeWalker) return;
  const walker = document.createTreeWalker(root, NodeFilter.SHOW_TEXT);
  const nodes = [];
  while (walker.nextNode()) nodes.push(walker.currentNode);
  for (const node of nodes) {
    if (node.parentElement?.closest('code, pre, a, script, style')) continue;
    const stripped = stripBareCardTargets(node.data);
    if (stripped !== node.data) node.data = stripped;
  }
}

export function appendCardLinkText(element, text, formatText = value => value) {
  // Escape | code span | card link (optionally an image) | bare target.
  const tokens = /\\[^\r\n]|(`+)(?:(?!\1)[\s\S])*?\1|(!?)\[((?:\\[^\r\n]|[^\[\]\\\r\n])+)\]\((#card=[^()\s<>"\\]+)\)|(?<![\][])[ \t]*[（(]?[ \t]*(?<!\[)(?<!\]\()#card=[^\s()（）<>"，。；;、\[\]]+[ \t]*[）)]?/g;
  let start = 0;
  let buffer = '';
  const flush = () => {
    if (!buffer) return;
    element.append(formatText(buffer));
    buffer = '';
  };
  for (const match of text.matchAll(tokens)) {
    buffer += text.slice(start, match.index);
    start = match.index + match[0].length;
    const [, ticks, image, label, href] = match;
    if (ticks !== undefined || image === '!' || match[0][0] === '\\') {
      buffer += match[0];
      continue;
    }
    if (href === undefined) {
      // A bare target has no name and is dropped; keep the words apart when needed.
      const left = match.index > 0 ? text[match.index - 1] : '';
      const right = text[match.index + match[0].length] ?? '';
      if (joinsWords(left, right)) buffer += ' ';
      continue;
    }
    let id;
    try { id = decodeURIComponent(href.slice('#card='.length)); }
    catch { buffer += match[0]; continue; }
    if (!validCardId(id)) { buffer += match[0]; continue; }
    flush();
    const link = element.ownerDocument.createElement('a');
    link.setAttribute('href', href);
    link.dataset.cardId = id;
    link.textContent = formatText(label.replace(escapedPunctuation, '$1'));
    element.append(link);
  }
  buffer += text.slice(start);
  flush();
}
