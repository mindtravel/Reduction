/** @typedef {{kind: 'paper', project: string, id: string, sha256: string, title: string}} PaperReference */
/** @typedef {{kind: 'card', name: string} | {kind: 'source', folder: string, relative: string} | PaperReference} DocumentReference */

/** @param {string} href @returns {DocumentReference | null | undefined} */
export function referenceFromLink(href) {
  if (!href.startsWith('#card=')) return undefined;
  try {
    const name = decodeURIComponent(href.slice('#card='.length));
    return name ? { kind: 'card', name } : null;
  } catch (_) {
    return null;
  }
}
