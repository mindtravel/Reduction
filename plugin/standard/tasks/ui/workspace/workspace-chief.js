import { workspaceMentions } from './workspace-mentions.js';
import { reviewOrganization } from './workspace-organization-review.js';
import { userQuestions } from './workspace-questions.js';
import { registerUpdateBlocker } from './js/features/chat/update-install.js';
import { renderText } from './js/rendering/text.js';
import { bindResearchSettings } from './workspace-research-settings.js';
import { cardPaneActive, showPage, showTextMode, toast } from './js/ui/ui.js';
import { createWorkspaceClient } from './js/core/workspace-client.js';
import { statusClass } from './js/features/agents/activity-entries.js';
import { dependencyGraph } from './js/features/agents/dependency-graph.js';
import { composeOriginalTask, showTaskOriginals, taskOriginalReference } from './workspace-originals.js';
import { openWorkspaceReport, reportReference } from './workspace-reports.js';
import { renderSuperAgentWorkspace } from './superagent-workspace.js';
import { registerFolderRowExtension, notifyFolderRowsChanged, registerFolderAdder } from './js/ui/folder-row-decorations.js';

// Workspace → task list → task detail. Opening the directory never submits a request.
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
  const tabs=document.querySelector('.topbar .tabs');
  // Desktop has no top-level task tab: a folder row's 管理 opens its own task view. The phone keeps
  // the 任务 tab exactly as before.
  const open=desktop?null:button('任务',focusTasks,'tab');
  if(open){
    open.id='openTasks';open.title='查看工作区任务';open.setAttribute('aria-controls','runProgress');
    document.getElementById('tabCards').before(open);
  }
  function markTasks(active) {
    if(!open)return;
    tabs.classList.toggle('task-focus',active);
    open.classList.toggle('active',active);
    if(active)open.setAttribute('aria-current','location');else open.removeAttribute('aria-current');
  }
  let phoneTasksOpen=false, openSingleWorkspace=false;
  function focusTasks() {
    if(!desktop && !phoneTasksOpen && screen==='directory')openSingleWorkspace=true;
    phoneTasksOpen=true;
    panel.classList.remove('hidden');
    if(!cardPaneActive())showPage('cards');
    place();markTasks(true);
    panel.focus({preventScroll:true});
    inbox.refresh().catch(error=>{if(desktop)showError(error);});
    refresh();
  }
  panel.tabIndex=-1;
  panel.addEventListener('focusin',()=>markTasks(true));
  document.addEventListener('focusin',e=>{
    if(!panel.contains(e.target) && e.target!==open && e.target.closest('#streamPage,#cardPage,#cardsPage,.composer,#tabStream,#tabCards'))markTasks(false);
  });
  for(const id of ['tabStream','tabCards'])document.getElementById(id).addEventListener('click',()=>{
    markTasks(false);
    if(!desktop){phoneTasksOpen=false;panel.classList.add('hidden');clearInterval(timer);}
    // The cards tab shows the card directory alone; the task panel waits to be asked for.
    else if(id==='tabCards'){if(folderTaskView)closeFolderTasks();else panel.classList.add('hidden');}
  });
  panel.setAttribute('aria-label',desktop?'任务':'工作区与任务');
  // The old workspace directory is not part of the cards tab any more. It opens only on request.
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
  const categories={all:'全部',running:'执行中',queued:'待执行',attention:'待处理',done:'已结束'};
  const chiefStatus={queued:'待执行',running:'执行中',paused:'待处理',done:'已交付',cancelled:'已停止'};
  const taskStates=[['succeeded','成功','done'],['inProgress','进行中','running'],['waiting','等你','review'],['interrupted','中断','failed']];
  const legacyTask=t=>t?.kind==='task' || t?.kind==='node';
  let screen='directory',space,task,filter='all',offset=0,revision=0,timer,last='';
  let nativeQuery=null;
  let managementView,managementGeneration=0;
  // Opening 管理 from a folder row shows that folder's tasks; closing it restores the plain card
  // directory and puts focus back on the row's 管理 button.
  let folderTaskView=false,folderTasksReturnFocus=null;
  const { api, workspaceArgs, record } = createWorkspaceClient(desktop);
  if(desktop)bindResearchSettings(data=>api('research-settings',data));
  // The card directory asks us, from outside CARD, to put the workspace facts on its folder rows.
  // The built-in personal workspace is not a folder bound to a user directory: it stays plain.
  let folderRows=new Map(), folderRowsRevision=0;
  // The single-store harness reports one 全部任务 row above the folders. It is not a card folder,
  // so it stays outside the card tree; old harnesses never report it and the row stays hidden.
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
    const cardFolders=Array.isArray(workspace.cardFolders)?workspace.cardFolders.filter(name=>typeof name==='string'&&name):[];
    if(cardFolders.length)meta.append(make('small','记忆 '+cardFolders.join('、'),'directory-memory'));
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
  const defaultOverview=binding=>desktop && Boolean(binding?.bound);
  let topics={}, topic='all', overview=desktop, topicCounts={};
  function updateTaskTopics(select) {
    select.replaceChildren(new Option('全部类别','all'));
    for(const [id,name] of Object.entries(topics))select.add(new Option(name+'（'+(topicCounts[id] || 0)+'）',id));
    select.value=topic;
  }
  const extraColors={'执行中':'running','待执行':'pending','待处理':'environment','待恢复':'environment','等待上游验收':'pending','已交付':'done','已结束':'done'};
  function dot(label,color){
    const el=make('span',undefined,'tool-dot run-dot '+(color || extraColors[label] || statusClass(label)));
    el.dataset.status=label;el.setAttribute('role','img');el.setAttribute('aria-label',label);el.title=label;
    return el;
  }
  const tip=make('div',undefined,'chief-tooltip');
  tip.id='chief-status-tip';tip.setAttribute('role','tooltip');tip.hidden=true;document.body.append(tip);
  let tipTarget=null, pointerTarget=null;
  function hideTip(){
    if(tipTarget)tipTarget.removeAttribute('aria-describedby');
    tipTarget=null;tip.hidden=true;
  }
  function explain(target){
    const source=target.closest?.('[data-status]');
    if(!source || !panel.contains(source)){hideTip();return;}
    hideTip();tipTarget=source;source.setAttribute('aria-describedby',tip.id);
    tip.textContent=source.dataset.status;tip.hidden=false;
    const rect=(source.matches('.run-dot')?source:source.querySelector('.run-dot') || source).getBoundingClientRect();
    tip.style.left=Math.max(4,Math.min(rect.left,innerWidth-tip.offsetWidth-5))+'px';
    tip.style.top=(rect.bottom+tip.offsetHeight+6<innerHeight?rect.bottom+4:rect.top-tip.offsetHeight-4)+'px';
  }
  function syncTip(){explain(pointerTarget || document.activeElement || document.body);}
  panel.addEventListener('pointerover',e=>{pointerTarget=e.target;syncTip();});
  panel.addEventListener('pointerleave',()=>{pointerTarget=null;syncTip();});
  panel.addEventListener('focusin',e=>{pointerTarget=null;explain(e.target);});
  panel.addEventListener('focusout',()=>queueMicrotask(syncTip));
  panel.addEventListener('scroll',syncTip);
  window.addEventListener('resize',hideTip);
  const display=s=>s.allTasks?(s.name || '全部任务'):(s.id || '历史未归属');
  const boundPaths=new Map();
  let orderTokens;
  function rememberLabels(data,view){
    if(view==='directory')for(const s of data)if(s.path){
      for(const path of [s.path,s.path.replaceAll('\\','/'),s.path.replaceAll('/','\\')])boundPaths.set(path,display(s));
    }
    if(view==='tasks'){
      const ids=(data.internalLabels || []).filter(Boolean).map(id=>id.replace(/[.*+?^${}()|[\]\\]/g,'\\$&'));
      orderTokens=ids.length?new RegExp('(^|[^a-zA-Z0-9_-])(?:'+ids.join('|')+')(?=$|[^a-zA-Z0-9_-])','g'):null;
    }
  }
  function displayText(raw){
    let text=String(raw || '').replace(/\b[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}\b/gi,'该任务');
    if(orderTokens)text=text.replace(orderTokens,'$1该工单');
    for(const [path,name] of boundPaths)text=text.split(path).join(name);
    return text;
  }
  const showError=e=>notice.textContent=e.message;
  function enter(s) {
    nativeQuery=null;
    openSingleWorkspace=false;
    phoneTasksOpen=true;
    panel.classList.remove('hidden');
    space=s;filter='all';topic='all';offset=0;overview=defaultOverview(s);
    if(!cardPaneActive())showPage('cards');
    place();markTasks(true);go(s?'tasks':'directory');
    panel.scrollTop=0;
  }
  // Adding a workspace means adding a card folder bound to a disk directory. The same flow serves
  // the old panel and the card directory's own control, so there is one way to bind a folder.
  const startNewWorkspace=()=>window.dispatchEvent(new Event('new-workspace'));
  const addWorkspaceButton=()=>button(desktop?'新增文件夹':'新增工作区',event=>{
    event.currentTarget.closest('dialog[open]')?.close();
    startNewWorkspace();
  },'add-action add-action-folder');
  if(desktop)registerFolderAdder(startNewWorkspace);
  function openFolderManagement(workspace,manageButton) {
    folderTaskView=true;
    folderTasksReturnFocus=manageButton || null;
    space=workspace;task=undefined;filter='all';topic='all';offset=0;
    overview=defaultOverview(workspace);
    panel.classList.remove('hidden');
    if(!cardPaneActive())showPage('cards');
    place();markTasks(false);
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
    markTasks(false);
    go('directory');
    returnFocus?.focus({preventScroll:true});
  }
  window.addEventListener('workspace-bindings-saved',()=>{
    refreshFolderRows();
    if(screen==='management'){if(folderTaskView)go('tasks');else enter();}
    else if(screen==='directory')go('directory');
  });
  window.addEventListener('open-staff-directory',()=>enter());
  window.addEventListener('organize-open-card',e=>{
    if(!e.detail?.name)return;
    const draft=document.getElementById('textInput');
    document.getElementById('tabStream').click();showTextMode();
    draft.value=[draft.value.trim(),'请整理卡片《'+e.detail.name+'》，给我看修改预览。'].filter(Boolean).join('\n\n');
    draft.dispatchEvent(new Event('input',{bubbles:true}));draft.focus();
  });
  window.addEventListener('mount-staff-directory',async e=>{
    const target=e.detail;
    try{const spaces=await api('directory');target.replaceChildren(...(desktop?[addWorkspaceButton()]:[]),...spaces.map(s=>spaceRow(s,()=>{
      target.closest('dialog[open]')?.close();enter(s);
    })));}
    catch{target.replaceChildren(button(desktop?'打开文件夹列表':'打开工作区列表',()=>enter()));}
  });
  new IntersectionObserver(entries=>{
    clearInterval(timer);
    if(entries[0].isIntersecting && (desktop || phoneTasksOpen)){ refresh();timer=setInterval(refresh,desktop?4000:15000); }
  }).observe(panel);
  let linkedOriginal;
  function go(next,returnTarget,original) {
    const previousManagement=managementView;managementView=undefined;previousManagement?.dispose();managementGeneration++;
    content.classList.remove('native-workspace');
    panel.classList.toggle('ledger-full',['tasks','management'].includes(next) && space?.protocol==='superagent-workspace-v1');
    if(next==='directory' || next==='tasks' && space?.protocol==='superagent-workspace-v1')nativeQuery=null;
    linkedOriginal=original;
    hideTip();screen=next;revision++;fetching='';last='';content.replaceChildren();actions.replaceChildren();crumbs.replaceChildren();notice.textContent='';
    page.removeAttribute('aria-busy');topicCounts={};
    body.querySelector('.chief-filter-options')?.remove();
    if(next==='tasks'||next==='management')header.append(actions);
    else body.insertBefore(actions,notice);
    header.hidden=next==='directory';panel.scrollTop=0;
    // The desktop task page is the directory now, so a folder's task view shows 任务 as the way back
    // instead of an older 工作区 directory crumb.
    if(desktop && folderTaskView)crumbs.append(button('任务',()=>closeFolderTasks(),'text-btn chief-crumb-home'));
    else crumbs.append(button(desktop?'文件夹':'工作区',()=>enter(),'text-btn chief-crumb-home'));
    if(next!=='directory'){
      const separator=()=>{
        const symbol=make('span','›','chief-crumb-separator');
        symbol.setAttribute('aria-hidden','true');
        return symbol;
      };
      const name=display(space);
      const workspace=button(name,()=>go('tasks',desktop && screen==='detail' && legacyTask(task)?task.target:undefined),'text-btn');
      workspace.title=name;
      crumbs.append(separator(),workspace);
      if(next==='tasks')workspace.setAttribute('aria-current','page');
      else {
        const current=make('span',next==='management'?(desktop?'设置':'管理'):'任务详情','chief-crumb-current');
        current.setAttribute('aria-current','page');
        crumbs.append(separator(),current);
      }
    }
    title.hidden=false;
    page.dataset.screen=next;
    title.textContent=next==='directory'?(desktop?'文件夹':'工作区'):
      next==='tasks'?(desktop?display(space)+' · 任务':'工作区任务'):
      next==='management'?(desktop?display(space)+' · 设置':'工作区管理'):
      displayText(task.title);
    if(next==='directory' && desktop)actions.append(addWorkspaceButton());
    if(!desktop && next!=='management' && !(next==='tasks' && space?.protocol==='superagent-workspace-v1'))actions.append(button('刷新',refresh,'text-btn'));
    if(next==='tasks' && space?.protocol==='superagent-workspace-v1'){
      actions.append(button('@'+display(space),()=>mentions.address(space.id),'text-btn'));
      actions.append(button('刷新',refresh,'text-btn'));
      const settings=button(desktop?'设置':'管理',()=>{go('management');},'text-btn');settings.dataset.openManagement='true';actions.append(settings);
    }else if(next==='tasks'){
      title.hidden=true;
      const options=make('div',undefined,'chief-filter-options');
      options.hidden=true;options.id='chiefFilterOptions';
      let loadingTopics=false;
      const summary=button('筛选',async()=>{
        options.hidden=!options.hidden;summary.setAttribute('aria-expanded',String(!options.hidden));
        if(desktop || options.hidden || loadingTopics || Object.keys(topics).length)return;
        loadingTopics=true;
        try{
          const labels=await api('topics');
          if(options.isConnected){topics=labels;updateTaskTopics(byTopic);}
        }catch(error){if(options.isConnected)notice.textContent='无法读取工单类别。'+error.message;}
        finally{loadingTopics=false;}
      },'chief-filter-button');
      summary.setAttribute('aria-expanded','false');summary.setAttribute('aria-controls',options.id);
      body.insertBefore(options,notice);
      options.onkeydown=e=>{if(e.key==='Escape'){options.hidden=true;summary.setAttribute('aria-expanded','false');summary.focus();}};
      const select=make('select');select.setAttribute('aria-label','筛选任务状态');
      for(const [key,label] of Object.entries(categories))select.add(new Option(label,key));
      select.value=filter;
      const byTopic=make('select');byTopic.setAttribute('aria-label','筛选工单类别');updateTaskTopics(byTopic);
      function apply(){
        filter=select.value;topic=byTopic.value;overview=mode.value==='orders';offset=0;last='';
        const active=Number(filter!=='all')+Number(topic!=='all')+Number(overview!==defaultOverview(space));
        summary.textContent=active?'筛选 · '+active:'筛选';
        refresh();
      }
      const mode=make('select');mode.setAttribute('aria-label','工单视图');
      mode.add(new Option('待办工单','orders'));mode.add(new Option('全部任务','originals'));
      mode.value=overview?'orders':'originals';
      for(const [name,control] of [['视图',mode],['类别',byTopic],['状态',select]]){
        const label=make('label',name);label.append(control);options.append(label);control.onchange=apply;
      }
      const active=Number(filter!=='all')+Number(topic!=='all')+Number(overview!==defaultOverview(space));
      if(active)summary.textContent='筛选 · '+active;
      actions.append(summary);
      if(space.bound){
        if(desktop)actions.append(button('用原件发起任务',()=>{
          const binding=space;
          composeOriginalTask(binding.id,display(binding),api,(id,goal)=>{
            space=binding;task={id,kind:'chief',title:goal};go('detail');
          });
        },'text-btn'));
        const mention=button('@'+display(space),()=>mentions.address(space.id),'text-btn');
        mention.title=desktop?'和这个文件夹的主管对话':'和这个工作区的主管对话';actions.append(mention);
      }
    }
    // Closing a folder's task view restores the card directory, not an older task directory.
    if(desktop && folderTaskView && (next==='tasks'||next==='detail'))
      actions.prepend(button('关闭',closeFolderTasks,'text-btn'));
    const binding=space;
    if(next==='management'){
      const generation=managementGeneration;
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
        // The harness settings dialog is named for the folder and 设置, not the harness product.
        if(desktop){
          const heading=managementView.element.querySelector('.superagent-panel-title h2');
          if(heading)heading.textContent=display(binding)+' · 设置';
          if(managementView.frame)managementView.frame.title=display(binding)+' · 设置';
        }
      }).catch(error=>{if(generation===managementGeneration)showError(error);});
      return;
    }
    refresh().then(()=>{
      if(returnTarget && screen==='tasks' && space===binding)
        [...content.querySelectorAll('[data-task-target]')].find(row=>row.dataset.taskTarget===returnTarget)?.focus();
    });
  }
  panel.addEventListener('keydown',event=>{
    if(event.key==='Escape' && !event.defaultPrevented && desktop && screen==='detail' && legacyTask(task)){
      event.preventDefault();event.stopPropagation();
      const attempt=event.target.closest('.chief-attempt[open]');
      if(attempt){attempt.open=false;attempt.querySelector('summary').focus();}
      else go('tasks',task.target);
    }
  });
  function taskCount(key,label,color,value,cls='chief-count'){
    const count=make('span',undefined,cls);
    count.dataset.taskCount=key;
    count.append(dot(label,color),String(value));
    return count;
  }
  function spaceRow(s,onOpen){
    const row=button('',typeof onOpen==='function'?onOpen:()=>enter(s),'chief-row chief-space-row');row.dataset.workspace=s.id;
    const names=make('span',undefined,'chief-row-name');
    const title=make('strong',display(s));
    title.title=display(s);
    names.append(title);
    if(s.protocol==='superagent-workspace-v1'){
      row.classList.add('chief-native-space');
      names.append(make('small',!s.bound?'目录不可用':s.writable?'读写':'只读'));
      const metrics=make('span',undefined,'chief-counts');
      if(['succeeded','inProgress','interrupted'].every(key=>Number.isSafeInteger(s.taskCounts?.[key]) && s.taskCounts[key]>=0)){
        for(const [key,label,color] of taskStates){
          const value=Number.isSafeInteger(s.taskCounts?.[key]) && s.taskCounts[key]>=0 ? s.taskCounts[key] : 0;
          metrics.append(taskCount(key,label,color,value));
        }
      }else if(s.bound)metrics.textContent='任务数未知';
      row.append(names,metrics);
      return row;
    }
    if(!desktop){row.append(names);return row;}
    const counts=Object.entries(categories).filter(([key])=>key!=='all' && s.counts[key]);
    const metrics=make('span',undefined,'chief-metrics');
    metrics.append(make('strong',s.orders?s.orders+' 张工单':s.total+' 个任务'));
    const countsLine=make('span',undefined,'chief-counts');
    for(const [key,label] of counts){
      countsLine.append(taskCount(key,label,({running:'running',queued:'pending',attention:'review',done:'done'})[key],s.counts[key]));
    }
    metrics.append(countsLine);
    row.append(names,metrics);
    if(!s.bound)return row;
    const group=make('div',undefined,'chief-space');
    const folder=button('',async()=>{
      try{await api('open-folder',{project:s.id});}catch(error){showError(error);}
    },'chief-folder');
    folder.title=desktop?'打开文件夹':'打开工作区文件夹';
    folder.setAttribute('aria-label','打开 '+display(s)+' 文件夹');
    group.append(row,folder);
    return group;
  }
  function taskRow(t){
    const row=button('',()=>{
      task=t;go('detail');
      if(desktop && legacyTask(t)){title.tabIndex=-1;title.focus({preventScroll:true});}
    },'chief-row');
    row.dataset.taskKind=t.kind;
    if(t.target)row.dataset.taskTarget=t.target;
    const names=make('span',undefined,'chief-row-name');
    names.append(make('strong',displayText(t.title)));
    const q=(t.kind==='order' || t.kind==='chief') && inbox.find(space.id,t.id);
    if(q && !q.answered)names.append(make('small','待你回答'));
    else if(q?.answered)names.append(make('small','已回复助手'));
    const label=q ? (q.answered?'已回复助手':'待你回答') : (chiefStatus[t.status] || t.status);
    row.append(dot(label,q?(q.answered?'running':'review'):undefined),names);
    row.dataset.status=label;
    return row;
  }
  function summaryText(text) {
    const clean=displayText(text).trim();
    const paragraph=clean.split(/\n\s*\n/).find(value=>value.trim()) || clean;
    const chars=Array.from(paragraph);
    return chars.length>360 ? chars.slice(0,360).join('')+'…' : paragraph;
  }
  function nodeList(parent, title, source) {
    const states={pending:'待开始',running:'执行中',done:'已交付',partial:'待处理',failed:'失败',cancelled:'已停止'};
    const nodes=source.map(n=>({id:n.id,title:displayText(n.title || n.id),label:n.label,
      status:states[n.status] || n.status,deps:n.deps}));
    const graph=dependencyGraph({title,nodes});
    if(graph)parent.append(graph);
    const list=make('ul',undefined,'run-nodes');
    const byId=new Map(nodes.map(n=>[n.id,n]));
    for(const n of nodes){
      const row=make('li',undefined,'run-node');
      const head=make('div',undefined,'run-node-head');
      if(n.status)head.append(dot(n.status));
      head.append(make('strong',[n.label && '#'+n.label,n.title].filter(Boolean).join(' ')));
      if(n.status)head.append(make('span',n.status,'run-state-text'));
      row.append(head);
      const deps=Array.isArray(n.deps)?n.deps.map(id=>byId.get(id)?.title).filter(Boolean):[];
      if(deps.length)row.append(make('small','依赖 '+deps.join('、')));
      list.append(row);
    }
    parent.append(list);
  }
  function dependencyDetails() {
    const group=make('details',undefined,'run-dependency-details');
    group.dataset.key='dependencies';
    group.append(make('summary','节点与依赖','run-plan-title'));
    content.append(group);
    return group;
  }
  function legacyDetail(d) {
    const summary=summaryText(d.result || d.error || d.dispatchError || d.task);
    const seen=new Set();
    const history=desktop && Math.max(task.attemptCount || 0,task.count || 0)>1 && Array.isArray(d.history)?d.history.filter(item=>{
      if(!Number.isSafeInteger(item?.number) || item.number<1 || seen.has(item.number))return false;
      seen.add(item.number);return true;
    }):[];
    if(summary && summary!==task.title && !history.some(item=>summaryText(item.result || item.dispatchError)===summary))
      content.append(make('p',summary));
    if(task.kind==='node' && space.bound && space.scope){
      const group=dependencyDetails(),binding=space,selected=task;
      const details=make('div');group.append(details);
      let loading=false,loaded=false;
      group.ontoggle=async()=>{
        if(!group.open || !group.isConnected || loading || loaded)return;
        loading=true;details.textContent='正在读取…';
        try {
          const graph=await api('record',{project:binding.id,scope:binding.scope,kind:'node',
            planId:selected.planId,nodeId:selected.nodeId,view:'dependencies'});
          if(!group.isConnected || space!==binding || task!==selected)return;
          details.replaceChildren();
          if(graph.nodes?.length)nodeList(details,displayText(selected.title),graph.nodes);
          else details.textContent=desktop?'此文件夹没有可显示的节点。':'此工作区没有可显示的节点。';
          loaded=true;
        }catch(error){if(group.isConnected)details.textContent=error.message;}
        finally{loading=false;}
      };
    }
    for(const item of history)content.append(attemptDetail(space,item));
    if(desktop && !history.length && [d.task,d.result,d.dispatchError,d.error,d.evidence].some(value=>value && value!==summary && value!==task.title)){
      const group=make('details',undefined,'chief-attempt');
      group.append(make('summary','查看完整记录'));
      appendAttemptFields(group,d);
      content.append(group);
    }
  }
  function appendAttemptFields(body,detail) {
    for(const [field,label] of [['task','执行目标'],['result','执行结果'],['dispatchError','派发错误'],['error','错误'],['evidence','证据']]){
      if(detail[field])body.append(make('strong',label),make('pre',detail[field],'run-text'));
    }
  }
  function attemptDetail(binding,item) {
    const group=make('details',undefined,'chief-attempt');
    const toggle=make('summary');
    toggle.append(make('strong','#'+(item.label || item.number)+' · '+(item.role || '执行')+' · '+item.status));
    if(item.result)toggle.append(make('span',summaryText(item.result),'chief-attempt-preview'));
    if(item.dispatchError)toggle.append(make('span','派发错误 · '+summaryText(item.dispatchError),'chief-attempt-preview'));
    if(item.error && item.error!==item.dispatchError)toggle.append(make('span','错误 · '+summaryText(item.error),'chief-attempt-preview'));
    const body=make('div');
    group.append(toggle,body);
    let loaded=false, loading=false;
    group.ontoggle=async()=>{
      if(!group.open || loaded || loading || !group.isConnected)return;
      loading=true;body.textContent='正在读取…';
      try {
        const detail=await record(binding,{kind:'attempt',number:item.number});
        if(!group.isConnected || space!==binding)return;
        body.replaceChildren();
        appendAttemptFields(body,detail);
        loaded=body.childElementCount>0;
        if(!loaded)body.textContent='未找到这次执行记录。';
      }catch(error){if(group.isConnected)body.textContent=error.message;}
      finally{loading=false;}
    };
    return group;
  }
  function showDeliveredCards(cards, ticket) {
    const binding = space;
    const project = binding.id;
    if (cards?.length) content.append(make('h3','关联卡片'));
    for (const card of cards || []) {
      if (card.href?.startsWith('#card=')) {
        const link = make('a', card.archiveState ? card.title+'（当前卡片）' : card.title);
        link.href = card.href;
        content.append(link);
      } else if (desktop && ticket && card.packageRevision && card.id) {
        const save = button('将「' + card.title + '」存为个人卡片', async () => {
          save.disabled = true;
          try {
            const saved = await api('publish-card', {
              project, id: ticket, cardId: card.id, packageRevision: card.packageRevision
            });
            const link = make('a', card.title);
            link.href = saved.href;
            save.replaceWith(link);
          } catch (error) {
            save.disabled = false;
            showError(error);
          }
        });
        content.append(save);
      } else content.append(make('span', card.title));
      if (ticket && card.archiveState && /^[a-f0-9]{64}$/.test(card.sha256)) {
        const group=make('details');
        const summary=make('summary','查看「'+card.title+'」交付时的正文');
        const source=make('pre');
        let page=0, busy=false;
        async function loadPage() {
          if(busy || page===null)return;
          busy=true;more.disabled=true;
          try {
            const args=workspaceArgs(binding,{ticket,deliveryCard:card.id,revision:card.sha256,cardPage:page});
            const result=await api('frozen-card-page',args);
            if(!group.isConnected)return;
            source.append(document.createTextNode(result.document));
            page=result.nextPage ?? null;
            more.hidden=page===null;
          } catch (error) { if(group.isConnected)showError(error); }
          finally { busy=false;more.disabled=false; }
        }
        const more=button('继续读取',loadPage);
        source.style.whiteSpace='pre-wrap';
        group.append(summary,source,more);
        group.addEventListener('toggle',()=>{if(group.open && page===0)loadPage();});
        content.append(group);
      }
    }
  }
  function orderDetail(data) {
    const binding=space;
    const question=inbox.find(binding.id,data.id);
    if(data.summary)content.append(make('p',summaryText(data.summary)));
    if(question && !question.answered)content.append(inbox.entry(question));
    else if(!data.summary)content.append(make('p',summaryText(data.deliverable || data.title)));
    for(const paper of data.papers || [])paperActions(paper);
    const delivery=data.delivery;
    showTaskOriginals(content, desktop, binding.id, delivery?.ticket, delivery?.originals,
      args => api('task-original', workspaceArgs(binding, args)), showError);
    showDeliveredCards(delivery?.cardDeliveries, delivery?.ticket);
    if(binding.bound) {
      const materials=delivery ? [['report','查看完整汇报'],['evidence','查看验收记录']] : [['evidence','查看验收记录']];
      for(const [kind,label] of materials) {
        const group=make('details');
        group.append(make('summary',label));
        const pane=make('div'),more=button('继续读取',load,'text-btn');
        group.append(pane,more);content.append(group);more.hidden=true;
        let cursor,loaded=false,loading=false,report='';
        group.ontoggle=()=>{if(group.open && !loaded)load();};
        async function load(){
          if(loading)return;
          loading=true;more.disabled=true;
          const args=workspaceArgs(binding,{order:data.id,kind});
          if(kind==='report')Object.assign(args,{page:cursor ?? 0,ticket:delivery.ticket,revision:delivery.revision});
          else if(cursor)args.before=cursor;
          try{
            const page=await api('order-review-material',args);
            if(!group.isConnected)return;
            if(kind==='report'){
              report+=page.markdown;renderText(pane,report,{formatText:displayText});pane.style.whiteSpace='pre-wrap';
              cursor=page.nextPage;
            }else{
              for(const item of page.items){
                const when=new Date(item.at).toLocaleString();
                pane.append(make('small',when),answerParagraph(item.note));
              }
              if(!loaded && !page.items.length)pane.append(make('p','暂无验收记录'));
              cursor=page.next;
            }
            loaded=true;more.hidden=cursor==null;
          }catch(error){if(group.isConnected){more.hidden=false;showError(error);}}
          finally{loading=false;more.disabled=false;}
        }
      }
    }
    if(!delivery)return;
    if(delivery.review){
      const review=delivery.review;
      content.append(make('p',review.decision==='accepted'?'已通过验收':'已提交修改意见','chief-meta'));
      if(review.note)content.append(answerParagraph(review.note));
      return;
    }
  }
  function answerParagraph(note) {
    const paragraph=make('p');
    renderText(paragraph,note || '',{formatText:displayText});
    return paragraph;
  }
  function paperActions(t) {
    const group=make('section',undefined,'chief-paper');
    group.setAttribute('aria-label','arXiv '+t.arxivId);
    const source=make('a','arXiv '+t.arxivId);
    source.href='https://arxiv.org/pdf/'+t.arxivId;source.target='_blank';source.rel='noopener noreferrer';
    const checksum=make('details');
    checksum.append(make('summary','原文校验值'),make('code',t.pdfSha256));
    if(!/v[1-9]\d*$/.test(t.arxivId))checksum.append(make('p','这份历史原件未记录版次。'));
    group.append(source,checksum);
    if(desktop && space.arxivPdf){
      const args={project:t.project,id:t.id,sha256:t.pdfSha256,arxivId:t.arxivId};
      const preview=button('预览已核对的 PDF',async()=>{
        try{
          const {openDocument}=await import('./js/features/cards/cards.js');
          openDocument({kind:'paper',...args,title:'arXiv '+t.arxivId});
        }catch(e){showError(e);}
      },'text-btn');
      const download=button('下载已核对的 PDF',async()=>{
        download.disabled=true;
        try{
          const {readWorkspacePaper}=await import('./js/features/cards/source-storage.js');
          const url=URL.createObjectURL(new Blob([await readWorkspacePaper(args)],{type:'application/pdf'}));
          const link=make('a');link.href=url;link.download='arXiv-'+t.arxivId.replaceAll('/','_')+'.pdf';
          document.body.append(link);link.click();link.remove();
          setTimeout(()=>URL.revokeObjectURL(url),30000);
        }catch(e){showError(e);}finally{download.disabled=false;}
      },'text-btn');
      group.append(preview,download);
      if(!t.card && space.savePaper !== false){
        const accept=button('确认将此 PDF 保存为卡片',async()=>{
          accept.disabled=true;
          try{await api('approve-paper',args);await refresh();}
          catch(e){showError(e);}finally{accept.disabled=false;}
        });
        group.append(accept);
      }
    }
    if(t.card)group.append(make('p','已保存到卡片「'+t.card+'」'));
    content.append(group);
  }
  function chiefDetail(t,expanded) {
    if (linkedOriginal && t.goal) title.textContent=displayText(t.goal);
    const summary=summaryText(t.summary || t.result || t.error || t.goal);
    if(summary && summary!==task.title)content.append(make('p',summary));
    const binding=space;
    showTaskOriginals(content, desktop, binding.id, t.id, t.originals,
      args => api('task-original', workspaceArgs(binding, args)), showError);
    if(t.nodes?.length){
      const group=dependencyDetails();
      group.open=expanded.has(group.dataset.key);
      nodeList(group,displayText(t.goal || task.title),t.nodes);
    }
    showDeliveredCards(t.cardDeliveries, t.id);
    if (linkedOriginal) {
      const {id,sha256} = linkedOriginal;
      linkedOriginal=undefined;
      const row = [...content.querySelectorAll('[data-original-id]')].find(item =>
        item.dataset.originalId === id && item.dataset.originalSha === sha256);
      if (row) {
        row.focus();
        row.querySelector('[data-original-preview]')?.click();
      } else api('task-original',workspaceArgs(binding,{ticket:t.id,id,sha256,offset:0})).then(original=>{
        if(space!==binding || task?.id!==t.id) return;
        if(original.sha256!==sha256 || !original.name || !Number.isSafeInteger(original.size))
          throw Error('这项任务没有可查看的对应版本原件。');
        showTaskOriginals(content,desktop,binding.id,t.id,[{...original,id,sha256}],
          args=>api('task-original',workspaceArgs(binding,args)),showError);
        const archived=[...content.querySelectorAll('[data-original-id]')].find(item=>
          item.dataset.originalId===id && item.dataset.originalSha===sha256);
        archived?.focus();
        archived?.querySelector('[data-original-preview]')?.click();
      }).catch(error=>{if(space===binding && task?.id===t.id)showError(error);});
    }
    if(t.deliveryProgress?.fulfilled?.length || t.deliveryProgress?.missing?.length) {
      const {fulfilled,missing}=t.deliveryProgress;
      const checks=make('details');
      checks.append(make('summary','交付核对 '+fulfilled.length+'/'+(fulfilled.length+missing.length)));
      for(const item of fulfilled)checks.append(make('p','已交付 · '+item.subject));
      for(const item of missing)checks.append(make('p','待完成 · '+item.subject+(item.reason?' · '+item.reason:'')));
      content.append(checks);
    }
    if(t.toolCalls?.length) {
      const trace=make('details');
      trace.append(make('summary','工具记录（'+t.toolCalls.length+'）'));
      for(const call of t.toolCalls) {
        const state=({ok:'成功',started:'未确认',failed:'失败',cancelled:'已取消'})[call.status] || call.status;
        trace.append(make('p',call.tool+' · '+state+(call.errorCode?' · '+call.errorCode:'')+
          (call.receipts?.length?' · '+call.receipts.map(r=>r.ref).join('、'):'')));
      }
      content.append(trace);
    }
    const question=inbox.find(space.id,t.id);
    if(question && !question.answered)content.append(inbox.entry(question));
    if(desktop && space.organize && t.proposals?.length)content.append(button('查看整理建议',()=>reviewOrganization(t,api,refresh)));
    if(t.papers?.length) {
      for(const paper of t.papers)paperActions({...paper, project:t.project, id:t.id});
    } else if(t.arxivId && t.pdfSha256)paperActions(t);
    if(t.result)content.append(button('带回对话草稿',()=>{
      const input=document.querySelector('#textInput');input.value=[input.value.trim(),t.result].filter(Boolean).join('\n\n');
      input.dispatchEvent(new Event('input',{bubbles:true}));document.getElementById('tabStream').click();showTextMode();input.focus();}));
  }
  let fetching='';
  async function refresh(){
    if(screen==='management')return;
    if(document.hidden || (!desktop && !phoneTasksOpen) || !panel.getClientRects().length)return;
    const binding=space, selected=task;
    const filters={filter,offset,topic,overview};
    const keyForRequest=JSON.stringify([screen,binding?.id,binding?.scope,selected?.id,selected?.target,filter,offset,topic,overview,nativeQuery]);
    if(fetching===keyForRequest)return;
    fetching=keyForRequest;
    const seq=++revision, view=screen;
    if(!desktop && !content.childElementCount){
      page.setAttribute('aria-busy','true');
      notice.textContent=view==='directory'?'正在读取电脑工作区…':view==='tasks'?'正在读取电脑任务…':'正在读取任务详情…';
    }
    try {
      if(desktop && !Object.keys(topics).length)topics=await api('topics');
      let data;
      if(view==='directory')data=await api('directory');
      else if(view==='tasks')data=await api('tasks',workspaceArgs(binding,binding?.protocol==='superagent-workspace-v1'
        ? {query:nativeQuery,offset}:filters));
      else if(selected.kind==='order')data=await api('order',workspaceArgs(binding,{id:selected.id}));
      else if(selected.kind==='chief')data=await api('detail',workspaceArgs(binding,{id:selected.id}));
      else {
        if(last)return;
        const key=selected.kind==='task'?{kind:'task',number:selected.number}:{kind:'node',planId:selected.planId,nodeId:selected.nodeId};
        data=await record(binding,key);
      }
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
        return;
      }
      const bound=view==='directory' ? data.filter(s=>(s.bound || s.protocol==='superagent-workspace-v1') && (desktop || s.scope)) : [];
      if(!desktop){
        notice.textContent='';
        if(view==='directory' && openSingleWorkspace){
          openSingleWorkspace=false;
          if(bound.length===1){enter(bound[0]);return;}
        }
      }
      const key=JSON.stringify(data);if(key===last)return;last=key;hideTip();
      rememberLabels(data,view);
      const expanded=new Set([...content.querySelectorAll('details[open]')].map(e=>e.dataset.key));content.replaceChildren();
      if(view==='directory') {
        const archived=desktop?data.filter(s=>!s.bound && s.protocol!=='superagent-workspace-v1'):[];
        if(bound.length){
          if(!desktop)content.append(make('p','选择工作区查看电脑任务。'));
          content.append(...bound.map(spaceRow));
        }else content.append(make('p',desktop?'还没有文件夹。':'没有可查看的工作区。请在电脑绑定工作区后刷新。'));
        if(archived.length){
          const group=make('details',undefined,'chief-archive');group.dataset.key='archive';group.open=expanded.has('archive');
          group.append(make('summary','历史归档（'+archived.length+'）'),...archived.map(spaceRow));content.append(group);
        }
      } else if(view==='tasks'){
        offset=data.offset;
        topicCounts=data.topicCounts || {};
        updateTaskTopics(body.querySelector('[aria-label="筛选工单类别"]'));
        notice.textContent='';
        content.append(...data.items.map(taskRow));
        if(!data.items.length)content.append(make('p',!desktop && !overview && filter==='all' && topic==='all'
          ?'这个工作区暂无任务。':'此状态下暂无任务。'));
        if(data.total>30){const pager=make('div',undefined,'chief-pager');
          const prev=button('上一页',()=>{offset-=30;refresh();}),next=button('下一页',()=>{offset+=30;refresh();});
          prev.disabled=offset===0;next.disabled=offset+30>=data.total;
          pager.append(prev,make('span',(offset+1)+'–'+(offset+data.items.length)+' / '+data.total),next);content.append(pager);}
      } else if(task.kind==='order'){
        orderDetail(data);
      } else if(task.kind==='chief')chiefDetail(data,expanded);
      else legacyDetail(data);
    }catch(e){
      if(seq===revision){
        last='';
        if(desktop)showError(e);
        else{
          content.replaceChildren();
          notice.textContent='无法读取电脑任务。'+e.message;
        }
      }
    }finally{
      if(seq===revision){fetching='';page.removeAttribute('aria-busy');}
    }
  }
  const mentions=workspaceMentions(()=>api('directory'),showTextMode);
  const inbox=userQuestions(api,displayText,()=>{
    if(desktop && screen==='detail' && legacyTask(task))return;
    last='';refresh();
  });
  registerUpdateBlocker(()=>inbox.prepareUpdateInstall());
  window.addEventListener('reduction-tasks-changed', () => {
    if (document.hidden) return;
    inbox.refresh().catch(() => {});
    refreshFolderRows();
    last='';
    refresh();
  });
  if (desktop) window.addEventListener('reduction-task-harness-changed', () => {
    space=task=undefined;topics={};orderTokens=undefined;
    refreshFolderRows();
    go('directory');
  });
  if(!desktop){
    window.addEventListener('reduction-phone-workspace-access-changed',()=>{
      space=task=undefined;topics={};orderTokens=undefined;
      openSingleWorkspace=phoneTasksOpen;
      go('directory');
    });
    document.addEventListener('visibilitychange',()=>{if(!document.hidden)refresh();});
  }
  if(desktop){
    // The card directory shows the bound folder rows even before the task pane is opened.
    refreshFolderRows();
    document.getElementById('tabCards')?.addEventListener('click',refreshFolderRows);
    document.addEventListener('visibilitychange',()=>{if(!document.hidden)refreshFolderRows();});
  }
  go('directory');
  let linkRequest=0;
  async function followOriginal(hash) {
    const request=++linkRequest;
    try {
      const report=reportReference(hash);
      const ref=report || taskOriginalReference(hash);
      if (!ref) return;
      const spaces=await api('directory');
      if (request!==linkRequest) return;
      const binding=spaces.find(s=>s.bound && s.id===ref.project && (desktop || s.scope));
      if (!binding) throw Error(desktop?'当前设备没有这份原件所属文件夹的读取权限。':'当前设备没有这份原件所属工作区的读取权限。');
      if (report) {
        await openWorkspaceReport(report,args=>api('report-page',workspaceArgs(binding,args)));
        return;
      }
      phoneTasksOpen=true;openSingleWorkspace=false;
      panel.classList.remove('hidden');
      if (!cardPaneActive()) showPage('cards');
      place();markTasks(true);
      space=binding;task={kind:'chief',id:ref.ticket,title:'原件所属任务'};
      go('detail',undefined,ref);
    } catch (error) {
      toast(error.message || '无法打开任务原件。');
    }
  }
  window.addEventListener('open-task-original',event=>followOriginal(event.detail));
  window.addEventListener('open-workspace-report',event=>followOriginal(event.detail));
  window.addEventListener('hashchange',()=>followOriginal(location.hash));
  if (location.hash.startsWith('#task-original=') || location.hash.startsWith('#workspace-report=') || location.hash.startsWith('#chief-report=')) followOriginal(location.hash);

});
