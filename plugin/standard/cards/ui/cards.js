import { createTextField } from '../../components/text-field.js';
import { decodeClosedFolders, decodeDraft } from "../../core/host-payload.js";
import { decodeMemoView, decodeShortcuts, decodeCardExportFormats } from '../../core/host-payload.js';
import { setLedgerView } from '../agents/activity.js';
import { renderCardList } from './card-list.js';
import { onFolderRowsChanged, addBoundFolder } from '../../ui/folder-row-decorations.js';
import { referenceFromLink } from './document-reference.js';
import { workspacePaperDocument, sourceDocument } from './source-documents.js';
import { readSourceDirectory, readSourceFile } from './source-storage.js';
import { componentForFile, insertAttachment, releaseAttachment, restoreDraftAttachments, settleAttachments, trackedDraftAttachments } from './attachment-insertion.js';
import { createCardConflict, showBlockComparison } from './card-conflict.js';
import { createBlockNotice } from './card-block-notice.js';
import { cardBlockTable } from './card-block-html.js';

import { createCardHostSync } from './card-host-sync.js';
import { createCardReading } from './card-reading.js';
import { currentCardWriteScope, pendingCardWrite, cardWriteQueue, cardSnapshot, fetchCardSnapshot, rememberCardSnapshot, forgetCardSnapshot, forgetCardWrite, needsCardDisplay, runCardWrite, cardChangeSourceText } from './card-write.js';
import { CardEditorSession, CARD_DRAFT_PREFIX, editorBase, normalizedCardName } from './editor-session.js';
import { DockWorkspace } from '../../ui/dock-workspace.js';
import { chooseCard, readCardDirectory } from './folder-menu.js';
import { copyPublicCard } from '../../components/html/source.js';
import { htmlFields } from './html-fields.js';
import { callBridge } from '../../core/bridge.js';
import { LEDGER_CARD, state } from '../../core/state.js';
import * as ui from '../../ui/ui.js';
import { CARD_PAGE_EVENTS, createCardPageMode } from './card-page-mode.js';
import { createCardPointer } from './card-pointer.js';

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
        setNameStatus('');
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
  if (mode !== 'edit' && mode !== 'new') {
    editBlockNotice?.clear();
    editBlockNotice = null;
    editNoticeFrame = null;
  }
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
  const nameState = document.getElementById('cardNameState');
  if (nameState && crumbsHidden) nameState.classList.add('hidden');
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

const livePane = document.getElementById('cardLivePreview');
const sourcePane = document.getElementById('cardText');
document.getElementById('cardPdf').onclick = () => {
  if (!editing()) editCard();
  if (!editing()) return;
  const picker = document.createElement('input');
  picker.type = 'file'; picker.accept = 'application/pdf,.pdf,text/html,.html,.htm';
  picker.onchange = () => attachFiles([...picker.files]);
  picker.click();
};

const { bindCardPointer, clearPointerContext, showBlockStamps } = createCardPointer(cardPath);
let htmlEditor = null;
const suggestionsButton = document.getElementById('cardSuggestions');
const presentCard = document.getElementById('cardPresent');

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

const hostSync = createCardHostSync({
  load, exists, syncCardShortcuts, syncCardExportFormats, syncFloatingCard, syncMemoView,
  markListDirty: () => { listDirty = true; },
  getCardWorkspace: () => cardWorkspace,
  workspaceDialog, pageMode, planCard: PLAN_CARD,
  refreshWorkspace, refreshOpenCard, refreshListIfNeeded,
});
export const onChanged = hostSync.onChanged;

const EDIT_ACTIVE_MS = 2000;
let lastInputAt = -Infinity;
function editorActivelyEditing() {
  const active = document.activeElement;
  const frame = livePane.querySelector('iframe');
  if (active && (active === ui.els.cardText || active === frame || ui.els.cardEditor.contains(active))) return true;
  return performance.now() - lastInputAt < EDIT_ACTIVE_MS;
}

