// Owns the conflict banner and its three choices, drawn only from CardEditorSession state;
// never decides whether a draft conflicts, merges versions, or keeps a second draft copy.
import { state } from '../../core/state.js';
import * as ui from '../../ui/ui.js';
import { planMerge } from './merge.js';
import { editorBase } from './editor-session.js';
import { fetchCardSnapshot } from './card-write.js';
import { settleAttachments, trackedDraftAttachments } from './attachment-insertion.js';

export function showBlockComparison({heading = '两个版本的不同', rows = []}) {
  const dialog = document.createElement('dialog');
  dialog.className = 'card-conflict-compare';
  dialog.setAttribute('aria-label', '比较两个版本');
  const title = document.createElement('h2');
  title.textContent = heading;
  const close = document.createElement('button');
  close.type = 'button';
  close.textContent = '关闭';
  close.onclick = () => dialog.close();
  const body = document.createElement('div');
  for (const [label, value] of rows) {
    const row = document.createElement('p');
    row.textContent = label + '：' + (value ?? '');
    body.append(row);
  }
  dialog.append(title, close, body);
  dialog.addEventListener('close', () => dialog.remove(), {once:true});
  document.body.append(dialog);
  dialog.showModal();
}

export function createCardConflict({editor, fields, pageMode, autoSave, showWriteRejection, saveStatus, refreshDraftPreview}) {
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

  return {showVersionConflict};
}
