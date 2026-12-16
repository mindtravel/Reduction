// Owns queued host card-change notifications, deferred reads and snapshot invalidation;
// never edits a card, decides card content, or renders the page.
import { state } from '../../core/state.js';
import * as ui from '../../ui/ui.js';
import { cardSnapshot, decodeCardChanges, fetchCardSnapshot, forgetCardSnapshot, markAllCardsStale } from './card-write.js';

export function createCardHostSync({
  load, exists, syncCardShortcuts, syncCardExportFormats, syncFloatingCard, syncMemoView,
  markListDirty, getCardWorkspace, workspaceDialog, pageMode, planCard,
  refreshWorkspace, refreshOpenCard, refreshListIfNeeded
}) {
  /** Refreshes the list and the card already being read. */
  let changeFrame = 0;
  const pendingChanges = new Map();
  const frameChanges = new Set();
  let syncScheduled = false;
  let syncing = false;
  document.addEventListener('visibilitychange', () => {
    if (document.visibilityState === 'visible') onChanged();
  });

  let hiddenCardsChanged = false;
  let allPending = false;

  function scheduleSync() {
    if (syncScheduled) return;
    syncScheduled = true;
    queueMicrotask(() => {
      syncScheduled = false;
      syncFromHost();
    });
  }

  function syncFromHost() {
    if (syncing || (!pendingChanges.size && !hiddenCardsChanged && !allPending)) return;
    syncing = true;
    try {
      do {
        const changes = new Map(pendingChanges);
        pendingChanges.clear();
        const hidden = hiddenCardsChanged;
        hiddenCardsChanged = false;
        const invalidate = allPending || hidden;
        allPending = false;
        load();
        const open = new Set();
        if (state.cardName && pageMode.state !== 'closed') open.add(state.cardName);
        if (workspaceDialog.open && getCardWorkspace()) {
          for (const viewName of getCardWorkspace().views.keys()) open.add(viewName);
        }
        const affected = new Set();
        if (invalidate) for (const name of open) affected.add(name);
        else for (const changedName of changes.keys()) {
          if (changedName && open.has(changedName)) affected.add(changedName);
        }
        for (const name of affected) {
          if (!name || name === planCard) continue;
          if (!exists(name)) { forgetCardSnapshot(name); continue; }
          const notified = invalidate ? undefined : changes.get(name);
          const current = cardSnapshot(name);
          if (notified !== undefined && current && !current.stale && current.revision === notified.revision) continue;
          const display = !(name === state.cardName && pageMode.state === 'edit');
          const fetched = fetchCardSnapshot(name, {display});
          if (fetched && !fetched.source && notified?.source) fetched.source = notified.source;
        }
        const workspacePlan = workspaceDialog.open && getCardWorkspace()?.views.has(planCard);
        if (changes.has(planCard) || (state.cardName === planCard && invalidate) || (workspacePlan && invalidate)) syncMemoView();
        if (hidden) {
          syncCardShortcuts();
          syncCardExportFormats();
          syncFloatingCard();
          syncMemoView();
        }
        for (const changedName of changes.keys()) frameChanges.add(changedName);
        if (invalidate) frameChanges.add('');
      } while (pendingChanges.size || hiddenCardsChanged || allPending);
    } finally {
      syncing = false;
    }
  }

  function onChanged(payload = '') {
    let decoded;
    try { decoded = decodeCardChanges(payload); }
    catch { decoded = {all: true, revisions: new Map()}; }
    if (decoded.all) {
      markAllCardsStale();
      allPending = true;
      frameChanges.add('');
    } else {
      for (const [id, change] of decoded.revisions) {
        const current = cardSnapshot(id);
        if (current && current.revision !== change.revision) current.stale = true;
        pendingChanges.set(id, change);
        frameChanges.add(id);
      }
    }
    markListDirty();
    // The host push owns the data: read it here, in the event, never inside the redraw frame.
    // While the card page cannot be seen, defer that read until it is shown.
    if (!(ui.cardPaneActive() || workspaceDialog.open || pageMode.state !== 'closed')) {
      hiddenCardsChanged = true;
      pendingChanges.clear();
      allPending = false;
      frameChanges.clear();
      return;
    }
    scheduleSync();
    if (changeFrame) return;
    changeFrame = requestAnimationFrame(() => {
      changeFrame = 0;
      const changed = new Set(frameChanges);
      frameChanges.clear();
      const currentChanged = changed.has('') || changed.has(state.cardName);
      if (workspaceDialog.open) refreshWorkspace(changed);
      if (pageMode.state === 'closed') {
        if (ui.cardPaneActive()) refreshListIfNeeded();
      } else if (currentChanged) refreshOpenCard();
    });
  }

  return {
    onChanged,
    syncFromHost,
    hiddenChanged: () => hiddenCardsChanged,
  };
}