function ensureEditNotice() {
  const frame = livePane.querySelector('iframe');
  const doc = frame?.contentDocument;
  if (!doc) return null;
  if (editNoticeFrame !== frame || !editBlockNotice) {
    editBlockNotice?.clear();
    editNoticeFrame = frame;
    editBlockNotice = createBlockNotice({
      doc, onDiff: showBlockComparison,
      onRevert: revertMergedBlock, onResolve: resolveBlockConflict,
    });
  }
  return editBlockNotice;
}

function revertMergedBlock(entry) {
  if (!editing() || !htmlEditor) return;
  const result = htmlEditor.revertMerged(entry.id);
  if (!result.ok) { ui.toast('这一处没能撤回，请稍后再试'); return; }
  editBlockNotice?.removeMark(entry.id);
  sourcePane.value = result.source;
  const frame = livePane.querySelector('iframe');
  if (frame) frame.cardSource = result.source;
  recordInput();
}

function resolveBlockConflict(conflict, choice) {
  if (!editing() || !htmlEditor) return;
  const result = htmlEditor.resolveConflict(conflict.id, choice);
  if (!result.ok) { ui.toast('这一处暂时没法处理，请稍后再试'); return; }
  editBlockNotice?.removeConflict(conflict.id);
  if (result.changed) {
    sourcePane.value = result.source;
    const frame = livePane.querySelector('iframe');
    if (frame) frame.cardSource = result.source;
  }
  activeBlockConflicts = Math.max(0, activeBlockConflicts - 1);
  if (activeBlockConflicts > 0) {
    const value = fields();
    const stored = editor.rememberMergeConflict(value);
    if (stored.status === 'storage_error') showWriteRejection('storage_error', value.name, value.text);
    saveStatus('这一块两边都改了，请选择保留哪一份');
    return;
  }
  const snapshot = pendingMergeSnapshot;
  pendingMergeSnapshot = null;
  if (snapshot) {
    const clean = sameCardBlocks(sourcePane.value, snapshot.content);
    if (clean) {
      sourcePane.value = snapshot.content;
      const frame = livePane.querySelector('iframe');
      if (frame) frame.cardSource = snapshot.content;
    }
    const applied = editor.applyMerge({snapshot, fields:fields()});
    ui.els.cardNameInput.value = applied.name;
    resetUndo();
    if (applied.dirty) {
      if (!composing) { clearTimeout(saveTimer); saveTimer = setTimeout(autoSave, 0); }
      saveStatus('已保存本机草稿');
    } else saveStatus('');
  } else recordInput();
}

function sameCardBlocks(source, snapshotContent) {
  const left = cardBlockTable(source), right = cardBlockTable(snapshotContent);
  if (!left.ok || !right.ok || left.blocks.length !== right.blocks.length) return false;
  return left.blocks.every((block, index) =>
    block.tag === right.blocks[index].tag && block.html === right.blocks[index].html);
}

