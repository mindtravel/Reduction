import { createTextField } from '../../components/text-field.js';
import { decodeClosedFolders, decodeDraft } from "../../core/host-payload.js";
import { decodeMemoView, decodeShortcuts, decodeCardExportFormats } from '../../core/host-payload.js';
import { setLedgerView } from '../agents/activity.js';
import { renderCardList } from './card-list.js';
import { onFolderRowsChanged, addBoundFolder } from '../../ui/folder-row-decorations.js';
import { referenceFromLink } from './document-reference.js';
import { workspacePaperDocument, sourceDocument } from './source-documents.js';
import { readSourceDirectory, readSourceFile } from './source-storage.js';
import { bindSuggestions } from './suggestions.js';
import { storeTranslationParts } from './multilingual-pdf/pdf-translation-storage.js';
import { mountCardPdfs } from './multilingual-pdf/pdf-inline-reader.js';
import { hasPrivateHtml } from '../../../plugins/card/privacy.js';
import { existingPdfAttachments } from './multilingual-pdf/pdf-card-protocol.js';
import { componentForFile, insertAttachment, releaseAttachment, restoreDraftAttachments, settleAttachments, trackedDraftAttachments } from './attachment-insertion.js';
import { openMultilingualPdfDialog } from './multilingual-pdf/multilingual-pdf-dialog.js';
import { planMerge } from './merge.js';
import { currentCardWriteScope, forgetCardWrite, pendingCardWrite, cardWriteQueue, runCardWrite, undoCardChange, cardSnapshot, fetchCardSnapshot, rememberCardSnapshot, markAllCardsStale, forgetCardSnapshot, needsCardDisplay, decodeCardChanges } from './card-write.js';
import { cardWriteSucceeded } from './card-write-contract.js';
import { CardEditorSession, CARD_DRAFT_PREFIX, editorBase, normalizedCardName } from './editor-session.js';
import { DockWorkspace } from '../../ui/dock-workspace.js';
import { chooseCard, readCardDirectory } from './folder-menu.js';
import { mountHtml } from '../../components/html/index.js';
import { copyPublicCard } from '../../components/html/source.js';
import { htmlFields } from './html-fields.js';
import { callBridge } from '../../core/bridge.js';
import { LEDGER_CARD, state } from '../../core/state.js';
import * as ui from '../../ui/ui.js';
import { CARD_PAGE_EVENTS, createCardPageMode } from './card-page-mode.js';
import { capabilitySelector, privacyContainerSelector, enclosingComponentSelector } from '../../../plugins/card/component-capabilities.js';

// Memo cards: each is a text collecting one kind of information over time. The app keeps
// them. The list shows their names and nothing else; an open card takes the whole screen,
// first to be read, and on request to be edited.

/** The review card for to-dos: written by the program, drawn by the page from the memo plugin. */
const PLAN_CARD = '计划';

const pageMode = createCardPageMode(); // docs/plugin/standard/cards/card-page-mode.md
let sourceView = null;
let disposeSource;
const OPEN_CARD_KEY = 'reduction.openCard';
const PAGE_KEY = 'reduction.lastPage';

