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

const SOURCE_ID = 'data-reduction-source-id';
const BLOCK = 'p,h1,h2,h3,h4,h5,h6,li,td,th,figcaption,blockquote,aside,dd,dt';
const NONEDITABLE = 'pre,a,img,audio,video,svg,math,iframe,object,form,button,select,textarea,' +
  '.card-text-format,.card-privacy-control,.card-copy,.card-source-head,.reduction-chart-output,' +
  '[contenteditable="false"]';
const RUNTIME = '.card-text-format,.card-privacy-control,.card-copy,.card-source-head,.reduction-chart-output';
const RUNTIME_ATTRS = [SOURCE_ID, 'data-card-editor-copy-origin', 'data-card-copy-origin',
  'data-reduction-field', 'data-reduction-block', 'data-reduction-table-index',
  'data-card-picture', 'data-card-privacy-control-target'];
const TEXT_SKIP = RUNTIME + ',script,style,template,noscript,[hidden],[aria-hidden="true"],' +
  '[data-slides],[data-pdf-group],.slide-reader,.card-inline-pdf';

function visibleText(root) {
  const walker = root.ownerDocument.createTreeWalker(root, NodeFilter.SHOW_TEXT);
  let text = '';
  while (walker.nextNode()) {
    const node = walker.currentNode;
    if (node.parentElement?.closest(TEXT_SKIP)) continue;
    text += node.data;
  }
  return text.replace(/\s+/g, '');
}

function leafBlocksIn(root) {
  const blocks = [...root.querySelectorAll(BLOCK)].filter(block => !block.closest(NONEDITABLE));
  return blocks.filter(block => !blocks.some(other => other !== block && block.contains(other)));
}

/** The one text extraction used by save self-checks and open-card checks. */
export function compareCardHtml(html, body) {
  const parsed = new DOMParser().parseFromString(html, 'text/html');
  const screenText = visibleText(body);
  const savedText = visibleText(parsed.body);
  const screenBlocks = leafBlocksIn(body).map(visibleText);
  const savedBlocks = leafBlocksIn(parsed.body).map(visibleText);
  const blockCount = Math.max(screenBlocks.length, savedBlocks.length);
  let firstDifferentBlock = -1;
  for (let index = 0; index < blockCount; index++) {
    if ((screenBlocks[index] ?? '') !== (savedBlocks[index] ?? '')) {
      firstDifferentBlock = index;
      break;
    }
  }
  return {
    equal: screenText === savedText,
    screenLength: screenText.length,
    savedLength: savedText.length,
    blockCount,
    firstDifferentBlock,
  };
}

