import { callBridge } from '../../core/bridge.js';
import { base64Of } from '../../core/pictures.js';
import { attachmentReferences } from '../../../plugins/card/components.js';
import { currentCardWriteScope } from './card-write.js';
import { isSlideDocument } from './slide-format.js';

// Each editor tab owns its undo history. sessionStorage keeps its staging log across a reload.
const stagingPrefix = 'reduction.card.staged:';
const draftPrefix = 'reduction.card.draft.id:';
const writePrefix = 'reduction.card.write:';

function stagingKey(expectedScope) {
  const scope = currentCardWriteScope();
  return scope && (!expectedScope || expectedScope === scope) ? stagingPrefix + scope : undefined;
}

function stagedIds(key) {
  return new Set(JSON.parse(sessionStorage.getItem(key) || '[]'));
}

function persistIds(key, ids) {
  if (ids.size) sessionStorage.setItem(key, JSON.stringify([...ids]));
  else sessionStorage.removeItem(key);
}

// A persisted draft can outlive the tab. The host also accepts release for an ID already owned by a card.
export function trackedDraftAttachments(scope) {
  if (!scope || !sessionStorage.length) return undefined;
  const ids = [...stagedIds(stagingPrefix + scope)];
  return ids.length ? ids : undefined;
}

function draftReferences(source) {
  if (!source?.includes('data-asset')) return [];
  return attachmentReferences(source);
}

export function restoreDraftAttachments(source, scope, previouslyStaged = []) {
  const key = stagingKey(scope);
  if (!key) return;
  const references = [...previouslyStaged, ...(draftReferences(source) || [])].filter(id => /^[0-9a-f]{32}$/.test(id));
  if (!references.length) return;
  const ids = stagedIds(key);
  for (const id of references) ids.add(id);
  persistIds(key, ids);
}

function releaseConfirmed(id) {
  try { return callBridge('releaseCardAttachment', id) === true; }
  catch { return false; }
}

export function releaseAttachment(id) {
  const key = stagingKey();
  if (!key || !releaseConfirmed(id)) return;
  const ids = stagedIds(key);
  ids.delete(id);
  persistIds(key, ids);
}

// Only discard bytes after the document, undo history and persisted drafts have stopped referring to them.
export function settleAttachments(retained, committedIds = [], expectedScope) {
  if (!sessionStorage.length) return;
  const key = stagingKey(expectedScope);
  if (!key) return;
  const staged = stagedIds(key);
  if (!staged.size) return;
  for (const id of committedIds) staged.delete(id);
  const sources = [...retained];
  for (let i = 0; i < localStorage.length; i++) {
    const name = localStorage.key(i);
    if (!name?.startsWith(draftPrefix) && !name?.startsWith(writePrefix)) continue;
    // Keep staging on an unreadable draft or write receipt until the editor can recover it.
    let value;
    try { value = JSON.parse(localStorage.getItem(name)); } catch { return; }
    const source = name.startsWith(draftPrefix) ? value?.text : value?.content;
    if (typeof source === 'string') sources.push(source);
  }
  const referenced = new Set();
  for (const source of sources) {
    const ids = draftReferences(source);
    if (!ids) return;
    for (const id of ids) referenced.add(id);
  }
  for (const id of staged) {
    if (!referenced.has(id) && releaseConfirmed(id)) staged.delete(id);
  }
  persistIds(key, staged);
}

function convert(attachment) {
  const result = JSON.parse(callBridge('cardComponents', JSON.stringify({attachment})) || '{}');
  if (typeof result.html !== 'string') throw Error(result.error || '无法生成附件组件');
  return result;
}

export function decodeAttachmentText(bytes) {
  const [first, second] = new Uint8Array(bytes, 0, Math.min(bytes.byteLength, 2));
  const encoding = first === 0xff && second === 0xfe ? 'utf-16le'
    : first === 0xfe && second === 0xff ? 'utf-16be' : 'utf-8';
  try {
    const text = new TextDecoder(encoding, {fatal:true}).decode(bytes);
    return text.includes('\0') ? undefined : text;
  } catch (error) {
    if (error instanceof TypeError) return undefined;
    throw error;
  }
}

export function stageOriginalAttachment(name, type, bytes) {
  const key = stagingKey();
  if (!key) throw Error('无法核对暂存附件所属的个人库');
  const id = callBridge('stageCardAttachment', name, type, base64Of(bytes));
  if (!/^[0-9a-f]{32}$/.test(id)) throw Error('原件未保存：' + name);
  try {
    const ids = stagedIds(key);
    ids.add(id);
    persistIds(key, ids);
  } catch (error) {
    callBridge('releaseCardAttachment', id);
    throw error;
  }
  return id;
}

/** The host retains the original bytes. CARD chooses the component and escapes its contents. */
export function componentForFile(file, bytes) {
  const id = stageOriginalAttachment(file.name, file.type, bytes);
  try {
    if (/\.html?$/i.test(file.name)) {
      const source=decodeAttachmentText(bytes);
      if(source && isSlideDocument(source)){
        const block=document.createElement('section');
        block.dataset.cardAttachmentBlock='';
        block.dataset.slides='';
        const link=document.createElement('a');
        link.dataset.asset='a_'+id;
        link.textContent=file.name;
        block.append(link);
        return {id,html:block.outerHTML};
      }
    }
    const attachment = {id, name:file.name, type:file.type};
    let component = convert(attachment);
    if (component.wantsText) {
      const text = decodeAttachmentText(bytes);
      if (text !== undefined) component = convert({...attachment, text});
    }
    return {id, html:component.html};
  } catch (error) {
    releaseAttachment(id);
    throw error;
  }
}

export function insertAttachment(source, component, position) {
  const doc = new DOMParser().parseFromString(source, 'text/html');
  const template = doc.createElement('template');
  template.innerHTML = component.html;
  const block = template.content.firstElementChild;
  if (!block || template.content.childElementCount !== 1) throw Error('CARD 附件组件无效');
  const body = doc.body;
  const placeholder = body.firstElementChild;
  if (body.children.length === 1 && !body.textContent.trim() && placeholder.matches('p:empty') && !placeholder.attributes.length) {
    placeholder.replaceWith(block);
    if (position) position.index = 1;
  } else {
    const index = position ? Math.min(position.index, body.children.length) : body.children.length;
    body.insertBefore(block, body.children[index] || null);
    if (position) position.index = index + 1;
  }
  return {source:'<!doctype html>\n' + doc.documentElement.outerHTML, pdf:block.matches('section[data-pdf-group]')};
}
