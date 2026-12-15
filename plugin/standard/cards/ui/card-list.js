import { firstLevelFolderNames, decorateFolderRow } from '../../ui/folder-row-decorations.js';
import { LONG_PRESS_MS } from '../../core/state.js';

/** The cards as a tree of folders: each folder holds its own cards and the folders inside it. */
function folderTree(cards, mounts, extraFolders) {
  const root = { path: '', name: '', cards: [], folders: new Map(), count: 0 };
  for (const card of cards) {
    if (card.label) {
      root.count += 1;
      root.cards.push({ card, leaf: card.label });
      continue;
    }
    const parts = card.name.split('/');
    const leaf = parts.pop();
    let at = root;
    at.count += 1;
    for (const part of parts) {
      if (!at.folders.has(part)) {
        at.folders.set(part, { path: at.path ? at.path + '/' + part : part, name: part, cards: [], folders: new Map(), count: 0 });
      }
      at = at.folders.get(part);
      at.count += 1;
    }
    at.cards.push({ card, leaf });
  }
  // A bound folder may still have no cards. It is shown as an empty first-level folder.
  for (const name of extraFolders) {
    if (!root.folders.has(name))
      root.folders.set(name, { path: name, name, cards: [], folders: new Map(), count: 0 });
  }
  for (const mount of mounts) {
    let at = root;
    for (const part of mount.split('/')) at = at?.folders.get(part);
    if (at) at.mount = true;
  }
  return root;
}

function rememberCurrentRow(event) {
  const current = event.target.closest('.directory-row');
  if (!current) return;
  const list = event.currentTarget;
  list.querySelector('.directory-row[tabindex="0"]')?.setAttribute('tabindex','-1');
  current.tabIndex = 0;
  list.dataset.current = current.dataset.key;
}

const boundLists = new WeakSet();

function updateFlatCards(list, cards, openDocument) {
  const desired = new Map(cards.map(card => ['card:' + card.id, card]));
  const existing = new Map();
  for (const child of [...list.children]) {
    const key = child.dataset?.key;
    if (key && desired.has(key) && child.classList.contains('card-row') && !existing.has(key)) {
      existing.set(key, child);
    } else {
      child.remove();
    }
  }
  let cursor = list.firstElementChild;
  for (const card of cards) {
    const key = 'card:' + card.id;
    const duplicate = cards.some(other => other.id !== card.id && other.name === card.name);
    const text = duplicate ? card.name + ' · ' + card.id.slice(0, 8) : card.name;
    let element = existing.get(key);
    if (element) {
      existing.delete(key);
      const label = element.querySelector('.directory-label');
      if (label && label.textContent !== text) label.textContent = text;
      if (element.title !== text) element.title = text;
      if (element.dataset.name !== card.id) element.dataset.name = card.id;
      if (element.className !== 'directory-row card-row') element.className = 'directory-row card-row';
      if (element.getAttribute('role') !== 'treeitem') element.setAttribute('role', 'treeitem');
      if (element.getAttribute('aria-level') !== '1') element.setAttribute('aria-level', '1');
      if (element.dataset.depth !== '0') element.dataset.depth = '0';
      if (element.style.getPropertyValue('--indent') !== '0px') element.style.setProperty('--indent', '0px');
      if (element.style.getPropertyValue('--type-step') !== '0px') element.style.setProperty('--type-step', '0px');
      element.onclick = () => openDocument({kind: 'card', name: card.id});
    } else {
      element = document.createElement('button');
      element.type = 'button';
      element.className = 'directory-row card-row';
      element.setAttribute('role', 'treeitem');
      element.setAttribute('aria-level', '1');
      element.dataset.key = key;
      element.dataset.name = card.id;
      element.dataset.depth = '0';
      element.style.setProperty('--indent', '0px');
      element.style.setProperty('--type-step', '0px');
      element.tabIndex = -1;
      const label = document.createElement('span');
      label.className = 'directory-label';
      label.textContent = text;
      element.title = text;
      element.append(label);
      element.onclick = () => openDocument({kind: 'card', name: card.id});
    }
    if (cursor === element) {
      cursor = element.nextElementSibling;
    } else {
      list.insertBefore(element, cursor);
      cursor = element.nextElementSibling;
    }
  }
  for (const element of existing.values()) element.remove();
}

