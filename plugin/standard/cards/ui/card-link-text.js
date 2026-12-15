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
function undoLabel(undo) {
  switch (undo.status ?? 'available') {
    case 'undone': return '已撤销';
    case 'changed': return '卡片已改过，无法撤销';
    case 'missing': return '无法撤销';
    default: return '撤销';
  }
}

/** The one renderer for the card links and undo entries listed under a reply in chat and the pet bubble. */
export function renderReplyCardLinks(container, cards, undos = [], onUndo = null) {
  if (!container) return null;
  container.querySelectorAll(':scope > .reply-card-links').forEach(row => row.remove());
  const document = container.ownerDocument, row = document.createElement('div');
  row.className = 'reply-card-links'; row.contentEditable = 'false'; row.dataset.replyCardLinks = '';
  row.style.cssText = 'display:flex;flex-wrap:wrap;align-items:baseline;gap:4px 12px;margin-top:8px;font-size:0.9em;line-height:1.5;';
  const seen = new Set();
  for (const card of Array.isArray(cards) ? cards : []) {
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
  const seenUndo = new Set();
  for (const undo of Array.isArray(undos) ? undos : []) {
    if (!undo || typeof undo.href !== 'string' || !undo.href.startsWith('#card=') ||
        typeof undo.revision !== 'string' || !undo.revision) continue;
    const id = decodedCardId(undo.href);
    if (!validCardId(id)) continue;
    const key = undo.href + '\n' + undo.revision;
    if (seenUndo.has(key)) continue;
    seenUndo.add(key);
    const control = document.createElement('button');
    control.type = 'button'; control.className = 'reply-card-undo'; control.contentEditable = 'false';
    control.dataset.cardId = id; control.dataset.revision = undo.revision;
    const title = typeof undo.title === 'string' && undo.title.trim() ? undo.title : id;
    control.textContent = undoLabel(undo);
    control.title = '撤销对「' + title + '」的改动';
    control.setAttribute('aria-label', control.title);
    control.style.cssText = 'font:inherit;color:inherit;background:none;border:0;padding:0;cursor:pointer;text-decoration:underline;text-underline-offset:0.22em;text-decoration-color:color-mix(in srgb,currentColor 38%,transparent);';
    const status = undo.status ?? 'available';
    control.dataset.undoState = status;
    if (status !== 'available') {
      control.disabled = true;
      control.style.cursor = 'default';
    } else if (typeof onUndo === 'function') {
      control.onclick = async () => {
        control.disabled = true;
        let result;
        try { result = await onUndo({...undo, cardId: id}); } catch { result = {status: 'unavailable'}; }
        if (result?.status === 'saved') {
          control.textContent = '已撤销'; control.dataset.undoState = 'undone';
        } else if (result?.status === 'version_conflict' || result?.status === 'not_found') {
          control.textContent = '卡片已改过，无法撤销'; control.dataset.undoState = 'changed';
        } else {
          control.textContent = '撤销未完成，请重试'; control.dataset.undoState = 'available'; control.disabled = false;
        }
      };
    }
    row.append(control);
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
