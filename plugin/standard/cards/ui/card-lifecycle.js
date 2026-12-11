import { callBridge } from '../../core/bridge.js';
import { firstLevelFolderNames } from '../../ui/folder-row-decorations.js';
import { currentCardWriteScope, forgetCardWrite, pendingCardWrite, pendingLifecycleWrites, readEditorSnapshot, runCardWrite } from './card-write.js';

import { cardWriteSucceeded } from './card-write-contract.js';
const intentKey = (action, id) => 'lifecycle:' + action + ':' + id;

function submit(key, input, action, notify, expectedScope, observed = () => {}) {
  const result = runCardWrite(key, input, expectedScope);
  observed(result);
  if (result.status === 'unavailable') {
    notify('个人库暂未就绪，本次操作尚未提交');
    return false;
  }
  if (result.status === 'pending') {
    notify('操作结果待核对，可在回收站重试');
    return false;
  }
  if (result.status === 'scope_changed') {
    notify('个人库已变化，请返回原来的库核对操作结果');
    return false;
  }
  forgetCardWrite(key, result.request);
  if (cardWriteSucceeded(action,result.status)) return true;
  notify(result.status === 'path_conflict' ? '目标位置已有另一张卡片' :
    result.status === 'storage_error' ? '无法在本机保存提交记录，请重试' : '操作失败，请核对卡片的当前状态');
  return false;
}

export function deleteCardWithReceipt(snapshot, notify) {
  const {cardId, revision, scope} = snapshot;
  return submit(intentKey('delete', cardId), {action:'delete', cardId, revision}, 'delete', notify, scope);
}

function action(label, run) {
  const button = document.createElement('button');
  button.type = 'button';
  button.className = 'text-btn';
  button.textContent = label;
  button.onclick = run;
  return button;
}

function sheet(title) {
  const dialog = document.createElement('dialog');
  dialog.className = 'card-lifecycle-dialog';
  const heading = document.createElement('h2');
  heading.textContent = title;
  const header = document.createElement('header');
  header.append(heading, action('关闭', () => dialog.close()));
  dialog.append(header);
  dialog.setAttribute('aria-label',title);
  dialog.addEventListener('close', () => dialog.remove(), {once:true});
  document.body.append(dialog);
  return dialog;
}

export function chooseCardDestination(card, path, cards, moved, notify) {
  const key = intentKey('move', card);
  const pending = pendingCardWrite(key);
  let snapshot = pending ?? readEditorSnapshot(card);
  if (!snapshot?.revision) return notify('未能读取卡片版本');
  // A workspace is a first-level folder even before any card lives in it.
  const directories = new Set(['', ...firstLevelFolderNames()]);
  for (const entry of cards) {
    if (entry.locked) continue;
    const parts = entry.name.split('/');
    for (let i=1; i<parts.length; i++) directories.add(parts.slice(0,i).join('/'));
  }
  const index = path.lastIndexOf('/');
  let title = path.slice(index+1);
  const dialog = sheet('移动卡片');
  const folder = document.createElement('select');
  folder.setAttribute('aria-label','目标目录');
  for (const item of [...directories].sort((a,b)=>a.localeCompare(b))) folder.add(new Option(item || '卡库根目录',item));
  folder.value = index < 0 ? '' : path.slice(0,index);
  let conflict = false;
  const review = document.createElement('details');
  const reviewTitle = document.createElement('summary');
  const reviewContent = document.createElement('pre');
  review.append(reviewTitle, reviewContent);
  review.hidden = true;
  const move = action(pending ? '重试移动' : '移动到此目录', () => {
    if (conflict) {
      const latest = readEditorSnapshot(card);
      if (!latest || latest.scope !== snapshot.scope) {
        notify('未能核对原卡库中的当前版本，请保留此操作并稍后重试');
        return;
      }
      snapshot = latest;
      path = latest.path;
      title = path.slice(path.lastIndexOf('/') + 1);
      reviewTitle.textContent = '当前卡片：' + path;
      reviewContent.textContent = new DOMParser().parseFromString(latest.content,'text/html').body.textContent;
      review.hidden = false;
      review.open = true;
      conflict = false;
      move.textContent = '按核对后的版本移动';
      notify('已读取当前路径和正文，请核对后再次点击移动');
      return;
    }
    const frozen = pendingCardWrite(key);
    const target = frozen?.path ?? (folder.value ? folder.value+'/'+title : title);
    if (!frozen && target === path) { dialog.close(); return; }
    let result;
    if (!submit(key, {action:'move', cardId:card, revision:snapshot.revision, path:target}, 'move', notify, snapshot.scope, value => { result = value; })) {
      folder.disabled = Boolean(pendingCardWrite(key));
      conflict = result?.status === 'version_conflict';
      move.textContent = folder.disabled ? '重试移动' : conflict ? '核对当前版本' : '移动到此目录';
      return;
    }
    dialog.close();
    moved(card, target);
  });
  folder.disabled = Boolean(pending);
  dialog.append(folder, move, review);
  dialog.showModal();
}

export function openCardTrash(refresh, notify) {
  const dialog = sheet('回收站');
  const pending = document.createElement('div');
  const rows = document.createElement('div');
  dialog.append(rows, pending);
  function render() {
    pending.replaceChildren();
    const writes = pendingLifecycleWrites();
    for (const {key, request} of writes) {
      const label = {move:'移动', delete:'删除', restore:'恢复'}[request.action];
      if (!label) continue;
      pending.append(action('重试上次'+label, () => {
        if (!submit(key, undefined, request.action, notify)) return;
        refresh();
        render();
        notify(label+'已完成');
      }));
    }
    try {
      const scope = currentCardWriteScope();
      if (!scope) throw Error('个人库暂未就绪');
      const data = JSON.parse(callBridge('listTrashedCards') || 'null');
      if (!Array.isArray(data)) throw Error();
      rows.replaceChildren();
      for (const item of data) {
        const line = document.createElement('div');
        const label = document.createElement('span');
        label.textContent = item.path;
        const date = document.createElement('small');
        date.textContent = new Date(item.deletedAt).toLocaleString();
        const detail = document.createElement('div');
        detail.append(label,date);
        const key = intentKey('restore', item.trashId);
        line.append(detail,action('恢复', () => {
          if (!submit(key, {action:'restore', trashId:item.trashId}, 'restore', notify, scope)) {
            render();
            return;
          }
          refresh();
          render();
          notify('已恢复“'+item.path+'”');
        }));
        rows.append(line);
      }
      if (!data.length) rows.textContent = '回收站为空';
    } catch { rows.textContent = '读取回收站失败'; }
  }
  render();
  dialog.showModal();
}
