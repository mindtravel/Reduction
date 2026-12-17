// DOM-only marks and per-block choices drawn over a mounted card. Nothing here is written
// into the authored card document or the library.

function timeLabel(at) {
  const date = new Date(at);
  const pad = value => String(value).padStart(2, '0');
  return pad(date.getHours()) + ':' + pad(date.getMinutes());
}

function labelsFor(entry) {
  const source = entry.sourceLabel || '在别处改过';
  return source + ' · ' + timeLabel(entry.at ?? Date.now());
}

export function createBlockNotice({doc, onDiff, onRevert, onResolve}) {
  let overlay = null;
  let menu = null;
  let tip = null;
  const marks = new Map();
  const conflicts = new Map();
  const positions = new Map();

  function ensureOverlay() {
    if (overlay?.isConnected) return overlay;
    overlay = doc.createElement('div');
    overlay.className = 'card-change-overlay';
    overlay.setAttribute('contenteditable', 'false');
    overlay.setAttribute('aria-live', 'polite');
    doc.body.append(overlay);
    return overlay;
  }
  function closeMenu() {
    menu?.remove();
    menu = null;
    tip?.remove();
    tip = null;
  }
  doc.addEventListener('pointerdown', event => {
    if (!menu) return;
    if (menu.contains(event.target)) return;
    closeMenu();
  }, true);
  doc.addEventListener('keydown', event => {
    if (event.key === 'Escape') closeMenu();
  });

  // The arrow's hit area; the stylesheet gives .card-change-mark the same height.
  const MARK_HEIGHT = 18;
  // Middle of the block's first line, so the arrow points at where the changed text starts.
  function firstLineMiddle(node, rect) {
    const style = doc.defaultView?.getComputedStyle(node);
    const line = parseFloat(style?.lineHeight) || (parseFloat(style?.fontSize) || 16) * 1.2;
    const inset = (parseFloat(style?.paddingTop) || 0) + (parseFloat(style?.borderTopWidth) || 0);
    return Math.min(inset + line / 2, Math.max(rect.height / 2, MARK_HEIGHT / 2));
  }
  // A change mark stands beside the card, not on it: its column is measured from the card's
  // own edge (the body box), so it never sits on the card's padding or inside a nested block.
  function place(element, target, anchor, gap = 0, beside = false) {
    const scrolling = doc.scrollingElement;
    const scrollX = scrolling?.scrollLeft ?? 0, scrollY = scrolling?.scrollTop ?? 0;
    const node = target ?? anchor;
    if (node?.isConnected) {
      const rect = node.getBoundingClientRect();
      const edge = beside ? doc.body.getBoundingClientRect().left : rect.left;
      // With no block left to point at, a mark points at the seam under its anchor.
      const top = !beside ? (target ? rect.top : rect.bottom - 8)
        : (target ? rect.top + firstLineMiddle(target, rect) : rect.bottom) - MARK_HEIGHT / 2;
      element.style.top = Math.max(0, top + scrollY + gap) + 'px';
      element.style.left = Math.max(2, edge + scrollX - 16) + 'px';
      if (target && !beside) element.style.height = Math.max(18, Math.min(rect.height, 4000)) + 'px';
    } else {
      element.style.top = scrollY + 12 + gap + 'px';
      element.style.left = '4px';
      if (target && !beside) element.style.height = '18px';
    }
  }
  function reposition() {
    for (const record of marks.values()) place(record.element, record.entry.target, record.entry.anchorPreview, 0, true);
    for (const record of conflicts.values()) place(record.element, record.entry.target, record.entry.anchorPreview);
  }
  doc.defaultView?.addEventListener('scroll', reposition, true);
  doc.defaultView?.addEventListener('resize', reposition);

  function openMenu(button, entry) {
    closeMenu();
    const host = ensureOverlay();
    const label = labelsFor(entry);
    const box = doc.createElement('div');
    box.className = 'card-change-menu';
    box.setAttribute('contenteditable', 'false');
    const head = doc.createElement('div');
    head.className = 'card-change-menu-label';
    head.textContent = label;
    const diff = doc.createElement('button');
    diff.type = 'button';
    diff.textContent = '看改了什么';
    diff.onclick = event => {
      event.preventDefault(); event.stopPropagation(); closeMenu();
      onDiff?.({heading: '这一块改了什么', entry, rows: [
        ['改前', entry.beforeHtml ?? '（新增）'],
        ['改后', entry.afterHtml ?? '（删除）'],
      ]});
    };
    const revert = doc.createElement('button');
    revert.type = 'button';
    revert.textContent = '撤回这一处';
    revert.onclick = event => {
      event.preventDefault(); event.stopPropagation(); closeMenu();
      onRevert?.(entry);
    };
    box.append(head, diff, revert);
    host.append(box);
    menu = box;
    const rect = button.getBoundingClientRect();
    const scrolling = doc.scrollingElement;
    box.style.top = (rect.bottom + (scrolling?.scrollTop ?? 0) + 4) + 'px';
    box.style.left = Math.max(4, rect.left + (scrolling?.scrollLeft ?? 0)) + 'px';
  }
  function showTip(button, entry) {
    if (menu) return;
    closeMenu();
    const host = ensureOverlay();
    const node = doc.createElement('div');
    node.className = 'card-change-tip';
    node.setAttribute('contenteditable', 'false');
    node.textContent = labelsFor(entry);
    host.append(node);
    tip = node;
    const rect = button.getBoundingClientRect();
    const scrolling = doc.scrollingElement;
    node.style.top = (rect.bottom + (scrolling?.scrollTop ?? 0) + 4) + 'px';
    node.style.left = Math.max(4, rect.left + (scrolling?.scrollLeft ?? 0)) + 'px';
  }

  function addMerged(entries = []) {
    const host = ensureOverlay();
    for (const entry of entries) {
      if (entry.target) {
        for (const [id, record] of marks) {
          if (record.entry.target === entry.target && record.entry.kind !== 'delete' && entry.kind !== 'delete') {
            record.element.remove(); marks.delete(id);
          }
        }
      }
      const button = doc.createElement('button');
      button.type = 'button';
      button.className = 'card-change-mark';
      button.setAttribute('contenteditable', 'false');
      button.setAttribute('data-card-change-id', entry.id);
      button.setAttribute('aria-label', labelsFor(entry));
      button.title = labelsFor(entry);
      button.addEventListener('pointerdown', event => { event.preventDefault(); event.stopPropagation(); });
      button.addEventListener('mousedown', event => { event.preventDefault(); event.stopPropagation(); });
      button.addEventListener('click', event => {
        event.preventDefault(); event.stopPropagation();
        openMenu(button, entry);
      });
      button.addEventListener('mouseenter', () => showTip(button, entry));
      button.addEventListener('focus', () => showTip(button, entry));
      button.addEventListener('mouseleave', () => { if (!menu) closeMenu(); });
      host.append(button);
      place(button, entry.target, entry.anchorPreview, 0, true);
      marks.set(entry.id, {entry, element: button});
    }
  }

  function addConflict(entry) {
    const host = ensureOverlay();
    const box = doc.createElement('div');
    box.className = 'card-block-conflict';
    box.setAttribute('contenteditable', 'false');
    box.setAttribute('role', 'group');
    box.setAttribute('aria-label', '这一块两边都改过');
    box.setAttribute('data-block-conflict-id', entry.id);
    const label = doc.createElement('span');
    label.className = 'card-block-conflict-label';
    label.textContent = '这一块两边都改了';
    box.append(label);
    const add = (text, run) => {
      const button = doc.createElement('button');
      button.type = 'button';
      button.textContent = text;
      button.addEventListener('pointerdown', event => { event.preventDefault(); event.stopPropagation(); });
      button.addEventListener('mousedown', event => { event.preventDefault(); event.stopPropagation(); });
      button.addEventListener('click', event => {
        event.preventDefault(); event.stopPropagation();
        run();
      });
      box.append(button);
      return button;
    };
    add('看分歧', () => onDiff?.({heading: '这一块的分歧', conflict: entry, rows: [
      ['原文', entry.baseHtml ?? '（无）'],
      ['我的', entry.mineHtml ?? '（已删除）'],
      ['助手', entry.theirsHtml ?? '（已删除）'],
    ]}));
    add('用我的', () => onResolve?.(entry, 'mine'));
    add('用助手的', () => onResolve?.(entry, 'theirs'));
    host.append(box);
    place(box, entry.target, entry.anchorPreview);
    conflicts.set(entry.id, {entry, element: box});
  }

  function removeMark(id) {
    const record = marks.get(id);
    if (!record) return;
    record.element.remove();
    marks.delete(id);
  }
  function removeConflict(id) {
    const record = conflicts.get(id);
    if (!record) return;
    record.element.remove();
    conflicts.delete(id);
  }
  function edited(blocks = []) {
    const touched = new Set(blocks);
    for (const [id, record] of marks) {
      const target = record.entry.target;
      if (!target) continue;
      let hit = touched.has(target);
      for (const block of touched) {
        if (target.contains?.(block) || block?.contains?.(target)) { hit = true; break; }
      }
      if (hit) removeMark(id);
    }
  }
  function clear() {
    closeMenu();
    for (const record of marks.values()) record.element.remove();
    for (const record of conflicts.values()) record.element.remove();
    marks.clear(); conflicts.clear();
    overlay?.remove(); overlay = null;
  }
  return {addMerged, addConflict, removeMark, removeConflict, edited, clear,
    counts: () => ({marks: marks.size, conflicts: conflicts.size})};
}
