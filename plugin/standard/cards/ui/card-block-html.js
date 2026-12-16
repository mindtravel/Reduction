// DOM adapter for block tables parsed from card HTML strings. No live editor or frame state here.
export function cardBlockTable(html) {
  if (typeof html !== 'string' || !html.trim()) return {ok: false, reason: 'empty-document', blocks: []};
  const doc = new DOMParser().parseFromString(html, 'text/html');
  const blocks = [];
  for (const node of doc.body.childNodes) {
    if (node.nodeType === 1) blocks.push({tag: node.localName, html: node.outerHTML});
    else if (node.nodeType === 3 && node.nodeValue.trim()) return {ok: false, reason: 'bare-text', blocks: []};
  }
  return {ok: true, blocks, document: doc};
}

export function replaceCardBlockAt(html, index, nextHtml) {
  const parsed = new DOMParser().parseFromString(html, 'text/html');
  const child = [...parsed.body.children][index];
  if (nextHtml == null) {
    if (child) child.remove();
  } else {
    const nextDoc = new DOMParser().parseFromString('<!doctype html><html><body>' + nextHtml + '</body></html>', 'text/html');
    const next = nextDoc.body.firstElementChild;
    if (next) {
      const imported = parsed.importNode(next, true);
      if (child) child.replaceWith(imported);
      else parsed.body.append(imported);
    }
  }
  return '<!doctype html>\n' + parsed.documentElement.outerHTML;
}
