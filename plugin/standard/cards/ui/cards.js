import { createTextField } from '../../components/text-field.js';
import { decodeClosedFolders, decodeDraft, decodeConflictReview } from "../../core/host-payload.js";
import { decodeMemoView, decodeShortcuts, decodeCardExportFormats } from '../../core/host-payload.js';
import { setLedgerView } from '../agents/activity.js';
import { renderCardList } from './card-list.js';
import { referenceFromLink } from './document-reference.js';
import { chiefPaperDocument, sourceDocument } from './source-documents.js';
import { readSourceDirectory, readSourceFile } from './source-storage.js';
import { bindSuggestions } from './suggestions.js';
import { storeTranslationParts } from './multilingual-pdf/pdf-translation-storage.js';
import { mountCardPdfs } from './multilingual-pdf/pdf-inline-reader.js';
import { existingPdfAttachments } from './multilingual-pdf/pdf-card-protocol.js';
import { componentForFile, insertAttachment, releaseAttachment, restoreDraftAttachments, settleAttachments, trackedDraftAttachments } from './attachment-insertion.js';
import { openMultilingualPdfDialog } from './multilingual-pdf/multilingual-pdf-dialog.js';
import { planMerge } from './merge.js';
import { currentCardWriteScope, forgetCardWrite, pendingCardWrite, readEditorSnapshot, runCardWrite } from './card-write.js';
import { DockWorkspace } from '../../ui/dock-workspace.js';
import { chooseCard, readCardDirectory } from './folder-menu.js';
import { mountHtml } from '../../components/html/index.js';
import { copyPublicCard } from '../../components/html/source.js';
import { htmlFields } from './html-fields.js';
import { callBridge } from '../../core/bridge.js';
import { LEDGER_CARD, state } from '../../core/state.js';
import * as ui from '../../ui/ui.js';

// Memo cards: each is a text collecting one kind of information over time. The app keeps
// them. The list shows their names and nothing else; an open card takes the whole screen,
// first to be read, and on request to be edited.

/** The review card for to-dos: written by the program, drawn by the page from the memo plugin. */
const PLAN_CARD = '计划';

/** The cards-alone pane's way back is the split mark alone; its name stays on the button for reading aloud. */

/** What the open card page is doing: 'closed', 'read', 'edit', 'new' or 'source'. */
let mode = 'closed';
let sourceView = null;
let disposeSource;
// The computer's cards-alone view shows the queue even when a card was open in the split view.
let queueOnly = false;
const OPEN_CARD_KEY = 'reduction.openCard';
const PAGE_KEY = 'reduction.lastPage';
const CARD_DRAFT_PREFIX = 'reduction.card.draft.id:';

export function restoreView() {
  const cardId = localStorage.getItem(OPEN_CARD_KEY);
  if (cardId && exists(cardId)) openDocument({ kind: 'card', name: cardId }, { activatePage: false });
  if (localStorage.getItem(PAGE_KEY) === 'cards') ui.showPage('cards');
  if (pendingCardWrite(CARD_DRAFT_PREFIX)) {
    ui.showPage('cards');
    newCard();
  } else if (cardId && mode === 'read' && pendingCardWrite(CARD_DRAFT_PREFIX + cardId)) {
    editCard();
  }
}


function load() {
  const cards = readCardDirectory();
  if (cards === undefined) return;
  state.cards = cards;
}

function exists(name) {
  return state.cards.some(card => card.id === name);
}

import { chooseCardDestination, deleteCardWithReceipt, openCardTrash } from './card-lifecycle.js';

function cardPath(id = state.cardName) {
  return state.cards.find(card => card.id === id)?.name || '';
}

const CLOSED_KEY = 'reduction_closed_folders';

let cardWorkspace;
const workspaceDialog = document.getElementById('cardWorkspace');
const addWindow = document.getElementById('dockAdd');

function openTaskOriginalLink(event, href) {
  const type = href?.startsWith('#chief-report=') ? 'open-chief-report' :
    href?.startsWith('#task-original=') ? 'open-task-original' : undefined;
  if (!type) return false;
  if (event.isTrusted) window.dispatchEvent(new CustomEvent(type,{detail:href}));
  return true;
}

function refreshWindow(name, target) {
  if (name === LEDGER_CARD && document.getElementById('openChief')) {
    window.dispatchEvent(new CustomEvent('mount-staff-directory',{detail:target}));
    return;
  }
  if (name === PLAN_CARD) { renderPlan(target); return; }
  const text = String(callBridge('readCard', name) || '');
  if (target.cardSource === text) return;
  target.cardSource = text;
  const previous = target.querySelector('iframe')?.contentDocument?.scrollingElement?.scrollTop || 0;
  mountHtml(target, text, doc => {
    if (doc.scrollingElement) doc.scrollingElement.scrollTop = previous;
    mountCardPdfs(doc,{host:target});
    doc.addEventListener('click', event => {
      const link=event.target.closest('a');
      if (!link) return;
      event.preventDefault();
      if (openTaskOriginalLink(event,link.getAttribute('href')) && event.isTrusted) workspaceDialog.close();
    });
  }, name);
}
function refreshWorkspace(changed) {
  if (!workspaceDialog.open || !cardWorkspace) return;
  for (const [name, body] of cardWorkspace.views) {
    if (!exists(name)) cardWorkspace.remove(name);
    else if (!changed || changed.has('') || changed.has(name)) refreshWindow(name, body);
  }
}
function chooseWindow() {
  load();
  if (!state.cards.length) { ui.toast('还没有卡片'); return; }
  chooseCard(addWindow, '', state.cards.filter(card => card.name !== LEDGER_CARD), name => cardWorkspace.open(name));
}
function openWorkspace(current) {
  load();
  workspaceDialog.showModal();
  if (!cardWorkspace) {
    cardWorkspace = new DockWorkspace(document.getElementById('dockHost'), {
      storageKey: 'reduction.cardWorkspace.v1', available: exists,
      title: name => state.cards.find(card => card.id === name)?.label || cardPath(name), mount: refreshWindow
    });
  }
  refreshWorkspace();
  if (current && exists(current)) cardWorkspace.open(current);
  cardWorkspace.arrange();
  if (!cardWorkspace.root || (current && cardWorkspace.views.size === 1 && state.cards.length > 1)) chooseWindow();
}
addWindow.onclick = chooseWindow;
document.getElementById('dockDone').onclick = () => workspaceDialog.close();
document.getElementById('openCardWorkspace').onclick = () => openWorkspace();
document.getElementById('compareCards').onclick = () => openWorkspace(state.cardName);
const organizeCard = document.getElementById('cardOrganize');
organizeCard.onclick = () => {
  if (!saveBeforeCardAction()) return;
  if (state.cardName) window.dispatchEvent(new CustomEvent('organize-open-card', {detail:{name:state.cardName}}));
};

function closedFolders() {
  try { return new Set(decodeClosedFolders(JSON.parse(localStorage.getItem(CLOSED_KEY) ?? '[]'), 'closedFolders')); } catch (_) { return new Set(); }
}

/** A card's name is a path: every "/" in it is a folder, to any depth; a card with none is at the top. */
function placeOf(name) {
  const at = name.lastIndexOf('/');
  return at < 0 ? { folder: '', leaf: name } : { folder: name.slice(0, at), leaf: name.slice(at + 1) };
}

/**
 * Where the open card is, written beside the tabs: the list, its folders, and then its own name.
 * Each step before the name is a way back to the list — the first to the whole of it, a folder to
 * the list with that folder open. The tabs only change the page: they leave the card as it is.
 * [instead] stands in for a name that is not there yet, as for a card being made.
 */
