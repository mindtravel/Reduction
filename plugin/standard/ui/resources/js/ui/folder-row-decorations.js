/**
 * The card directory draws the cards and their folders. A plugin outside CARD may offer extra
 * first-level folders and decorate one of its rows with controls of its own through this one
 * small interface. Nothing here knows which plugin registers, so with nothing registered the
 * directory looks exactly as it did before.
 *
 * A registration is an object with optional methods:
 *   folderNames(): string[]      first-level folders to draw even when they hold no cards.
 *   decorate(name, row): boolean add controls to the row of a first-level folder; true when used.
 *
 * A plugin may also offer the action that adds a folder bound to a disk directory. The card
 * directory draws its own control for it; nothing here knows which plugin registered the action.
 */
const extensions = [];
const listeners = new Set();
let folderAdder = null;

export function registerFolderRowExtension(extension) {
  if (!extension || typeof extension !== 'object')
    throw TypeError('folder row extension must be an object');
  if (typeof extension.folderNames !== 'function' && typeof extension.decorate !== 'function')
    throw TypeError('folder row extension must name folders or decorate a row');
  if (!extensions.includes(extension)) extensions.push(extension);
  notifyFolderRowsChanged();
}

export function folderRowExtensions() {
  return extensions.slice();
}

/** First-level folder names an extension asks to show even when no card path reaches them. */
export function firstLevelFolderNames() {
  const names = [];
  for (const extension of extensions) {
    if (typeof extension.folderNames !== 'function') continue;
    for (const name of extension.folderNames() || []) {
      if (typeof name === 'string' && name && !name.includes('/') && !names.includes(name)) names.push(name);
    }
  }
  return names;
}

/** Let every extension decorate the row; true when at least one did. */
export function decorateFolderRow(name, row) {
  let decorated = false;
  for (const extension of extensions) {
    if (typeof extension.decorate === 'function' && extension.decorate(name, row)) decorated = true;
  }
  return decorated;
}

/** Register the action that adds a first-level folder bound to a disk directory. */
export function registerFolderAdder(adder) {
  if (typeof adder !== 'function') throw TypeError('folder adder must be a function');
  folderAdder = adder;
  notifyFolderRowsChanged();
}

/** The registered add-a-bound-folder action, or null when no plugin offers one. */
export function addBoundFolder() {
  return folderAdder;
}

/** Called when an extension's folders or their row data change, so the tree can be redrawn. */
export function onFolderRowsChanged(listener) {
  listeners.add(listener);
  return () => listeners.delete(listener);
}

export function notifyFolderRowsChanged() {
  for (const listener of [...listeners]) {
    try { listener(); } catch (_) { /* One listener cannot stop the others. */ }
  }
}
