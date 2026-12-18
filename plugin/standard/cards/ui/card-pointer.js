// Owns the pointer target fact shown on a card and reports it as the host's mouse context;
// never judges the user's message, edits a card, or changes a card version.
import { callBridge } from '../../core/bridge.js';
import { state } from '../../core/state.js';
import { capabilitySelector, privacyContainerSelector, enclosingComponentSelector } from '../../../plugins/card/component-capabilities.js';

export function createCardPointer(cardPath) {
  // What the pointer is over in a card: one structured fact reported to the host for every message.
  let pointerPayload = null, pointerElement = null, pointerDoc = null, pointerHoldActive = false, pointerLastSerialized = '';

  function normalizePointerText(value, limit = 4000) {
    return String(value ?? '').replace(/\s+/gu, ' ').trim().slice(0, limit);
  }

  function cleanPointerText(element, limit = 4000) {
    if (!element) return '';
    if (typeof element.cloneNode !== 'function') return normalizePointerText(element.textContent, limit);
    const copy = element.cloneNode(true);
    copy.querySelectorAll('[data-card-copy],button,input,select,textarea,.card-copy,.card-source-head,.card-text-format,.slide-bar,.pdf-options,.pdf-status').forEach(node => node.remove());
    return normalizePointerText(copy.textContent, limit);
  }

  const pointerDirectorySelector = capabilitySelector('directory');
  const pointerBlocksByDoc = new WeakMap();
  function pointerBlocks(doc) {
    let blocks = pointerBlocksByDoc.get(doc);
    if (!blocks) {
      blocks = [...doc.body.querySelectorAll(pointerDirectorySelector)].filter(element =>
        element.matches(privacyContainerSelector) || !element.parentElement?.closest(enclosingComponentSelector));
      pointerBlocksByDoc.set(doc, blocks);
    }
    return blocks;
  }
  function pointerBlock(element, doc) {
    let found = 0;
    pointerBlocks(doc).forEach((block, index) => {
      if (block === element || block.contains(element)) found = index + 1;
    });
    return found;
  }

  function pointerCard(cardId, kind, fields = {}) {
    const info = state.cards.find(card => card.id === cardId);
    const payload = {cardId, cardName: info?.name || cardPath(cardId) || cardId, kind};
    for (const [key, value] of Object.entries(fields)) {
      if (value !== undefined && value !== null && value !== '') payload[key] = value;
    }
    return payload;
  }

  function pointerTableCell(cell) {
    const row = cell.parentElement;
    const table = cell.closest('table');
    const rowNumber = row?.rowIndex >= 0 ? row.rowIndex + 1 : 1;
    const columnNumber = cell.cellIndex + 1;
    const rows = table ? [...table.rows] : [];
    const header = rows[0];
    const columnLabel = header && header !== row && header.cells[columnNumber - 1]
      ? cleanPointerText(header.cells[columnNumber - 1], 1000) : '';
    const rowLabel = row && row.cells.length > 1 && columnNumber > 1
      ? cleanPointerText(row.cells[0], 1000) : '';
    return {
      row: rowNumber, column: columnNumber,
      ...(rowLabel ? {rowLabel} : {}), ...(columnLabel ? {columnLabel} : {}),
      text: cleanPointerText(cell)
    };
  }

  let pointerMemo = null;
  function pointerMemoAt(doc, element, version, key) {
    const memo = pointerMemo;
    return memo && memo.doc === doc && memo.element === element && memo.version === version && memo.key === key ? memo.hit : null;
  }
  function rememberPointer(doc, element, version, key, hit) {
    pointerMemo = {doc, element, version, key, hit};
    return hit;
  }

  function cardPointerAt(target, cardId, doc, version) {
    const element = target?.nodeType === 1 ? target : target?.parentElement;
    if (!element) return null;
    if (element.closest('button,input,select,textarea,.card-copy,.card-margin-notes,.card-text-format,.card-privacy-control,.card-source-head')) return null;
    const pdf = element.closest('.card-inline-pdf');
    if (pdf) {
      const page = element.closest('.pdf-page');
      if (!page) return null;
      const pageNumber = Number(page.dataset.page) || 1;
      const key = String(pageNumber);
      const cached = pointerMemoAt(doc, page, version, key);
      if (cached) return cached;
      const title = cleanPointerText(pdf.querySelector(':scope > header strong'), 500);
      return rememberPointer(doc, page, version, key,
        {payload: pointerCard(cardId, 'pdf-page', {page: pageNumber, ...(title ? {text: title} : {})}), element: page});
    }
    const slide = element.closest('.slide-reader');
    if (slide) {
      const page = Number(slide.dataset.pointerPage || slide.querySelector('[data-slide-number]')?.value) || 1;
      const rawText = slide.dataset.pointerText;
      const text = normalizePointerText(rawText) || cleanPointerText(slide);
      const key = page + '\n' + (rawText ?? '') + '\n' + text;
      const cached = pointerMemoAt(doc, slide, version, key);
      if (cached) return cached;
      return rememberPointer(doc, slide, version, key,
        {payload: pointerCard(cardId, 'slide-page', {page, ...(text ? {text} : {})}), element: slide});
    }
    const chartOutput = element.closest('.reduction-chart-output');
    const chartTable = element.closest('table[data-chart]');
    if (chartOutput || chartTable) {
      const previous = chartOutput?.previousElementSibling;
      const table = chartTable || (previous?.matches?.('table') ? previous : previous?.querySelector?.('table[data-chart]'));
      const cell = chartTable ? element.closest('td,th') : null;
      if (cell) {
        const cached = pointerMemoAt(doc, cell, version, '');
        if (cached) return cached;
        return rememberPointer(doc, cell, version, '',
          {payload: pointerCard(cardId, 'chart', pointerTableCell(cell)), element: chartOutput || chartTable || table || cell});
      }
      const unit = chartOutput || table || chartTable;
      const cached = pointerMemoAt(doc, unit, version, '');
      if (cached) return cached;
      const caption = cleanPointerText(table?.querySelector(':scope > caption')) || cleanPointerText(chartOutput || table);
      return rememberPointer(doc, unit, version, '',
        {payload: pointerCard(cardId, 'chart', caption ? {text: caption} : {}), element: chartOutput || table || chartTable});
    }
    const table = element.closest('table');
    if (table) {
      const cell = element.closest('td,th');
      if (cell) {
        const cached = pointerMemoAt(doc, cell, version, '');
        if (cached) return cached;
        return rememberPointer(doc, cell, version, '',
          {payload: pointerCard(cardId, 'table-cell', pointerTableCell(cell)), element: cell});
      }
      const cached = pointerMemoAt(doc, table, version, '');
      if (cached) return cached;
      const text = cleanPointerText(table.querySelector(':scope > caption')) || cleanPointerText(table);
      return rememberPointer(doc, table, version, '',
        {payload: pointerCard(cardId, 'table', text ? {text} : {}), element: table});
    }
    const media = element.closest('img,svg,audio,video');
    if (media) {
      const figure = media.closest('figure');
      const unit = figure && figure.querySelectorAll('img,svg,audio,video').length === 1 ? figure : media;
      const cached = pointerMemoAt(doc, unit, version, '');
      if (cached) return cached;
      const caption = cleanPointerText(figure?.querySelector(':scope > figcaption')) ||
        (media.getAttribute('alt') || '').trim().slice(0, 4000) || (media.getAttribute('title') || '').trim().slice(0, 4000);
      const kind = media.localName === 'audio' ? 'audio' : media.localName === 'video' ? 'video' : 'image';
      return rememberPointer(doc, unit, version, '',
        {payload: pointerCard(cardId, kind, caption ? {text: caption} : {}), element: unit});
    }
    const heading = element.closest('h1,h2,h3,h4,h5,h6');
    if (heading) {
      const cached = pointerMemoAt(doc, heading, version, '');
      if (cached) return cached;
      const text = cleanPointerText(heading);
      return rememberPointer(doc, heading, version, '',
        {payload: pointerCard(cardId, 'heading', text ? {text} : {}), element: heading});
    }
    const item = element.closest('li');
    if (item) {
      const cached = pointerMemoAt(doc, item, version, '');
      if (cached) return cached;
      const text = cleanPointerText(item);
      return rememberPointer(doc, item, version, '',
        {payload: pointerCard(cardId, 'list-item', text ? {text} : {}), element: item});
    }
    const block = element.closest('p,blockquote,dd,dt,figcaption,pre,aside');
    if (block) {
      const cached = pointerMemoAt(doc, block, version, '');
      if (cached) return cached;
      const text = cleanPointerText(block);
      return rememberPointer(doc, block, version, '',
        {payload: pointerCard(cardId, 'paragraph', text ? {text} : {}), element: block});
    }
    return null;
  }

  function setPointerHighlight() {
    if (pointerElement?.isConnected) pointerElement.classList.toggle('card-pointer-target', pointerHoldActive);
  }

  function publishPointer(hit, doc) {
    const payload = hit?.payload || null;
    if (!payload) {
      pointerMemo = null;
      if (!pointerPayload) return;
      pointerElement?.classList.remove('card-pointer-target');
      pointerPayload = null; pointerElement = null; pointerDoc = null;
      if (pointerLastSerialized !== '') {
        pointerLastSerialized = '';
        callBridge('setPointerContext', '');
      }
      return;
    }
    if (pointerElement && pointerElement !== hit.element) pointerElement.classList.remove('card-pointer-target');
    if (!['pdf-page', 'slide-page'].includes(payload.kind) && payload.block == null) {
      const block = pointerBlock(hit.element, doc);
      if (block) payload.block = block;
    }
    pointerPayload = payload; pointerElement = hit.element; pointerDoc = doc;
    setPointerHighlight();
    const serialized = JSON.stringify(payload);
    if (serialized !== pointerLastSerialized) {
      pointerLastSerialized = serialized;
      callBridge('setPointerContext', serialized);
    }
  }

  function clearPointerContext() {
    publishPointer(null, null);
  }

  function bindCardPointer(doc, cardId, target) {
    const version = () => {
      const frame = doc.defaultView?.frameElement;
      return frame && typeof frame.cardSource === 'string' ? frame.cardSource : (target?.cardSource ?? '');
    };
    const update = event => {
      if (event.pointerType === 'touch') return;
      try {
        const hit = cardPointerAt(event.target, cardId, doc, version());
        publishPointer(hit, doc);
      } catch (_) {
        clearPointerContext();
      }
    };
    doc.addEventListener('pointermove', update, {passive: true});
    doc.addEventListener('mouseover', update, {passive: true});
    doc.addEventListener('mouseleave', () => { if (pointerDoc === doc) clearPointerContext(); });
    doc.addEventListener('mouseout', event => { if (!event.relatedTarget && pointerDoc === doc) clearPointerContext(); });
    // Clear after the frame is gone: Chromium refuses a synchronous bridge call during its dismissal.
    doc.defaultView?.addEventListener('pagehide', () => {
      setTimeout(() => { if (pointerDoc === doc) clearPointerContext(); }, 0);
    }, {once: true});
  }

  window.addEventListener('reduction-pointer-hold', event => {
    pointerHoldActive = Boolean(event.detail);
    if (!pointerHoldActive) pointerElement?.classList.remove('card-pointer-target');
    setPointerHighlight();
  });
  document.addEventListener('pointermove', event => {
    if (pointerDoc && !(event.target instanceof HTMLIFrameElement)) clearPointerContext();
  }, {capture: true, passive: true});
  window.addEventListener('pagehide', clearPointerContext);
  callBridge('setPointerContext', '');

  // Who wrote each block and when, as small grey read-only text; a block without a stamp is the user's.
  const STAMP_WHO = {assistant: '助手', organizer: '整理', import: '导入', device: '另一台设备', self: '你'};
  function showBlockStamps(doc, stamps) {
    if (!Array.isArray(stamps)) return;
    pointerBlocks(doc).forEach((block, index) => {
      const stamp = stamps[index];
      if (!stamp || typeof stamp.by !== 'string' || /^(table|ul|ol)$/i.test(block.tagName)) return;
      const label = doc.createElement('span');
      label.className = 'card-copy card-stamp'; label.contentEditable = 'false';
      label.setAttribute('aria-hidden', 'true');
      label.style.cssText = 'float:right;margin-left:8px;font-size:11px;color:#999;user-select:none;';
      const at = Number(stamp.at) ? new Date(Number(stamp.at)).toLocaleString([], {month:'numeric', day:'numeric', hour:'2-digit', minute:'2-digit'}) : '';
      label.textContent = [STAMP_WHO[stamp.by] ?? stamp.by, at].filter(Boolean).join(' · ');
      block.prepend(label);
    });
  }

  return {bindCardPointer, clearPointerContext, showBlockStamps};
}
