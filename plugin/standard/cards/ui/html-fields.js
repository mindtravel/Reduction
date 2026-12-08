import { bindTableSelection } from './table-selection.js';
import { bindCaretNavigation } from './caret-navigation.js';
import { bindTextFormat } from './text-format.js';
import { bindImagePaste } from './image-paste.js';
import { preparePictures, bindPictures } from './image-edit.js';
import { drawChart } from '../../../plugins/card/chart-table.js';
import { SOURCE } from '../../components/html/source.js';
import { validateHtml } from '../../../plugins/card/privacy.js';
import { preparePrivacyControls, bindPrivacyControls } from './privacy-controls.js';
import { prepareEditorCopyTargets } from '../../components/html/copy-targets.js';

// Keep the authored document separate from edit handles and generated chart markup.
export function htmlFields(source, commit, undo, tables) {
  validateHtml(source);
  const doc = new DOMParser().parseFromString(source, 'text/html');
  const preview = doc.cloneNode(true);
  const bindCopyTargets = prepareEditorCopyTargets(doc, preview, source);
  const excluded = SOURCE + ',[data-pdf-group],[data-pdf-translation],script,style,template,noscript,svg,math,iframe,object,form,a,button,select,textarea,audio,video,[hidden],[aria-hidden="true"],[contenteditable="false"]';
  function editableNodes(root) {
    if (!root.children.length && !root.textContent.trim()) root.append(root.ownerDocument.createElement('p'));
    for (const el of root.querySelectorAll('p,h1,h2,h3,h4,h5,h6,li,td,th,figcaption')) {
      if (!el.firstChild) el.append(root.ownerDocument.createTextNode(''));
    }
    const walker = root.ownerDocument.createTreeWalker(root, NodeFilter.SHOW_TEXT);
    const nodes = [];
    while (walker.nextNode()) {
      const node = walker.currentNode;
      if (!node.parentElement.closest(excluded) && (node.data.trim() || node.data === '')) nodes.push(node);
    }
    return nodes;
  }
  const originals = editableNodes(doc.body);
  preview.querySelectorAll('[data-reduction-field]').forEach(el => el.removeAttribute('data-reduction-field'));
  editableNodes(preview.body).forEach((node, index) => {
    const handle = preview.createElement('span');
    handle.dataset.reductionField = index;
    node.replaceWith(handle);
    handle.append(node);
  });
  Array.from(preview.body.querySelectorAll("table")).forEach((table,i)=>{ table.dataset.reductionTableIndex=String(i); });
  preparePictures(preview);
  const privacyTargets = preparePrivacyControls(doc, preview);
  // Drop positions refer to the authored top-level blocks, before the reader adds labels and table wrappers.
  preview.body.querySelectorAll('[data-reduction-block]').forEach(el => el.removeAttribute('data-reduction-block'));
  Array.from(preview.body.children).forEach((el, index) => { el.dataset.reductionBlock = String(index); });
  const serialize = document => '<!doctype html>\n' + document.documentElement.outerHTML;
  return {
    html: serialize(preview),
    bindCopies: bindCopyTargets,
    updateReadOnlyBlock(change) {
      change(doc);
      commit(serialize(doc));
    },
    bind(frame) {
      bindCopyTargets(frame);
      if(tables) bindTableSelection(frame,tables);
      // Native Chromium selections cannot leave the contenteditable that owns their start.
      // Drag in the document, then restore field editing for a simple caret placement.
      const fields = () => frame.querySelectorAll('[data-reduction-field]');
      let selecting = false, start, touchInput = false;
      frame.addEventListener('pointerdown', event => {
        touchInput = event.pointerType === 'touch' || event.sourceCapabilities?.firesTouchEvents === true;
      }, true);
      frame.addEventListener('pointerup', () => { touchInput = false; }, true);
      frame.addEventListener('mousedown', event => {
        // Long-press on touch selects natively. Disabling the editing hosts for a mouse
        // drag would make that selection clamp or jump when the touch ends.
        if (touchInput || event.sourceCapabilities?.firesTouchEvents ||
            event.button !== 0 || event.detail > 1 || !event.target.closest('[data-reduction-field]')) return;
        start = frame.caretRangeFromPoint(event.clientX,event.clientY);
        if (!start) return;
        selecting = true;
        for (const field of fields()) field.contentEditable = 'false';
      }, true);
      function extend(event) {
        if (!selecting || !start || !(event.buttons & 1)) return;
        const end = frame.caretRangeFromPoint(event.clientX,event.clientY);
        if (!end) return;
        event.preventDefault();
        frame.getSelection().setBaseAndExtent(start.startContainer,start.startOffset,end.startContainer,end.startOffset);
      }
      frame.addEventListener('mousemove', extend, true);
      function finishSelection(event) {
        if (!selecting) return;
        selecting = false;
        const selection = frame.getSelection();
        const anchor = selection.anchorNode, end = selection.focusNode;
        const a = selection.anchorOffset, b = selection.focusOffset;
        // Re-enabling separate editing hosts immediately clamps a multi-field range.
        // Leave them selectable until the next ordinary click places the caret.
        if (event && !selection.isCollapsed &&
            anchor?.parentElement?.closest('[data-reduction-field]') !== end?.parentElement?.closest('[data-reduction-field]')) return;
        const caret = event && selection.isCollapsed && event.target.closest?.('[data-reduction-field]');
        for (const field of fields()) field.contentEditable = 'plaintext-only';
        if (caret) caret.focus({preventScroll:true});
        if (anchor?.isConnected && end?.isConnected) selection.setBaseAndExtent(anchor,a,end,b);
      }
      frame.addEventListener('mouseup', finishSelection, true);
      frame.defaultView.addEventListener('blur', () => finishSelection(null));
      bindCaretNavigation(frame);
      bindTextFormat(frame, originals, bindHandle, () => commit(serialize(doc)));
      bindImagePaste(frame, doc, originals, [...doc.body.querySelectorAll('img,svg')], index => commit(serialize(doc),index));
      bindPictures(frame, doc, () => commit(serialize(doc)), undo);
      bindPrivacyControls(frame, privacyTargets, () => commit(serialize(doc)));
      for (const handle of frame.querySelectorAll('[data-reduction-field]')) bindHandle(handle);
      function bindHandle(handle) {
        const original = originals[Number(handle.dataset.reductionField)];
        if (!original) return;
        handle.contentEditable = 'plaintext-only';
        handle.style.minWidth = '.25em';
        if (!original.data) handle.style.display = 'inline-block';
        const apply = () => {
          const value = handle.innerText;
          if (original.data === value) return;
          original.data = value;
          if (!value) handle.style.display = 'inline-block';
          drawChart(handle.closest('table[data-chart]'));
          commit(serialize(doc));
        };
        handle.addEventListener('input', event => { if (!event.isComposing) apply(); });
        handle.addEventListener('compositionend', apply);
      }
    }
  };
}
