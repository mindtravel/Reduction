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
import { mergeCardBlocks } from './card-block-merge.js';
import { cardBlockTable } from './card-block-html.js';

const SOURCE_ID = 'data-reduction-source-id';
const BLOCK = 'p,h1,h2,h3,h4,h5,h6,li,td,th,figcaption,blockquote,aside,dd,dt';
const NONEDITABLE = 'pre,a,img,audio,video,svg,math,iframe,object,form,button,select,textarea,' +
  '.card-text-format,.card-privacy-control,.card-copy,.card-source-head,.reduction-chart-output,' +
  '[contenteditable="false"]';
const RUNTIME = '.card-text-format,.card-privacy-control,.card-copy,.card-source-head,.reduction-chart-output,' +
  '.card-change-mark,.card-change-tip,.card-change-menu,.card-block-conflict,.card-change-overlay';
const RUNTIME_ATTRS = [SOURCE_ID, 'data-card-editor-copy-origin', 'data-card-copy-origin',
  'data-reduction-field', 'data-reduction-block', 'data-reduction-table-index',
  'data-card-picture', 'data-card-privacy-control-target', 'data-card-change-mark',
  'data-card-change-id', 'data-block-conflict-id'];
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
  const sourceIdByElement = new WeakMap();
  sourceElements.forEach((element, index) => sourceIdByElement.set(element, nonce + ':' + index));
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
  const mergeRecords = new Map();
  const conflictRecords = new Map();
  let mergeExternalHandler = null, revertMergedHandler = null, resolveConflictHandler = null;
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
    mergeExternal(options) {
      return mergeExternalHandler ? mergeExternalHandler(options) : {ok: false, reason: 'not-bound', blocks: [], merged: [], conflicts: []};
    },
    revertMerged(id) {
      return revertMergedHandler ? revertMergedHandler(id) : {ok: false};
    },
    resolveConflict(id, choice) {
      return resolveConflictHandler ? resolveConflictHandler(id, choice) : {ok: false};
    },
    blockElement(ref) {
      if (!boundFrame || !ref) return null;
      for (const element of boundFrame.body.querySelectorAll('[' + SOURCE_ID + ']'))
        if (element.getAttribute(SOURCE_ID) === ref) return element;
      return null;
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
        if (persist) {
          tables?.edited?.(blocks);
          commit(serialize(doc));
        }
      }

      function sourceIdOf(element) { return sourceIdByElement.get(element) ?? null; }
      function registerSourceId(sourceEl, id) {
        sourcesById.set(id, sourceEl);
        sourceIdByElement.set(sourceEl, id);
      }
      function unregisterElement(element) {
        const id = sourceIdByElement.get(element);
        if (!id) return;
        sourcesById.delete(id);
        trackedSources.delete(element);
        sourceIdByElement.delete(element);
      }
      function unregisterSubtree(root, keepRoot = false) {
        if (!keepRoot) unregisterElement(root);
        for (const child of root.querySelectorAll('*')) unregisterElement(child);
      }
      function unregisterDescendants(root) {
        for (const child of root.querySelectorAll('*')) unregisterElement(child);
      }
      function previewElementForRef(ref) {
        if (!ref) return null;
        for (const element of frame.body.querySelectorAll('[' + SOURCE_ID + ']'))
          if (element.getAttribute(SOURCE_ID) === ref) return element;
        return null;
      }
      function hostOf(previewEl) {
        let host = previewEl;
        while (host?.parentElement && host.parentElement !== frame.body) host = host.parentElement;
        return host?.parentElement === frame.body ? host : previewEl;
      }
      function ensureEmptyEditableFields(root) {
        const document = root.ownerDocument;
        const targets = [];
        if (root.nodeType === 1 && root.matches?.(BLOCK)) targets.push(root);
        targets.push(...root.querySelectorAll(BLOCK));
        for (const element of targets) if (!element.firstChild) element.append(document.createTextNode(''));
      }
      function editableTextNodes(root) {
        const walker = root.ownerDocument.createTreeWalker(root, NodeFilter.SHOW_TEXT);
        const nodes = [];
        while (walker.nextNode()) {
          const node = walker.currentNode;
          if (!node.parentElement.closest(excluded) && (node.data.trim() || node.data === '')) nodes.push(node);
        }
        return nodes;
      }
      function cloneToPreview(node) {
        const document = frame;
        if (node.nodeType === 3) return document.createTextNode(node.nodeValue);
        if (node.nodeType === 8) return document.createComment(node.nodeValue);
        if (node.nodeType !== 1) return null;
        const element = document.createElement(node.localName);
        for (const attribute of node.attributes) element.setAttribute(attribute.name, attribute.value);
        for (const child of node.childNodes) {
          const clone = cloneToPreview(child);
          if (clone) element.append(clone);
        }
        return element;
      }
      function currentBlockEntries() {
        const entries = [];
        for (const node of doc.body.childNodes) {
          if (node.nodeType === 3 && node.nodeValue.trim()) return null;
          if (node.nodeType !== 1) continue;
          const ref = sourceIdOf(node);
          if (!ref) return null;
          const previewEl = previewElementForRef(ref);
          if (!previewEl) return null;
          entries.push({tag: node.localName, html: node.outerHTML, ref, sourceEl: node, previewEl});
        }
        return entries;
      }
      function parseBlockElement(html) {
        const parsed = new DOMParser().parseFromString('<!doctype html><html><body>' + html + '</body></html>', 'text/html');
        const element = parsed.body.firstElementChild;
        return element ? doc.importNode(element, true) : null;
      }
      function rebuildPreviewElement(sourceEl, existingEl, topId) {
        const document = frame;
        const runtimeKids = existingEl
          ? [...existingEl.children].filter(el => el.matches?.(RUNTIME) || el.classList?.contains('card-copy')) : [];
        const runtimeAttrs = new Map();
        if (existingEl) for (const attribute of RUNTIME_ATTRS) {
          if (attribute === SOURCE_ID) continue;
          if (existingEl.hasAttribute(attribute)) runtimeAttrs.set(attribute, existingEl.getAttribute(attribute));
        }
        const target = existingEl && existingEl.localName === sourceEl.localName
          ? existingEl : document.createElement(sourceEl.localName);
        for (const attribute of [...target.attributes]) target.removeAttribute(attribute);
        for (const attribute of sourceEl.attributes) target.setAttribute(attribute.name, attribute.value);
        for (const [name, value] of runtimeAttrs) if (!target.hasAttribute(name)) target.setAttribute(name, value);
        target.setAttribute(SOURCE_ID, topId);
        target.replaceChildren();
        for (const child of sourceEl.childNodes) {
          const clone = cloneToPreview(child);
          if (clone) target.append(clone);
        }
        const sourceNodes = [...sourceEl.querySelectorAll('*')];
        const previewNodes = [...target.querySelectorAll('*')];
        for (let index = 0; index < sourceNodes.length; index++) {
          const id = nonce + ':' + nextSourceId++;
          registerSourceId(sourceNodes[index], id);
          previewNodes[index]?.setAttribute(SOURCE_ID, id);
        }
        const sourceTexts = editableTextNodes(sourceEl);
        const previewTexts = editableTextNodes(target);
        previewTexts.forEach((node, index) => {
          const handle = document.createElement('span');
          handle.dataset.reductionField = String(originals.length);
          originals.push(sourceTexts[index] ?? doc.createTextNode(''));
          node.replaceWith(handle);
          handle.append(node);
        });
        for (const element of [target, ...target.querySelectorAll(NONEDITABLE)]) {
          if (!element.matches?.(NONEDITABLE)) continue;
          element.contentEditable = 'false';
          element.spellcheck = false;
        }
        for (const kid of runtimeKids) target.append(kid);
        return target;
      }
      function createSourceBlock(html) {
        const sourceEl = parseBlockElement(html);
        if (!sourceEl) return null;
        ensureEmptyEditableFields(sourceEl);
        return sourceEl;
      }
      function createNewBlock(html) {
        const sourceEl = createSourceBlock(html);
        if (!sourceEl) return null;
        const ref = nonce + ':' + nextSourceId++;
        registerSourceId(sourceEl, ref);
        const previewEl = rebuildPreviewElement(sourceEl, null, ref);
        return {ref, sourceEl, previewEl, html: sourceEl.outerHTML, tag: sourceEl.localName};
      }
      function updateExistingBlock(old, block) {
        const parsed = parseBlockElement(block.html);
        if (!parsed) return null;
        const sourceEl = old.sourceEl, previewEl = old.previewEl;
        if (parsed.localName !== sourceEl.localName) {
          ensureEmptyEditableFields(parsed);
          unregisterSubtree(sourceEl);
          sourceEl.remove();
          registerSourceId(parsed, old.ref);
          const nextPreview = rebuildPreviewElement(parsed, null, old.ref);
          previewEl.replaceWith(nextPreview);
          return {ref: old.ref, sourceEl: parsed, previewEl: nextPreview, html: parsed.outerHTML, tag: parsed.localName};
        }
        unregisterDescendants(sourceEl);
        for (const attribute of [...sourceEl.attributes]) sourceEl.removeAttribute(attribute.name);
        for (const attribute of parsed.attributes) sourceEl.setAttribute(attribute.name, attribute.value);
        sourceEl.replaceChildren(...[...parsed.childNodes].map(node => doc.importNode(node, true)));
        ensureEmptyEditableFields(sourceEl);
        const nextPreview = rebuildPreviewElement(sourceEl, previewEl, old.ref);
        return {ref: old.ref, sourceEl, previewEl: nextPreview, html: sourceEl.outerHTML, tag: sourceEl.localName};
      }
      function removeBlockByRef(ref) {
        const sourceEl = sourcesById.get(ref);
        const previewEl = previewElementForRef(ref);
        if (previewEl) hostOf(previewEl).remove();
        if (sourceEl) {
          unregisterSubtree(sourceEl);
          sourceEl.remove();
        }
      }
      function reorderPreviewHosts(orderedPreviewEls) {
        const hosts = orderedPreviewEls.map(hostOf);
        const hostSet = new Set(hosts);
        const attached = hosts.filter(host => host.isConnected);
        const current = [...frame.body.children].filter(child => hostSet.has(child) && child.isConnected);
        const index = new Map(current.map((host, position) => [host, position]));
        const seq = attached.map(host => index.get(host)).filter(value => value !== undefined);
        const keep = new Set();
        if (seq.length) {
          const tailsIdx = [], tailsVal = [], prev = Array(seq.length).fill(-1);
          for (let i = 0; i < seq.length; i++) {
            let low = 0, high = tailsVal.length;
            while (low < high) { const mid = (low + high) >> 1; if (tailsVal[mid] < seq[i]) low = mid + 1; else high = mid; }
            if (low > 0) prev[i] = tailsIdx[low - 1];
            tailsVal[low] = seq[i]; tailsIdx[low] = i;
          }
          let at = tailsIdx[tailsIdx.length - 1] ?? -1;
          while (at >= 0) { keep.add(attached[at]); at = prev[at]; }
        }
        for (let i = 0; i < hosts.length; i++) {
          const host = hosts[i];
          if (!host || keep.has(host)) continue;
          const previous = hosts[i - 1];
          if (previous && previous.parentElement === frame.body) {
            if (previous.nextSibling !== host) frame.body.insertBefore(host, previous.nextSibling);
          } else if (!previous) {
            const next = hosts[i + 1];
            if (next && next.parentElement === frame.body) frame.body.insertBefore(host, next);
            else frame.body.append(host);
          } else frame.body.append(host);
        }
      }
      function applyMergeResult(result, current) {
        const oldByRef = new Map(current.map(entry => [entry.ref, entry]));
        const plans = [];
        const used = new Set();
        for (const block of result.blocks) {
          if (block.ref && oldByRef.has(block.ref)) {
            const old = oldByRef.get(block.ref);
            used.add(block.ref);
            if (old.tag === block.tag && old.html === block.html) {
              plans.push({...old, block});
            } else {
              const updated = updateExistingBlock(old, block);
              if (!updated) return null;
              plans.push({...updated, block});
            }
          } else {
            const created = createNewBlock(block.html);
            if (!created) return null;
            plans.push({...created, block});
          }
        }
        for (const old of oldByRef.values()) if (!used.has(old.ref)) removeBlockByRef(old.ref);
        for (const plan of plans) doc.body.append(plan.sourceEl);
        reorderPreviewHosts(plans.map(plan => plan.previewEl));
        return plans;
      }
      function neighborRef(plans, index, direction) {
        for (let at = index + direction; at >= 0 && at < plans.length; at += direction)
          return plans[at]?.ref ?? null;
        return null;
      }
      function insertBlockWithAnchors(html, {afterRef, beforeRef}) {
        const created = createNewBlock(html);
        if (!created) return null;
        const after = afterRef ? previewElementForRef(afterRef) : null;
        const before = beforeRef ? previewElementForRef(beforeRef) : null;
        const afterSource = afterRef ? sourcesById.get(afterRef) : null;
        const beforeSource = beforeRef ? sourcesById.get(beforeRef) : null;
        if (afterSource) afterSource.after(created.sourceEl);
        else if (beforeSource) beforeSource.before(created.sourceEl);
        else doc.body.append(created.sourceEl);
        const host = hostOf(created.previewEl);
        if (after) hostOf(after).after(host);
        else if (before) hostOf(before).before(host);
        else frame.body.append(host);
        return created;
      }
      function anchorEntry(plans, baseIndex) {
        const byBase = new Map();
        for (const plan of plans) if (plan.block?.baseIndex != null) byBase.set(plan.block.baseIndex, plan);
        let after = null, before = null;
        for (const [b, plan] of byBase) {
          if (b < baseIndex && (!after || b > after.baseId)) after = {baseId: b, plan};
          if (b > baseIndex && (!before || b < before.baseId)) before = {baseId: b, plan};
        }
        return {afterRef: after?.plan.ref ?? null, beforeRef: before?.plan.ref ?? null,
          anchorPreview: after?.plan.previewEl ?? before?.plan.previewEl ?? null};
      }
      function moveBlockByRef(ref, {afterRef, beforeRef}) {
        const sourceEl = sourcesById.get(ref);
        const previewEl = previewElementForRef(ref);
        if (!sourceEl || !previewEl) return false;
        const afterSource = afterRef ? sourcesById.get(afterRef) : null;
        const beforeSource = beforeRef ? sourcesById.get(beforeRef) : null;
        if (afterRef === ref || beforeRef === ref) return false;
        if (afterSource) afterSource.after(sourceEl);
        else if (beforeSource) beforeSource.before(sourceEl);
        else doc.body.append(sourceEl);
        const host = hostOf(previewEl);
        const after = afterRef ? previewElementForRef(afterRef) : null;
        const before = beforeRef ? previewElementForRef(beforeRef) : null;
        if (after) hostOf(after).after(host);
        else if (before) hostOf(before).before(host);
        else frame.body.append(host);
        return true;
      }
      mergeExternalHandler = ({baseText, theirsText, sourceLabel = '', time = Date.now()} = {}) => {
        if (!frame?.isConnected) return {ok: false, reason: 'not-bound', blocks: [], merged: [], conflicts: []};
        const base = cardBlockTable(baseText), theirs = cardBlockTable(theirsText);
        if (!base.ok || !theirs.ok) return {ok: false, reason: 'unparseable', blocks: [], merged: [], conflicts: []};
        const current = currentBlockEntries();
        if (!current) return {ok: false, reason: 'mapping', blocks: [], merged: [], conflicts: []};
        const result = mergeCardBlocks(base.blocks, current, theirs.blocks);
        if (!result.ok) return result;
        const plans = applyMergeResult(result, current);
        if (!plans) return {ok: false, reason: 'apply-failed', blocks: [], merged: [], conflicts: []};
        const oldPosition = new Map(current.map((entry, index) => [entry.ref, {
          afterRef: current[index - 1]?.ref ?? null, beforeRef: current[index + 1]?.ref ?? null,
        }]));
        const plansByRef = new Map(plans.map(plan => [plan.ref, plan]));
        const anchorsFor = (entry) => {
          if (entry.resultIndex >= 0) {
            return {afterRef: neighborRef(plans, entry.resultIndex, -1),
              beforeRef: neighborRef(plans, entry.resultIndex, 1)};
          }
          return anchorEntry(plans, entry.baseIndex);
        };
        for (const entry of result.merged) {
          const anchors = anchorsFor(entry);
          const targetPlan = entry.resultIndex >= 0 ? plans[entry.resultIndex] : null;
          Object.assign(entry, {
            target: targetPlan?.previewEl ?? null,
            targetRef: targetPlan?.ref ?? null,
            afterRef: anchors.afterRef ?? null,
            beforeRef: anchors.beforeRef ?? null,
            anchorPreview: anchors.anchorPreview ?? null,
            beforePosition: entry.ref ? oldPosition.get(entry.ref) : null,
            at: time, sourceLabel,
          });
          mergeRecords.set(entry.id, entry);
        }
        for (const conflict of result.conflicts) {
          const anchors = conflict.resultIndex >= 0 ? anchorsFor(conflict) : anchorEntry(plans, conflict.baseIndex);
          const targetPlan = conflict.resultIndex >= 0 && conflict.minePresent ? plans[conflict.resultIndex] : null;
          Object.assign(conflict, {
            target: targetPlan?.previewEl ?? null,
            targetRef: targetPlan?.ref ?? null,
            afterRef: anchors.afterRef ?? null,
            beforeRef: anchors.beforeRef ?? null,
            anchorPreview: targetPlan?.previewEl ?? anchors.anchorPreview ?? null,
            at: time, sourceLabel,
          });
          conflictRecords.set(conflict.id, conflict);
        }
        return {...result, source: serialize(doc)};
      };
      revertMergedHandler = (entryId) => {
        const record = mergeRecords.get(entryId);
        if (!record) return {ok: false};
        const kind = record.kind;
        if (kind === 'add') {
          if (record.targetRef && sourcesById.has(record.targetRef)) removeBlockByRef(record.targetRef);
        } else if (kind === 'delete') {
          const created = insertBlockWithAnchors(record.beforeHtml, {afterRef: record.afterRef, beforeRef: record.beforeRef});
          if (!created) return {ok: false};
        } else {
          const entries = currentBlockEntries() ?? [];
          const old = entries.find(entry => entry.ref === record.targetRef);
          if (!old) return {ok: false};
          if (old.tag !== record.beforeTag || old.html !== record.beforeHtml) {
            const updated = updateExistingBlock(old, {tag: record.beforeTag, html: record.beforeHtml});
            if (!updated) return {ok: false};
          }
          if (kind !== 'modify' && record.beforePosition) {
            moveBlockByRef(record.targetRef, record.beforePosition);
          }
        }
        mergeRecords.delete(entryId);
        return {ok: true, source: serialize(doc), changed: true};
      };
      resolveConflictHandler = (conflictId, choice) => {
        const record = conflictRecords.get(conflictId);
        if (!record) return {ok: false};
        let changed = false;
        if (choice === 'theirs') {
          if (record.theirsPresent) {
            if (record.targetRef && sourcesById.has(record.targetRef)) {
              const entries = currentBlockEntries() ?? [];
              const old = entries.find(entry => entry.ref === record.targetRef);
              if (!old) return {ok: false};
              if (old.tag !== record.theirsTag || old.html !== record.theirsHtml) {
                const updated = updateExistingBlock(old, {tag: record.theirsTag, html: record.theirsHtml});
                if (!updated) return {ok: false};
                changed = true;
              }
            } else {
              const created = insertBlockWithAnchors(record.theirsHtml, {afterRef: record.afterRef, beforeRef: record.beforeRef});
              if (!created) return {ok: false};
              changed = true;
            }
          } else if (record.targetRef && sourcesById.has(record.targetRef)) {
            removeBlockByRef(record.targetRef);
            changed = true;
          }
        }
        conflictRecords.delete(conflictId);
        return {ok: true, source: serialize(doc), changed};
      };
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
