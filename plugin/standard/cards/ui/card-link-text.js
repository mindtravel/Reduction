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

const bareCardReference = /(?<![\]\[])[ \t]*[（(]?[ \t]*(?<!\[)#card=[^\s()（）<>"'，。；;、\[\]]+[ \t]*[）)]?/g;

/** A card target is navigation, never text: the reader sees only the name, or nothing. */
export function stripBareCardReferences(text) {
  const kept = [];
  const masked = String(text ?? '').replace(/!?\[[^\]\r\n]*\]\([^)\r\n]*\)/g, match => {
    return '\u0001' + (kept.push(match) - 1) + '\u0002';
  });
  let value = masked.replace(bareCardReference, '');
  kept.forEach((link, index) => { value = value.replace('\u0001' + index + '\u0002', link); });
  return value;
}

/** Strip bare targets from text nodes; code and existing anchors keep their bytes. */
export function stripBareCardReferencesIn(root) {
  if (!root) return;
  const visit = node => {
    for (const child of Array.from(node.childNodes || [])) {
      if (child.nodeType === 3) {
        const next = stripBareCardReferences(child.nodeValue || '');
        if (next !== child.nodeValue) child.nodeValue = next;
      } else if (child.nodeType === 1 && !/^(PRE|CODE|A)$/.test(child.tagName)) visit(child);
    }
  };
  visit(root);
}

/** Marks canonical local-card links; literal text and malformed input stay untouched. */
export function formatCardLinks(root) {
  if (!root) return;
  stripBareCardReferencesIn(root);
  for (const anchor of root.querySelectorAll('a[href^="#card="]')) {
    const id = decodedCardId(anchor.getAttribute('href') || '');
    if (!id) continue;
    anchor.classList.add('card-link');
    anchor.dataset.cardId = id;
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
    if (start < match.index) element.append(formatText(stripBareCardReferences(text.slice(start, match.index))));
    const link = element.ownerDocument.createElement('a');
    link.setAttribute('href', href);
    link.dataset.cardId = id;
    link.textContent = formatText(label.replace(escapedPunctuation, '$1'));
    element.append(link);
    start = match.index + match[0].length;
  }
  if (start < text.length) element.append(formatText(stripBareCardReferences(text.slice(start))));
}