function setTitle(reference, instead = '') {
  const selected = state.cards.find(item => item.id === reference);
  const name = selected?.label || selected?.name || reference;
  const crumbs = document.getElementById('cardCrumbs');
  crumbs.innerHTML = '';
  crumbs.title = name || '';
  const mark = (folder) => {
    const sign = document.createElement('button');
    sign.setAttribute('aria-label', '选择' + (folder || '全部') + '下的卡片');
    sign.addEventListener('click', () => browse(sign, folder));
    sign.className = 'crumb crumb-mark';
    sign.textContent = '›';
    return sign;
  };
  function browse(anchor, folder) {
    if (listDirty) load();
    chooseCard(anchor, folder, state.cards.filter(card => card.name !== LEDGER_CARD), name => {
      if (name === state.cardName) return;
      openDocument({ kind: 'card', name }, { saveDraft: true, activatePage: false });
    });
  }
  const parts = instead ? [] : (name || '').split('/');
  const leaf = instead || (parts.pop() || '');
  let path = '';
  for (const part of parts) {
    const parent = path;
    path = path ? path + '/' + part : part;
    const here = path;
    const step = document.createElement('button');
    step.className = 'crumb';
    step.textContent = part;
    step.addEventListener('click', () => browse(step, here));
    crumbs.append(mark(parent), step);
  }
  const card = selected;
  const canRename = card && !card.locked && name !== PLAN_CARD && !instead;
  const last = document.createElement(canRename ? 'button' : 'span');
  if (canRename) {
    last.title = '编辑卡片路径';
    last.addEventListener('click', () => {
      const input = createTextField();
      input.className = 'crumb-rename';
      input.setAttribute('aria-label', '卡片路径');
      input.maxLength = ui.els.cardNameInput.maxLength;
      input.value = name;
      last.replaceWith(input);
      input.focus();
      input.setSelectionRange(name.lastIndexOf('/') + 1, name.length);
      input.addEventListener('keydown', event => {
        if (event.isComposing) return;
        if (event.key === 'Escape') input.value = name;
        if (event.key === 'Enter' || event.key === 'Escape') input.blur();
      });
      input.addEventListener('blur', () => {
        const value = input.value.trim();
        input.replaceWith(last);
        if (!value || value === name || state.cardName !== reference) return;
        editCard();
        if (mode !== 'edit') return;
        ui.els.cardNameInput.value = value;
        recordInput();
        autoSave();
      }, {once:true});
    });
  }
  last.className = 'crumb here';
  last.textContent = leaf;
  crumbs.append(mark(path), last);
  // The end of a path is what tells one card from another: when it does not all fit, that end is what shows.
  crumbs.scrollLeft = crumbs.scrollWidth;
}

/** Back to the list, with [folder] and the folders it lies in open and in view; a blank [folder] is the list as it stands. */
function backToFolder(folder) {
  if (!canLeaveDocument(true)) return;
  const closed = closedFolders();
  let path = '';
  for (const part of folder.split('/').filter(Boolean)) {
    path = path ? path + '/' + part : part;
    closed.delete(path);
  }
  localStorage.setItem(CLOSED_KEY, JSON.stringify(Array.from(closed)));
  show('closed');
  renderList();
  const head = Array.from(document.querySelectorAll('#cardList .card-folder')).find((el) => el.dataset.folder === folder);
  if (head) head.scrollIntoView({ block: 'start' });
}

const SOURCE_OPEN_KEY = 'reduction.openSourceDirectories';

let listDirty = false;
function refreshListIfNeeded() {
  if (!listDirty) return;
  load();
  renderList();
}

function renderList() {
  listDirty = false;
  const closed=closedFolders();
  let openedSources;
  try { openedSources=new Set(decodeClosedFolders(JSON.parse(localStorage.getItem(SOURCE_OPEN_KEY) || '[]'),'sourceFolders')); }
  catch { openedSources=new Set(); }
  renderCardList(ui.els.cardList, state.cards, decodeShortcuts(JSON.parse(callBridge('cardSourceShortcuts') ?? '[]'), 'shortcuts'),
    closed, { openDocument: reference => openDocument(reference, { saveDraft: true, activatePage: false }),
      readDirectory: readSourceDirectory, openedSources, rememberFolders() {
      localStorage.setItem(CLOSED_KEY,JSON.stringify([...closed]));
      localStorage.setItem(SOURCE_OPEN_KEY,JSON.stringify([...openedSources]));
    } });
  ui.refreshCardLibrarySync();
}

const locateSourceButton = document.getElementById('cardLocate');
locateSourceButton.onclick = () => {
  if (!sourceView?.info.folder) return;
  const { folder, relative } = sourceView.info;
  if (callBridge('showCardSource', folder, relative) !== true) ui.toast('此设备无法定位该文件');
};

function show(next) {
  const closed = next === 'closed' && mode !== 'closed';
  if (mode === 'source' && next !== 'source') {
    disposeSource?.();
    disposeSource = undefined;
    sourceView = null;
  }
  mode = next;
  if (next === 'closed' && ui.cardPaneActive()) refreshListIfNeeded();
  if (closed || next === 'new') localStorage.removeItem(OPEN_CARD_KEY);
  else if (next !== 'closed' && state.cardName) localStorage.setItem(OPEN_CARD_KEY, state.cardName);
  const editing = mode === 'edit' || mode === 'new';
  // An open card takes the place of the list under the tabs; the tabs, and the way back to speech, stay.
  // On a computer the same card sits in its own pane while the conversation stays in the other.
  const alone = queueOnly && ui.effectivePaneLayout() === 'cards';
  const open_ = mode !== 'closed';
  const source = mode === 'source';
  const pane = ui.cardPaneActive();
  ui.els.cardPage.classList.toggle('hidden', alone || !open_ || !pane);
  ui.els.cardsPage.classList.toggle('hidden', alone ? !pane : (open_ || !pane));
  document.getElementById('cardCrumbs').classList.toggle('hidden', alone || !open_ || !pane);
  if (alone) refreshListIfNeeded();
  if (open_) document.getElementById('cardCrumbs').scrollLeft = 1e6;
  const plan = state.cardName === PLAN_CARD && mode === 'read';
  const ledger = mode === 'read' && state.cardName === LEDGER_CARD && !alone && pane;
  const liveLedger = setLedgerView(ledger);
  ui.els.cardPlan.classList.toggle('hidden', !plan);
  ui.els.cardBody.classList.toggle('hidden', source ? false : (plan || liveLedger));
  ui.els.cardEditor.classList.toggle('hidden', !editing);
  // A card the program writes can be read, copied and floated, not edited.
  const open = state.cards.find((card) => card.id === state.cardName) || {};
  const locked = open.locked === true;
  setTitle(mode === 'new' ? '' : source ? sourceView.info.relative : state.cardName, mode === 'new' ? '新卡片' : '');
  ui.els.cardFloat.classList.toggle('hidden', source || mode === 'new' || state.cardName === LEDGER_CARD);
  document.getElementById('compareCards').hidden = source || mode === 'new';
  organizeCard.hidden = !state.cardName || !document.documentElement.classList.contains('desktop-client');
  // Keep the clicked passage in place when entering the editor changes the available actions.
  for (const button of [presentCard, suggestionsButton]) {
    button.hidden = (mode !== 'read' && mode !== 'edit') || state.cardName === LEDGER_CARD || state.cardName === PLAN_CARD;
    button.disabled = mode === 'edit';
    button.title = button.disabled ? '阅读卡片时可用' : '';
  }
  ui.els.cardFloat.textContent = callBridge('floatingCard') === state.cardName ? '取消悬浮' : '悬浮';
  ui.els.cardAttach.classList.toggle('hidden', source || locked);
  document.getElementById('cardPdf').hidden = source || locked || plan || ledger;
  // The name can be changed while editing: that is also how a card is moved into a folder.
  ui.els.cardNameField.classList.toggle('hidden', mode !== 'new');
  if (mode === 'read') ui.els.cardNameInput.value = cardPath();
  ui.els.cardCopy.classList.toggle('hidden', source);
  ui.els.cardDelete.classList.toggle('hidden', source || mode === 'new' || locked);
  document.getElementById('cardMove').hidden = source || mode === 'new' || locked;
  const exportMenu = /** @type {HTMLSelectElement} */ (document.getElementById('cardExport'));
  exportMenu.closest('label').classList.toggle('hidden', !state.cardName);
  if (state.cardName && exportMenu.options.length === 1) {
    const raw = callBridge('cardExportFormats');
    if (raw) {
      for (const route of decodeCardExportFormats(JSON.parse(raw), 'cardExportFormats')) {
        exportMenu.add(new Option(route.label, route.format));
      }
    }
    exportMenu.disabled = exportMenu.options.length === 1;
  }
  document.getElementById('cardSourceEdit').hidden = !source || !sourceView.edit;
  if (!source) sourceReader.hidden = true;
  locateSourceButton.classList.toggle('hidden', !source || !sourceView.info.folder);
}

