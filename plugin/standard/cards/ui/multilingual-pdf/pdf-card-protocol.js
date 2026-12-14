import { cardMediaPath } from '../../../core/card-media.js';
import { normalizeAttachmentReferences } from '../../../../plugins/card/components.js';

// A user gesture belongs to one newly imported attachment, never to stored card markup.
let comparison;
export function requestComparison(group, ref) {
  comparison = {group,ref,until:performance.now()+30000};
}

export function takeComparison(group, ref) {
  if (!comparison || comparison.group!==group || comparison.ref!==ref) return false;
  const valid=performance.now()<comparison.until;
  comparison=undefined;
  return valid;
}

export const versions = group => [...group.querySelectorAll(':scope > p[data-pdf-version] > a[data-asset]')]
  .filter(link => cardMediaPath(link.dataset.asset, 'pdf'));

export function existingPdfAttachments(doc) {
  normalizeAttachmentReferences(doc);
  const items = new Map();
  for (const node of doc.querySelectorAll('img[data-asset$=".pdf"],section[data-pdf-group] > p[data-pdf-version] > a[data-asset]')) {
    const reference = node.dataset.asset?.slice(2);
    if (node.closest('card-private,[data-card-privacy]') || items.has(reference) || !cardMediaPath('a_' + reference, 'pdf')) continue;
    const group = node.closest('section[data-pdf-group]');
    const title = group?.querySelector(':scope > h3')?.textContent.trim();
    const version = node.textContent.trim();
    items.set(reference, node.alt || [title, version].filter(Boolean).join(' · ') || 'PDF');
  }
  return [...items].map(([reference, label]) => ({reference, label}));
}

function sourceLink(doc, reference, label, page) {
  const link = doc.createElement('a');
  link.href = '#';
  link.dataset.asset = reference.startsWith('a_') ? reference : 'a_' + reference;
  link.textContent = label;
  if (page) link.dataset.page = String(page);
  return link;
}

export function appendPdfVersion(copy, reference, label, title) {
  if (title && !versions(copy).length && !copy.querySelector(':scope > h3')) {
    const heading = copy.ownerDocument.createElement('h3');
    heading.textContent = title;
    copy.prepend(heading);
  }
  const line = copy.ownerDocument.createElement('p');
  line.dataset.pdfVersion = '';
  line.append(sourceLink(copy.ownerDocument, reference, label));
  copy.append(line);
}

export function appendPageNote(copy, reference, page, label, excerpt) {
  const doc = copy.ownerDocument;
  const note = doc.createElement('blockquote');
  note.dataset.pdfNote = crypto.randomUUID();
  note.append(sourceLink(doc, reference, label, page));
  if (excerpt) {
    const quote = doc.createElement('q');
    quote.textContent = excerpt;
    note.append(doc.createElement('br'), quote);
  }
  note.append(doc.createElement('p'));
  copy.append(note);
}

export function pageNotes(group, reference, page) {
  return [...group.querySelectorAll(':scope > blockquote[data-pdf-note]')].filter(note => {
    const anchor = note.querySelector('a[data-asset]');
    return anchor?.dataset.asset?.slice(2) === reference && (page === undefined || Number(anchor.dataset.page) === page);
  });
}

export function findPageNote(group, id) {
  return [...group.querySelectorAll(':scope > blockquote[data-pdf-note]')].find(note => note.dataset.pdfNote === id);
}
