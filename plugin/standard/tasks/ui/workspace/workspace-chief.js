import { cardPaneActive, showPage, showTextMode, toast } from './js/ui/ui.js';
import { createWorkspaceClient } from './js/core/workspace-client.js';
import { renderSuperAgentWorkspace } from './superagent-workspace.js';
import { workspaceMentions } from './workspace-mentions.js';
import { registerFolderRowExtension, notifyFolderRowsChanged, registerFolderAdder } from './js/ui/folder-row-decorations.js';

// The folder page and the one task store behind it. A folder row opens the folder's permissions;
// the 全部任务 row opens the task list and every ticket's detail. Opening the directory never
// submits a request.
document.addEventListener('DOMContentLoaded', () => {
  const make = (tag, text, cls) => {
    const n=document.createElement(tag);
    if(text!==undefined)n.textContent=text;
    if(cls)n.className=cls;
    return n;
  };
  const button=(label,fn,cls='secondary-btn')=>{
    const n=make('button',label,cls);n.type='button';n.onclick=fn;return n;
  };
  const desktop=document.documentElement.classList.contains('desktop-client');
  const panel=document.getElementById('runProgress');
  const card=document.getElementById('cardPage'), list=document.getElementById('cardsPage');
  panel.tabIndex=-1;
  panel.setAttribute('aria-label','任务');
  panel.classList.add('hidden');
  const page=document.getElementById('runRows');
  page.className='chief-pane';
  function place() {
    const parent=card.classList.contains('hidden') ? list : card;
    if(panel.parentElement===parent)return;
    parent.prepend(panel);
  }
  new MutationObserver(place).observe(card,{attributes:true,attributeFilter:['class']});
  place();
  const header=make('header'),crumbs=make('nav',undefined,'chief-crumbs');
  crumbs.setAttribute('aria-label','任务目录路径');
  header.append(crumbs);
  const body=make('div',undefined,'chief-body'), actions=make('div',undefined,'chief-actions');
  const title=make('h2'),notice=make('p',undefined,'chief-notice'),content=make('div');
  notice.setAttribute('role','status');
  content.className='chief-content';
  body.append(title,actions,notice,content);page.replaceChildren(header,body);
  const taskStates=[['succeeded','成功','done'],['inProgress','进行中','running'],['waiting','等你','review'],['interrupted','中断','failed']];
  let screen='tasks',space,offset=0,revision=0,timer,last='';
  let nativeQuery=null;
  let managementView,managementGeneration=0;
  let folderTaskView=false,folderTasksReturnFocus=null;
  const { api, workspaceArgs } = createWorkspaceClient(desktop);
  let folderRows=new Map(), folderRowsRevision=0;
  let allTasks=null;
  const allTasksRow=desktop?make('div',undefined,'directory-row directory-workspace all-tasks-row'):null;
  if(allTasksRow){
    allTasksRow.id='allTasksRow';allTasksRow.hidden=true;allTasksRow.tabIndex=0;
    allTasksRow.setAttribute('role','button');allTasksRow.setAttribute('aria-label','全部任务');
    allTasksRow.addEventListener('keydown',event=>{
      if(event.target!==allTasksRow)return;
      if(event.key==='Enter'||event.key===' '){event.preventDefault();allTasksRow.click();}
    });
    allTasksRow.addEventListener('click',event=>{
      if(!allTasks || event.target.closest('button'))return;
      openFolderManagement(allTasks,allTasksRow.querySelector('.directory-manage'));
    });
    document.getElementById('cardList').before(allTasksRow);
  }
  const folderCount=value=>Number.isSafeInteger(value) && value>=0;
  const hasFourCounts=counts=>Boolean(counts) && ['succeeded','inProgress','interrupted'].every(key=>folderCount(counts[key]));
  function taskCount(key,label,color,value,cls='chief-count'){
    const el=make('span',undefined,cls);
    el.dataset.taskCount=key;
    const dot=make('span',undefined,'tool-dot run-dot '+(color || 'pending'));
    dot.dataset.status=label;dot.setAttribute('role','img');dot.setAttribute('aria-label',label);dot.title=label;
    el.append(dot,String(value));
    return el;
  }
  function renderAllTasks(row) {
    allTasks=row || null;
    if(!allTasksRow)return;
    allTasksRow.hidden=!row;
    allTasksRow.replaceChildren();
    if(!row)return;
    const name=row.name || '全部任务';
    allTasksRow.setAttribute('aria-label',name);
    allTasksRow.append(make('span',name,'directory-label'));
    const meta=make('span',undefined,'directory-workspace-meta');
    const metrics=make('span',undefined,'directory-task-counts');
    for(const [key,label,color] of taskStates){
      const value=folderCount(row.taskCounts?.[key])?row.taskCounts[key]:0;
      metrics.append(taskCount(key,label,color,value,'directory-task-count'));
    }
    meta.append(metrics);
    const manage=make('button','管理','directory-manage');manage.type='button';
    manage.onclick=event=>{event.stopPropagation();openFolderManagement(row,manage);};
    meta.append(manage);
    allTasksRow.append(meta);
  }
  // A folder under the single-store harness has permissions only; its 管理 opens those settings,
  // while task management stays behind 全部任务.
  function openFolderPermissions(workspace) {
    window.dispatchEvent(new CustomEvent('open-folder-settings',{detail:{project:workspace.id,name:workspace.name}}));
  }
  function decorateFolderRow(name,row) {
    const workspace=folderRows.get(name);
    if(!workspace)return false;
    const available=workspace.folderOnly ? workspace.available!==false : workspace.bound;
    row.classList.add('directory-workspace');
    row.dataset.folderWorkspace=workspace.id;
    const meta=make('span',undefined,'directory-workspace-meta');
    meta.append(make('small',!available?'目录不可用':workspace.writable?'读写':'只读','directory-access'));
    if(!workspace.folderOnly && hasFourCounts(workspace.taskCounts)){
      const metrics=make('span',undefined,'directory-task-counts');
      for(const [key,label,color] of taskStates){
        const value=folderCount(workspace.taskCounts[key])?workspace.taskCounts[key]:0;
        metrics.append(taskCount(key,label,color,value,'directory-task-count'));
      }
      meta.append(metrics);
    }else if(!workspace.folderOnly && workspace.bound)meta.append(make('span','任务数未知','directory-unknown'));
    if(available){
      const folder=make('button',undefined,'directory-folder-button');
      folder.type='button';folder.title='打开文件夹';
      folder.setAttribute('aria-label','打开 '+workspace.name+' 文件夹');
      folder.onclick=async event=>{
        event.stopPropagation();
        try{await api('open-folder',{project:workspace.id});}
        catch(error){toast(error.message || '无法打开文件夹');}
      };
      meta.append(folder);
    }
    const manage=make('button','管理','directory-manage');manage.type='button';
    manage.onclick=event=>{
      event.stopPropagation();
      if(workspace.folderOnly)openFolderPermissions(workspace);
      else openFolderManagement(workspace,manage);
    };
    meta.append(manage);
    row.append(meta);
    return true;
  }
  registerFolderRowExtension({
    folderNames:()=>[...folderRows.values()].filter(workspace=>workspace.bound || workspace.folderOnly)
      .map(workspace=>workspace.name),
    decorate:(name,row)=>decorateFolderRow(name,row)
  });
  if(desktop)registerFolderAdder(()=>window.dispatchEvent(new Event('new-workspace')));
  async function refreshFolderRows(){
    if(!desktop)return;
    const seq=++folderRowsRevision;
    try{
      const rows=await api('directory');
      if(seq!==folderRowsRevision)return;
      const next=new Map();
      let nextAllTasks=null;
      for(const row of Array.isArray(rows)?rows:[]){
        const project=row.project || row.id;
        if(!project || project==='personal')continue;
        if(row.allTasks){
          nextAllTasks={...row,id:project,project,name:row.name||'全部任务',
            bound:Boolean(row.scope),
            taskCounts:row.taskCounts && typeof row.taskCounts==='object'?row.taskCounts:null};
          continue;
        }
        if(row.protocol!=='superagent-workspace-v1' && !row.bound)continue;
        const name=row.name || row.id || project;
        if(!name || name.includes('/'))continue;
        next.set(name,{...row,id:project,project,name,
          bound:row.protocol==='superagent-workspace-v1'?Boolean(row.scope):Boolean(row.bound),
          folderOnly:row.folderOnly===true,
          available:row.available!==false,
          taskCounts:row.taskCounts && typeof row.taskCounts==='object'?row.taskCounts:null});
      }
      folderRows=next;
      renderAllTasks(nextAllTasks);
      notifyFolderRowsChanged();
    }catch(_){/* keep the rows drawn before when the host cannot answer */}
  }
  const display=s=>s.allTasks?(s.name || '全部任务'):(s.id || '历史未归属');
  const showError=e=>notice.textContent=e.message;
  function openFolderManagement(workspace,manageButton) {
    folderTaskView=true;
    folderTasksReturnFocus=manageButton || null;
    space=workspace;offset=0;nativeQuery=null;
    panel.classList.remove('hidden');
    if(!cardPaneActive())showPage('cards');
    place();
    // The open task view is the only content of the cards area; the directory comes back on 关闭.
    list.classList.add('folder-tasks-open');
    go('tasks');
    panel.scrollTop=0;
    panel.focus({preventScroll:true});
  }
  // Leaving the folder's task view restores the card directory exactly as it was.
  function closeFolderTasks() {
    const returnFocus=folderTasksReturnFocus;
    folderTasksReturnFocus=null;
    folderTaskView=false;
    list.classList.remove('folder-tasks-open');
    panel.classList.add('hidden');
    go('tasks');
    returnFocus?.focus({preventScroll:true});
  }
  window.addEventListener('workspace-bindings-saved',()=>{
    refreshFolderRows();
    if(screen==='management' && folderTaskView)go('tasks');
  });
  new IntersectionObserver(entries=>{
    clearInterval(timer);
    if(entries[0].isIntersecting && desktop && folderTaskView){ refresh();timer=setInterval(refresh,4000); }
  }).observe(panel);
  function go(next) {
    const previousManagement=managementView;managementView=undefined;previousManagement?.dispose();managementGeneration++;
    content.classList.remove('native-workspace');
    panel.classList.toggle('ledger-full',next==='tasks' && space?.protocol==='superagent-workspace-v1');
    if(next==='tasks')nativeQuery=null;
    screen=next;revision++;fetching='';last='';content.replaceChildren();actions.replaceChildren();crumbs.replaceChildren();notice.textContent='';
    page.removeAttribute('aria-busy');
    if(next==='tasks'||next==='management')header.append(actions);
    header.hidden=false;panel.scrollTop=0;
    crumbs.append(button('任务',()=>closeFolderTasks(),'text-btn chief-crumb-home'));
    if(next!=='tasks' || space){
      const separator=()=>{
        const symbol=make('span','›','chief-crumb-separator');
        symbol.setAttribute('aria-hidden','true');
        return symbol;
      };
      const name=space?display(space):'';
      const workspace=button(name,()=>go('tasks'),'text-btn');
      workspace.title=name;
      crumbs.append(separator(),workspace);
      if(next==='tasks')workspace.setAttribute('aria-current','page');
      else {
        const current=make('span',next==='management'?'设置':'任务详情','chief-crumb-current');
        current.setAttribute('aria-current','page');
        crumbs.append(separator(),current);
      }
    }
    title.hidden=false;
    page.dataset.screen=next;
    title.textContent=next==='tasks'?(desktop?display(space)+' · 任务':'工作区任务'):(desktop?display(space)+' · 设置':'工作区管理');
    if(next==='tasks' && space?.protocol==='superagent-workspace-v1'){
      actions.append(button('刷新',refresh,'text-btn'));
      const settings=button(desktop?'设置':'管理',()=>{go('management');},'text-btn');settings.dataset.openManagement='true';actions.append(settings);
    }
    if(desktop && folderTaskView && next==='tasks')actions.prepend(button('关闭',closeFolderTasks,'text-btn'));
    if(next==='management'){
      const generation=managementGeneration,binding=space;
      notice.textContent=desktop?'正在读取设置…':'正在读取工作区管理…';
      import('./superagent-panel/host.js').then(module=>{
        if(generation!==managementGeneration||screen!=='management'||space!==binding)return;
        notice.textContent='';
        managementView=module.mountSuperAgentPanel({binding,request:body=>api('panel',body),
          onClose:()=>{
            if(!managementView)return;
            managementView=undefined;
            go('tasks');
            actions.querySelector('[data-open-management]')?.focus({preventScroll:true});
          }});
        if(desktop){
          const heading=managementView.element.querySelector('.superagent-panel-title h2');
          if(heading)heading.textContent=display(space)+' · 设置';
          if(managementView.frame)managementView.frame.title=display(space)+' · 设置';
        }
      }).catch(error=>{if(generation===managementGeneration)showError(error);});
      return;
    }
    refresh();
  }
  let fetching='';
  async function refresh(){
    if(screen!=='tasks' || !space)return;
    if(document.hidden || !panel.getClientRects().length)return;
    const binding=space;
    const keyForRequest=JSON.stringify([screen,binding.id,binding.scope,offset,nativeQuery]);
    if(fetching===keyForRequest)return;
    fetching=keyForRequest;
    const seq=++revision;
    try {
      const data=await api('tasks',workspaceArgs(binding,{query:nativeQuery,offset}));
      if(seq!==revision)return;
      if(data?.protocol==='superagent-workspace-v1'){
        const key=JSON.stringify(data);if(key===last)return;last=key;notice.textContent='';
        renderSuperAgentWorkspace(content,data,{
          desktop,
          read:query=>{nativeQuery=query;last='';return refresh();},
          change:async(action,id)=>{await api(action,workspaceArgs(binding,{id}));last='';return refresh();},
          page:next=>{offset=next;nativeQuery=null;last='';return refresh();},
          back:()=>{nativeQuery=null;last='';return refresh();},
          fail:showError
        });
      }
    }catch(e){
      if(seq===revision)showError(e);
    }finally{
      if(seq===revision){fetching='';page.removeAttribute('aria-busy');}
    }
  }
  window.addEventListener('reduction-tasks-changed', () => {
    if (document.hidden) return;
    refreshFolderRows();
    last='';
    refresh();
  });
  if (desktop) window.addEventListener('reduction-task-harness-changed', () => {
    space=undefined;last='';
    refreshFolderRows();
  });
  workspaceMentions(()=>api('directory'),showTextMode);
  if(desktop){
    refreshFolderRows();
    document.getElementById('tabCards')?.addEventListener('click',()=>{
      if(folderTaskView)closeFolderTasks();else panel.classList.add('hidden');
    });
    document.getElementById('tabStream')?.addEventListener('click',()=>{panel.classList.add('hidden');});
    document.addEventListener('visibilitychange',()=>{if(!document.hidden)refreshFolderRows();});
  }
});