function renderOpenCard() {
  setTitle(state.cardName);
  if (state.cardName === LEDGER_CARD && setLedgerView(ui.cardPaneActive() && !(queueOnly && ui.effectivePaneLayout() === 'cards'))) return;
  if (state.cardName === PLAN_CARD) {
    renderPlan();
    return;
  }
  ui.els.cardPlan.classList.add('hidden');
  ui.els.cardBody.classList.remove('hidden');
  const text = String(callBridge('readCard', state.cardName) || '').trim();
  const frame = ui.els.cardBody.querySelector('iframe');
  if (!frame?.boundForEditing && frame?.contentDocument && frame.cardName === state.cardName && frame.cardSource === text) {
    frame.contentDocument.dispatchEvent(new Event('card-suggestions-changed'));
    return;
  }
  const editor = createCardEditor(text);
  renderHtmlCard(ui.els.cardBody, editor.html, undefined, text, editor);

  const mounted = ui.els.cardBody.querySelector('iframe');
  if (mounted) {
    mounted.preparedEditor = editor;
    mounted.cardName = state.cardName;
    mounted.cardSource = text;
  }
  ui.els.cardBody.scrollTop = 0;
}

const livePane = document.getElementById('cardLivePreview');
const sourcePane = document.getElementById('cardText');
function launchPdf(groupId, attachment, page) {
  if (mode === 'source') return;
  const editableCard = () => {
    const card = state.cards.find(item => item.id === state.cardName);
    return mode === 'new' || (card && !card.locked);
  };
  const writable = editableCard();
  if (writable && !editing()) editCard();
  const name = state.cardName;
  const draftName = mode === 'new' && ui.els.cardNameInput.value.trim();
  const readSource = () => editing() ? sourcePane.value : String(callBridge('readCard', name) || '');
  const parse = () => new DOMParser().parseFromString(readSource(), 'text/html');
  const find = doc => [...doc.querySelectorAll('section[data-pdf-group]')].find(el => el.dataset.pdfGroup === groupId);
  const doc = parse();
  let group = groupId && find(doc);
  if (groupId && !group) return;
  let saved = group?.outerHTML;
  if (!group) {
    group = doc.createElement('section');
    groupId = group.dataset.pdfGroup = crypto.randomUUID();
  }
  openMultilingualPdfDialog(group, attachment, page, writable && editing() ? next => {
    if (!editing() || !editableCard() || (state.cardName !== name && cardPath() !== draftName))
      throw Error('卡片已切换或锁定，请重新打开');
    const current = parse();
    const previous = find(current);
    if (previous?.outerHTML !== saved) throw Error('组件已有其他修改，请重新打开');
    if (previous) previous.replaceWith(next.cloneNode(true));
    else current.body.append(next.cloneNode(true));
    saved = next.outerHTML;
    sourcePane.value = '<!doctype html>\n' + current.documentElement.outerHTML;
    recordInput();
  } : null, existingPdfAttachments(doc));
}
document.getElementById('cardPdf').onclick = () => {
  if (!editing()) editCard();
  if (!editing()) return;
  const picker = document.createElement('input');
  picker.type = 'file'; picker.accept = 'application/pdf,.pdf';
  picker.onchange = () => attachFiles([...picker.files]);
  picker.click();
};