function mergeSnapshotIntoEditor(snapshot) {
  if (composing) {
    pendingExternalRefresh = true;
    saveStatus('这张卡在别处被改过');
    return {handled:true, deferred:true};
  }
  if (editor.pending()) { showWriteRetry(); return {handled:true, pending:true}; }
  if (editor.rejected && editor.rejected !== 'version_conflict') return {unsupported:true};
  if (activeBlockConflicts > 0) {
    if (pendingMergeSnapshot?.revision !== snapshot.revision) saveStatus('这张卡在别处被改过');
    return {handled:true, conflicts:activeBlockConflicts};
  }
  const frame = livePane.querySelector('iframe');
  if (!frame || !htmlEditor?.mergeExternal) return {unsupported:true};
  let result;
  try {
    result = htmlEditor.mergeExternal({
      baseText: editor.base.text, theirsText: snapshot.content,
      sourceLabel: cardChangeSourceText(snapshot.source), time: Date.now(),
    });
  } catch { return {unsupported:true}; }
  if (!result.ok) return {unsupported:true, reason:result.reason};
  const clean = sameCardBlocks(result.source, snapshot.content);
  sourcePane.value = clean ? snapshot.content : result.source;
  frame.cardSource = sourcePane.value;
  const notice = ensureEditNotice();
  if (result.merged.length) notice?.addMerged(result.merged);
  if (result.conflicts.length) {
    activeBlockConflicts = result.conflicts.length;
    pendingMergeSnapshot = snapshot;
    editor.rejected = undefined;
    const value = fields();
    const stored = editor.rememberMergeConflict(value);
    if (stored.status === 'storage_error') showWriteRejection('storage_error', value.name, value.text);
    for (const conflict of result.conflicts) notice?.addConflict(conflict);
    saveStatus('这一块两边都改了，请选择保留哪一份');
    return {handled:true, conflicts:result.conflicts.length};
  }
  activeBlockConflicts = 0;
  pendingMergeSnapshot = null;
  const applied = editor.applyMerge({snapshot, fields:fields()});
  ui.els.cardNameInput.value = applied.name;
  resetUndo();
  if (applied.dirty) {
    if (!composing) { clearTimeout(saveTimer); saveTimer = setTimeout(autoSave, 0); }
    saveStatus('已保存本机草稿');
  } else saveStatus('');
  return {handled:true, conflicts:0, dirty:applied.dirty};
}