// The visible rows are kept in reading order, including files from mounted directories.
/** [opened] holds the folder paths the user expanded; every other folder is drawn collapsed. */
export function renderCardList(list, cards, shortcuts, opened, actions) {
  const { openDocument, readDirectory, openedSources, rememberFolders } = actions;
  const active = list.contains(document.activeElement);
  const oldTop = list.scrollTop;
  if (list.getAttribute('role') !== 'tree') list.setAttribute('role', 'tree');
  if (list.getAttribute('aria-label') !== '卡片目录') list.setAttribute('aria-label', '卡片目录');
  const flat = shortcuts.length === 0 && cards.every(card => !card.label && !card.name.includes('/'));
  if (flat) {
    updateFlatCards(list, cards, openDocument);
  } else {
  list.replaceChildren();

  function baseRow(parent, label, depth, key, tag, branch) {
    const element = document.createElement(tag);
    if (tag === 'button') element.type = 'button';
    element.className = 'directory-row ' + (branch ? 'card-folder' : 'card-row') + (depth ? ' inside' : '');
    element.setAttribute('role','treeitem');
    element.setAttribute('aria-level',String(depth + 1));
    element.dataset.key = key;
    element.dataset.depth = String(depth);
    element.style.setProperty('--indent', Math.min(depth * 18, 120) + 'px');
    element.style.setProperty('--type-step', (depth <= 3 ? depth * 2 : 6 + Math.log2(depth - 2)) + 'px');
    element.tabIndex = -1;
    const title = document.createElement('span');
    title.className = 'directory-label';
    title.textContent = label;
    element.title = label;
    element.append(title);
    parent.append(element);
    return element;
  }
  function row(parent, label, depth, key, branch) {
    return baseRow(parent,label,depth,key,'button',branch);
  }
  // A folder row holds other buttons once an extension decorates it, so it is a container rather
  // than a button. It keeps the tree item role, the roving tabindex and the arrow controls.
  function folderRow(parent, label, depth, key) {
    return baseRow(parent,label,depth,key,'div',true);
  }
  function branch(parent, label, depth, key, isOpen, changed, children) {
    const head = folderRow(parent,label,depth,key);
    const setOpen = value => {
      head.setAttribute('aria-expanded',String(value));
      head.classList.toggle('closed',!value);
    };
    function removeChildren() {
      while (head.nextElementSibling && Number(head.nextElementSibling.dataset.depth) > depth)
        head.nextElementSibling.remove();
    }
    function refresh() {
      head.focus({preventScroll:true});
      removeChildren();
      const fragment = document.createDocumentFragment();
      children(fragment,refresh);
      head.after(fragment);
    }
    setOpen(isOpen);
    if (isOpen) children(parent,refresh);
    head.onclick = event => {
      // Controls an extension adds to the row keep their own action.
      if (event.target !== head && event.target.closest('button')) return;
      const expand = head.getAttribute('aria-expanded') === 'false';
      changed(expand);
      setOpen(expand);
      if (expand) refresh();
      else removeChildren();
    };
    return head;
  }
  function source(parent, folder, relative, label, depth, origin) {
    const pathKey = JSON.stringify([origin,folder,relative]);
    branch(parent,label,depth,'source:'+pathKey,openedSources.has(pathKey),expand=>{
      if(expand) openedSources.add(pathKey); else openedSources.delete(pathKey);
      rememberFolders();
    }, (target,refresh)=>{
      const entries = readDirectory(folder,relative);
      if (!entries) {
        const retry = row(target,'目录不可读 · 重试',depth+1,'retry:'+pathKey,false);
        retry.classList.add('directory-retry');
        retry.onclick = refresh;
        return;
      }
      if (!entries.length) {
        const status = document.createElement('div');
        status.dataset.depth = String(depth+1);
        status.className = 'directory-status';
        status.setAttribute('role','status');
        status.style.paddingInlineStart = Math.min((depth+1)*18,120)+27+'px';
        status.textContent = '空目录';
        target.append(status);
        return;
      }
      for (const entry of entries) {
        const path = relative ? relative+'/'+entry.name : entry.name;
        if(entry.directory) source(target,folder,path,entry.name,depth+1,origin);
        else {
          const file = row(target,entry.name,depth+1,'file:'+JSON.stringify([origin,folder,path]),false);
          file.classList.add('card-source-file');
          file.onclick = () => openDocument({ kind: 'source', folder, relative: path });
        }
      }
    });
  }
  // Right-click, touch long press or the menu key opens the folder's only action.
  function bindFolderMenu(head, path, workspace) {
    let timer = null, origin = null, suppressClick = false;
    const cancel = () => { clearTimeout(timer); timer = null; origin = null; };
    head.addEventListener('contextmenu', event => {
      event.preventDefault();
      actions.folderMenu(head, path, workspace, event.clientX, event.clientY);
    });
    head.addEventListener('keydown', event => {
      if (event.key !== 'ContextMenu' && !(event.shiftKey && event.key === 'F10')) return;
      event.preventDefault();
      const box = head.getBoundingClientRect();
      actions.folderMenu(head, path, workspace, box.left, box.bottom);
    });
    head.addEventListener('pointerdown', event => {
      if (event.pointerType === 'mouse' || event.button !== 0) return;
      origin = {x:event.clientX, y:event.clientY};
      clearTimeout(timer);
      timer = setTimeout(() => {
        if (!origin) return;
        suppressClick = true;
        origin = null;
        actions.folderMenu(head, path, workspace, event.clientX, event.clientY);
        setTimeout(() => { suppressClick = false; }, 600);
      }, LONG_PRESS_MS);
    });
    head.addEventListener('pointermove', event => {
      if (origin && (Math.abs(event.clientX - origin.x) > 10 || Math.abs(event.clientY - origin.y) > 10)) cancel();
    });
    head.addEventListener('pointerup', cancel);
    head.addEventListener('pointercancel', cancel);
    head.addEventListener('click', event => {
      if (!suppressClick) return;
      suppressClick = false;
      event.preventDefault();
      event.stopImmediatePropagation();
    }, true);
  }
  function draw(parent,folder,depth) {
    if(folder.mount) source(parent,folder.path,'','原件',depth,'mount');
    for(const {card,leaf} of folder.cards) {
      const duplicate = folder.cards.some(entry => entry.card.id !== card.id && entry.card.name === card.name);
      const button = row(parent,duplicate ? leaf + ' · ' + card.id.slice(0,8) : leaf,depth,'card:'+card.id,false);
      button.dataset.name = card.id;
      button.onclick = () => openDocument({ kind: 'card', name: card.id });
    }
    // A first-level folder offered by an extension is bound to a disk directory. It leads the
    // directory; ordinary card folders follow. Both groups keep their name order.
    const pinned = depth === 0 ? new Set(firstLevelFolderNames()) : null;
    const rank = name => pinned?.has(name) ? 0 : 1;
    for(const name of [...folder.folders.keys()].sort((a,b)=>rank(a)-rank(b)||a.localeCompare(b,'zh'))) {
      const inner = folder.folders.get(name);
      const head = branch(parent,name,depth,'folder:'+inner.path,opened.has(inner.path),expand=>{
        if(expand) opened.add(inner.path); else opened.delete(inner.path);
        rememberFolders();
      },target=>draw(target,inner,depth+1));
      head.dataset.folder = inner.path;
      // Only a first-level folder can stand for a workspace; deeper folders stay plain.
      const decorated = depth === 0 && decorateFolderRow(name, head);
      if (decorated) head.classList.add('directory-workspace');
      else {
        const count = document.createElement('span');
        count.className = 'count';
        count.textContent = String(inner.count);
        head.append(count);
      }
      if (actions.folderMenu) bindFolderMenu(head, inner.path, decorated);
    }
  }
  const fragment = document.createDocumentFragment();
  for(const {folder,label} of shortcuts) source(fragment,folder,'',label,0,'shortcut');
  draw(fragment,folderTree(cards,shortcuts.map(item=>item.folder),firstLevelFolderNames()),0);
  list.append(fragment);
  }
  if (!list.childElementCount) {
    const empty = document.createElement('div');
    empty.className='card-empty';empty.textContent='还没有卡片。';
    list.append(empty);
  }

  function rows(){return [...list.querySelectorAll('.directory-row')];}
  const remembered = rows().find(el=>el.dataset.key===list.dataset.current) || rows()[0];
  if(remembered) {
    if (remembered.tabIndex !== 0) remembered.tabIndex = 0;
    if (list.dataset.current !== remembered.dataset.key) list.dataset.current = remembered.dataset.key;
    if(active && document.activeElement !== remembered) remembered.focus({preventScroll:true});
  }
  for (const row of rows()) if (row !== remembered && row.tabIndex !== -1) row.tabIndex = -1;
  list.scrollTop = oldTop;
  if (!boundLists.has(list)) {
    list.addEventListener('focusin',rememberCurrentRow);
    list.addEventListener('click',rememberCurrentRow,true);
    boundLists.add(list);
  }
  list.onkeydown = event => {
    if(event.altKey||event.metaKey||event.ctrlKey||event.shiftKey||event.isComposing)return;
    const current=event.target.closest('.directory-row');
    if(!current)return;
    // A folder row is a container, not a native button: Enter and Space still expand or fold it.
    if((event.key==='Enter'||event.key===' ') && event.target===current && current.tagName!=='BUTTON'){
      event.preventDefault();event.stopPropagation();current.click();return;
    }
    if(!['Home','End','ArrowDown','ArrowUp','ArrowRight','ArrowLeft'].includes(event.key))return;
    event.preventDefault();event.stopPropagation();
    const all=rows(),index=all.indexOf(current),depth=Number(current.dataset.depth);
    const expanded=current.getAttribute('aria-expanded');
    let target;
    switch(event.key){
      case 'Home': target=all[0];break;
      case 'End': target=all.at(-1);break;
      case 'ArrowDown': target=all[index+1];break;
      case 'ArrowUp': target=all[index-1];break;
      case 'ArrowRight':
        if(expanded==='false')current.click();
        else if(expanded==='true' && Number(all[index+1]?.dataset.depth)>depth)target=all[index+1];
        break;
      case 'ArrowLeft':
        if(expanded==='true')current.click();
        else target=all.slice(0,index).reverse().find(el=>Number(el.dataset.depth)<depth);
        break;
    }
    target?.focus();
  };
}