function mountReadingBlocks(doc, target) {
  const name = state.cardName;
  const writable = () => {
    const card = state.cards.find(item => item.id === state.cardName);
    return mode === 'new' || (card && !card.locked && mode !== 'source');
  };
  mountCardPdfs(doc, {
    host: target,
    editNotes: launchPdf,
    save: writable() ? ({group, reference, index}, ref, details, pages) => {
      if (state.cardName !== name || !writable()) throw Error('卡片已切换或锁定');
      if (!editing()) editCard();
      if (!editing()) throw Error('卡片不可编辑');
      htmlEditor.updateReadOnlyBlock(source => {
        const container = group
          ? [...source.querySelectorAll('section[data-pdf-group]')].find(el => el.dataset.pdfGroup === group)
          : [...source.querySelectorAll('img[data-attachment]')].filter(el => el.dataset.attachment === reference)[index]?.parentElement;
        if (!container || (group && ![...container.querySelectorAll('a[data-attachment]')].some(a => a.dataset.attachment === ref)))
          throw Error('原 PDF 已从卡片移除');
        if ([...container.children].some(el => el.dataset.pdfTranslation === ref)) throw Error('此版本已有译文，请重新打开');
        const translated = source.documentElement.outerHTML.length + details.outerHTML.length > 55000
          ? storeTranslationParts(source, ref, pages) : details;
        container.append(source.importNode(translated,true));
      });
      autoSave();
      if (localStorage.getItem(draftKey())) throw Error('译文已保存在本机草稿，请核对卡片保存状态');
    } : null
  });
}
let htmlEditor = null;
const suggestionsButton = document.getElementById('cardSuggestions');
const presentCard = document.getElementById('cardPresent');
function renderHtmlCard(target, text, pictureIndex, authored, preparedEditor) {
  const card = state.cardName;
  if (target === ui.els.cardBody) {
    presentCard.onclick = () => {
      const dialog = document.createElement('dialog');
      dialog.setAttribute('aria-label', '逐页演示');
      const frame = document.createElement('iframe');
      frame.title = '演示内容';
      frame.style.cssText = 'display:block;width:85vw;height:75vh;border:0';
      frame.onload = () => frame.contentWindow.showOverlayCard(state.cardName, text, true);
      frame.src = 'card-render.html';
      dialog.append(frame);
      for (const [label, direction] of [['上一页', -1], ['下一页', 1], ['关闭', 0]]) {
        const button = document.createElement('button');
        button.textContent = label;
        button.onclick = () => direction ? frame.contentWindow.turnCardPage?.(direction) : dialog.close();
        dialog.append(button);
      }
      dialog.onclose = () => dialog.remove();
      document.body.append(dialog);
      dialog.showModal();
    };
  }
  const positionKey = state.cardName && 'reduction.cardScroll.' + state.cardName;
  const pane = target === ui.els.cardBody ? livePane : target;
  ui.els.cardBody.querySelector(':scope > .card-margin-notes')?.remove();
  mountHtml(pane, text, doc => {
    preparedEditor?.bindCopies(doc);
    if (target === ui.els.cardBody && mode === 'read') {
      bindSuggestions(doc, state.cardName, suggestionsButton);
    }
    bindFileDrop(doc);
    doc.addEventListener('keydown', event => {
      if (event.altKey && !event.ctrlKey && !event.metaKey && !event.shiftKey &&
          (event.key === 'ArrowUp' || event.key === 'ArrowDown')) {
        event.preventDefault();
        doc.scrollingElement.scrollBy({top:event.key === 'ArrowDown' ? 1 : -1, behavior:'instant'});
      } else browseAdjacentCard(event);
    });
    mountReadingBlocks(doc,pane);
    doc.defaultView.frameElement.cardReady = true;
    doc.addEventListener('click', event => {
      const pdfLink = event.target.closest('section[data-pdf-group] a[data-attachment]');
      if (pdfLink) {
        event.preventDefault();
        if (event.isTrusted) launchPdf(pdfLink.closest('section').dataset.pdfGroup, pdfLink.dataset.attachment, Number(pdfLink.dataset.page) || 1);
        return;
      }
      const link = event.target.closest('a');
      if (link) {
        event.preventDefault();
        const ref=link.getAttribute('href') || '';
        if(openTaskOriginalLink(event,ref)) return;
        if(ref.startsWith('#card=')){
          if(event.isTrusted)openReference(ref);
          return;
        }
        if (link.hasAttribute('data-path')) {
          if (event.isTrusted && !callBridge('revealCardPath', link.dataset.path)) window.alert('此设备无法定位该路径');
          return;
        }
        if (link.hasAttribute('data-attachment')) {
          if (event.isTrusted) {
            ui.toast('选择「ZIP」可取回这张卡的原件');
            const menu = document.getElementById('cardExport');
            menu.focus();
            try { menu.showPicker?.(); } catch { /* Keyboard users can open the focused select. */ }
          }
          return;
        }
        if (event.isTrusted && /^https?:\/\//i.test(link.getAttribute('href') || '')) window.open(link.href, '_blank', 'noopener,noreferrer');
      } else if (event.target.closest('audio,video,img')) return;
      else if (editing() || target === livePane || mode === 'source') return;
      else if (!doc.getSelection()?.toString()) {
        const heading = event.target.closest('h1,h2,h3,h4,h5,h6');
        const field = event.target.closest('[data-reduction-field]');
        if (field || !heading) {
          const caret = doc.caretRangeFromPoint(event.clientX, event.clientY);
          editCard();
          if (editing() && field?.isContentEditable && caret && field.contains(caret.startContainer)) {
            field.focus({preventScroll:true});
            const selection = doc.getSelection();
            selection.removeAllRanges(); selection.addRange(caret);
          }
          return;
        }
        editCard({
          index: [...doc.querySelectorAll(heading.localName)].indexOf(heading),
          tag: heading.localName, text: heading.textContent,
          screenTop: doc.defaultView.frameElement.getBoundingClientRect().top + heading.getBoundingClientRect().top
        });
      }
    });
    if (target === livePane) {
      // Attachment dimensions arrive after iframe load. Keep the requested viewport
      // instead of letting Chromium anchor it to a paragraph below a loading image.
      doc.documentElement.style.overflowAnchor = 'none';
      htmlEditor.bind(doc);
      doc.defaultView.frameElement.boundForEditing = true;
      if (pictureIndex && typeof pictureIndex === "object") {
        if (pictureIndex.left === undefined) doc.defaultView.focus();
        doc.scrollingElement.scrollLeft = pictureIndex.left || 0;
        doc.scrollingElement.scrollTop = pictureIndex.scroll;
      } else if (pictureIndex !== undefined) {
        const picture = doc.querySelector('[data-card-picture="' + pictureIndex + '"]');
        picture?.scrollIntoView({block:'nearest'});
        picture?.dispatchEvent(new MouseEvent('click',{bubbles:true}));
      }
    }
    if (positionKey) {
      const viewport = doc.scrollingElement;
      const visible = () => doc.defaultView?.frameElement?.getClientRects().length &&
        target.offsetHeight && (editing() || mode === 'read');
      const stored = Number(localStorage.getItem(positionKey)) || 0;
      const top = pictureIndex?.scroll ?? stored;
      let restoring = pictureIndex === undefined || typeof pictureIndex === 'object';
      const heading = pictureIndex?.heading;
      const anchor = heading && doc.querySelectorAll(heading.tag)[heading.index];
      const anchored = anchor && anchor.textContent === heading.text;
      let restoredTop = viewport.scrollTop;
      const restore = () => {
        if (!restoring || !visible()) return;
        if (anchored) {
          const frameTop = doc.defaultView.frameElement.getBoundingClientRect().top;
          viewport.scrollTop += frameTop + anchor.getBoundingClientRect().top - heading.screenTop;
        } else viewport.scrollTop = top;
        restoredTop = viewport.scrollTop;
      };
      const finish = () => { restoring = false; observer.disconnect(); };
      const observer = new ResizeObserver(restore);
      if (restoring) {
        doc.documentElement.style.overflowAnchor = 'none';
        observer.observe(doc.body);
        observer.observe(doc.documentElement);
        restore();
        for (const event of ['wheel','touchstart','pointerdown','keydown']) {
          doc.addEventListener(event, finish, {once:true, capture:true, passive:true});
        }
      }
      doc.addEventListener('scroll', () => {
        if (restoring && viewport.scrollTop !== restoredTop) finish();
        if (visible() && (!restoring || anchored || viewport.scrollTop === top))
          localStorage.setItem(positionKey, String(viewport.scrollTop));
      }, {passive:true});
      doc.defaultView.addEventListener('pagehide', finish, {once:true});
    }
  }, card, {readCopy: () => ({
    card, source: state.cardName === card && editing() ? sourcePane.value : authored ?? text
  })});
}

/**
 * The review card: today, later, no date. Each to-do is a row with its time and state; a
 * tap finishes it, another opens it again. When the reminders cannot work as they should,
 * the card says so and offers the two permissions instead of promising anything.
 */
function renderPlan(plan = ui.els.cardPlan) {
  if (plan === ui.els.cardPlan) {
    ui.els.cardBody.classList.add('hidden');
    plan.classList.remove('hidden');
  }
  let data;
  try {
    data = decodeMemoView(JSON.parse(callBridge('memoView')), 'memoView');
  } catch (_) {
    plan.textContent = '无法读取备忘卡数据';
    return;
  }
  plan.innerHTML = '';

  const reminders = data.reminders;
  if (!reminders) {
    const warning = document.createElement('div');
    warning.className = 'plan-warning';
    warning.textContent = '这台设备只显示待办，不会发送系统提醒。';
    plan.appendChild(warning);
  } else if (!reminders.exact || !reminders.notify) {
    const warning = document.createElement('div');
    warning.className = 'plan-warning';
    const lines = [];
    if (!reminders.notify) lines.push('通知权限没有打开：早上不会弹出当天的提醒。');
    if (!reminders.exact) lines.push('没有精确闹钟权限：早上的提醒可能晚一些，也可能在省电时被推迟。');
    lines.push('这两种情况下，App 被系统杀掉后不能保证还会提醒；计划卡片本身始终准确。');
    warning.textContent = lines.join('');
    const actions = document.createElement('div');
    actions.className = 'plan-actions';
    if (!reminders.notify) actions.appendChild(planButton('打开通知权限', () => callBridge('askForNotifications')));
    if (!reminders.exact) actions.appendChild(planButton('允许精确闹钟', () => callBridge('askForExactAlarms')));
    warning.appendChild(actions);
    plan.appendChild(warning);
  }

  const blocks = [
    ['今天', data.today],
    ['未来', data.future],
    ['没日期', data.undated],
  ];
  for (const [title, items] of blocks) {
    const head = document.createElement('div');
    head.className = 'plan-head';
    head.textContent = title;
    plan.appendChild(head);
    if (!Array.isArray(items) || !items.length) {
      const empty = document.createElement('div');
      empty.className = 'plan-empty';
      empty.textContent = '（没有）';
      plan.appendChild(empty);
      continue;
    }
    for (const item of items) plan.appendChild(planRow(item));
  }
}

function planButton(label, onTap) {
  const button = document.createElement('button');
  button.className = 'secondary-btn plan-btn';
  button.textContent = label;
  button.addEventListener('click', () => {
    onTap();
    ui.toast('设置好后回到这里，状态会自动更新');
  });
  return button;
}

function planRow(item) {
  const row = document.createElement('button');
  row.className = 'plan-row' + (item.done ? ' done' : '') + (item.overdue ? ' overdue' : '');
  const box = document.createElement('span');
  box.className = 'plan-box';
  box.textContent = item.done ? '✓' : '';
  const text = document.createElement('span');
  text.className = 'plan-text';
  text.textContent = item.text;
  const when = document.createElement('span');
  when.className = 'plan-when';
  when.textContent = item.overdue ? (item.due ? item.due + ' · 已过期' : '已过期') : (item.due || 'empty');
  row.append(box, text, when);
  row.addEventListener('click', () => {
    if (callBridge('setMemoDone', item.id, !item.done) !== true) {
      ui.toast('改不了这一条');
      return;
    }
    renderPlan();
  });
  return row;
}

/** The to-dos changed in the app: the plan card follows if it is open. */
export function onMemosChanged() {
  if (workspaceDialog.open && cardWorkspace?.views.has(PLAN_CARD)) renderPlan(cardWorkspace.views.get(PLAN_CARD));
  if (mode === 'read' && state.cardName === PLAN_CARD) renderPlan();
}

export function loadCards() {
  load();
  renderList();
}

/** Refreshes the list and the card already being read. */
let changeFrame = 0;
const pendingChanges = new Set();
document.addEventListener('visibilitychange', () => {
  if (document.visibilityState === 'visible') onChanged();
});

export function onChanged(name = '') {
  pendingChanges.add(name);
  listDirty = true;
  if (changeFrame) return;
  changeFrame = requestAnimationFrame(() => {
    changeFrame = 0;
    const currentChanged = pendingChanges.has('') || pendingChanges.has(state.cardName);
    if (workspaceDialog.open) { load(); refreshWorkspace(pendingChanges); }
    pendingChanges.clear();
    if (mode === 'closed') {
      if (ui.cardPaneActive()) refreshListIfNeeded();
    } else if (currentChanged) refreshOpenCard();
  });
}

function refreshOpenCard() {
  load();
  if (mode === 'edit' && !exists(state.cardName) && !hasUnsavedCardDraft()) {
    show('closed');
    return;
  }
  if (mode === 'read') {
    if (exists(state.cardName)) renderOpenCard();
    else show('closed');
  }
  if (mode === 'edit' && exists(state.cardName)) {
    if (pendingCardWrite(draftKey())) {
      showWriteRetry();
      show(mode);
      return;
    }
    const snapshot = readEditorSnapshot(state.cardName);
    const latest = snapshot?.content ?? callBridge('readCard', state.cardName);
    const path = snapshot?.path ?? cardPath();
    const pending = hasUnsavedCardDraft();
    const draftIncluded = pending && ui.els.cardNameInput.value === path &&
      typeof latest === 'string' && includesDraftWithFigures(latest, sourcePane.value);
    if (typeof latest === 'string' && (!pending || draftIncluded)) {
      const bodyChanged = latest !== original.text;
      if (draftIncluded) {
        localStorage.removeItem(draftKey());
        activeReview = null;
        saveStatus('已保存');
      }
      ui.els.cardNameInput.value = path;
      original = snapshot ? editorBase(snapshot) : {text:latest, path};
      if (bodyChanged || draftIncluded) {
        ui.els.cardText.value = latest;
        resetUndo();
        refreshDraftPreview();
      }
    }
  }
  if (mode !== 'closed') show(mode);
}

export function openReference(ref) {
  const reference = referenceFromLink(ref);
  if (reference === null) ui.toast('卡片链接无效');
  return reference?.kind === 'card' ? openLinkedCard(reference.name) : false;
}

export function openLinkedCard(reference, options = {}) {
  if (reference === LEDGER_CARD && document.getElementById('openChief'))
    return openDocument({kind:'card',name:LEDGER_CARD},options);
  try {
    const id = callBridge('resolveCardLink',reference);
    if (id) return openDocument({kind:'card',name:id},options);
  } catch (_) { /* An ambiguous or unavailable reference cannot select a different card. */ }
  ui.toast('这张卡片已删除或链接无法定位');
  return false;
}

const sourceReader = document.getElementById('cardSourceReader');
const sourceReaderKey = () => 'reduction.documentReader.' + sourceView.info.format;

function renderSourceView() {
  ui.els.cardPlan.classList.add('hidden');
  ui.els.cardBody.classList.remove('hidden');
  ui.els.cardBody.querySelector(':scope > .card-margin-notes')?.remove();
  disposeSource?.();
  let preferred;
  try { preferred = localStorage.getItem(sourceReaderKey()); } catch (_) {}
  const { options, selected, fallbackLabel, dispose } = sourceView.open(livePane, preferred);
  sourceReader.replaceChildren(...options.map(({ label, id }) => new Option(label, id)));
  sourceReader.value = selected;
  sourceReader.hidden = options.length < 2;
  disposeSource = dispose;
  if (fallbackLabel) {
    const status = document.createElement('p');
    status.setAttribute('role', 'status');
    status.textContent = '所选阅读器不可用，正在使用' + fallbackLabel + '。';
    livePane.prepend(status);
  }
  ui.els.cardBody.scrollTop = 0;
}

sourceReader.addEventListener('change', () => {
  if (!sourceView) return;
  try { localStorage.setItem(sourceReaderKey(), sourceReader.value); } catch (_) {}
  renderSourceView();
});

function mountedDocument(folder, relative) {
  const info = readSourceFile(folder, relative);
  if ('error' in info) {
    ui.toast(info.error || '读不了这个文件');
    return null;
  }
  return sourceDocument(info);
}

document.getElementById('cardSourceEdit').addEventListener('click', () => {
  const selected = sourceView;
  selected?.edit?.(() => {
    if (sourceView !== selected) return;
    openDocument({ kind: 'source', folder: selected.info.folder, relative: selected.info.relative },
      { activatePage: false });
    ui.toast('文件已保存');
  });
});

/**
 * @param {import('./document-reference.js').DocumentReference} reference
 * @param {{saveDraft?: boolean, activatePage?: boolean}} options
 */
export function openDocument(reference, options = {}) {
  const { saveDraft = false, activatePage = true } = options;
  if (!canLeaveDocument(saveDraft)) return false;
  if (reference.kind !== 'card') {
    const view = reference.kind === 'paper' ? chiefPaperDocument(reference) : mountedDocument(reference.folder, reference.relative);
    if (!view) return false;
    sourceView = view;
    state.cardName = '';
    queueOnly = false;
    show('source');
    renderSourceView();
    if (activatePage) ui.showPage('cards');
    return true;
  }
  let name = reference.name;
  if (name === LEDGER_CARD && document.getElementById('openChief')) {
    window.dispatchEvent(new Event('open-staff-directory'));
    return true;
  }
  if (listDirty || !exists(name)) load();
  if (!exists(name)) {
    const matches = state.cards.filter(card => card.name === name);
    if (matches.length === 1) name = matches[0].id;
    else if (matches.length > 1) { ui.toast('有多张同名卡片，请从目录选择'); return false; }
  }
  if (!exists(name)) {
    ui.toast('找不到这张卡片');
    return false;
  }
  queueOnly = false;
  state.cardName = name;
  show('read');
  renderOpenCard();
  if (activatePage) ui.showPage('cards');
  return true;
}

function browseAdjacentCard(event) {
  if (event.target.closest?.('#runProgress')) return;
  if (event.key !== 'ArrowLeft' && event.key !== 'ArrowRight') return;
  if (event.defaultPrevented || event.isComposing || event.repeat ||
      event.altKey || event.ctrlKey || event.metaKey || event.shiftKey) return;
  if (event.target.isContentEditable || event.target.closest?.('input, textarea, select, video, audio, [role="slider"]') ||
      document.querySelector('.backdrop:not(.hidden), dialog[open]')) return;
  const onTab = event.target === ui.els.tabStream || event.target === ui.els.tabCards;
  if (state.page === 'stream' || mode === 'closed' || onTab) {
    const page = event.key === 'ArrowRight' ? 'cards' : 'stream';
    if (state.page !== page) {
      event.preventDefault();
      ui.showPage(page);
      if (onTab) (page === 'cards' ? ui.els.tabCards : ui.els.tabStream).focus();
    }
    return;
  }
  if (mode !== 'read' && mode !== 'edit') return;
  refreshListIfNeeded();
  const rows = Array.from(ui.els.cardList.querySelectorAll('.card-row[data-name]'));
  const index = rows.findIndex(row => row.dataset.name === state.cardName);
  const next = rows[index + (event.key === 'ArrowRight' ? 1 : -1)];
  if (index < 0 || !next) return;
  event.preventDefault();
  openDocument({ kind: 'card', name: next.dataset.name }, { saveDraft: true, activatePage: false });
}
document.addEventListener('keydown', browseAdjacentCard);

let saveTimer;
let original = { text: '', path: '' };
let rejectedWrite;
const editing = () => mode === 'edit' || mode === 'new';
const draftKey = () => CARD_DRAFT_PREFIX + state.cardName;
const saveStatus = (message) => { document.getElementById('cardSaveState').textContent = message; };
const editorBase = snapshot => ({text:snapshot.content, path:snapshot.path, revision:snapshot.revision, scope:snapshot.scope});
const normalizedName = value => value.trim().replace(/\s*\/\s*/g, '/');

function showWriteRetry(submitted = true) {
  saveStatus(submitted ? '保存结果待核对，草稿已保留。' : '个人库暂未就绪，草稿已保留。');
  const retry = document.createElement('button');
  retry.type = 'button';
  retry.textContent = '重试';
  retry.onclick = () => autoSave(true);
  document.getElementById('cardSaveState').append(retry);
}

function showWriteRejection(status, name, text) {
  const snapshot = mode === 'edit' ? readEditorSnapshot(state.cardName) : null;
  if ((status === 'version_conflict' || status === 'scope_changed') && snapshot) {
    if (status === 'version_conflict' && name === snapshot.path &&
        resolveConcurrentEdit(original.text, text, snapshot.content, snapshot)) return;
    saveStatus(status === 'scope_changed' ? '个人库已变化，草稿已保留。' : '卡片位置或版本已变化，草稿已保留。');
    const useLocation = document.createElement('button');
    useLocation.type = 'button';
    useLocation.textContent = '核对当前位置';
    useLocation.onclick = () => {
      const latest = readEditorSnapshot(state.cardName);
      if (!latest) return;
      ui.els.cardNameInput.value = latest.path;
      resolveConcurrentEdit(original.text, sourcePane.value, latest.content, latest);
    };
    document.getElementById('cardSaveState').append(useLocation);
    return;
  }
  if (status === 'version_conflict' && !original.revision && mode === 'edit' && name === cardPath() &&
      resolveConcurrentEdit(original.text, text, callBridge('readCard', state.cardName))) return;
  const messages = {
    scope_changed: '个人库已变化，原提交需要核对，草稿已保留。',
    path_conflict: '目标位置已有卡片，草稿已保留。',
    limit: '用途说明过长，草稿已保留。',
    not_found: '找不到原卡，草稿已保留。',
    storage_error: '无法在本机保存提交记录，请保留当前内容。',
    'saved-move-rejected': '名称不可用，正文已保存。',
  };
  saveStatus(messages[status] || '写入失败，草稿已保留。');
}

function hasUnsavedCardDraft() {
  if (!editing()) return false;
  const { name, text } = fields();
  if (text !== original.text || normalizedName(name) !== original.path) return true;
  return Boolean(localStorage.getItem(draftKey()) || pendingCardWrite(draftKey()));
}

function canLeaveDocument(saveDraft) {
  if (document.querySelector('.source-editor[open]')) {
    ui.toast('请先完成当前文件的编辑');
    return false;
  }
  if (saveDraft && editing()) autoSave();
  if (hasUnsavedCardDraft() || (!saveDraft && mode === 'new')) {
    ui.toast('请先保存当前草稿');
    return false;
  }
  return true;
}

let previewFrame = 0;
let renderedDraft = null;
function cardScroll(target) {
  const viewport = target.querySelector('iframe')?.contentDocument?.scrollingElement;
  return {scroll: viewport?.scrollTop || 0, left: viewport?.scrollLeft || 0};
}

function refreshDraftPreview(pictureIndex) {
  cancelAnimationFrame(previewFrame);
  if (renderedDraft === ui.els.cardText.value) return;
  renderedDraft = ui.els.cardText.value;
  const existing = livePane.querySelector('iframe');
  if (existing?.cardReady && existing.cardSource === renderedDraft && existing.preparedEditor &&
      existing.cardName === state.cardName && !existing.boundForEditing) {
    htmlEditor = existing.preparedEditor;
    htmlEditor.bind(existing.contentDocument);
    existing.boundForEditing = true;
    return;
  }
  htmlEditor = createCardEditor(renderedDraft);
  renderHtmlCard(livePane, htmlEditor.html, pictureIndex ?? cardScroll(livePane), renderedDraft, htmlEditor);
}

function createCardEditor(text) {
  return htmlFields(text, (value, pictureIndex) => {
    renderedDraft = sourcePane.value = value;
    recordInput();
    if (pictureIndex !== undefined) {
      renderedDraft = null;
      refreshDraftPreview(pictureIndex);
    }
  }, undoEdit);
}
// A saved document may already contain the entire draft plus newly inserted figures.
function includesDraftWithFigures(saved, draft) {
  if (saved === draft) return true;
  const doc = new DOMParser().parseFromString(saved, 'text/html');
  const before = new DOMParser().parseFromString(draft, 'text/html');
  const nodes = [...before.body.childNodes];
  let index = 0;
  for (const node of [...doc.body.childNodes]) {
    if (nodes[index]?.isEqualNode(node)) index++;
    else if (node.nodeName === 'FIGURE') node.remove();
    else return false;
  }
  return index === nodes.length && doc.documentElement.isEqualNode(before.documentElement);
}

let attachmentSession = 0;
function beginEditing(position, snapshot) {
  attachmentSession++;
  flushSnapshot();
  clearTimeout(saveTimer);
  activeReview = null;
  rejectedWrite = undefined;
  original = snapshot ? editorBase(snapshot) : {text:ui.els.cardText.value, path:cardPath(), scope:currentCardWriteScope()};
  saveStatus('');
  renderedDraft = null;
  const storedDocument = original.text;
  const stored = localStorage.getItem(draftKey());
  const pending = pendingCardWrite(draftKey());
  if (!stored && !pending) { resetUndo(); refreshDraftPreview(position); return; }
  const draft = stored ? decodeDraft(JSON.parse(stored), 'draft') :
    {original, name:pending.path || original.path, text:pending.content};
  restoreDraftAttachments(draft.text, draft.original.scope || pending?.scope, draft.stagedAttachments);
  if (pending) restoreDraftAttachments(pending.content, pending.scope);
  if (!pending && draft.name === cardPath() && includesDraftWithFigures(storedDocument, draft.text)) {
    localStorage.removeItem(draftKey());
    resetUndo();
    refreshDraftPreview(position);
    return;
  }
  original = snapshot && !draft.original.revision && draft.original.text === snapshot.content &&
    draft.original.path === snapshot.path ? editorBase(snapshot) : draft.original;
  rejectedWrite = draft.rejected;
  ui.els.cardNameInput.value = draft.name;
  ui.els.cardText.value = callBridge('importCard', draft.text);
  if (state.cardName && document.documentElement.classList.contains('desktop-client')) {
    notifyDesktopDraft(state.cardName, original.text, ui.els.cardText.value);
  }
  resetUndo();
  refreshDraftPreview(position);
  if (pending) showWriteRetry();
  else if (rejectedWrite) showWriteRejection(rejectedWrite, draft.name, ui.els.cardText.value);
  else saveStatus('已恢复本机草稿');
  if (!pending && !rejectedWrite && mode !== 'new' && original.text !== storedDocument)
    saveTimer = setTimeout(autoSave, 700);
}

let activeReview = null;
function resolveConcurrentEdit(base, draft, current, snapshot) {
  if (typeof current !== 'string') return false;
  const name = state.cardName;
  function stillCurrent() {
    if (state.cardName !== name || sourcePane.value !== draft) return false;
    if (!snapshot) return callBridge('readCard', name) === current;
    const latest = readEditorSnapshot(name);
    return latest?.revision === snapshot.revision && latest.scope === snapshot.scope;
  }
  function saveComparison(value) {
    if (!stillCurrent()) return false;
    original = snapshot ? editorBase(snapshot) : {text:current, path:cardPath()};
    sourcePane.value = value;
    recordInput(false);
    autoSave();
    return true;
  }
  const plan = planMerge(base,draft,current);
  if (!plan) {
    saveStatus('段落位置或结构已改变，请比较两个版本');
    const status = document.getElementById('cardSaveState');
    const compare = document.createElement('button');
    compare.textContent = '查看分歧';
    status.append(compare);
    compare.onclick = () => {
      const d = document.createElement('dialog');
      for (const [label,value] of [['我的草稿',draft],['已保存版本',current]]) {
        const box=document.createElement('details'), title=document.createElement('summary'), body=document.createElement('pre');
        title.textContent=label; body.textContent=value; box.append(title,body);d.append(box);
      }
      for (const [label,value] of [['采用我的完整草稿',draft],['采用已保存版本',current]]) {
        const choice=document.createElement('button');
        choice.textContent=label;
        choice.onclick=()=>{
          d.close();
          if (!saveComparison(value)) {autoSave();return;}
          refreshDraftPreview();
        };
        d.append(choice);
      }
      const close=document.createElement('button'); close.textContent='继续编辑'; close.onclick=()=>d.close();
      d.append(close); document.body.append(d);d.onclose=()=>d.remove();d.showModal();
    };
    return true;
  }
  function save(choices) {
    if (!saveComparison(plan.finish(choices))) return false;
    refreshDraftPreview();
    return true;
  }
  if (!plan.conflicts.length) return save([]);
  if (activeReview?.name===name && activeReview.draft===draft && activeReview.current===current) return true;
  const id = crypto.randomUUID();
  const review = activeReview = {id,name,draft,current};
  const status = document.getElementById('cardSaveState');
  const button = document.createElement('button');
  button.textContent = '比较冲突修改';
  status.textContent = '正在合并';
  let explanation = '';
  review.report = text => {
    if (name !== state.cardName || sourcePane.value !== draft) return;
    let response;
    try { response = decodeConflictReview(JSON.parse(text)); } catch (_) {}
    const signals = value => (value.match(/\d+(?:[.,]\d+)*|不|没|禁止|必须|仅|never|must|not/gi) || []).join('|');
    const proposed = response?.kind === 'merge' ? response.merged : undefined;
    if (Array.isArray(proposed) && proposed.length===plan.conflicts.length &&
        plan.conflicts.every((e,i)=>!e.private && typeof proposed[i]==='string' && proposed[i].trim() &&
          signals(e.draft)===signals(e.current) && signals(proposed[i])===signals(e.draft))) {
      activeReview=null;
      if (save(proposed)) return;
      autoSave();
      return;
    }
    explanation = response?.kind === 'question' ? response.ask : '两处修改可能影响原意，请选择要保留的文字。';
    button.textContent=explanation;
    status.replaceChildren(button);
    if(review.summary) review.summary.textContent = explanation;
  };
  button.onclick = () => {
    const dialog = document.createElement('dialog');
    const summary = document.createElement('p');
    review.summary = summary;
    summary.textContent = explanation || '正在比较分歧';
    dialog.append(summary);
    const choices = plan.conflicts.map(entry => {
      const field=document.createElement('fieldset');
      const prior=document.createElement('legend'); prior.textContent='原文 · '+entry.original; field.append(prior);
      const group=crypto.randomUUID();
      for(const [label,value] of [['我的修改',entry.draft],['已保存的修改',entry.current]]) {
        const option=document.createElement('label'), radio=document.createElement('input');
        radio.type='radio'; radio.name=group; radio.value=value;
        option.append(radio,document.createTextNode(label+' · '+value)); field.append(option);
      }
      dialog.append(field); return field;
    });
    const apply=document.createElement('button'); apply.textContent='确认合并';
    apply.onclick=()=>{const selected=choices.map(f=>f.querySelector(':checked'));if(selected.some(x=>!x))return;
      dialog.close();activeReview=null;if(!save(selected.map(x=>x.value)))autoSave();};
    const later=document.createElement('button');later.textContent='稍后';later.onclick=()=>dialog.close();
    dialog.append(apply,later);document.body.append(dialog);dialog.addEventListener('close',()=>dialog.remove(),{once:true});dialog.showModal();
  };
  const publicChanges = plan.conflicts.filter(e=>!e.private).map(({original,draft,current})=>({original,draft,current}));
  if (publicChanges.length === plan.conflicts.length) callBridge('reviewCardConflict',id,JSON.stringify(publicChanges));
  else review.report('私人标注有分歧，请在本机选择。');
  return true;
}
export function conflictReviewed(id,text) {
  if(activeReview?.id===id) activeReview.report(text);
}

function autoSave(retry = false) {
  flushSnapshot();
  clearTimeout(saveTimer);
  if (!editing()) return;
  const creating = mode === 'new';
  const name = normalizedName(ui.els.cardNameInput.value);
  const text = ui.els.cardText.value;
  const key = draftKey();
  const pending = pendingCardWrite(key);
  if (pending && retry !== true) { showWriteRetry(); return; }
  if (!pending) {
    const saved = localStorage.getItem(key);
    if (!name || !saved || rejectedWrite) return;
    const staged = JSON.stringify({...fields(), original});
    try {
      if (staged !== saved) localStorage.setItem(key, staged);
    } catch {
      showWriteRejection('storage_error', name, text);
      return;
    }
  }
  const renamed = !creating && name !== original.path;
  if (!pending && !creating && !original.revision) {
    showWriteRejection('version_conflict', name, text);
    return;
  }
  const input = creating ? {action:'create', path:name, content:text} :
    {action:'save', cardId:state.cardName, revision:original.revision, content:text, ...(renamed ? {path:name} : {})};
  const result = runCardWrite(key, input, original.scope);
  const {status, request} = result;
  if (status === 'unavailable') { showWriteRetry(false); return; }
  if (status === 'pending') { showWriteRetry(); return; }
  if (status === 'scope_changed' && request) {
    saveStatus('个人库已变化，原提交需要核对，草稿已保留。');
    const stop = document.createElement('button');
    stop.type = 'button';
    stop.textContent = '保留草稿，停止重试';
    stop.onclick = () => {
      localStorage.setItem(key, JSON.stringify({...fields(), original, rejected:status}));
      rejectedWrite = status;
      forgetCardWrite(key, request);
      showWriteRejection(status, name, text);
    };
    document.getElementById('cardSaveState').append(stop);
    return;
  }
  if (!['created', 'saved', 'saved-move-rejected'].includes(status)) {
    if (request && status !== 'storage_error') {
      localStorage.setItem(key, JSON.stringify({...fields(), original, rejected:status}));
      rejectedWrite = status;
      forgetCardWrite(key, request);
    }
    showWriteRejection(status, name, text);
    return;
  }
  const id = result.cardId;
  const live = readEditorSnapshot(id);
  if (!live && status === 'created') {
    saveStatus('这次新建已完成，但当前找不到那张卡。草稿已保留。');
    return;
  }
  const savedText = request.content;
  const savedPath = result.path ?? (status === 'saved-move-rejected' ? original.path : name);
  const laterEdit = text !== savedText || name !== (request.path ?? original.path);
  const moveRejected = status === 'saved-move-rejected';
  const retainDraft = laterEdit || moveRejected;
  const committedBase = live && (!retainDraft || live.revision === result.revision) ? editorBase(live) :
    {text:savedText, path:savedPath, revision:result.revision, scope:request.scope};
  const rejected = moveRejected ? status : undefined;
  if (retainDraft) {
    try {
      localStorage.setItem(CARD_DRAFT_PREFIX + id, JSON.stringify({...fields(), original:committedBase, rejected}));
    } catch {
      saveStatus('上次写入已有结果，本机草稿保存失败，请复制新改动。');
      return;
    }
  } else {
    ui.els.cardNameInput.value = committedBase.path;
    ui.els.cardText.value = committedBase.text;
    localStorage.removeItem(CARD_DRAFT_PREFIX + id);
  }
  original = committedBase;
  rejectedWrite = rejected;
  settleAttachments([text, ...undoStack.map(item => item.text)], result.attachmentIds, request.scope);
  if (id !== state.cardName) localStorage.removeItem(key);
  forgetCardWrite(key, request);
  if (creating || renamed || live && live.path !== savedPath) {
    state.cardName = id;
    load();
    renderList();
    show('edit');
  }
  if (retainDraft && document.documentElement.classList.contains('desktop-client')) {
    notifyDesktopDraft(id, original.text, text);
  }
  if (status === 'saved-move-rejected') saveStatus('名称不可用，正文已保存');
  else if (laterEdit) {
    saveStatus('上次已保存，新修改保留在草稿中');
    saveTimer = setTimeout(autoSave, 700);
  } else {
    resetUndo();
    refreshDraftPreview();
    saveStatus('已自动保存');
  }
}

let previousFields;
const undoStack = [];
function fields() {
  return { name: ui.els.cardNameInput.value, text: ui.els.cardText.value, stagedAttachments:trackedDraftAttachments(original?.scope) };
}
function resetUndo() {
  previousFields = fields();
  undoStack.length = 0;
  settleAttachments([previousFields.text], [], original?.scope);
}
export function undoEdit() {
  const previous = undoStack.pop();
  if (!previous || !editing()) return;
  ui.els.cardNameInput.value = previous.name;
  ui.els.cardText.value = previous.text;
  recordInput(false);
  settleAttachments([previous.text, ...undoStack.map(item => item.text)], [], original?.scope);
  autoSave();
}
// Report the first edit immediately. During key repeat the desktop needs only the latest snapshot.
let snapshotWindow;
/** @type {[string, string, string] | null} */
let queuedSnapshot = null;
function flushSnapshot() {
  clearTimeout(snapshotWindow);
  snapshotWindow = undefined;
  if (queuedSnapshot) {
    const args = queuedSnapshot;
    queuedSnapshot = null;
    callBridge('cardDraftSnapshot', ...args);
  }
}
function notifyDesktopDraft(name, base, text) {
  if (queuedSnapshot && queuedSnapshot[0] !== name) flushSnapshot();
  if (snapshotWindow === undefined) {
    callBridge('cardDraftSnapshot', name, base, text);
    snapshotWindow = setTimeout(flushSnapshot, 120);
  } else {
    queuedSnapshot = [name, base, text];
  }
}

function recordInput(remember = true) {
  if (!editing()) return;
  clearTimeout(saveTimer);
  rejectedWrite = undefined;
  if (remember && previousFields) {
    undoStack.push(previousFields);
    if (undoStack.length > 100) undoStack.shift();
  }
  previousFields = fields();
  if (document.documentElement.classList.contains('desktop-client') && mode === 'edit') {
    notifyDesktopDraft(state.cardName, original.text, previousFields.text);
  }
  cancelAnimationFrame(previewFrame);
  if (renderedDraft !== sourcePane.value) previewFrame = requestAnimationFrame(() => refreshDraftPreview());
  const draft = { original, ...previousFields };
  try {
    localStorage.setItem(draftKey(), JSON.stringify(draft));
  } catch (_) {
    saveStatus('本机草稿保存失败，请复制当前内容');
    return;
  }
  if (pendingCardWrite(draftKey())) showWriteRetry();
  else saveStatus('已保存本机草稿');
  saveTimer = setTimeout(autoSave, 700);
}

ui.els.cardNameInput.addEventListener('input', () => {
  if (mode === 'read') {
    const value = ui.els.cardNameInput.value;
    editCard();
    ui.els.cardNameInput.value = value;
  }
  recordInput();
});
document.getElementById('cardEditor').addEventListener('input', recordInput);
// Capture the completed click so a tap that opens the editor cannot immediately close it.
document.addEventListener('click', (event) => {
  if (!editing() || !ui.cardPaneActive()) return;
  if (event.target.closest('dialog, #cardSaveState, .card-folder-menu, .crumb, .crumb-rename, #cardNameField, #cardEditor label, #cardEditor input, #cardText, #cardLivePreview, #cardTools button')) return;
  if (ui.els.cardEditor.contains(document.activeElement)) document.activeElement.blur();
  if (mode === 'new') back();
  else autoSave();
}, true);

window.addEventListener('pagehide', autoSave);
document.addEventListener('visibilitychange', () => { if (document.hidden) autoSave(); });

export function editCard(heading) {
  const card = state.cards.find((item) => item.id === state.cardName);
  if (mode !== 'read' || !card || card.locked) return;
  const snapshot = readEditorSnapshot(state.cardName);
  ui.els.cardNameInput.value = snapshot?.path ?? cardPath();
  ui.els.cardText.value = snapshot?.content ?? String(callBridge('readCard', state.cardName) || '');
  const position = cardScroll(ui.els.cardBody);
  if (heading?.tag) position.heading = heading;
  beginEditing(position, snapshot);
  show('edit');
}

export function newCard() {
  if (!canLeaveDocument(true)) return;
  state.cardName = '';
  setTitle('', '新卡片');
  ui.els.cardNameInput.value = '';
  ui.els.cardText.value = '<!doctype html><html><body><p></p></body></html>';
  beginEditing({scroll:0, left:0});
  show('new');
}

/** Whether a card is open: read, being edited, or being made. */
export function isOpen() {
  return mode !== 'closed';
}

/** The page under the tabs changed: the open card shows only on the cards page, and waits there meanwhile. */
export function onPage() {
  show(mode);
}

/** The computer changed between the split view and the cards-alone view. */
export function onPanesChanged(layout, changed) {
  if (layout === 'cards') {
    if (changed) queueOnly = true;
  } else {
    queueOnly = false;
  }
  show(mode);
}

/** One step back: from editing to reading, from reading to the list. False when no card is open. */
function returnToCardList() {
  show('closed');
  const rows = () => [...ui.els.cardList.querySelectorAll('.directory-row[data-name]')];
  let target = rows().find(row => row.dataset.name === state.cardName);
  if (!target && state.cardName && exists(state.cardName)) {
    backToFolder(placeOf(cardPath()).folder);
    target = rows().find(row => row.dataset.name === state.cardName);
  }
  target ??= ui.els.cardList.querySelector('.directory-row[tabindex="0"]');
  target?.focus({preventScroll:true});
  target?.scrollIntoView({block:'nearest'});
}

export function back() {
  if (mode === 'closed') return false;
  if (!canLeaveDocument(true)) return true;
  if (mode === 'source') {
    state.cardName = '';
    returnToCardList();
    return true;
  }
  returnToCardList();
  return true;
}

/** Floats the open card over other apps, or puts it away if it is the one floating. */
export function toggleFloat() {
  if (callBridge('floatingCard') === state.cardName) {
    callBridge('floatCard', '');
    ui.toast('已取消悬浮');
  } else if (callBridge('floatCard', state.cardName) === true) {
    ui.toast('离开应用后，这张卡片会浮在屏幕上');
  } else {
    ui.toast('请在打开的系统页面里允许“显示在其他应用上层”，再回来点一次');
  }
  show(mode);
}

/** Draws the pages of the PDF kept as [id] and has the app keep each as a picture. Returns how many. */
async function keepPages(id, data, progress) {
  const { drawPages } = await import('../../core/pdf.js');
  return drawPages(data, (page, jpeg, count) => {
    if (callBridge('saveCardPage', id, page, jpeg) !== true) throw new Error('第 ' + page + ' 页存不下');
    if (progress) progress(page, count);
  });
}

/** Insert files in selection order. A drop position indexes the authored body, including on a new card. */
export async function attachMedia(event) {
  const files = [...(event.target.files || [])];
  event.target.value = '';
  const selection = livePane.querySelector('iframe')?.contentDocument?.getSelection();
  const anchor = selection?.anchorNode;
  const block = (anchor?.nodeType === 1 ? anchor : anchor?.parentElement)?.closest('[data-reduction-block]');
  await attachFiles(files, block ? {index:Number(block.dataset.reductionBlock) + 1} : undefined);
}

function bindFileDrop(target) {
  target.addEventListener('dragover', event => {
    if (!event.dataTransfer.types.includes('Files')) return;
    event.preventDefault();
    event.dataTransfer.dropEffect = editing() ? 'copy' : 'none';
  });
  target.addEventListener('drop', event => {
    if (!event.dataTransfer.types.includes('Files')) return;
    event.preventDefault();
    if (!editing()) return;
    let position;
    if (target.body) {
      const blocks = [...target.body.querySelectorAll('[data-reduction-block]')];
      const next = blocks.find(el => {
        const rect = el.getBoundingClientRect();
        return event.clientY < rect.top + rect.height / 2;
      });
      if (next) position = {index:Number(next.dataset.reductionBlock)};
    }
    void attachFiles([...event.dataTransfer.files], position);
  });
}

bindFileDrop(ui.els.cardPage);

async function attachFiles(files, position) {
  const session = attachmentSession;
  const active = () => editing() && session === attachmentSession;
  for (const file of files) {
    if (!active()) return;
    try {
      if (file.size > 20 * 1024 * 1024) throw Error('附件超过 20 MB');
      const source = sourcePane.value;
      const bytes = await file.arrayBuffer();
      if (!active()) return;
      if (position && sourcePane.value !== source) {
        ui.toast('正文已变化，请重新选择插入位置');
        return;
      }
      const component = componentForFile(file, bytes);
      let inserted;
      try {
        inserted = insertAttachment(sourcePane.value, component, position);
      } catch (error) {
        releaseAttachment(component.id);
        throw error;
      }
      sourcePane.value = inserted.source;
      recordInput();
      ui.toast('已插入 ' + file.name);
      if (inserted.pdf) {
        void keepPages(component.id, bytes).catch(() => {
          if (active()) ui.toast('PDF 原件已保存，部分缩略图未生成');
        });
      }
    } catch (error) {
      ui.toast('放不进去：' + (error?.message || '读不了这个文件'));
    }
  }
}

document.getElementById('cardExport').addEventListener('change', event => {
  const format = event.target.value;
  event.target.value = '';
  if (!format || !state.cardName) return;
  if (!saveBeforeCardAction()) return;
  const result = callBridge('exportCard', state.cardName, format);
  if (result?.startsWith('已复制到剪贴板：')) ui.toast(format + '到达剪切板！');
  else if (result?.startsWith('已导出到 ')) ui.toast(format + '已导出！');
  else ui.toast(result || '导出失败');
});

export async function copyCard() {
  try {
    const card = state.cardName;
    const source = editing() ? sourcePane.value : String(callBridge('readCard', card) || '');
    ui.toast(await copyPublicCard({card, source}) ? '卡片已复制' : '无可复制内容');
  } catch (failure) {
    ui.toast(failure.message || '复制失败');
  }
}

function saveBeforeCardAction() {
  if (!editing()) return true;
  autoSave();
  if (!hasUnsavedCardDraft()) return true;
  ui.toast('请先处理尚未保存的卡片修改');
  return false;
}

document.getElementById('cardMove').onclick = () => {
  if (!state.cardName || !saveBeforeCardAction()) return;
  chooseCardDestination(state.cardName, cardPath(), state.cards, (id,path) => {
    loadCards();
    openDocument({kind:'card',name:id});
    ui.toast('已移动到“'+path+'”');
  }, ui.toast);
};
document.getElementById('openCardTrash').onclick = () => openCardTrash(loadCards, ui.toast);

export function deleteCard() {
  if (!state.cardName) return;
  const id = state.cardName;
  if (!saveBeforeCardAction()) return;
  const path = cardPath(id);
  try {
    const snapshot = readEditorSnapshot(id);
    if (!snapshot) throw Error();
    if (!deleteCardWithReceipt(snapshot, ui.toast)) return;
  } catch { ui.toast('删除失败，请核对当前卡片'); return; }
  loadCards();
  show('closed');
  ui.toast('已将“' + path + '”移入回收站');
}