function fallbackWholeCardConflict(snapshot) {
  if (composing) {
    if (!hasUnsavedCardDraft()) pendingExternalRefresh = true;
    saveStatus('这张卡在别处被改过');
    return;
  }
  if (hasUnsavedCardDraft()) {
    if (editor.rejected === 'version_conflict') showVersionConflict();
    else saveStatus('这张卡在别处被改过');
    return;
  }
  if (editorActivelyEditing()) {
    const current = fields();
    const result = editor.markConflict(current);
    if (result.status === 'storage_error') showWriteRejection('storage_error', current.name, current.text);
    else showVersionConflict();
    return;
  }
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
      const outcome = mergeSnapshotIntoEditor(snapshot);
      if (outcome.unsupported) fallbackWholeCardConflict(snapshot);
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
  if (hostSync.hiddenChanged()) { hostSync.syncFromHost(); listDirty = false; }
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
  setNameStatus('');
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
let composing = false;
let pendingExternalRefresh = false;
let deferredPreview = false;
let activeBlockConflicts = 0;
let pendingMergeSnapshot = null;
let editBlockNotice = null;
let editNoticeFrame = null;
let lastEdit = {type:'', explicitDelete:false};
function setComposing(active) {
  if (composing === active) return;
  composing = active;
  if (active) { clearTimeout(saveTimer); saveTimer = undefined; return; }
  queueMicrotask(() => {
    if (composing) return;
    if (pendingExternalRefresh) { pendingExternalRefresh = false; refreshOpenCard(); }
    else if (deferredPreview) { deferredPreview = false; refreshDraftPreview(); }
  });
}
function noteInput(edit) {
  const type = edit?.type ?? '';
  const explicitDelete = edit?.explicitDelete ?? (/^delete/.test(type) ||
    Boolean(edit?.replaced && type.startsWith('insert')));
  const replaced = edit && 'replaced' in edit ? Boolean(edit.replaced)
    : lastEdit.type === type ? lastEdit.replaced : false;
  lastEdit = {type, explicitDelete, replaced};
}
function cardEditDiagnostic(event, data) {
  try { callBridge('cardEditDiagnostic', JSON.stringify({event, data})); }
  catch { /* Diagnostics never interrupt editing. */ }
}
function recordDivergence(event, comparison) {
  cardEditDiagnostic(event, {
    screenLength: comparison.screenLength,
    savedLength: comparison.savedLength,
    blockCount: comparison.blockCount,
    firstDifferentBlock: comparison.firstDifferentBlock,
  });
}
function observeCardSave({result, base, beforeText, frameBefore, explicitDelete, composingAtStart}) {
  const afterText = fields().text;
  const data = {
    composing: composingAtStart || composing,
    rerendered: Boolean(frameBefore && livePane.querySelector('iframe') !== frameBefore),
    baseRevision: base.revision ?? '',
    resultRevision: result?.revision ?? '',
    lengthBefore: beforeText.length,
    lengthAfter: afterText.length,
    explicitDelete,
  };
  cardEditDiagnostic('card.save', data);
  if (data.lengthBefore > 0 && data.lengthAfter < data.lengthBefore * 0.8 && !explicitDelete)
    cardEditDiagnostic('card.save.shrunk', data);
}
function rebuildSourceFromScreen() {
  if (!htmlEditor) return false;
  const rebuilt = htmlEditor.resyncFromScreen();
  sourcePane.value = rebuilt;
  const frame = livePane.querySelector('iframe');
  if (frame) frame.cardSource = rebuilt;
  return true;
}
function keepDivergedDraft() {
  const value = fields();
  try { editor.record(value, false); }
  catch { showWriteRejection('storage_error', value.name, value.text); return false; }
  if (document.documentElement.classList.contains('desktop-client') && pageMode.state === 'edit')
    notifyDesktopDraft(state.cardName, editor.base.text, value.text);
  return true;
}
const editor = new CardEditorSession({storage:()=>localStorage,writes:cardWriteQueue,
  decodeDraft:raw=>decodeDraft(JSON.parse(raw),'draft'),settle:settleAttachments});
const editing = () => pageMode.state === 'edit' || pageMode.state === 'new';
const draftKey = () => CARD_DRAFT_PREFIX + state.cardName;
const saveStatus = (message) => { const area=document.getElementById('cardSaveState'); delete area.dataset.conflict; area.textContent = message; };
const normalizedName = normalizedCardName;
function setNameStatus(message = '') {
  const area = document.getElementById('cardNameState');
  if (!area) return;
  area.textContent = message;
  area.classList.toggle('hidden', !message || !ui.cardPaneActive());
}
function renameReason(result, path) {
  if (result.status === 'path_conflict') {
    const existing = result.existingPath || result.to || path;
    return '这个名称已有卡片：' + existing;
  }
  if (result.status === 'forbidden') return result.reason || '这张卡片不能改名';
  if (result.status === 'not_found') return result.renamedTo ? '卡片已改名为「' + result.renamedTo + '」' : '卡片不存在';
  if (result.status === 'version_conflict') return '卡片已改过，请重新读取后再改名';
  if (result.status === 'operation_conflict') return '改名请求冲突，请重试';
  if (result.status === 'invalid') return '卡片名称无效';
  if (result.status === 'scope_changed') return '个人库已变化，改名未完成';
  if (result.status === 'pending') return '改名结果待核对，稍后会重试';
  if (result.status === 'storage_error') return '无法在本机保存改名记录，请重试';
  if (result.status === 'unavailable') return '个人库暂未就绪，改名尚未提交';
  return '改名未完成，请重试';
}
function applyCardRename(cardId, targetPath) {
  const base = editor.base;
  const path = normalizedName(targetPath);
  if (!base?.revision || !path || path === base.path) { setNameStatus(''); return true; }
  setNameStatus('');
  const key = 'rename:' + cardId;
  const result = runCardWrite(key, {action:'rename', cardId, revision:base.revision, path}, base.scope);
  if (result.status === 'renamed') {
    forgetCardWrite(key, result.request);
    const next = {...base, path:result.to || result.path || path, revision:result.revision || base.revision};
    editor.applyRename({path:next.path, revision:next.revision});
    rememberCardSnapshot({cardId, path:next.path, revision:next.revision, scope:next.scope, content:next.text});
    ui.els.cardNameInput.value = next.path;
    setNameStatus('');
    if (workspaceDialog.open) refreshWorkspace(new Set([cardId]));
    if (state.cardName === cardId) { load(); renderList(); if (editing()) startEditing(); else render(); }
    return true;
  }
  if (result.request && result.status !== 'pending' && result.status !== 'scope_changed') {
    forgetCardWrite(key, result.request);
  }
  setNameStatus(renameReason(result, path));
  return false;
}
const { refreshWindow, renderOpenCard, clearEditNotice, renderHtmlCard } = createCardReading({
  pageMode, planCard: PLAN_CARD, editor, livePane, sourcePane, presentCard, suggestionsButton,
  getHtmlEditor: () => htmlEditor,
  cardPath, storedCardText, createCardEditor, editing, editCard, recordInput, autoSave,
  hasUnsavedCardDraft, draftKey, refreshOpenCard, refreshWorkspace, renderPlan, setTitle, exists,
  bindFileDrop, browseAdjacentCard, openTaskOriginalLink, openReference, bindCardPointer, showBlockStamps,
  closeWorkspace: () => workspaceDialog.close(), workspaceIsOpen: () => workspaceDialog.open,
});
const { showVersionConflict } = createCardConflict({editor, fields, pageMode, autoSave, showWriteRejection, saveStatus, refreshDraftPreview});

function showWriteRetry(submitted = true) {
  saveStatus(submitted ? '保存结果待核对，草稿已保留。' : '个人库暂未就绪，草稿已保留。');
  const retry = document.createElement('button');
  retry.type = 'button';
  retry.textContent = '重试';
  retry.onclick = () => autoSave(true);
  document.getElementById('cardSaveState').append(retry);
}

function showWriteRejection(status, name, text) {
  if (status === 'version_conflict') { showVersionConflict(); return; }
  const messages = {
    scope_changed: '个人库已变化，原提交需要核对，草稿已保留。',
    path_conflict: '目标位置已有卡片，草稿已保留。',
    limit: '用途说明过长，草稿已保留。',
    not_found: '找不到原卡，草稿已保留。',
    storage_error: '无法在本机保存提交记录，请保留当前内容。',
  };
  saveStatus(messages[status] || '写入失败，草稿已保留。');
}

function hasUnsavedCardDraft() { return editing() && editor.hasUnsaved(fields()); }

/** Local editing work that a full exit should mention and flush before leaving. */
export function exitWork() {
  const items = [];
  if (hasUnsavedCardDraft()) items.push('卡片编辑区有尚未保存的草稿');
  const pending = cardWriteQueue.pendingKeys().length;
  if (pending > 0) items.push(pending + ' 项卡片保存结果待核对');
  return items;
}

/** Persists the current editor draft to local storage without sending a save. */
export function flushExitDrafts() {
  if (!editing() || composing) return;
  if (!hasUnsavedCardDraft()) return;
  try { editor.persist(fields(), editor.rejected, editor.key, editor.base); } catch {}
}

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
  if (composing) { deferredPreview = true; return; }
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
  editBlockNotice?.clear();
  editBlockNotice = null;
  editNoticeFrame = null;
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
    },
    composing: setComposing,
    input: noteInput,
    edited: blocks => editBlockNotice?.edited(blocks),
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
  lastInputAt = -Infinity;
  activeBlockConflicts = 0;
  pendingMergeSnapshot = null;
  editBlockNotice?.clear();
  editBlockNotice = null;
  editNoticeFrame = null;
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

