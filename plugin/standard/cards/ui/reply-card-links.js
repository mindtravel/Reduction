/** The one renderer for the card links listed under a reply in chat and the pet bubble. */
export function renderReplyCardLinks(container, cards) {
  if (!container) return null;
  container.querySelectorAll(':scope > .reply-card-links').forEach(row => row.remove());
  if (!Array.isArray(cards) || !cards.length) return null;
  const document = container.ownerDocument;
  const row = document.createElement('div');
  row.className = 'reply-card-links';
  row.contentEditable = 'false';
  row.dataset.replyCardLinks = '';
  row.style.cssText = 'display:flex;flex-wrap:wrap;gap:4px 12px;margin-top:8px;font-size:0.9em;line-height:1.5;';
  const seen = new Set();
  for (const card of cards) {
    if (!card || typeof card.href !== 'string' || !card.href.startsWith('#card=')) continue;
    if (seen.has(card.href)) continue;
    seen.add(card.href);
    const link = document.createElement('a');
    link.setAttribute('href', card.href);
    link.className = 'card-link';
    try { link.dataset.cardId = decodeURIComponent(card.href.slice('#card='.length)); }
    catch { link.dataset.cardId = card.href.slice('#card='.length); }
    link.textContent = typeof card.title === 'string' && card.title.trim() ? card.title : link.dataset.cardId;
    link.style.color = 'inherit';
    link.style.textDecoration = 'underline';
    link.style.textUnderlineOffset = '0.22em';
    link.style.textDecorationColor = 'color-mix(in srgb,currentColor 38%,transparent)';
    row.append(link);
  }
  if (!row.children.length) return null;
  container.append(row);
  return row;
}