// Keep the authored document separate from edit handles and generated chart markup.
export function htmlFields(source, commit, undo, tables) {
  validateHtml(source);
  const doc = new DOMParser().parseFromString(source, 'text/html');
  const preview = doc.cloneNode(true);
  const nonce = crypto.randomUUID();
  const sourceElements = [...doc.body.querySelectorAll('*')];
  const sourcesById = new Map(sourceElements.map((element, index) => [nonce + ':' + index, element]));
  let nextSourceId = sourceElements.length;
  [...preview.body.querySelectorAll('*')].forEach((element, index) => element.setAttribute(SOURCE_ID, nonce + ':' + index));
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
    handle.dataset.reductionField = String(index);
    node.replaceWith(handle);
    handle.append(node);
  });
  Array.from(preview.body.querySelectorAll("table")).forEach((table,i)=>{ table.dataset.reductionTableIndex=String(i); });
  preparePictures(preview);
  const privacyTargets = preparePrivacyControls(doc, preview);
  preview.body.querySelectorAll('[data-reduction-block]').forEach(el => el.removeAttribute('data-reduction-block'));
  Array.from(preview.body.children).forEach((el, index) => { el.dataset.reductionBlock = String(index); });

  function cleanElement(element) {
    for (const child of element.querySelectorAll('[data-reduction-field]')) child.replaceWith(...child.childNodes);
    for (const runtime of element.querySelectorAll(RUNTIME)) runtime.remove();
    for (const node of [element, ...element.querySelectorAll('*')]) {
      for (const attribute of RUNTIME_ATTRS) node.removeAttribute(attribute);
      for (const attribute of ['contenteditable','spellcheck','tabindex']) node.removeAttribute(attribute);
      node.classList?.remove('card-copy-host', 'card-copy-wrap', 'text-table-scroll', 'card-source-code');
      if (node.classList?.length === 0) node.removeAttribute('class');
    }
    return element;
  }
  function serialize(document) {
    const clone = document.cloneNode(true);
    for (const node of [clone.documentElement, ...clone.querySelectorAll('*')])
      for (const attribute of RUNTIME_ATTRS) node.removeAttribute(attribute);
    return '<!doctype html>\n' + clone.documentElement.outerHTML;
  }
  let boundFrame = null;
  let fullResync = () => serialize(doc);
  return {
    // The mounted preview must keep edit handles and source identities. Authored writes use serialize(doc).
    html: '<!doctype html>\n' + preview.documentElement.outerHTML,
    bindCopies: bindCopyTargets,
    updateReadOnlyBlock(change) {
      change(doc);
      commit(serialize(doc));
    },
    compareWith(html) {
      return boundFrame ? compareCardHtml(html, boundFrame.body)
        : {equal: true, screenLength: 0, savedLength: 0, blockCount: 0, firstDifferentBlock: -1};
    },
    resyncFromScreen() {
      return fullResync();
    },
    bind(frame) {
      boundFrame = frame;
      bindCopyTargets(frame);
      if(tables) bindTableSelection(frame,tables);

      frame.body.contentEditable = 'true';
      frame.body.spellcheck = false;
      for (const element of frame.body.querySelectorAll(NONEDITABLE)) {
        element.contentEditable = 'false';
        element.spellcheck = false;
      }

      const trackedSources = new Set();
      function blockFor(node) {
        const element = node?.nodeType === 1 ? node : node?.parentElement;
        return element?.closest?.(BLOCK) ?? null;
      }
      function leafBlocks() {
        const blocks = [...frame.body.querySelectorAll(BLOCK)].filter(block => !block.closest(NONEDITABLE));
        return blocks.filter(block => !blocks.some(other => other !== block && block.contains(other)));
      }
      function sourceOf(block) {
        if (!block) return null;
        const source = sourcesById.get(block.getAttribute(SOURCE_ID));
        return source?.isConnected ? source : null;
      }
      function sourceParent(block) {
        for (let element = block.parentElement; element && element !== frame.body; element = element.parentElement) {
          const source = sourcesById.get(element.getAttribute(SOURCE_ID));
          if (source?.isConnected) return source;
        }
        return doc.body;
      }
      function previousSource(block, parent) {
        for (let sibling = block.previousElementSibling; sibling; sibling = sibling.previousElementSibling) {
          const candidates = sibling.matches(BLOCK) ? [sibling] : [];
          const nested = [...sibling.querySelectorAll(BLOCK)].filter(node => !node.closest(NONEDITABLE));
          candidates.push(...nested.filter(node => !nested.some(other => other !== node && node.contains(other))));
          for (let index = candidates.length - 1; index >= 0; index--) {
            const source = sourceOf(candidates[index]);
            if (source?.parentElement === parent) return source;
          }
          const source = sourceOf(sibling);
          if (source?.parentElement === parent) return source;
        }
        return null;
      }
      function nextSource(block, parent) {
        for (let sibling = block.nextElementSibling; sibling; sibling = sibling.nextElementSibling) {
          const candidates = sibling.matches(BLOCK) ? [sibling] : [];
          const nested = [...sibling.querySelectorAll(BLOCK)].filter(node => !node.closest(NONEDITABLE));
          candidates.push(...nested.filter(node => !nested.some(other => other !== node && node.contains(other))));
          for (const candidate of candidates) {
            const source = sourceOf(candidate);
            if (source?.parentElement === parent) return source;
          }
          const source = sourceOf(sibling);
          if (source?.parentElement === parent) return source;
        }
        return null;
      }
      function insertSource(block, source) {
        const parent = sourceParent(block);
        const before = previousSource(block, parent), after = nextSource(block, parent);
        if (before) before.after(source);
        else if (after) parent.insertBefore(source, after);
        else parent.append(source);
      }
      function reconcile() {
        const entries = [];
        const claimed = new Set();
        let structural = false;
        for (const block of leafBlocks()) {
          const id = block.getAttribute(SOURCE_ID);
          let source = sourcesById.get(id);
          if (!source || !source.isConnected || claimed.has(source)) {
            source = doc.createElement(block.localName);
            const shell = cleanElement(block.cloneNode(false));
            for (const attribute of [...shell.attributes]) source.setAttribute(attribute.name, attribute.value);
            const nextId = nonce + ':' + nextSourceId++;
            block.setAttribute(SOURCE_ID, nextId);
            sourcesById.set(nextId, source);
            insertSource(block, source);
            structural = true;
          }
          claimed.add(source);
          entries.push([block, source]);
        }
        for (const source of [...trackedSources]) {
          if (claimed.has(source)) continue;
          if (source.isConnected) source.remove();
          trackedSources.delete(source);
          structural = true;
        }
        for (const source of claimed) trackedSources.add(source);
        return {entries, structural};
      }
      function rememberBlocks() {
        for (const block of leafBlocks()) {
          const source = sourceOf(block);
          if (source) trackedSources.add(source);
        }
      }
      rememberBlocks();
      function syncBlock(block, source = sourceOf(block)) {
        if (!source) return;
        if (!block.isConnected) {
          source.remove();
          return;
        }
        source.innerHTML = cleanElement(block.cloneNode(true)).innerHTML;
      }
      fullResync = () => {
        const entries = [];
        const claimed = new Set();
        for (const block of leafBlocks()) {
          const id = block.getAttribute(SOURCE_ID);
          let source = sourcesById.get(id);
          if (!source || !source.isConnected || claimed.has(source)) {
            source = doc.createElement(block.localName);
            const shell = cleanElement(block.cloneNode(false));
            for (const attribute of [...shell.attributes]) source.setAttribute(attribute.name, attribute.value);
            const nextId = nonce + ':' + nextSourceId++;
            block.setAttribute(SOURCE_ID, nextId);
            sourcesById.set(nextId, source);
            sourceParent(block).append(source);
          }
          claimed.add(source);
          entries.push([block, source]);
        }
        for (const source of [...trackedSources]) {
          if (claimed.has(source)) continue;
          if (source.isConnected) source.remove();
          trackedSources.delete(source);
        }
        for (const [block, source] of entries) {
          const parent = sourceParent(block);
          if (source.parentElement !== parent) parent.append(source);
          syncBlock(block, source);
        }
        for (const source of claimed) trackedSources.add(source);
        const screenOfSource = new Map([[doc.body, frame.body]]);
        for (const element of frame.body.querySelectorAll('*')) {
          const source = sourcesById.get(element.getAttribute(SOURCE_ID));
          if (source && !screenOfSource.has(source)) screenOfSource.set(source, element);
        }
        const ancestors = new Set();
        for (const source of claimed) {
          for (let node = source.parentElement; node; node = node.parentElement) ancestors.add(node);
        }
        for (const parent of ancestors) {
          const children = [...parent.children];
          if (!children.length || children.some(child => !screenOfSource.has(child))) continue;
          const desired = children.slice().sort((left, right) => {
            const a = screenOfSource.get(left), b = screenOfSource.get(right);
            return a === b ? 0 : (a.compareDocumentPosition(b) & Node.DOCUMENT_POSITION_FOLLOWING ? -1 : 1);
          });
          for (const child of desired) parent.append(child);
        }
        return serialize(doc);
      };
      function blocksIn(range) {
        const blocks = [...frame.body.querySelectorAll(BLOCK)]
          .filter(block => !block.closest(NONEDITABLE) && range.intersectsNode(block))
          .map(blockFor).filter(Boolean);
        return [...new Set(blocks)]
          .filter(block => !blocks.some(other => other !== block && block.contains(other)));
      }
      function selectedBlocks() {
        const selection = frame.getSelection();
        if (!selection?.rangeCount || selection.isCollapsed) {
          const block = blockFor(selection?.startContainer);
          return block ? [block] : [];
        }
        return blocksIn(selection.getRangeAt(0));
      }
      function syncSelection(blocks = selectedBlocks(), persist = true) {
        const {entries, structural} = reconcile();
        if (structural) for (const [block, source] of entries) syncBlock(block, source);
        else for (const block of blocks) syncBlock(block);
        for (const table of frame.querySelectorAll('table[data-chart]')) drawChart(table);
        if (persist) commit(serialize(doc));
      }
      function range() {
        const selection = frame.getSelection();
        if (!selection?.rangeCount || selection.isCollapsed) return null;
        return selection.getRangeAt(0);
      }
      function copyRange(value) {
        if (!value || !frame.defaultView) return '';
        const holder = frame.createElement('div');
        holder.append(value.cloneContents());
        return cleanElement(holder).innerHTML;
      }

      let composing = false;
      const finishComposition = () => { if (!composing) return; composing = false; tables?.composing?.(false); };
      frame.addEventListener('compositionstart', () => { composing = true; tables?.composing?.(true); });
      frame.addEventListener('compositionend', () => {
        finishComposition();
        syncSelection();
      });
      frame.addEventListener('beforeinput', event => {
        if (!event.isComposing) finishComposition();
        const current = frame.getSelection();
        tables?.input?.({type:event.inputType, replaced:Boolean(current?.rangeCount && !current.isCollapsed)});
        if (event.inputType !== 'insertText' || event.isComposing) return;
        const value = range();
        if (!value || !event.data) return;
        event.preventDefault();
        const blocks = blocksIn(value);
        value.deleteContents();
        const text = frame.createTextNode(event.data);
        value.insertNode(text);
        value.setStartAfter(text);
        value.collapse(true);
        const selection = frame.getSelection();
        selection.removeAllRanges();
        selection.addRange(value);
        syncSelection(blocks);
      });
      frame.addEventListener('input', event => {
        if (!event.isComposing) finishComposition();
        tables?.input?.({type:event.inputType || 'input'});
        const blocks = new Set(selectedBlocks());
        const target = blockFor(event.target) ?? blockFor(frame.getSelection()?.anchorNode);
        if (target) blocks.add(target);
        const result = blocks.size ? [...blocks]
          : [...frame.body.querySelectorAll(BLOCK)].map(blockFor).filter(Boolean);
        syncSelection(result, !event.isComposing && !composing);
      });
      frame.addEventListener('copy', event => {
        if (event.defaultPrevented || !event.clipboardData) return;
        const value = range();
        if (!value) return;
        event.preventDefault();
        event.clipboardData.setData('text/plain', value.toString());
        event.clipboardData.setData('text/html', copyRange(value));
      });
      frame.addEventListener('cut', event => {
        if (event.defaultPrevented || !event.clipboardData) return;
        const value = range();
        if (!value) return;
        event.preventDefault();
        event.clipboardData.setData('text/plain', value.toString());
        event.clipboardData.setData('text/html', copyRange(value));
        const blocks = blocksIn(value);
        value.deleteContents();
        const selection = frame.getSelection();
        selection.removeAllRanges();
        selection.addRange(value);
        tables?.input?.({type:'deleteByCut', explicitDelete:true});
        syncSelection(blocks);
      });

      bindCaretNavigation(frame);
      bindTextFormat(frame, () => syncSelection());
      bindImagePaste(frame, doc, originals, [...doc.body.querySelectorAll('img,svg')], index => commit(serialize(doc),index));
      bindPictures(frame, doc, () => commit(serialize(doc)), undo);
      bindPrivacyControls(frame, privacyTargets, () => commit(serialize(doc)));
      // Runtime controls may have been added by the binders above.
      for (const element of frame.body.querySelectorAll(NONEDITABLE)) {
        element.contentEditable = 'false';
        element.spellcheck = false;
      }
    }
  };
}