function autoSave(retry = false, divergenceAttempt = 0) {
  if (composing) return;
  flushSnapshot();
  clearTimeout(saveTimer);
  if (!editing()) return;
  if (activeBlockConflicts > 0) { saveStatus('这一块两边都改了，请选择保留哪一份'); return; }
  if (editor.rejected === 'version_conflict') { showVersionConflict(); return; }
  const value = fields();
  const baseBefore = {...editor.base};
  const beforeText = baseBefore.text;
  const frameBefore = livePane.querySelector('iframe');
  const composingAtStart = composing;
  const explicitDelete = lastEdit.explicitDelete;
  const result = editor.save(value, {retry});
  const {status,request} = result;
  if (status === 'unchanged') return;
  const observe = () => observeCardSave({result, base:baseBefore, beforeText, frameBefore, explicitDelete, composingAtStart});
  if (status === 'unavailable') { observe(); showWriteRetry(false); return; }
  if (status === 'pending') { observe(); showWriteRetry(); return; }
  if (status === 'scope_changed' && request) {
    observe();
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
  if (!result.applied) {
    if (status === 'version_conflict' && !result.applied) {
      const latest = fetchCardSnapshot(state.cardName);
      if (latest && latest.revision !== editor.base.revision) {
        editor.rejected = undefined;
        const outcome = mergeSnapshotIntoEditor(latest);
        if (outcome.handled) { observe(); return; }
        editor.rejected = 'version_conflict';
      }
    }
    showWriteRejection(status,value.name,value.text); observe(); return;
  }
  if (!result.retainDraft) ui.els.cardNameInput.value = result.fields.name;
  // The receipt is what moves the stored version and body forward for every view of this card.
  if (result.cardId && result.base) rememberCardSnapshot({cardId:result.cardId, path:result.base.path, revision:result.base.revision, scope:result.base.scope, content:result.base.text});
  if (result.cardId && workspaceDialog.open) refreshWorkspace(new Set([result.cardId]));
  if (result.cardId && normalizedName(value.name) !== editor.base.path)
    applyCardRename(result.cardId, normalizedName(value.name));
  if (result.reopen) {
    state.cardName = result.cardId;load();renderList();startEditing();
  }
  if (result.retainDraft && document.documentElement.classList.contains('desktop-client'))
    notifyDesktopDraft(result.cardId,editor.base.text,result.fields?.text ?? value.text);
  if (result.laterEdit) {
    saveStatus('上次已保存，新修改保留在草稿中');saveTimer = setTimeout(autoSave,700);
  } else {
    const savedText = result.base?.text ?? value.text;
    const frame = livePane.querySelector('iframe');
    if (frame && frame.cardSource !== savedText) refreshDraftPreview();
    const comparison = !composing && htmlEditor ? htmlEditor.compareWith(savedText) : null;
    if (comparison && !comparison.equal) {
      recordDivergence('card.save.diverged', comparison);
      if (divergenceAttempt === 0) {
        const rebuilt = rebuildSourceFromScreen();
        if (rebuilt && keepDivergedDraft()) {
          observe();
          autoSave(false, 1);
          return;
        }
      }
      rebuildSourceFromScreen();
      keepDivergedDraft();
      saveStatus('有内容没存上，草稿已保留');
      observe();
      return;
    }
    resetUndo();refreshDraftPreview();saveStatus('已自动保存');
  }
  window.dispatchEvent(new Event('reduction-exit-work-changed'));
  observe();
  if (result.applied && !result.retainDraft) lastEdit = {type:'', explicitDelete:false};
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
  lastInputAt = performance.now();
  clearTimeout(saveTimer);
  const value=fields(), result=editor.record(value,remember,{undo});
  if (document.documentElement.classList.contains('desktop-client') && pageMode.state === 'edit')
    notifyDesktopDraft(state.cardName,editor.base.text,value.text);
  window.dispatchEvent(new Event('reduction-exit-work-changed'));
  cancelAnimationFrame(previewFrame);
  if (livePane.querySelector('iframe')?.cardSource !== sourcePane.value)
    previewFrame=requestAnimationFrame(()=>refreshDraftPreview());
  if (result.status === 'storage_error') {saveStatus('本机草稿保存失败，请复制当前内容');return;}
  if (editor.rejected === 'version_conflict') { showVersionConflict(); return; }
  if (result.pending) showWriteRetry();
  else saveStatus(activeBlockConflicts > 0 ? '这一块两边都改了，请选择保留哪一份' : '已保存本机草稿');
  if (!composing && activeBlockConflicts === 0) saveTimer=setTimeout(autoSave,700);
}

ui.els.cardNameInput.addEventListener('compositionstart', () => setComposing(true));
ui.els.cardNameInput.addEventListener('compositionend', () => { setComposing(false); recordInput(); });
ui.els.cardNameInput.addEventListener('input', event => {
  setNameStatus('');
  if (event.isComposing || composing) return;
  if (pageMode.state === 'read') {
    const value = ui.els.cardNameInput.value;
    editCard();
    ui.els.cardNameInput.value = value;
  }
  recordInput();
});
document.getElementById('cardEditor').addEventListener('input', event => {
  if (event.isComposing || composing) return;
  recordInput();
});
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
  if (!editor.rejected && editor.base.revision && snapshot && editor.base.revision !== snapshot.revision)
    refreshOpenCard();
}