export function restoreView() {
  const cardId = localStorage.getItem(OPEN_CARD_KEY);
  if (cardId && exists(cardId)) openDocument({ kind: 'card', name: cardId }, { activatePage: false });
  if (localStorage.getItem(PAGE_KEY) === 'cards') ui.showPage('cards');
  if (pendingCardWrite(CARD_DRAFT_PREFIX)) {
    ui.showPage('cards');
    newCard();
  } else if (cardId && pageMode.state === 'read' && pendingCardWrite(CARD_DRAFT_PREFIX + cardId)) {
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

// One owner per fact: a card's version and body live in the store, and every redraw reads them there.
function storedCardText(name) { const snapshot = cardSnapshot(name); return snapshot?.display ?? snapshot?.content ?? ''; }
function syncCardShortcuts() {
  try { state.cardShortcuts = decodeShortcuts(JSON.parse(callBridge('cardSourceShortcuts') ?? '[]'), 'shortcuts'); }
  catch { state.cardShortcuts = []; }
}
function syncCardExportFormats() {
  try {
    const raw = callBridge('cardExportFormats');
    state.cardExportFormats = raw ? decodeCardExportFormats(JSON.parse(raw), 'cardExportFormats') : [];
  } catch { state.cardExportFormats = []; }
}
function syncFloatingCard() {
  state.floatingCard = callBridge('floatingCard') || '';
}
function syncMemoView() {
  try { state.memo = decodeMemoView(JSON.parse(callBridge('memoView')), 'memoView'); }
  catch { state.memo = null; }
}

import { chooseCardDestination, deleteCardWithReceipt, openCardTrash, deleteFolderWithReceipt, pendingFolderDelete } from './card-lifecycle.js';

function cardPath(id = state.cardName) {
  return state.cards.find(card => card.id === id)?.name || '';
}

// Folders start collapsed; only the ones the user opened are remembered. See docs/plugin/standard/cards/card-directory.md.
const OPEN_KEY = 'reduction.openCardFolders';

let cardWorkspace;
const workspaceDialog = document.getElementById('cardWorkspace');
const addWindow = document.getElementById('dockAdd');

if (document.documentElement.classList.contains('desktop-client')) {
  document.getElementById('openCardWorkspace').textContent = '卡片窗口';
  workspaceDialog.setAttribute('aria-label', '卡片窗口');
  workspaceDialog.querySelector('.dock-toolbar strong').textContent = '卡片窗口';
  document.getElementById('dockDone').setAttribute('aria-label', '关闭窗口');
}

function openTaskOriginalLink(event, href) {
  const type = href?.startsWith('#workspace-report=') || href?.startsWith('#chief-report=') ? 'open-workspace-report' :
    href?.startsWith('#task-original=') ? 'open-task-original' : undefined;
  if (!type) return false;
  if (event.isTrusted) window.dispatchEvent(new CustomEvent(type,{detail:href}));
  return true;
}

function refreshWindow(name, target) {
  if (name === LEDGER_CARD && document.getElementById('openTasks')) {
    window.dispatchEvent(new CustomEvent('mount-staff-directory',{detail:target}));
    return;
  }
  if (name === PLAN_CARD) { renderPlan(target); return; }
  let snapshot = cardSnapshot(name);
  if (!snapshot || snapshot.stale || needsCardDisplay(name)) snapshot = fetchCardSnapshot(name, {display: true});
  const text = snapshot?.display ?? snapshot?.content ?? '';
  if (target.cardSource === text) return;
  target.cardSource = text;
  const previous = target.querySelector('iframe')?.contentDocument?.scrollingElement?.scrollTop || 0;
  mountHtml(target, text, doc => {
    if (doc.scrollingElement) doc.scrollingElement.scrollTop = previous;
    bindCardPointer(doc, name, target);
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
    else if (!changed || changed.has('') || changed.has(name)) {
      if (name === PLAN_CARD) syncMemoView();
      else {
        const snapshot = cardSnapshot(name);
        if (!snapshot || snapshot.stale || needsCardDisplay(name)) fetchCardSnapshot(name, {display: true});
      }
      refreshWindow(name, body);
    }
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
// Choosing a secondary library action closes the disclosure that held it.
for (const item of document.querySelectorAll('.card-library-more-items button')) {
  item.addEventListener('click', () => item.closest('details')?.removeAttribute('open'));
}
document.getElementById('compareCards').onclick = () => openWorkspace(state.cardName);
const organizeCard = document.getElementById('cardOrganize');
organizeCard.onclick = () => {
  if (!saveBeforeCardAction()) return;
  if (state.cardName) window.dispatchEvent(new CustomEvent('organize-open-card', {detail:{name:state.cardName}}));
};

function openFolders() {
  try { return new Set(decodeClosedFolders(JSON.parse(localStorage.getItem(OPEN_KEY) ?? '[]'), 'openFolders')); } catch (_) { return new Set(); }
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
        if (pageMode.state !== 'edit') return;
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
  const opened = openFolders();
  let path = '';
  for (const part of folder.split('/').filter(Boolean)) {
    path = path ? path + '/' + part : part;
    opened.add(path);
  }
  localStorage.setItem(OPEN_KEY, JSON.stringify(Array.from(opened)));
  render();
  renderList();
  const head = Array.from(document.querySelectorAll('#cardList .card-folder')).find((el) => el.dataset.folder === folder);
  if (head) head.scrollIntoView({ block: 'start' });
}

const SOURCE_OPEN_KEY = 'reduction.openSourceDirectories';

let listDirty = false;
function refreshListIfNeeded() {
  if (!listDirty) return;
  listDirty = false;
  renderList();
}

// A plugin that decorates first-level folders changed its folders: redraw from the loaded data.
onFolderRowsChanged(() => {
  listDirty = true;
  if (pageMode.state === 'closed' && ui.cardPaneActive()) refreshListIfNeeded();
});

const bindFolderButton = document.getElementById('cardBindFolder');
// The folder binding flow belongs to the task plugin; CARD only shows the control it offers.
function renderBindFolder() {
  if (!bindFolderButton) return;
  const adder = addBoundFolder();
  bindFolderButton.hidden = !adder;
  bindFolderButton.onclick = adder ? () => {
    const current = addBoundFolder();
    if (current) current();
  } : null;
}

function renderList() {
  listDirty = false;
  renderBindFolder();
  const opened=openFolders();
  let openedSources;
  try { openedSources=new Set(decodeClosedFolders(JSON.parse(localStorage.getItem(SOURCE_OPEN_KEY) || '[]'),'sourceFolders')); }
  catch { openedSources=new Set(); }
  renderCardList(ui.els.cardList, state.cards, state.cardShortcuts,
    opened, { openDocument: reference => openDocument(reference, { saveDraft: true, activatePage: false }),
      readDirectory: readSourceDirectory, openedSources, folderMenu: openFolderMenu,
      rememberFolders() {
      localStorage.setItem(OPEN_KEY,JSON.stringify([...opened]));
      localStorage.setItem(SOURCE_OPEN_KEY,JSON.stringify([...openedSources]));
    } });
  ui.refreshCardLibrarySync();
}

const FOLDER_MENU_CLASS = 'card-folder-actions';

function closeFolderMenu() {
  document.querySelector('.' + FOLDER_MENU_CLASS)?.remove();
}

/** The folder row's only action: delete the folder (desktop right-click, touch long press or menu key). */
function openFolderMenu(anchor, folder, workspace, x, y) {
  closeFolderMenu();
  const menu = document.createElement('dialog');
  menu.className = FOLDER_MENU_CLASS;
  menu.setAttribute('aria-label', '文件夹操作');
  const item = document.createElement('button');
  item.type = 'button';
  item.textContent = pendingFolderDelete(folder) ? '重试删除文件夹' : '删除文件夹';
  item.onclick = () => { menu.close(); requestDeleteFolder(folder, workspace); };
  menu.append(item);
  menu.addEventListener('close', () => menu.remove(), {once:true});
  menu.onclick = event => { if (event.target === menu) menu.close(); };
  document.body.append(menu);
  const width = Math.min(260, innerWidth - 8);
  menu.style.left = Math.max(4, Math.min(x, innerWidth - width - 4)) + 'px';
  menu.style.top = Math.max(4, Math.min(y, innerHeight - 60)) + 'px';
  menu.showModal();
  item.focus({ preventScroll: true });
}

function cardsUnderFolder(folder) {
  return state.cards.filter(card => card.name === folder || card.name.startsWith(folder + '/'));
}

function requestDeleteFolder(folder, workspace) {
  const cards = cardsUnderFolder(folder);
  if (!cards.length) { ui.toast('这个文件夹里没有卡片'); return; }
  // The open editor reports its unsaved card; the host rejects the whole delete if it is inside.
  const editingPath = editing() && hasUnsavedCardDraft() ? cardPath(state.cardName) : '';
  confirmDeleteFolder(folder, cards.length, workspace, editingPath);
}

function forgetDeletedFolder(folder) {
  const opened = openFolders();
  let changed = false;
  for (const path of [...opened]) {
    if (path === folder || path.startsWith(folder + '/')) { opened.delete(path); changed = true; }
  }
  if (changed) localStorage.setItem(OPEN_KEY, JSON.stringify([...opened]));
}

function confirmDeleteFolder(folder, count, workspace, editingPath) {
  const name = folder.split('/').pop();
  const dialog = document.createElement('dialog');
  dialog.className = 'card-lifecycle-dialog';
  dialog.setAttribute('aria-label', '删除文件夹');
  const heading = document.createElement('h2');
  heading.textContent = '删除文件夹';
  const close = document.createElement('button');
  close.type = 'button';
  close.className = 'text-btn';
  close.textContent = '关闭';
  close.onclick = () => dialog.close();
  const header = document.createElement('header');
  header.append(heading, close);
  const text = document.createElement('p');
  text.textContent = '删除「' + name + '」及其中 ' + count + ' 张卡片？可在回收站恢复。';
  dialog.append(header, text);
  if (workspace) {
    const note = document.createElement('p');
    note.textContent = '不影响磁盘上的工作区文件夹和它的授权。';
    dialog.append(note);
  }
  const confirm = document.createElement('button');
  confirm.type = 'button';
  confirm.className = 'text-btn';
  confirm.textContent = '删除';
  confirm.onclick = () => {
    const result = deleteFolderWithReceipt(folder, editingPath, ui.toast);
    if (result.status !== 'deleted-folder') { dialog.close(); return; }
    forgetDeletedFolder(folder);
    const openInside = state.cardName &&
      (cardPath(state.cardName) === folder || cardPath(state.cardName).startsWith(folder + '/'));
    if (openInside) {
      forgetCardSnapshot(state.cardName);
      enter(CARD_PAGE_EVENTS.close);
    }
    dialog.close();
    loadCards();
    ui.toast('已将「' + name + '」及其中 ' + result.count + ' 张卡片移入回收站');
  };
  dialog.append(confirm);
  dialog.addEventListener('close', () => dialog.remove(), {once:true});
  document.body.append(dialog);
  dialog.showModal();
  confirm.focus({ preventScroll: true });
}

const locateSourceButton = document.getElementById('cardLocate');
locateSourceButton.onclick = () => {
  if (!sourceView?.info.folder) return;
  const { folder, relative } = sourceView.info;
  if (callBridge('showCardSource', folder, relative) !== true) ui.toast('此设备无法定位该文件');
};

function enter(event) {
  const before = pageMode.state;
  const after = pageMode.transition(event);
  if (before === 'source' && after !== 'source') { disposeSource?.(); disposeSource = undefined; sourceView = null; }
  if ((after === 'closed' && before !== 'closed') || after === 'new') localStorage.removeItem(OPEN_CARD_KEY);
  else if (after !== 'closed' && state.cardName) localStorage.setItem(OPEN_CARD_KEY, state.cardName);
  render();
}
function startEditing() {
  if (pageMode.state === 'edit') render();
  else enter(CARD_PAGE_EVENTS.startEdit);
  if (pageMode.state === 'edit' && editor.rejected === 'version_conflict') showVersionConflict();
}
let renderedKey = null;
function render() {
  const mode = pageMode.state;
  if (!ui.cardPaneActive()) clearPointerContext();
  if (mode !== 'read') clearEditNotice();
  if (mode === 'closed' && ui.cardPaneActive()) refreshListIfNeeded();
  // An open card takes the place of the list under the tabs; the tabs, and the way back to speech, stay.
  // On a computer the same card sits in its own pane while the conversation stays in the other.
  const open_ = mode !== 'closed';
  const source = mode === 'source';
  const pane = ui.cardPaneActive();
  ui.els.cardPage.classList.toggle('hidden', !open_ || !pane);
  ui.els.cardsPage.classList.toggle('hidden', open_ || !pane);
  const crumbs = document.getElementById('cardCrumbs');
  const crumbsHidden = !open_ || !pane;
  if (crumbs.classList.contains('hidden') !== crumbsHidden) {
    crumbs.classList.toggle('hidden', crumbsHidden);
    if (!crumbsHidden) crumbs.scrollLeft = 1e6;
  }
  const plan = state.cardName === PLAN_CARD && mode === 'read';
  const ledger = mode === 'read' && state.cardName === LEDGER_CARD && pane;
  const liveLedger = setLedgerView(ledger);
  ui.els.cardPlan.classList.toggle('hidden', !plan);
  ui.els.cardBody.classList.toggle('hidden', source ? false : (plan || liveLedger));
  ui.els.cardEditor.classList.toggle('hidden', mode !== 'edit' && mode !== 'new');
  // A card the program writes can be read, copied and floated, not edited.
  const open = state.cards.find((card) => card.id === state.cardName) || {};
  const locked = open.locked === true;
  const key = JSON.stringify([mode, state.cardName, open.label ?? open.name ?? '', locked, state.floatingCard,
    cardPath(), state.cardExportFormats.map((route) => route.format).join(','),
    source ? [sourceView?.info?.relative, sourceView?.info?.folder, Boolean(sourceView?.edit)] : null,
    document.documentElement.classList.contains('desktop-client')]);
  if (key === renderedKey) return;
  renderedKey = key;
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
  ui.els.cardFloat.textContent = state.floatingCard === state.cardName ? '取消悬浮' : '悬浮';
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
    for (const route of state.cardExportFormats) {
      exportMenu.add(new Option(route.label, route.format));
    }
    exportMenu.disabled = exportMenu.options.length === 1;
  }
  document.getElementById('cardSourceEdit').hidden = !source || !sourceView.edit;
  if (!source) sourceReader.hidden = true;
  locateSourceButton.classList.toggle('hidden', !source || !sourceView.info.folder);
}

function renderOpenCard(options = {}) {
  setTitle(state.cardName);
  if (state.cardName === LEDGER_CARD && setLedgerView(ui.cardPaneActive())) return;
  if (state.cardName === PLAN_CARD) {
    renderPlan();
    return;
  }
  ui.els.cardPlan.classList.add('hidden');
  ui.els.cardBody.classList.remove('hidden');
  // The phone shows asset placeholders; editing still opens the raw card source.
  const text = String(storedCardText(state.cardName)).trim();
  const frame = ui.els.cardBody.querySelector('iframe');
  if (!frame?.boundForEditing && frame?.contentDocument && frame.cardName === state.cardName && frame.cardSource === text) {
    frame.cardRawSource = cardSnapshot(state.cardName)?.content ?? frame.cardRawSource ?? '';
    frame.contentDocument.dispatchEvent(new Event('card-suggestions-changed'));
    return;
  }
  clearEditNotice();
  const external = options.external && frame?.cardName === state.cardName &&
    typeof frame.cardSource === 'string' && frame.cardSource !== text
    ? {cardId: state.cardName, previous: frame.cardRawSource, shown: frame.cardSource,
       revision: cardSnapshot(state.cardName)?.revision} : null;
  const editor = createCardEditor(text);
  renderHtmlCard(ui.els.cardBody, editor.html, undefined, text, editor, options.pdfComparison, external);

  const mounted = ui.els.cardBody.querySelector('iframe');
  if (mounted) {
    mounted.preparedEditor = editor;
    mounted.cardName = state.cardName;
    mounted.cardSource = text;
    mounted.cardRawSource = cardSnapshot(state.cardName)?.content ?? '';
  }
  ui.els.cardBody.scrollTop = 0;
}

const livePane = document.getElementById('cardLivePreview');
const sourcePane = document.getElementById('cardText');
function launchPdf(groupId, attachment, page) {
  if (pageMode.state === 'source') return;
  const editableCard = () => {
    const card = state.cards.find(item => item.id === state.cardName);
    return pageMode.state === 'new' || (card && !card.locked);
  };
  const writable = editableCard();
  if (writable && !editing()) editCard();
  const name = state.cardName;
  const draftName = pageMode.state === 'new' && ui.els.cardNameInput.value.trim();
  const readSource = () => editing() ? sourcePane.value : storedCardText(name);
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
  picker.type = 'file'; picker.accept = 'application/pdf,.pdf,text/html,.html,.htm';
  picker.onchange = () => attachFiles([...picker.files]);
  picker.click();
};

function mountReadingBlocks(doc, target, pdfComparison) {
  const name = state.cardName;
  const writable = () => {
    const card = state.cards.find(item => item.id === state.cardName);
    return pageMode.state === 'new' || (card && !card.locked && pageMode.state !== 'source');
  };
  if(doc.querySelector('section[data-slides]')){
    const active=()=>state.cardName===name && doc.defaultView?.frameElement?.isConnected;
    void import('./slide-viewer.js').then(({mountSlides})=>{
      if(!active())return;
      mountSlides(doc,{
        canShare:()=>{
          if(!active()||!name||!callBridge('canShareCard',name))return false;
          const live=cardSnapshot(name) ?? fetchCardSnapshot(name);
          return !!live&&!hasPrivateHtml(live.content)&&(!editing()||!hasPrivateHtml(sourcePane.value));
        },
        save:writable()?change=>{
          if(!active()||!writable())throw Error('卡片已切换或锁定');
          if(!editing())editCard();
          if(!editing()||!active())throw Error('卡片已有变化，请重新选择');
          if(name){
            const snapshot=fetchCardSnapshot(name);
            if(!snapshot||snapshot.scope!==editor.base.scope||snapshot.revision!==editor.base.revision)
              throw Error('版本已变化，输入已保留');
          }
          htmlEditor.updateReadOnlyBlock(change);
        }:null,
      });
    });
  }
  mountCardPdfs(doc, {
    host: target,
    comparison: pdfComparison,
    editNotes: launchPdf,
    save: writable() ? ({group, reference, index}, ref, details, pages) => {
      const containerIn = source => group
        ? [...source.querySelectorAll('section[data-pdf-group]')].find(el => el.dataset.pdfGroup === group)
        : [...source.querySelectorAll('img[data-asset]')].filter(el => el.dataset.asset?.slice(2) === reference)[index]?.parentElement;
      const checkContainer = container => {
        if (!container || (group && ![...container.querySelectorAll('a[data-asset]')].some(a => a.dataset.asset?.slice(2) === ref)))
          throw Error('原 PDF 已从卡片移除');
      };
      const buildContent = base => {
        const source = new DOMParser().parseFromString(base, 'text/html');
        const container = containerIn(source);
        checkContainer(container);
        if ([...container.children].some(el => el.dataset.pdfTranslation === ref)) return null;
        const translated = base.length + details.outerHTML.length > 55000
          ? storeTranslationParts(source, ref, pages) : source.importNode(details, true);
        container.append(translated);
        return '<!doctype html>\n' + source.documentElement.outerHTML;
      };
      const keepTranslation = message => { ui.toast(message); return false; };
      const editingWithDraft = () => pageMode.state === 'edit' && state.cardName === name && hasUnsavedCardDraft();
      if (editingWithDraft())
        return keepTranslation('卡片正在编辑且有未保存稿，译文已保留，稍后再试');
      if (pageMode.state === 'new' && state.cardName === name) {
        const current = new DOMParser().parseFromString(sourcePane.value, 'text/html');
        const existing = containerIn(current);
        checkContainer(existing);
        if ([...existing.children].some(el => el.dataset.pdfTranslation === ref)) return true;
        htmlEditor.updateReadOnlyBlock(source => {
          const container = containerIn(source);
          checkContainer(container);
          const translated = source.documentElement.outerHTML.length + details.outerHTML.length > 55000
            ? storeTranslationParts(source, ref, pages) : details;
          container.append(source.importNode(translated, true));
        });
        autoSave();
        if (localStorage.getItem(draftKey())) throw Error('译文已保存在本机草稿，请核对卡片保存状态');
        return true;
      }
      const card = state.cards.find(item => item.id === name);
      if (!card || card.locked) return keepTranslation('卡片已切换或锁定，译文已保留');
      const key = 'pdf-translation:' + name + ':' + ref;
      const commit = (result, snapshot) => {
        const saved = result.request?.content;
        const scope = result.request?.scope ?? snapshot?.scope;
        const path = result.path ?? snapshot?.path ?? cardPath(name);
        if (typeof saved !== 'string' || !result.cardId || !result.revision || !scope) {
          forgetCardSnapshot(name);
          return false;
        }
        rememberCardSnapshot({cardId:name, path, revision:result.revision, scope, content:saved, presented:false});
        settleAttachments([saved], result.attachmentIds ?? [], scope);
        if (state.cardName === name && pageMode.state === 'edit' && !hasUnsavedCardDraft()) refreshOpenCard();
        return true;
      };
      const pending = pendingCardWrite(key);
      let snapshot = null, content = '', result;
      if (pending) {
        content = pending.content;
        result = runCardWrite(key, null, pending.scope);
      } else {
        snapshot = fetchCardSnapshot(name);
        if (!snapshot) return keepTranslation('暂时读不到卡片版本，译文已保留，稍后再试');
        try { content = buildContent(snapshot.content); }
        catch { return keepTranslation('原 PDF 已从卡片移除，译文未写入'); }
        if (content === null) return true;
        result = runCardWrite(key, {action:'save', cardId:name, revision:snapshot.revision, content}, snapshot.scope);
      }
      if (result.status === 'version_conflict') {
        forgetCardWrite(key, result.request);
        if (editingWithDraft()) return keepTranslation('卡片正在编辑且有未保存稿，译文已保留，稍后再试');
        snapshot = fetchCardSnapshot(name);
        if (!snapshot) return keepTranslation('暂时读不到卡片版本，译文已保留，稍后再试');
        try { content = buildContent(snapshot.content); }
        catch { return keepTranslation('原 PDF 已从卡片移除，译文未写入'); }
        if (content === null) return true;
        result = runCardWrite(key, {action:'save', cardId:name, revision:snapshot.revision, content}, snapshot.scope);
      }
      if (result.status === 'unavailable' || result.status === 'pending' || result.status === 'storage_error' || result.status === 'scope_changed')
        return keepTranslation('译文暂未写入卡片，已保留，稍后再试');
      if (!cardWriteSucceeded('save', result.status)) {
        forgetCardWrite(key, result.request);
        return keepTranslation('卡片版本或位置已变化，译文未写入，请稍后再试');
      }
      forgetCardWrite(key, result.request);
      if (!commit(result, snapshot)) return keepTranslation('译文暂未写入卡片，已保留，稍后再试');
      return true;
    } : null
  });
}
// What the pointer is over in a card: one structured fact reported to the host for every message.
let pointerPayload = null, pointerElement = null, pointerDoc = null, pointerHoldActive = false, pointerLastSerialized = '';
let editNoticeCleanup = null;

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
  doc.defaultView?.addEventListener('pagehide', () => { if (pointerDoc === doc) clearPointerContext(); }, {once: true});
}

function clearEditNotice() {
  const dispose = editNoticeCleanup;
  editNoticeCleanup = null;
  if (dispose) dispose();
}

function changedTopLevelBlocks(from, to) {
  const oldBlocks = [...new DOMParser().parseFromString(from, 'text/html').body.children];
  const newBlocks = [...new DOMParser().parseFromString(to, 'text/html').body.children];
  if (!oldBlocks.length || !newBlocks.length) return [];
  const signature = node => {
    let target = node;
    if (target.matches?.('.text-table-scroll,.card-copy-wrap')) {
      const inner = [...target.children].find(child => !child.matches?.('button,[data-card-copy]'));
      if (inner) target = inner;
    }
    const copy = target.cloneNode(true);
    copy.querySelectorAll('[data-card-copy],button,.card-copy,.card-source-head,.card-text-format,.card-margin-notes,.card-privacy-control').forEach(el => el.remove());
    return copy.localName + '|' + (copy.textContent || '').replace(/\s+/gu, ' ').trim();
  };
  if (oldBlocks.length === newBlocks.length) {
    const changed = [];
    for (let i = 0; i < oldBlocks.length; i++) if (signature(oldBlocks[i]) !== signature(newBlocks[i])) changed.push(i);
    return changed;
  }
  let prefix = 0;
  while (prefix < oldBlocks.length && prefix < newBlocks.length && signature(oldBlocks[prefix]) === signature(newBlocks[prefix])) prefix++;
  let suffix = 0;
  while (suffix < oldBlocks.length - prefix && suffix < newBlocks.length - prefix &&
    signature(oldBlocks[oldBlocks.length - 1 - suffix]) === signature(newBlocks[newBlocks.length - 1 - suffix])) suffix++;
  return Array.from({length: newBlocks.length - prefix - suffix}, (_, i) => prefix + i);
}

function showExternalChangeNotice(doc, cardId, previous, revision, shown = previous) {
  clearEditNotice();
  const changed = changedTopLevelBlocks(shown, doc.documentElement.outerHTML);
  const elements = changed.map(index => doc.body.children[index]).filter(Boolean);
  if (!elements.length) return;
  for (const element of elements) element.classList.add('card-edit-just-changed');
  const first = elements[0];
  const button = doc.createElement('button');
  button.type = 'button';
  button.className = 'card-privacy-control card-edit-undo';
  button.textContent = '撤销';
  const place = () => {
    const rect = first.getBoundingClientRect();
    const width = doc.documentElement.clientWidth || 600;
    button.style.top = Math.max(4, rect.top) + 'px';
    button.style.left = Math.max(4, Math.min(rect.right - 48, width - 64)) + 'px';
  };
  place();
  doc.body.append(button);
  doc.defaultView?.addEventListener('scroll', place, true);
  const dispose = () => {
    doc.defaultView?.removeEventListener('scroll', place, true);
    for (const element of elements) element.classList.remove('card-edit-just-changed');
    button.remove();
  };
  editNoticeCleanup = dispose;
  button.onclick = () => {
    const result = undoCardChange(cardId, revision, previous);
    if (result.status !== 'saved') {
      ui.toast(result.status === 'version_conflict' ? '卡片已变化，未覆盖最新改动' : '撤销未完成，请重试');
      return;
    }
    clearEditNotice();
    const scope = cardSnapshot(cardId)?.scope || currentCardWriteScope();
    if (result.cardId && result.revision && scope)
      rememberCardSnapshot({cardId: result.cardId, path: result.path ?? cardPath(cardId),
        revision: result.revision, scope, content: previous});
    else forgetCardSnapshot(cardId);
    if (state.cardName === cardId && pageMode.state === 'read') renderOpenCard();
    if (workspaceDialog.open) refreshWorkspace(new Set([cardId]));
  };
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

let htmlEditor = null;
const suggestionsButton = document.getElementById('cardSuggestions');
const presentCard = document.getElementById('cardPresent');
function renderHtmlCard(target, text, pictureIndex, authored, preparedEditor, pdfComparison, external = null) {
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
    if (target === ui.els.cardBody && pageMode.state === 'read') {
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
    mountReadingBlocks(doc,pane,pdfComparison);
    if (target === ui.els.cardBody) {
      bindCardPointer(doc, card, target);
      if (external && external.cardId === card)
        showExternalChangeNotice(doc, card, external.previous, external.revision, external.shown);
    }
    doc.defaultView.frameElement.cardReady = true;
    doc.addEventListener('click', event => {
      const pdfLink = event.target.closest('section[data-pdf-group] a[data-asset]');
      if (pdfLink) {
        event.preventDefault();
        if (event.isTrusted) launchPdf(pdfLink.closest('section').dataset.pdfGroup, pdfLink.dataset.asset?.slice(2), Number(pdfLink.dataset.page) || 1);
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
        if (link.hasAttribute('data-asset')) {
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
      else if (editing() || target === livePane || pageMode.state === 'source') return;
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
        target.offsetHeight && (editing() || pageMode.state === 'read');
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
  const data = state.memo;
  if (!data) {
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
  const repeat = item.repeat ? ' · ' + item.repeat : '';
  when.textContent = item.overdue ? (item.due ? item.due + repeat + ' · 已过期' : '已过期') : ((item.due || 'empty') + repeat);
  row.append(box, text, when);
  row.addEventListener('click', () => {
    if (callBridge('setMemoDone', item.id, !item.done) !== true) {
      ui.toast('改不了这一条');
      return;
    }
    syncMemoView();
    renderPlan();
  });
  return row;
}

/** The to-dos changed in the app: the plan card follows if it is open. */
export function onMemosChanged() {
  const workspacePlan = workspaceDialog.open && cardWorkspace?.views.has(PLAN_CARD);
  const mainPlan = pageMode.state === 'read' && state.cardName === PLAN_CARD;
  if (!workspacePlan && !mainPlan) return;
  syncMemoView();
  if (workspacePlan) renderPlan(cardWorkspace.views.get(PLAN_CARD));
  if (mainPlan) renderPlan();
}

export function loadCards() {
  load();
  syncCardShortcuts();
  syncCardExportFormats();
  syncFloatingCard();
  syncMemoView();
  renderList();
}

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
      if (workspaceDialog.open && cardWorkspace) {
        for (const viewName of cardWorkspace.views.keys()) open.add(viewName);
      }
      const affected = new Set();
      if (invalidate) for (const name of open) affected.add(name);
      else for (const changedName of changes.keys()) {
        if (changedName && open.has(changedName)) affected.add(changedName);
      }
      for (const name of affected) {
        if (!name || name === PLAN_CARD) continue;
        if (!exists(name)) { forgetCardSnapshot(name); continue; }
        const notified = invalidate ? undefined : changes.get(name);
        const current = cardSnapshot(name);
        if (notified !== undefined && current && !current.stale && current.revision === notified) continue;
        const display = !(name === state.cardName && pageMode.state === 'edit');
        fetchCardSnapshot(name, {display});
      }
      const workspacePlan = workspaceDialog.open && cardWorkspace?.views.has(PLAN_CARD);
      if (changes.has(PLAN_CARD) || (state.cardName === PLAN_CARD && invalidate) || (workspacePlan && invalidate)) syncMemoView();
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

export function onChanged(payload = '') {
  let decoded;
  try { decoded = decodeCardChanges(payload); }
  catch { decoded = {all: true, revisions: new Map()}; }
  if (decoded.all) {
    markAllCardsStale();
    allPending = true;
    frameChanges.add('');
  } else {
    for (const [id, revision] of decoded.revisions) {
      const current = cardSnapshot(id);
      if (current && current.revision !== revision) current.stale = true;
      pendingChanges.set(id, revision);
      frameChanges.add(id);
    }
  }
  listDirty = true;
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

function refreshOpenCard() {
  if (pageMode.state === 'edit' && !exists(state.cardName) && !hasUnsavedCardDraft()) {
    enter(CARD_PAGE_EVENTS.close);
    return;
  }
  if (pageMode.state === 'read') {
    if (exists(state.cardName)) renderOpenCard({ external: true });
    else enter(CARD_PAGE_EVENTS.close);
  }
  if (pageMode.state === 'edit' && exists(state.cardName)) {
    const snapshot = cardSnapshot(state.cardName);
    if (!snapshot || snapshot.stale) {
      if (editor.rejected === 'version_conflict') showVersionConflict();
      else saveStatus('这张卡在别处被改过，暂时没能读到新内容。');
    } else if (snapshot.revision !== editor.base.revision) {
      if (hasUnsavedCardDraft()) {
        if (editor.rejected === 'version_conflict') showVersionConflict();
        else saveStatus('这张卡在别处被改过');
      } else {
        const path = snapshot.path;
        const result = editor.refresh({snapshot, content:snapshot.content, path,
          fields:fields(), containsDraft:includesDraftWithFigures});
        if (result.pending) { showWriteRetry(); render(); return; }
        if (result.accepted) {
          if (result.draftIncluded) saveStatus('已保存');
          ui.els.cardNameInput.value = path;
          if (result.bodyChanged || result.draftIncluded) {
            ui.els.cardText.value = snapshot.content;
            resetUndo();
            refreshDraftPreview();
          }
        }
      }
    }
  }
  if (pageMode.state !== 'closed') render();
}

export function openReference(ref) {
  const reference = referenceFromLink(ref);
  if (reference === null) ui.toast('卡片链接无效');
  return reference?.kind === 'card' ? openLinkedCard(reference.name) : false;
}

export function openLinkedCard(reference, options = {}) {
  if (reference === LEDGER_CARD && document.getElementById('openTasks'))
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
 * @param {{saveDraft?: boolean, activatePage?: boolean, pdfComparison?: {group: string, ref: string}}} options
 */
export function openDocument(reference, options = {}) {
  const { saveDraft = false, activatePage = true, pdfComparison = null } = options;
  if (!canLeaveDocument(saveDraft)) return false;
  if (reference.kind !== 'card') {
    const view = reference.kind === 'paper' ? workspacePaperDocument(reference) : mountedDocument(reference.folder, reference.relative);
    if (!view) return false;
    sourceView = view;
    state.cardName = '';
    enter(CARD_PAGE_EVENTS.openSource);
    renderSourceView();
    if (activatePage) ui.showPage('cards');
    return true;
  }
  let name = reference.name;
  if (name === LEDGER_CARD && document.getElementById('openTasks')) {
    window.dispatchEvent(new Event('open-staff-directory'));
    return true;
  }
  if (hiddenCardsChanged) { syncFromHost(); listDirty = false; }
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
  clearPointerContext();
  clearEditNotice();
  state.cardName = name;
  if (name === PLAN_CARD) syncMemoView();
  if (name !== PLAN_CARD) {
    const current = cardSnapshot(name);
    if (!current || current.stale || needsCardDisplay(name)) {
      const fresh = fetchCardSnapshot(name, {display: true});
      if (!fresh) { ui.toast('暂时读不到这张卡片，请稍后再试'); return false; }
    }
  }
  enter(CARD_PAGE_EVENTS.openCard);
  renderOpenCard({ pdfComparison });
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
  if (state.page === 'stream' || pageMode.state === 'closed' || onTab) {
    const page = event.key === 'ArrowRight' ? 'cards' : 'stream';
    if (state.page !== page) {
      event.preventDefault();
      ui.showPage(page);
      if (onTab) (page === 'cards' ? ui.els.tabCards : ui.els.tabStream).focus();
    }
    return;
  }
  // While editing, arrows belong to the text; only reading switches cards.
  if (pageMode.state !== 'read') return;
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
const editor = new CardEditorSession({storage:()=>localStorage,writes:cardWriteQueue,snapshot:id=>fetchCardSnapshot(id),
  decodeDraft:raw=>decodeDraft(JSON.parse(raw),'draft'),settle:settleAttachments});
const editing = () => pageMode.state === 'edit' || pageMode.state === 'new';
const draftKey = () => CARD_DRAFT_PREFIX + state.cardName;
const saveStatus = (message) => { const area=document.getElementById('cardSaveState'); delete area.dataset.conflict; area.textContent = message; };
const normalizedName = normalizedCardName;

function showWriteRetry(submitted = true) {
  saveStatus(submitted ? '保存结果待核对，草稿已保留。' : '个人库暂未就绪，草稿已保留。');
  const retry = document.createElement('button');
  retry.type = 'button';
  retry.textContent = '重试';
  retry.onclick = () => autoSave(true);
  document.getElementById('cardSaveState').append(retry);
}

function showVersionConflict() {
  const area = document.getElementById('cardSaveState');
  const labels = () => [...area.querySelectorAll('button')].map(button => button.textContent);
  if (area.dataset.conflict === 'version_conflict' &&
      ['看分歧', '用我的', '用卡库里的'].every(label => labels().includes(label))) return;
  area.dataset.conflict = 'version_conflict';
  area.replaceChildren(document.createTextNode('卡片已在别处改过，草稿已保留。'));
  const add = (label, run) => {
    const button = document.createElement('button');
    button.type = 'button';
    button.textContent = label;
    button.onclick = run;
    area.append(button);
  };
  add('看分歧', showConflictComparison);
  add('用我的', useMyDraft);
  add('用卡库里的', useLibraryVersion);
}

function conflictLatest() {
  if (pageMode.state !== 'edit') return null;
  const latest = fetchCardSnapshot(state.cardName);
  if (!latest) { ui.toast('暂时读不到这张卡片，请稍后再试'); return null; }
  if (latest.scope !== editor.base.scope) { ui.toast('个人库已变化，请返回原来的库核对'); return null; }
  return latest;
}

function showConflictComparison() {
  const latest = conflictLatest();
  if (!latest) return;
  const draft = fields().text;
  const plan = planMerge(editor.base.text, draft, latest.content);
  const dialog = document.createElement('dialog');
  dialog.className = 'card-conflict-compare';
  dialog.setAttribute('aria-label', '比较两个版本');
  const heading = document.createElement('h2');
  heading.textContent = '两个版本的不同';
  const close = document.createElement('button');
  close.type = 'button';
  close.textContent = '关闭';
  close.onclick = () => dialog.close();
  const body = document.createElement('div');
  const line = (parent, text, tag = 'p') => {
    const node = document.createElement(tag);
    node.textContent = text;
    parent.append(node);
    return node;
  };
  if (plan?.conflicts.length) {
    for (const entry of plan.conflicts)
      for (const [label, value] of [['原文', entry.original], ['我的草稿', entry.draft], ['卡库里的', entry.current]])
        line(body, label + '：' + value);
  } else line(body, plan ? '没有同一处的分歧，但不会自动合并。' : '段落位置或结构已变，请对照两份内容。');
  for (const [label, value] of [['我的草稿', draft], ['卡库里的', latest.content]]) {
    const details = document.createElement('details');
    line(details, label, 'summary');
    line(details, value, 'pre');
    body.append(details);
  }
  dialog.append(heading, close, body);
  dialog.addEventListener('close', () => dialog.remove(), {once:true});
  document.body.append(dialog);
  dialog.showModal();
}

function useMyDraft() {
  const latest = conflictLatest();
  if (!latest) return;
  const current = fields();
  const name = editor.current?.name === editor.base.path ? latest.path : current.name;
  const chosen = {...current, name};
  ui.els.cardNameInput.value = name;
  editor.rebase(editorBase(latest));
  try { editor.record(chosen, false); }
  catch { showWriteRejection('storage_error', chosen.name, chosen.text); return; }
  autoSave();
}

function useLibraryVersion() {
  const latest = conflictLatest();
  if (!latest) return;
  const previous = {...fields()};
  editor.rebase(editorBase(latest));
  editor.rejected = undefined;
  editor.undoStack.push(previous);
  if (editor.undoStack.length > 100) editor.undoStack.shift();
  editor.current = {name:latest.path, text:latest.content, stagedAttachments:trackedDraftAttachments(latest.scope)};
  editor.discardDraft();
  ui.els.cardNameInput.value = latest.path;
  ui.els.cardText.value = latest.content;
  settleAttachments(editor.retainedTexts(latest.content), [], latest.scope);
  saveStatus('已换成卡库里的内容');
  refreshDraftPreview();
}

function showWriteRejection(status, name, text) {
  if (status === 'version_conflict') { showVersionConflict(); return; }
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

function hasUnsavedCardDraft() { return editing() && editor.hasUnsaved(fields()); }

function canLeaveDocument(saveDraft) {
  if (document.querySelector('.source-editor[open]')) {
    ui.toast('请先完成当前文件的编辑');
    return false;
  }
  if (saveDraft && editing()) autoSave();
  if (hasUnsavedCardDraft() || (!saveDraft && pageMode.state === 'new')) {
    ui.toast('请先保存当前草稿');
    return false;
  }
  return true;
}

let previewFrame = 0;
function cardScroll(target) {
  const viewport = target.querySelector('iframe')?.contentDocument?.scrollingElement;
  return {scroll: viewport?.scrollTop || 0, left: viewport?.scrollLeft || 0};
}

function refreshDraftPreview(pictureIndex) {
  cancelAnimationFrame(previewFrame);
  const source = ui.els.cardText.value;
  const existing = livePane.querySelector('iframe');
  if (existing?.cardReady && existing.cardSource === source && existing.preparedEditor &&
      existing.cardName === state.cardName) {
    htmlEditor = existing.preparedEditor;
    if (!existing.boundForEditing) {
      htmlEditor.bind(existing.contentDocument);
      existing.boundForEditing = true;
    }
    return;
  }
  htmlEditor = createCardEditor(source);
  renderHtmlCard(livePane, htmlEditor.html, pictureIndex ?? cardScroll(livePane), source, htmlEditor);
  const mounted = livePane.querySelector('iframe');
  if (mounted) {
    mounted.cardName = state.cardName;
    mounted.cardSource = source;
    mounted.preparedEditor = htmlEditor;
  }
}

function createCardEditor(text) {
  return htmlFields(text, (value, pictureIndex) => {
    sourcePane.value = value;
    const frame = livePane.querySelector('iframe');
    if (frame) frame.cardSource = value;
    recordInput();
    if (pictureIndex !== undefined) refreshDraftPreview(pictureIndex);
  }, undoEdit, {
    source: () => sourcePane.value,
    version: () => JSON.stringify([editor.id,editor.base.revision,editor.base.scope]),
    apply: (source,change) => JSON.parse(callBridge('cardComponents',JSON.stringify({source,change})) || '{}'),
    commit: value => {
      sourcePane.value=value;
      recordInput();
      refreshDraftPreview();
    }
  });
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
  const base = snapshot ? editorBase(snapshot) : {text:ui.els.cardText.value, path:cardPath(), scope:currentCardWriteScope()};
  const restored = editor.open({id:state.cardName, base,
    fields:{name:ui.els.cardNameInput.value,text:ui.els.cardText.value,stagedAttachments:trackedDraftAttachments(base.scope)},
    containsDraft:includesDraftWithFigures});
  saveStatus('');
  if (restored.draft) restoreDraftAttachments(restored.draft.text,
    restored.draft.original.scope || restored.pending?.scope, restored.draft.stagedAttachments);
  if (restored.pending) restoreDraftAttachments(restored.pending.content, restored.pending.scope);
  if (restored.restored) {
    ui.els.cardNameInput.value = editor.current.name;
    ui.els.cardText.value = callBridge('importCard', editor.current.text);
    if (state.cardName && document.documentElement.classList.contains('desktop-client'))
      notifyDesktopDraft(state.cardName, editor.base.text, ui.els.cardText.value);
  }
  resetUndo();
  refreshDraftPreview(position);
  if (restored.pending) showWriteRetry();
  else if (editor.rejected && editor.rejected !== 'version_conflict')
    showWriteRejection(editor.rejected, editor.current.name, ui.els.cardText.value);
  else if (!editor.rejected && restored.restored) saveStatus('已恢复本机草稿');
}

function autoSave(retry = false) {
  flushSnapshot();
  clearTimeout(saveTimer);
  if (!editing()) return;
  if (editor.rejected === 'version_conflict') { showVersionConflict(); return; }
  const value = fields();
  const result = editor.save(value, {retry});
  const {status,request} = result;
  if (status === 'unchanged') return;
  if (status === 'unavailable') { showWriteRetry(false); return; }
  if (status === 'pending') { showWriteRetry(); return; }
  if (status === 'scope_changed' && request) {
    saveStatus('个人库已变化，原提交需要核对，草稿已保留。');
    const stop = document.createElement('button');
    stop.type = 'button';stop.textContent = '保留草稿，停止重试';
    stop.onclick = () => {
      try { editor.stopRetry(fields()); }
      catch { showWriteRejection('storage_error',value.name,value.text); return; }
      showWriteRejection(status,value.name,value.text);
    };
    document.getElementById('cardSaveState').append(stop);
    return;
  }
  if (result.missingCurrent) {
    saveStatus('这次新建已完成，但当前找不到那张卡。草稿已保留。');return;
  }
  if (!result.applied) { showWriteRejection(status,value.name,value.text);return; }
  if (!result.retainDraft) {
    ui.els.cardNameInput.value = result.fields.name;
    ui.els.cardText.value = result.fields.text;
  }
  // The receipt is what moves the stored version and body forward for every view of this card.
  if (result.cardId && result.base) rememberCardSnapshot({cardId:result.cardId, path:result.base.path, revision:result.base.revision, scope:result.base.scope, content:result.base.text});
  if (result.cardId && workspaceDialog.open) refreshWorkspace(new Set([result.cardId]));
  if (result.reopen) {
    state.cardName = result.cardId;load();renderList();startEditing();
  }
  if (result.retainDraft && document.documentElement.classList.contains('desktop-client'))
    notifyDesktopDraft(result.cardId,editor.base.text,value.text);
  if (result.moveRejected) saveStatus('名称不可用，正文已保存');
  else if (result.laterEdit) {
    saveStatus('上次已保存，新修改保留在草稿中');saveTimer = setTimeout(autoSave,700);
  } else { resetUndo();refreshDraftPreview();saveStatus('已自动保存'); }
}

function fields() {
  return {name:ui.els.cardNameInput.value,text:ui.els.cardText.value,stagedAttachments:trackedDraftAttachments(editor.base?.scope)};
}
function resetUndo() {
  editor.resetUndo(fields());
  settleAttachments([editor.current.text],[],editor.base?.scope);
}
export function undoEdit() {
  if (!editing()) return;
  const previous=editor.takeUndo();
  if (!previous) return;
  ui.els.cardNameInput.value=previous.name;
  ui.els.cardText.value=previous.text;
  recordInput(false,true);
  settleAttachments(editor.retainedTexts(previous.text),[],editor.base?.scope);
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

function recordInput(remember = true, undo = false) {
  if (!editing()) return;
  clearTimeout(saveTimer);
  const value=fields(), result=editor.record(value,remember,{undo});
  if (document.documentElement.classList.contains('desktop-client') && pageMode.state === 'edit')
    notifyDesktopDraft(state.cardName,editor.base.text,value.text);
  cancelAnimationFrame(previewFrame);
  if (livePane.querySelector('iframe')?.cardSource !== sourcePane.value)
    previewFrame=requestAnimationFrame(()=>refreshDraftPreview());
  if (result.status === 'storage_error') {saveStatus('本机草稿保存失败，请复制当前内容');return;}
  if (editor.rejected === 'version_conflict') { showVersionConflict(); return; }
  if (result.pending) showWriteRetry();
  else saveStatus('已保存本机草稿');
  saveTimer=setTimeout(autoSave,700);
}

ui.els.cardNameInput.addEventListener('input', () => {
  if (pageMode.state === 'read') {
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
  if (pageMode.state === 'new') back();
  else autoSave();
}, true);

export function editCard(heading) {
  const card = state.cards.find((item) => item.id === state.cardName);
  if (pageMode.state !== 'read' || !card || card.locked) return;
  const snapshot = fetchCardSnapshot(state.cardName);
  if (!snapshot) { ui.toast('暂时读不到这张卡片，请稍后再试'); return; }
  ui.els.cardNameInput.value = snapshot.path;
  ui.els.cardText.value = snapshot.content;
  const position = cardScroll(ui.els.cardBody);
  if (heading?.tag) position.heading = heading;
  beginEditing(position, snapshot);
  startEditing();
}

export function newCard() {
  if (!canLeaveDocument(true)) return;
  state.cardName = '';
  setTitle('', '新卡片');
  ui.els.cardNameInput.value = '';
  ui.els.cardText.value = '<!doctype html><html><body><p></p></body></html>';
  beginEditing({scroll:0, left:0});
  enter(CARD_PAGE_EVENTS.startNew);
}

/** Whether a card is open: read, being edited, or being made. */
export function isOpen() {
  return pageMode.state !== 'closed';
}

/** The page under the tabs changed: the open card shows only on the cards page, and waits there meanwhile. */
export function onPage() {
  if (hiddenCardsChanged) {
    syncFromHost();
    listDirty = false;
    renderList();
  }
  render();
}

/** The computer opened or folded the cards pane beside the conversation. */
export function onPanesChanged(layout) {
  if (hiddenCardsChanged) {
    syncFromHost();
    listDirty = false;
    renderList();
  }
  // Folding the split must not discard the card the reader was working on.
  if (layout === 'single' && isOpen()) {
    if (state.page === 'cards') render();
    else ui.showPage('cards');
    return;
  }
  render();
}

/** One step back: from editing to reading, from reading to the list. False when no card is open. */
function returnToCardList() {
  enter(CARD_PAGE_EVENTS.close);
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
  if (pageMode.state === 'closed') return false;
  if (!canLeaveDocument(true)) return true;
  if (pageMode.state === 'source') {
    state.cardName = '';
    returnToCardList();
    return true;
  }
  returnToCardList();
  return true;
}

/** Floats the open card over other apps, or puts it away if it is the one floating. */
export function toggleFloat() {
  if (state.floatingCard === state.cardName) {
    callBridge('floatCard', '');
    state.floatingCard = '';
    ui.toast('已取消悬浮');
  } else if (callBridge('floatCard', state.cardName) === true) {
    state.floatingCard = state.cardName;
    ui.toast('离开应用后，这张卡片会浮在屏幕上');
  } else {
    ui.toast('请在打开的系统页面里允许“显示在其他应用上层”，再回来点一次');
  }
  render();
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
    const snapshot = editing() ? null : (cardSnapshot(card) ?? fetchCardSnapshot(card, {display: true}));
    const source = editing() ? sourcePane.value : (snapshot?.content ?? '');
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
    const snapshot = fetchCardSnapshot(id);
    if (!snapshot) throw Error();
    if (!deleteCardWithReceipt(snapshot, ui.toast)) return;
  } catch { ui.toast('删除失败，请核对当前卡片'); return; }
  forgetCardSnapshot(id);
  loadCards();
  enter(CARD_PAGE_EVENTS.close);
  ui.toast('已将“' + path + '”移入回收站');
}