export function newCard() {
  if (!canLeaveDocument(true)) return;
  setNameStatus('');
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
  if (hostSync.hiddenChanged()) {
    hostSync.syncFromHost();
    listDirty = false;
    renderList();
  }
  render();
}

/** The computer opened or folded the cards pane beside the conversation. */
export function onPanesChanged(layout) {
  if (hostSync.hiddenChanged()) {
    hostSync.syncFromHost();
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
  setNameStatus('');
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

function unsavedScreenReason() {
  if (composing) return '有内容没存上，先处理再导出';
  if (activeBlockConflicts > 0) return '这一块两边都改了，请选择保留哪一份';
  if (editor.pending()) return '保存结果待核对，草稿已保留。';
  if (editor.rejected === 'version_conflict') return '卡片已在别处改过，请先处理保存冲突';
  if (hasUnsavedCardDraft()) return '有内容没存上，草稿已保留';
  if (editor.base?.revision && htmlEditor) {
    const comparison = htmlEditor.compareWith(editor.base.text);
    if (comparison && !comparison.equal) return '有内容没存上';
  }
  return '';
}

function saveScreenForExport() {
  if (!composing) autoSave();
  const reason = unsavedScreenReason();
  if (!reason) return true;
  saveStatus(reason);
  ui.toast('有内容没存上，先处理再导出（见状态栏）');
  return false;
}

async function refreshScreenForExport() {
  const name = state.cardName;
  const fresh = fetchCardSnapshot(name, {display: true});
  if (!fresh) { ui.toast('暂时读不到卡片最新版本，请稍后再试'); return false; }
  const current = () => ui.els.cardBody.querySelector('iframe');
  const freshShown = frame => frame?.cardName === name && frame.cardReady === true &&
    frame.cardRawSource === fresh.content;
  const frame = current();
  if (freshShown(frame)) return true;
  renderOpenCard();
  const next = current();
  if (!next) return true;
  if (freshShown(next)) return true;
  if (!next.cardReady) await new Promise(resolve => {
    if (next.cardReady) { resolve(); return; }
    const done = () => { next.removeEventListener('load', done); resolve(); };
    next.addEventListener('load', done);
  });
  return freshShown(current());
}

let exportInProgress = false;
async function exportCurrentCard(format) {
  if (exportInProgress || !state.cardName) return;
  exportInProgress = true;
  try {
    if (editing()) {
      if (!saveScreenForExport()) return;
    } else if (!(await refreshScreenForExport())) return;
    const result = callBridge('exportCard', state.cardName, format);
    if (result?.startsWith('已复制到剪贴板：')) ui.toast(format + '到达剪切板！');
    else if (result?.startsWith('已导出到 ')) ui.toast(format + '已导出！');
    else ui.toast(result || '导出失败');
  } finally {
    exportInProgress = false;
  }
}

document.getElementById('cardExport').addEventListener('change', event => {
  const format = event.target.value;
  event.target.value = '';
  if (!format || !state.cardName) return;
  void exportCurrentCard(format);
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
