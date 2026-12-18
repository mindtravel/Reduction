import { createTextField } from '../../components/text-field.js';
import { CUSTOM_PROFILE, MODEL_PROFILES, modelResolution, pairedApiRoute } from '../../core/settings-defaults.js';
import { decodeAppInfo } from "../../core/host-payload.js";
import { callBridge, callBridgeAsync } from '../../core/bridge.js';
import { clearHistory as clearStoredHistory } from '../chat/history-store.js';
import { readSettingsForEdit, saveSettings as persistSettings, saveTaskModels, settingsFailure } from './settings-store.js';
import {createModelConflictView} from './model-settings-conflicts.js';
import { state, uid } from '../../core/state.js';
import * as ui from '../../ui/ui.js';
import './local-api-settings.js';
import { persistVoiceService, voiceServiceEdited } from './voice-service-settings.js';
import { openPromptLibrary, promptLibraryValue } from './prompt-library.js';
import { registerUpdateBlocker } from '../chat/update-install.js';
import { invalidateHarnessProbe } from './tool-plugins.js';

const field = id => document.getElementById(id);
const roleSelectors = {assistant: 'assistantProfile', worker: 'workerPlugin'};
const rolePanels = Array.from(document.querySelectorAll('[data-model-role]'));
let roleModels;
let taskConfig, taskChanges={};
const taskRole=role=>taskConfig?.roles?.[role];
const taskRoleState=role=>taskConfig?.roleSettings?.[role];
const waitingForModels=()=>desktopFolders&&taskConfig===undefined;
const taskId=({provider,model})=>'task:'+encodeURIComponent(provider)+'/'+encodeURIComponent(model);
function taskModel(role) {
  if(taskChanges[role])return taskChanges[role].selection;
  const current=taskRole(role);
  return taskRoleState(role)?.override?current:null;
}
function taskOption(select,role) {
  const selected=taskModel(role);
  const ids=new Set();
  for(const option of select.querySelectorAll('[data-task]'))option.remove();
  for(const entry of taskConfig?.models||[]){
    if(!entry.installed||!entry.provider||!entry.model||ids.has(taskId(entry)))continue;
    if(entry.roles&&!entry.roles.includes(role))continue;
    const option=new Option(entry.label||entry.name+' · '+entry.model,taskId(entry));
    ids.add(option.value);
    option.dataset.task=entry.provider;
    option.dataset.model=entry.model;
    option.disabled=!taskRole(role)||!taskConfig.workspace?.workspaceBinding;
    select.insertBefore(option,select.querySelector('option[value="custom"]'));
  }
  if(selected){
    const value=taskId(selected);
    if(!ids.has(value)){
      const option=new Option(selected.model+'（当前工作区）',value);
      option.dataset.task=selected.provider;option.dataset.model=selected.model;
      option.disabled=true;select.append(option);
    }
    select.value=value;
  }
  select.disabled=!!taskRoleState(role)?.locked||taskConfig===null||waitingForModels();
  if((taskConfig===null||waitingForModels())&&!taskChanges[role])select.value='';
  return selected;
}
window.addEventListener('reduction-task-models',({detail})=>{
  if(!roleModels||formState==='Saving'||ui.els.settingsSheet.classList.contains('hidden'))return;
  taskConfig=detail;
  document.querySelectorAll('.directory-executor').forEach(fillExecutorChoice);
  rolePanels.forEach(panel=>showRole(panel,true));
  renderSharedStatus();
  refreshAccounts();
});

/** A folder's default executor: the settings' one, or one of the executors a task can be given. */
function fillExecutorChoice(select) {
  const chosen = select.value || select.dataset.saved || '';
  select.replaceChildren(new Option('默认执行者：按设置', ''));
  const choices = taskConfig?.executors || [];
  for (const {id, label} of choices) select.append(new Option('默认执行者：' + label, id));
  if (chosen && !choices.some(choice => choice.id === chosen)) select.append(new Option('默认执行者：' + chosen + '（现在不可用）', chosen));
  select.value = chosen;
  select.hidden = !choices.length && !chosen;
}
function formats(types) {
  const names={text:'文字',image:'图片',audio:'音频'};
  return types?.map(type=>names[type]||type).join('、')||'待确认';
}
function capabilityText(capabilities) {
  if(!capabilities)return '';
  if(capabilities.source==='unknown')return '能力待确认';
  const parts=['输入 '+formats(capabilities.inputs),'输出 '+formats(capabilities.outputs)];
  if(capabilities.tools)parts.push('工具调用');
  return parts.join(' · ');
}
function describeModel(role) {
  const selected=taskModel(role);
  const effective=taskRole(role);
  let capabilities;
  const parts=[];
  if(selected){
    const entry=taskConfig?.models?.find(item=>taskId(item)===taskId(selected));
    if(entry?.installed){
      const login={ready:'已登录',signed_out:'未登录',wrong_auth:'登录方式不符'};
      if(entry.available===false)parts.push(entry.reason||'不可用');
      else parts.push(login[entry.login]||'登录待确认');
      capabilities=entry.capabilities;
    }else if(!taskChanges[role]&&effective?.configured){
      capabilities=effective.capabilities;
      if(effective?.reason)parts.push(effective.reason);
    }else{
      parts.push('本机模型暂不可用');
      if(effective?.reason)parts.push(effective.reason);
    }
  }else if(roleModels&&taskConfig!==null&&!waitingForModels()){
    const draft=roleModels[role];
    const config=draft[draft.plugin];
    if(!taskRoleState(role)?.override&&effective?.provider===draft.plugin&&effective?.model===config?.model&&!roleDirty(role))
      capabilities=effective.capabilities;
    if(!capabilities&&config){
      try{capabilities=modelResolution(role,draft).capabilities;}catch{}
    }
  }
  if(capabilities)parts.push(capabilityText(capabilities));
  if(taskRoleState(role)?.locked)parts.push('此工作区已锁定模型');
  return parts.join(' · ');
}
function renderRoleSelectors() {
  for (const select of Object.values(roleSelectors).map(field)) {
    select.replaceChildren();
    const groups = new Map();
    for (const {id, label, group} of Object.values(MODEL_PROFILES)) {
      if (group && !groups.has(group)) {
        const options = document.createElement('optgroup');
        options.label = group;
        groups.set(group, options);
        select.append(options);
      }
      (groups.get(group) || select).append(new Option(label, id));
    }
    select.append(new Option('自定义', CUSTOM_PROFILE));
    // A field kept from a newer release is not a model entry and offers no choice.
    const configured=new Set(Object.values(roleModels||{}).flatMap(role=>[role.plugin,...Object.keys(role).filter(id=>id!=='plugin'&&typeof role[id]?.baseUrl==='string')]));
    for(const id of configured)if(!MODEL_PROFILES[id]&&id!==CUSTOM_PROFILE){
      const option=new Option('自定义',id);option.dataset.custom='';select.append(option);
    }
  }
}
renderRoleSelectors();
let openedSettings;
let savedForm;
let formState='Closed', formEpoch=0, liveSettings, pollTimer, unconfirmed=false, priorSettingsBack;
let conflictBusy=false, reportedSettingsBlocked=false;
function reportSettingsBlocked(){
  const blocked=formState==='Saving'||conflictBusy;
  if(blocked===reportedSettingsBlocked)return;
  reportedSettingsBlocked=blocked;
  callBridge('settingsGuideBlocked', blocked);
}
const clone=value=>JSON.parse(JSON.stringify(value));
function markSettings(next,message='') {
  formState=next;ui.els.settingsSheet.dataset.modelState=next;
  ui.els.settingsSheet.querySelector('.sheet-body').inert=next==='Saving';
  field('modelSettingsMessage').textContent=message;
  field('saveSettings').disabled=['Reading','Saving','Unavailable'].includes(next);
  field('reloadModelSettings').disabled=['Reading','Saving'].includes(next);
  const discard=field('discardSettingsDraft');
  if (discard) {
    discard.hidden = !['Editing', 'Conflict', 'Unavailable'].includes(next);
    discard.disabled = discard.hidden || conflicts.busy;
  }
  reportSettingsBlocked();
}
function formDirty(){return savedForm!==undefined&&settingsFormSnapshot()!==savedForm;}
function roleDirty(role){return !!openedSettings&&JSON.stringify(roleModels[role])!==JSON.stringify(openedSettings.roleModels[role]);}
function syncLabel(status){
  if(!status||status.syncState==='unavailable')return '共享配置暂不可用';
  if(status.syncState==='conflict')return '存在完整配置冲突';
  if(!status.configured)return '尚未保存共享配置';
  return {local:'已加密保存到本机资料库',pending:'本机已保存，等待对端确认',synced:'对端已确认此版本'}[status.syncState]||'共享配置暂不可用';
}
function renderSharedStatus(snapshot=liveSettings||openedSettings) {
  for(const panel of rolePanels){
    const role=panel.dataset.modelRole,details=snapshot?.modelSettings?.roles?.[role];
    const status=panel.querySelector('[data-model-sync]'),button=panel.querySelector('[data-model-conflict]');
    const description=panel.querySelector('[data-model-capabilities]');
    const detailsText=describeModel(role);
    if(description.textContent!==detailsText)description.textContent=detailsText;
    description.hidden=!detailsText;
    const changed=openedSettings&&snapshot?.settingsContext?.roleRevisions?.[role]!==openedSettings.settingsContext?.roleRevisions?.[role];
    status.textContent=taskConfig===null?'本机模型暂时无法读取':Object.hasOwn(taskChanges,role)?'模型选择尚未保存':taskModel(role)?
      '仅用于本机任务':formState==='Unavailable'?'共享配置暂不可用':changed?'资料库中此角色已更新，请重新读取':
      roleDirty(role)?'本页模型修改尚未保存':syncLabel(details);
    button.hidden=!details?.conflictIds?.length;
    button.disabled=!openedSettings||['Reading','Saving','Unavailable'].includes(formState)||conflicts.busy;
  }
  field('reloadModelSettings').textContent=formDirty()||unconfirmed?'重新读取（放弃本页修改）':'重新读取设置';
}
function libraryChanged() {
  unconfirmed=unconfirmed||formState==='Saving';formEpoch++;
  markSettings('Unavailable',settingsFailure('library_changed').message);
  conflicts.invalidate();renderSharedStatus();
}
function rebaseResolvedRole(role,actual) {
  if(!openedSettings||actual.settingsContext.libraryId!==openedSettings.settingsContext.libraryId){libraryChanged();return;}
  const baseline=savedForm===undefined?null:JSON.parse(savedForm);
  openedSettings.roleModels[role]=clone(actual.roleModels[role]);
  openedSettings.settingsContext.roleRevisions[role]=actual.settingsContext.roleRevisions[role];
  openedSettings.modelSettings.roles[role]=clone(actual.modelSettings.roles[role]);
  roleModels[role]=clone(actual.roleModels[role]);state.settings=actual;liveSettings=actual;
  showRole(rolePanels.find(panel=>panel.dataset.modelRole===role));
  if(baseline){
    const ids=new Set([roleSelectors[role],role+'Base',role+'Model',role+'Key']);
    const current=JSON.parse(settingsFormSnapshot());
    baseline[0]=baseline[0].map(row=>ids.has(row[0])?current[0].find(next=>next[0]===row[0]):row);
    baseline[1][role]=clone(roleModels[role]);savedForm=JSON.stringify(baseline);
  }
  markSettings(formDirty()||unconfirmed?'Editing':'Ready','已确认此角色的完整配置，其他草稿已保留。');
  renderSharedStatus();
}
const conflicts=createModelConflictView({
  original:()=>openedSettings,token:()=>formEpoch,draft:role=>clone(roleModels[role]),isDirty:roleDirty,
  commit:rebaseResolvedRole,scopeChanged:libraryChanged,
  busyChanged:busy=>{conflictBusy=busy;reportSettingsBlocked();}
});
for(const panel of rolePanels){
  const capabilities=document.createElement('p');capabilities.className='model-sync-state';
  capabilities.dataset.modelCapabilities='';capabilities.setAttribute('aria-live','polite');
  const paired=document.createElement('p');paired.className='model-sync-state';paired.dataset.pairedTask='';paired.hidden=true;
  const summary=document.createElement('p');summary.className='model-sync-state';summary.dataset.modelSync='';
  const review=document.createElement('button');review.type='button';review.className='secondary-btn';
  review.dataset.modelConflict=panel.dataset.modelRole;review.textContent='查看完整配置冲突';review.hidden=true;
  review.onclick=()=>conflicts.open(panel.dataset.modelRole);
  panel.append(capabilities,paired,summary,review);
}
function noteSettingsEdit() {
  if(!openedSettings||['Reading','Saving','Unavailable'].includes(formState))return;
  if(formDirty()&&formState==='Ready')markSettings('Editing','修改尚未保存。');
  renderSharedStatus();
}
function scheduleStatusRefresh() {
  clearTimeout(pollTimer);
  if(ui.els.settingsSheet.classList.contains('hidden')){
    if(window.onAndroidBack===settingsBack)window.onAndroidBack=priorSettingsBack;
    return;
  }
  pollTimer=setTimeout(()=>{
    if(ui.els.settingsSheet.classList.contains('hidden'))return;
    try{
      const actual=readSettingsForEdit();
      if(openedSettings&&actual.settingsContext.libraryId!==openedSettings.settingsContext.libraryId)libraryChanged();
      else{liveSettings=actual;renderSharedStatus(actual);}
    }catch{
      if(openedSettings&&!['Reading','Saving'].includes(formState))markSettings('Unavailable','共享配置暂时无法读取，草稿已保留。');
    }
    scheduleStatusRefresh();
  },1500);
}
new MutationObserver(scheduleStatusRefresh).observe(ui.els.settingsSheet,{attributes:true,attributeFilter:['class']});
for(const event of ['input','change'])ui.els.settingsSheet.addEventListener(event,noteSettingsEdit);
field('reloadModelSettings').addEventListener('click',()=>openSettings());
function closeBlocked(){return ['Reading','Saving'].includes(formState)||conflicts.busy;}
function settingsBack(...args){
  if(!ui.els.settingsSheet.classList.contains('hidden')&&closeBlocked())return true;
  return typeof priorSettingsBack==='function'?priorSettingsBack.apply(this,args):false;
}
for(const id of ['closeSettings','settingsBackdrop'])field(id).addEventListener('click',event=>{
  if(closeBlocked()){event.preventDefault();event.stopImmediatePropagation();}
},true);
field('discardSettingsDraft').addEventListener('click',()=>{
  if(!['Editing','Conflict','Unavailable'].includes(formState)||conflicts.busy)return;
  ++formEpoch;conflicts.close();clearTimeout(pollTimer);
  taskConfig=undefined;taskChanges={};roleModels=undefined;openedSettings=undefined;liveSettings=undefined;savedForm=undefined;unconfirmed=false;
  for(const input of ui.els.settingsSheet.querySelectorAll('input,select,textarea')){
    if(['skinSelect','languageSelect'].includes(input.id))continue;
    if(input.type==='checkbox')input.checked=false;else input.value='';
  }
  directoryList.replaceChildren();
  openPromptLibrary(state.settings.promptLibrary);
  markSettings('Closed');ui.closeSheets();
});


function settingsFormSnapshot() {
  const fields = [...ui.els.settingsSheet.querySelectorAll('input, select, textarea')]
    .filter(field => !['skinSelect', 'languageSelect', ...Object.values(roleSelectors)].includes(field.id))
    .map(field => [field.id, field.type, field.value, field.checked]);
  return JSON.stringify([fields, roleModels, promptLibraryValue(), taskChanges]);
}
export function updateInstallBlockReason() {
  if(formState==='Saving'||conflicts.busy)return '设置正在保存，请等待确认后再安装更新';
  return unconfirmed||formDirty()
    ? '设置中有未保存或未确认的修改，请先保存、重新读取或放弃修改，再安装更新' : null;
}
registerUpdateBlocker(updateInstallBlockReason);

// One "Name: value" per line. A line without a value keeps its name, so saving reports it instead of dropping it.
function parseHeaders(text) {
  const headers = {};
  for (const line of text.split('\n').map(line => line.trim()).filter(Boolean)) {
    const colon = line.indexOf(':');
    headers[(colon < 0 ? line : line.slice(0, colon)).trim()] = colon < 0 ? '' : line.slice(colon + 1).trim();
  }
  return headers;
}
const headerText = headers => Object.entries(headers || {}).map(([name, value]) => name + ': ' + value).join('\n');

// What the host last found for a role's custom entry, and whether the user set the interface by hand.
const detection = {};
const manualEndpoint = {};
const endpointSignature = config => JSON.stringify([config?.baseUrl || '', config?.model || '', config?.key || '']);
const canDetect = () => typeof window.Android?.detectModelEndpoint === 'function';

// The one line a custom entry shows about its interface; opening it is the manual override.
function detectedLine(panel) {
  const role = panel.dataset.modelRole, draft = roleModels[role], config = draft[draft.plugin];
  const found = detection[role];
  const saved = openedSettings?.roleModels[role]?.[draft.plugin];
  const current = '接口类型：' + (field(role + 'Protocol').selectedOptions[0]?.text || '');
  panel.querySelector('[data-model-detected]').textContent =
    found && found.signature === endpointSignature(config) ? found.text
    : manualEndpoint[role] || !canDetect() || saved && endpointSignature(saved) === endpointSignature(config) ? current
    : '保存时自动识别接口类型';
}

// Asks the host which interface each new or edited custom entry speaks. An entry that is saved
// unchanged, or set by hand, is never probed. Returns whether any entry could not be recognised.
function undetectedPanels() {
  return rolePanels.filter(panel => {
    const role = panel.dataset.modelRole, draft = roleModels[role], config = draft[draft.plugin];
    if (!canDetect() || MODEL_PROFILES[draft.plugin] || taskModel(role) || manualEndpoint[role]) return false;
    if (!config?.baseUrl || !config.model) return false;
    const signature = endpointSignature(config), saved = openedSettings.roleModels[role]?.[draft.plugin];
    // A failure is reported once; saving again keeps the entry as it is.
    return !(saved && endpointSignature(saved) === signature) && detection[role]?.signature !== signature;
  });
}
async function detectEndpoints(panels) {
  const answers = new Map();
  let failed = false;
  for (const panel of panels) {
    const role = panel.dataset.modelRole, draft = roleModels[role], config = draft[draft.plugin];
    const signature = endpointSignature(config);
    let answer = answers.get(signature);
    if (!answer) {
      try {
        const raw = await callBridgeAsync('detectModelEndpoint', JSON.stringify({baseUrl: config.baseUrl, model: config.model,
          key: config.key, headers: config.headers || {}, sessionHeader: config.sessionHeader || ''}));
        answer = typeof raw === 'string' && raw ? JSON.parse(raw) : null;
      } catch { answer = null; }
      if (!answer) continue;
      answers.set(signature, answer);
    }
    if (answer.ok) {
      const protocol = field(role + 'Protocol');
      let option = [...protocol.options].find(option => option.value === answer.protocol);
      if (!option) protocol.append(option = new Option(answer.label, answer.protocol));
      option.text = answer.label;
      protocol.value = answer.protocol;
      detection[role] = {signature, text: '已识别：' + answer.label};
      captureRole(role);
    } else {
      failed = true;
      detection[role] = {signature, text: answer.message + '可在此手动设置；再次保存会按当前设置保存。'};
      panel.querySelector('[data-model-advanced]').open = true;
    }
    detectedLine(panel);
  }
  return failed;
}

// Model names are free text. The suggestions are the names already used with the same address.
const MODEL_NAMES_KEY = 'reduction.modelNames';
function usedModelNames() {
  try { return JSON.parse(localStorage.getItem(MODEL_NAMES_KEY) || '{}') || {}; } catch { return {}; }
}
function rememberModelNames() {
  const used = usedModelNames();
  for (const profile of Object.values(roleModels)) for (const entry of Object.values(profile)) {
    if (!entry?.baseUrl || !entry.model) continue;
    used[entry.baseUrl] = [entry.model, ...(used[entry.baseUrl] || []).filter(name => name !== entry.model)].slice(0, 20);
  }
  try { localStorage.setItem(MODEL_NAMES_KEY, JSON.stringify(used)); } catch {}
}
function suggestModelNames(role) {
  const base = field(role + 'Base').value.trim();
  const names = new Set(base ? usedModelNames()[base] || [] : []);
  for (const profile of Object.values(roleModels)) for (const entry of Object.values(profile)) {
    if (base && entry?.baseUrl === base && entry.model) names.add(entry.model);
  }
  field(role + 'ModelNames').replaceChildren(...[...names].map(name => new Option(name, name)));
}

function captureRole(role) {
  const draft = roleModels[role];
  if (taskModel(role)||!draft[draft.plugin]) return;
  const next = {
    ...draft[draft.plugin],
    baseUrl: field(role + 'Base').value.trim(), model: field(role + 'Model').value.trim(), key: field(role + 'Key').value.trim()
  };
  if (!MODEL_PROFILES[draft.plugin]) {
    // A default is left out of the saved entry, so a device on an older release can still read it.
    const protocol = field(role + 'Protocol').value;
    const sessionHeader = field(role + 'SessionHeader').value.trim();
    const headers = parseHeaders(field(role + 'Headers').value);
    delete next.protocol; delete next.sessionHeader; delete next.headers;
    if (protocol && protocol !== 'completions') next.protocol = protocol;
    if (sessionHeader) next.sessionHeader = sessionHeader;
    if (Object.keys(headers).length) next.headers = headers;
  }
  draft[draft.plugin] = next;
}

// Balance or plan of each role's saved choice, as the host answered. The host holds the keys and keeps
// answers briefly; the page asks when it opens and when the person refreshes, never on a timer.
// Only the desktop bridge answers, so the phone shows no line.
const canReadAccounts = () => typeof window.Android?.modelAccounts === 'function';
let accounts = {}, accountsTurn = 0;
function accountRequest(role) {
  const task = taskModel(role);
  if (task) return task.provider ? {role, subscription: task.provider} : null;
  const plugin = roleModels?.[role]?.plugin;
  // An unsaved choice has no saved key to ask with.
  return plugin && openedSettings?.roleModels?.[role]?.plugin === plugin ? {role, plugin} : null;
}
const accountKey = request => request ? (request.subscription ? 's:' + request.subscription : 'p:' + request.plugin) : '';
async function refreshAccounts(refresh = false) {
  if (!canReadAccounts() || !roleModels) return;
  const turn = ++accountsTurn, button = field('refreshModelAccounts');
  const roles = rolePanels.map(panel => accountRequest(panel.dataset.modelRole)).filter(Boolean);
  if (refresh) button.disabled = true;
  let answer = {};
  try {
    const raw = await callBridgeAsync('modelAccounts', JSON.stringify({refresh, roles}));
    answer = typeof raw === 'string' && raw ? JSON.parse(raw) : {};
  } catch { answer = {}; }
  if (turn !== accountsTurn) return;
  accounts = Object.fromEntries(roles.filter(row => answer[row.role]).map(row => [row.role, {key: accountKey(row), value: answer[row.role]}]));
  button.disabled = false;
  rolePanels.forEach(accountLine);
}
function accountClock(seconds, now) {
  const at = new Date(seconds * 1000), pad = value => String(value).padStart(2, '0');
  const time = pad(at.getHours()) + ':' + pad(at.getMinutes());
  return at.toDateString() === now.toDateString() ? time : (at.getMonth() + 1) + '月' + at.getDate() + '日 ' + time;
}
export function accountText(account, now = new Date()) {
  if (!account) return '';
  const symbols = {CNY: '¥', USD: '$'};
  const money = ({amount, currency}) => symbols[currency] ? symbols[currency] + amount : [amount, currency].filter(Boolean).join(' ');
  const parts = [];
  if (account.balances?.length) parts.push('余额 ' + account.balances.map(money).join(' / ') + (account.exhausted ? '，已不足' : ''));
  const windows = (account.windows || []).map(window => (window.label ? window.label + '额度' : '额度') + '已用 ' + window.usedPercent + '%' +
    (window.resetsAt ? '，' + accountClock(window.resetsAt, now) + ' 恢复' : '')).join('；');
  const plan = [account.plan, windows].filter(Boolean).join(' · ');
  if (plan) parts.push(plan);
  return parts.join(' · ');
}
function accountLine(panel) {
  const role = panel.dataset.modelRole, line = panel.querySelector('[data-model-account]');
  const kept = accounts[role], text = kept && kept.key === accountKey(accountRequest(role)) ? accountText(kept.value) : '';
  if (line.textContent !== text) line.textContent = text;
  line.hidden = !text;
  field('refreshModelAccounts').hidden = !rolePanels.some(item => !item.querySelector('[data-model-account]').hidden);
}
field('refreshModelAccounts').addEventListener('click', () => refreshAccounts(true));

function roleStatus(panel) {
  const role = panel.dataset.modelRole;
  const draft = roleModels[role];
  const config = draft[draft.plugin];
  const status = panel.querySelector('.plugin-status');
  const task=taskModel(role);
  accountLine(panel);
  status.toggleAttribute('data-harness-model',!!task);
  if(task||taskConfig===null||waitingForModels()){
    status.translate=!task;
    status.textContent=task?.model||(waitingForModels()?'正在读取模型…':'任务配置暂时不可用');
    return;
  }
  const profile = MODEL_PROFILES[draft.plugin];
  const paired=panel.querySelector('[data-paired-task]');
  paired.textContent='';paired.hidden=true;
  let resolution;
  try {resolution=modelResolution(role,draft);}catch{status.translate=true;status.textContent='暂时无法读取模型配置';return;}
  const remote=resolution.taskRole;
  if(!desktopFolders&&remote?.model){
    paired.textContent=[role==='assistant'?'电脑分配任务':'电脑执行',remote.model,
      remote.configured?capabilityText(remote.capabilities):'未配置'].filter(Boolean).join(' · ');
    paired.hidden=false;
  }
  const route = resolution.route;
  if (route === 'desktop' || route === 'check') {
    const name = document.createElement('span');
    name.translate = false;
    name.textContent = resolution.model || config?.model || draft.plugin;
    status.translate = true;
    status.replaceChildren(name, ' · ', route === 'desktop' ? '配对电脑' : '发送时核验配对电脑');
    return;
  }
  const model = config && resolution.localReady ? resolution.model : '';
  status.translate = !model;
  status.textContent = resolution.reason === 'host_unavailable' ? '暂时无法读取模型配置'
    : !resolution.known ? '此设备未安装所选模型' : profile?.model ? profile.label : model || '待配置';
}

for(const event of ['reduction-phone-workspace-access-changed']){
  window.addEventListener(event,()=>{
    if(!desktopFolders&&roleModels&&!ui.els.settingsSheet.classList.contains('hidden'))rolePanels.forEach(roleStatus);
  });
}

function showRole(panel,keepFields=false) {
  const role = panel.dataset.modelRole;
  const draft = roleModels[role];
  const selector = field(roleSelectors[role]);
  if (![...selector.options].some(option=>option.value===draft.plugin)) {
    let paired=false;try{paired=!!pairedApiRoute(role,draft);}catch{}
    const unavailable = new Option(paired ? draft.plugin + '（配对电脑）' : '自定义', draft.plugin);
    unavailable.dataset.custom = '';
    selector.append(unavailable);
  }
  selector.value = draft.plugin;
  const config = draft[draft.plugin];
  const task=taskOption(selector,role);
  panel.querySelector('[data-model-api]').classList.toggle('hidden', !!task || !config || taskConfig===null || waitingForModels());
  // Protocol and headers belong to a custom entry; a catalogue preset declares its own.
  const advanced = panel.querySelector('[data-model-advanced]');
  advanced.hidden = !!MODEL_PROFILES[draft.plugin];
  if(!keepFields){
    field(role + 'Base').value = config?.baseUrl || '';
    field(role + 'Model').value = config?.model || '';
    field(role + 'Key').value = config?.key || '';
    const protocol = field(role + 'Protocol');
    const saved = config?.protocol || 'completions';
    if (![...protocol.options].some(option => option.value === saved)) protocol.append(new Option(saved, saved));
    protocol.value = saved;
    field(role + 'SessionHeader').value = config?.sessionHeader || '';
    field(role + 'Headers').value = headerText(config?.headers);
    // Shut by default: the summary line is all a user needs to see.
    advanced.open = false;
    delete manualEndpoint[role];
  }
  suggestModelNames(role);
  detectedLine(panel);
  roleStatus(panel);
}

for (const panel of rolePanels) {
  const role = panel.dataset.modelRole;
  panel.querySelector('[data-model-api]').addEventListener('input', event => {
    // Touching the override means the user knows better than the probe.
    if (event.target.closest('[data-model-advanced]')) { manualEndpoint[role] = true; delete detection[role]; }
    captureRole(role);
    if (event.target.id === role + 'Base') suggestModelNames(role);
    detectedLine(panel);
    roleStatus(panel);
  });
  field(roleSelectors[role]).addEventListener('change', event => {
    captureRole(role);
    const id=event.target.value;
    const {task,model}=event.target.selectedOptions[0].dataset;
    const current=taskRole(role);
    const state=taskRoleState(role);
    if(task||state?.override){
      if(state?.override&&current.provider===task&&current.model===model)delete taskChanges[role];
      else taskChanges[role]={
        revision:taskChanges[role]?.revision??current.revision,
        workspaceBinding:taskChanges[role]?.workspaceBinding??taskConfig.workspace.workspaceBinding,
        selection:task?{provider:task,model}:null
      };
    } else delete taskChanges[role];
    if(task){showRole(panel);return;}
    roleModels[role].plugin = id;
    const profile=MODEL_PROFILES[id];
    if(profile){
      roleModels[role][id] ??= {baseUrl:profile.defaultBaseUrl||'',model:profile.defaultModel||'',key:''};
      if(!roleModels[role][id].baseUrl)roleModels[role][id].baseUrl=profile.defaultBaseUrl||'';
      if(!roleModels[role][id].model)roleModels[role][id].model=profile.defaultModel||'';
    } else if(id===CUSTOM_PROFILE||id.startsWith('ext-')||Object.values(roleModels).some(profile=>profile[id])) {
      roleModels[role][id] ??= {baseUrl:'',model:'',key:''};
    }
    showRole(panel);
  });
}

let clearArmed = false;
let clearTimer = null;

const directoryList = document.getElementById('agentDirectories');

const desktopFolders = document.documentElement.classList.contains('desktop-client');

const usageElements = {
  library: 'dataUsageLibrary', history: 'dataUsageHistory', diagnostics: 'dataUsageDiagnostics',
  work: 'dataUsageWork', exports: 'dataUsageExports', retired: 'dataUsageRetired'
};
function formatStorageBytes(value) {
  const bytes = Math.max(0, Number(value) || 0);
  if (bytes < 1024) return bytes + ' B';
  if (bytes < 1024 * 1024) return (bytes / 1024).toFixed(1) + ' KB';
  if (bytes < 1024 * 1024 * 1024) return (bytes / (1024 * 1024)).toFixed(1) + ' MB';
  return (bytes / (1024 * 1024 * 1024)).toFixed(1) + ' GB';
}
function renderDataUsage(snapshot) {
  if (!snapshot || typeof snapshot !== 'object') return;
  const usage = snapshot.usage || {};
  for (const [key, id] of Object.entries(usageElements)) {
    const node = document.getElementById(id);
    if (node) node.textContent = formatStorageBytes(usage[key]);
  }
  const last = document.getElementById('dataUsageLastCleanup');
  if (last) {
    const at = Number(snapshot.lastCleanupAt) || 0;
    last.textContent = at > 0 ? '上次清理：' + new Date(at).toLocaleString('zh-CN', {hour12: false}) : '上次清理：尚未清理';
  }
  const note = document.getElementById('dataUsageWorkNote');
  if (note) {
    const retained = Array.isArray(snapshot.retainedWork) ? snapshot.retainedWork.length : 0;
    note.hidden = retained === 0;
    note.textContent = retained > 0 ? '保留 ' + retained + ' 个未交付或使用中的工作目录' : '';
  }
}
function refreshDataUsage() {
  if (!desktopFolders) return;
  callBridgeAsync('dataUsage')
    .then(raw => { if (typeof raw === 'string' && raw) renderDataUsage(JSON.parse(raw)); })
    .catch(() => {});
}
const cleanupDataButton = document.getElementById('cleanupDataNow');
if (cleanupDataButton) cleanupDataButton.addEventListener('click', async () => {
  if (cleanupDataButton.disabled) return;
  const status = document.getElementById('cleanupDataStatus');
  cleanupDataButton.disabled = true;
  if (status) status.textContent = '正在清理…';
  try {
    const raw = await callBridgeAsync('cleanupDataNow');
    if (typeof raw !== 'string') throw new Error('cleanup unavailable');
    const result = JSON.parse(raw);
    let moved = 0, deleted = 0, bytes = 0;
    for (const item of result.actions || []) {
      moved += item.action === 'moved' ? Number(item.count) || 0 : 0;
      deleted += item.action === 'deleted' ? Number(item.count) || 0 : 0;
      bytes += Number(item.bytes) || 0;
    }
    const message = moved + deleted === 0 ? '没有需要清理的内容'
      : result.firstRun ? '已移入待删除 ' + moved + ' 项（' + formatStorageBytes(bytes) + '），30 天后自动删除'
      : '已处理 ' + (moved + deleted) + ' 项（' + formatStorageBytes(bytes) + '）';
    if (status) status.textContent = message;
    ui.toast(message);
    refreshDataUsage();
  } catch (_) {
    if (status) status.textContent = '清理未完成，请稍后重试';
    ui.toast('清理未完成，请稍后重试');
  } finally {
    cleanupDataButton.disabled = false;
  }
});
const openExportsButton = document.getElementById('openExportsFolder');
if (openExportsButton) openExportsButton.addEventListener('click', () => {
  if (callBridge('openExportsFolder') !== true) ui.toast('未能打开导出文件夹');
});
let choosingFolder = false;
let directoryRadioSequence = 0;

async function chooseFolder(initial = '') {
  if (choosingFolder) return null;
  choosingFolder = true;
  try {
    const response = await fetch('/chief/choose-folder', {
      method: 'POST', headers: {'X-Reduction':'1','Content-Type':'application/json'},
      body: JSON.stringify({initial})
    });
    if (!response.ok) throw Error('无法打开系统文件夹选择器');
    return (await response.json()).path || null;
  } catch (error) {
    ui.toast(error.message);
    return null;
  } finally {
    choosingFolder = false;
  }
}

function directoryIdentity(raw) {
  const path = raw.replaceAll('\\', '/');
  return /^[A-Za-z]:\//.test(path) || path.startsWith('//') ? path.replace(/\/$/,'').toLowerCase() : raw.replace(/\/$/,'');
}

function folderName(path) {
  return path.split(/[\\/]/).filter(Boolean).pop()?.replace(/:$/, '') || path;
}

function workspaceName(path, current) {
  const base = folderName(path);
  const used = new Set([...directoryList.querySelectorAll('.directory-project')].filter(el => el !== current).map(el => el.value.trim()));
  let name = base;
  for (let i = 2; used.has(name); i++) name = base + '-' + i;
  return name;
}

function addDirectory({ path = '', access = 'read', protectGit = true, projectId = '', executor = '' } = {}, workspace = false) {
  const row = document.createElement('div');
  row.className = 'agent-directory';
  const input = desktopFolders ? document.createElement('button') : createTextField({ label: '目录路径', autocomplete: 'off' });
  input.dataset.boundPath = path;
  if (desktopFolders) {
    input.type = 'button';
    input.className = 'directory-picker';
    const icon = document.createElement('span');
    icon.className = 'directory-folder-icon';
    icon.setAttribute('aria-hidden', 'true');
    const label = document.createElement('span');
    input.append(icon, label);
    function displayPath(selected) {
      input.dataset.boundPath = selected;
      input.title = selected;
      label.textContent = folderName(selected) || '选择文件夹';
      input.setAttribute('aria-label', '选择文件夹 ' + selected);
    }
    displayPath(path);
    input.onclick = async () => {
      const selected = await chooseFolder(input.dataset.boundPath);
      if (!selected || !input.isConnected || ui.els.settingsSheet.classList.contains('hidden')) return;
      if (project.value === project.dataset.suggested) {
        project.value = project.dataset.suggested = workspaceName(selected, project);
      }
      displayPath(selected);
    };
  } else {
    input.placeholder = path ? '已绑定 · 输入新目录可更换' : '输入工作区目录';
  }

  const accessOptions = document.createElement('div');
  accessOptions.className = 'directory-access-options';
  accessOptions.setAttribute('role', 'radiogroup');
  accessOptions.setAttribute('aria-label', '目录权限');
  const radioName = 'directory-access-' + (++directoryRadioSequence);
  for (const [value, label] of [['read', '只读'], ['write', '可写'], ['full', '完全权限']]) {
    const option = document.createElement('label');
    const radio = document.createElement('input');
    radio.type = 'radio';
    radio.name = radioName;
    radio.value = value;
    radio.checked = value === access;
    option.append(radio, document.createTextNode(label));
    accessOptions.append(option);
  }
  const fullNote = document.createElement('small');
  fullNote.className = 'directory-full-note settings-help';
  fullNote.textContent = '这个文件夹里的任务可以改动电脑上任何你能改的东西。';
  fullNote.hidden = access !== 'full';
  const isolationNote = document.createElement('small');
  isolationNote.className = 'directory-isolation-note settings-help';
  isolationNote.textContent = '可写文件夹之间不互相隔离：任务能删除另一个可写文件夹里的内容。';
  const gitProtect = document.createElement('label');
  gitProtect.className = 'directory-git-protect';
  const gitCheckbox = document.createElement('input');
  gitCheckbox.type = 'checkbox';
  gitCheckbox.checked = protectGit !== false;
  gitProtect.append(gitCheckbox, document.createTextNode('保护 .git（防止删除，不影响提交）'));
  gitProtect.hidden = access === 'full';
  accessOptions.addEventListener('change', () => {
    const selected = accessOptions.querySelector('input:checked')?.value || 'read';
    fullNote.hidden = selected !== 'full';
    gitProtect.hidden = selected === 'full';
  });

  const remove = document.createElement('button');
  remove.type = 'button';
  remove.className = 'secondary-btn';
  remove.textContent = '移除';
  remove.addEventListener('click', () => row.remove());

  const project = createTextField();
  project.placeholder = desktopFolders ? (workspace ? '文件夹标识' : '文件夹标识（可选）') :
    (workspace ? '工作区标识' : '工作区标识（可选）');
  project.required = workspace;
  input.required = workspace;
  project.setAttribute('aria-label', desktopFolders ? '文件夹标识' : '工作区标识');
  project.value = projectId;

  project.className = 'directory-project';
  // Who does this folder's tasks when a request names no one; the same list a task can be handed to.
  const executorChoice = document.createElement('select');
  executorChoice.className = 'directory-executor';
  executorChoice.setAttribute('aria-label', '默认执行者');
  executorChoice.dataset.saved = executor;
  fillExecutorChoice(executorChoice);
  if (desktopFolders) row.append(input, project, accessOptions, executorChoice, remove, fullNote, isolationNote, gitProtect);
  else row.append(input, accessOptions, project, remove, fullNote, isolationNote, gitProtect);
  directoryList.append(row);
  return input;
}

function addSelectedDirectory(selected, workspace) {
  const paths = [...directoryList.querySelectorAll('[data-bound-path]')];
  const key = directoryIdentity(selected);
  const existing = paths.find(el => directoryIdentity(el.dataset.boundPath) === key);
  const path = existing || addDirectory({path:selected}, workspace);
  const project = path.closest('.agent-directory').querySelector('.directory-project');
  const insideWorkspace = paths.some(el => el.dataset.boundPath &&
    el.closest('.agent-directory').querySelector('.directory-project').value.trim() &&
    key.startsWith(directoryIdentity(el.dataset.boundPath) + '/'));
  if (!project.value.trim() && (workspace || !insideWorkspace)) {
    project.value = project.dataset.suggested = workspaceName(selected, project);
  }
  if (workspace) project.required = true;
  return path;
}

const addDirectoryButton = document.getElementById('addAgentDirectory');
if (desktopFolders) addDirectoryButton.classList.add('add-action', 'add-action-folder');
addDirectoryButton.addEventListener('click', async () => {
  if (!desktopFolders) { addDirectory().focus(); return; }
  const selected = await chooseFolder();
  if (selected && !ui.els.settingsSheet.classList.contains('hidden')) addSelectedDirectory(selected, false).focus();
});

// A folder row whose tasks live in one global store offers permissions only; its 管理 opens the
// folder section of Settings at that folder, not a per-folder task view.
window.addEventListener('open-folder-settings', event => {
  const project = String(event.detail?.project || '').trim();
  openSettings();
  const advanced = document.getElementById('advancedSettings');
  if (advanced) advanced.open = true;
  const directories = directoryList.closest('details');
  if (directories) directories.open = true;
  if (!project) return;
  requestAnimationFrame(() => {
    const row = [...directoryList.querySelectorAll('.agent-directory')].find(candidate =>
      candidate.querySelector('.directory-project')?.value.trim() === project);
    if (!row) return;
    row.scrollIntoView({block: 'center'});
    row.querySelector('.directory-access-options input:checked')?.focus();
  });
});

function directoriesFromForm() {
  const entries = [];
  const seen = new Set();
  const projects = new Set();
  for (const row of directoryList.children) {
    const input = row.querySelector('[data-bound-path]');
    const raw = (desktopFolders ? '' : input.value.trim()) || input.dataset.boundPath || '';
    if (!raw && input.required) {
      ui.toast(desktopFolders ? '请输入文件夹目录' : '请输入工作区目录'); input.focus(); return null;
    }
    if (!raw) continue;
    const windowsPath = /^[A-Za-z]:[\\/]|^[\\/]{2}[^\\/]/.test(raw);
    const path = windowsPath ? raw.replaceAll('\\', '/') : raw;
    const prefix = (windowsPath ? /^(?:[A-Za-z]:\/|\/\/[^/]+\/[^/]+(?:\/|$))/ : /^(?:~\/|\/)/).exec(path)?.[0];
    const tail = prefix && path.slice(prefix.length).replace(/\/$/, '');
    const identity = directoryIdentity(raw);
    if (!prefix || /[\x00-\x1f\x7f]/.test(raw) || path.slice(prefix.length).includes('//') || (path.slice(prefix.length).startsWith('/')) ||
        (tail && tail.split('/').some(part => part === '.' || part === '..')) || seen.has(identity)) {
      ui.toast('请填写互不重复的绝对目录路径');
      input.focus();
      return null;
    }
    seen.add(identity);
    // Match the spelling used by the native host for the selected project directory.
    const savedPath = tail ? raw.replace(windowsPath ? /[\\/]$/ : /\/$/, '') : raw;
    const project = row.querySelector('.directory-project');
    const projectId = project.value.trim();
    if (!projectId && project.required) {
      ui.toast(desktopFolders ? '请输入文件夹标识' : '请输入工作区标识'); project.focus(); return null;
    }
    if (projectId && projects.has(projectId)) {
      ui.toast('每个项目只能绑定一个工作目录');
      project.focus();
      return null;
    }
    projects.add(projectId);
    const access = row.querySelector('.directory-access-options input:checked')?.value || 'read';
    const protectGit = row.querySelector('.directory-git-protect input').checked;
    const executor = row.querySelector('.directory-executor')?.value || '';
    entries.push(executor ? {path: savedPath, access, protectGit, projectId, executor} : {path: savedPath, access, protectGit, projectId});
  }
  return entries;
}

function populateSettings(actual) {
  state.settings=actual;openedSettings=clone(actual);liveSettings=actual;unconfirmed=false;
  document.getElementById('assistantName').value = state.settings.assistantName || '';
  document.getElementById('wakePhrase').value = state.settings.wakePhrase || '';
  ui.els.apiKeyInput.value = state.settings.apiKey || '';
  taskChanges={};
  roleModels = JSON.parse(JSON.stringify(state.settings.roleModels));
  renderRoleSelectors();rolePanels.forEach(panel=>showRole(panel));
  openPromptLibrary(state.settings.promptLibrary);
  if (window.Android?.checkUpdate && !document.documentElement.classList.contains('desktop-client') &&
      !ui.els.voiceSelect.querySelector('option[value="android-system"]')) {
    ui.els.voiceSelect.add(new Option('安卓原生 · 中文离线音色', 'android-system'));
  }
  ui.els.voiceSelect.value = state.settings.voice;
  ui.els.autoSpeakInput.checked = !!state.settings.autoSpeak;
  ui.els.wakeWordInput.checked = !!state.settings.wakeWordEnabled;
  ui.els.bargeInInput.checked = state.settings.bargeInEnabled !== false;
  ui.els.headsetMicInput.checked = state.settings.headsetMicEnabled === true;
  document.getElementById('summaryBeforeCut').checked = state.settings.summaryBeforeCut !== false;
  document.getElementById('summaryFolder').value = state.settings.summaryFolder || '';
  directoryList.replaceChildren();
  state.settings.agentDirectories.forEach(entry => addDirectory(entry));

  refreshAppInfo();
  savedForm = settingsFormSnapshot();
  markSettings('Ready');renderSharedStatus();
  refreshAccounts();
}
export function openSettings() {
  if(formState==='Saving'||conflicts.busy)return;
  if(window.onAndroidBack!==settingsBack){priorSettingsBack=window.onAndroidBack;window.onAndroidBack=settingsBack;}
  const wasHidden=ui.els.settingsSheet.classList.contains('hidden');
  taskConfig=undefined;
  ++formEpoch;markSettings('Reading','正在读取资料库设置…');
  ui.openSheet(ui.els.settingsSheet,ui.els.settingsBackdrop);
  try {populateSettings(readSettingsForEdit());}
  catch {markSettings('Unavailable','共享配置暂时无法读取，草稿已保留。');renderSharedStatus();}
  if(desktopFolders&&!wasHidden)window.dispatchEvent(new Event('reduction-task-harness-changed'));
  refreshDataUsage();
  scheduleStatusRefresh();
}

function openRoleAt(detail) {
  document.getElementById('settings-page-tab-0')?.click();
  const role = detail?.role === 'worker' ? 'worker' : 'assistant';
  const panel = rolePanels.find(item => item.dataset.modelRole === role) || rolePanels[0];
  if (!panel) return;
  panel.open = true;
  const select = field(roleSelectors[panel.dataset.modelRole]);
  if (detail?.provider && taskConfig && roleModels) {
    taskOption(select, panel.dataset.modelRole);
    const options = [...select.options];
    const match = options.find(option => option.dataset.task === detail.provider &&
        option.dataset.model === detail.model)
      || options.find(option => option.dataset.task === detail.provider);
    if (match && select.value !== match.value) {
      select.value = match.value;
      select.dispatchEvent(new Event('change', {bubbles:true}));
    }
  }
  panel.scrollIntoView({block:'center'});
  select?.focus({preventScroll:true});
}
window.addEventListener('reduction-settings-open-at', event => {
  const detail = event.detail;
  if (detail === 'roles' || (detail && typeof detail === 'object' && detail.role)) openRoleAt(detail);
});
export function openSettingsAt(target) {
  if(formState==='Saving'||conflicts.busy)return false;
  if(ui.els.settingsSheet.classList.contains('hidden'))openSettings();
  if(ui.els.settingsSheet.classList.contains('hidden'))return false;
  window.dispatchEvent(new CustomEvent('reduction-settings-open-at',{detail:target ?? 'connect'}));
  return true;
}

function refreshAppInfo() {
  const raw = callBridge('getAppInfo');
  ui.setAppInfo('');
  if (typeof raw === 'string' && raw && document.documentElement.classList.contains('desktop-client')) {
    ui.setAppInfo(raw);
  } else if (typeof raw === 'string' && raw) {
    try {
      const info = decodeAppInfo(JSON.parse(raw), 'appInfo');
      const host = info.pcHost ? (info.pcUser ? info.pcUser + '@' : '') + info.pcHost + ':' + (info.pcPort || 22) : '未设置';
      ui.setAppInfo(
        `版本 ${info.version} · Android ${info.android} (API ${info.sdk})\n` +
        `设备 ${info.device}\n` +
        `Key：${info.hasKey ? '已设置' : '未设置'}\n` +
        `电脑：${host}\n` +
        `音频缓存：${Number(info.cacheMb || 0).toFixed(1)} MB`
      );
    } catch (error) {
      ui.setAppInfo('');
    }
  }
}

window.addEventListener('new-workspace', async () => {
  const selected = await chooseFolder();
  if (!selected) return;
  openSettings();
  document.getElementById('settings-page-tab-0')?.click();
  for (let group = directoryList.closest('details'); group; group = group.parentElement.closest('details')) {
    group.open = true;
  }
  const path = addSelectedDirectory(selected, true);
  path.focus();
  path.scrollIntoView({ block: 'center' });
});

function currentSettingsFromForm() {
  const wakePhrase = document.getElementById('wakePhrase').value.trim();
  if (wakePhrase && !/^[a-z]+(?: +[a-z]+)*$/i.test(wakePhrase)) {
    ui.toast('唤醒词请输入英文单词，用空格分隔');
    return null;
  }
  for (const role of Object.keys(roleSelectors)) captureRole(role);
  const agentDirectories = directoriesFromForm();
  if (!agentDirectories) return null;
  return {
    agentDirectories,
    promptLibrary: promptLibraryValue(),
    assistantName: document.getElementById('assistantName').value.trim(),
    wakePhrase: document.getElementById('wakePhrase').value.trim(),
    apiKey: ui.els.apiKeyInput.value.trim(),
    roleModels,
    voice: ui.els.voiceSelect.value || openedSettings.voice,
    autoSpeak: ui.els.autoSpeakInput.checked,
    webSearchEnabled: state.settings.webSearchEnabled,
    wakeWordEnabled: ui.els.wakeWordInput.checked,
    bargeInEnabled: ui.els.bargeInInput.checked,
    headsetMicEnabled: ui.els.headsetMicInput.checked,
    summaryBeforeCut: document.getElementById('summaryBeforeCut').checked,
    summaryFolder: document.getElementById('summaryFolder').value.trim(),
    pcHost: state.settings.pcHost || '',
    pcPort: state.settings.pcPort || 22,
    pcUser: state.settings.pcUser || ''
  };
}

export function saveSettingsForm() {
  if(!openedSettings||['Reading','Saving','Unavailable'].includes(formState)||conflicts.busy)return;
  // Only edited services need a separate host receipt.
  if(!voiceServiceEdited())return saveSharedSettings();
  const turn=formEpoch;
  return persistVoiceService().then(()=>{ if(turn===formEpoch)return saveSharedSettings(); },error=>{
    ui.toast(error?.message || '语音服务未能保存');
    markSettings('Editing', error?.message || '语音服务未能保存');
  });
}

async function saveSharedSettings() {
  const turn=formEpoch,libraryId=openedSettings.settingsContext.libraryId;
  for (const role of Object.keys(roleSelectors)) captureRole(role);
  const pending=undetectedPanels();
  if(pending.length){
    markSettings('Saving','正在识别接口类型…');
    const failed=await detectEndpoints(pending);
    if(turn!==formEpoch)return;
    markSettings('Editing',failed?'有接口未能自动识别，请看对应模型下的说明。':'');
    if(failed)return;
  }
  const recognised=[...new Set(pending.map(panel=>detection[panel.dataset.modelRole]?.text).filter(Boolean))].join('；');
  const next=currentSettingsFromForm();if(!next)return;
  markSettings('Saving','正在保存并读回设置…');unconfirmed=true;
  const result=persistSettings(next,openedSettings);
  if(turn!==formEpoch)return;
  if(!result.ok){
    unconfirmed=!['revision_conflict','model_conflict','invalid_settings','library_changed'].includes(result.code);
    if(result.code==='library_changed')libraryChanged();
    else{
      markSettings(['revision_conflict','model_conflict'].includes(result.code)?'Conflict':'Editing',result.message);
      renderSharedStatus();
      try{const actual=readSettingsForEdit();if(actual.settingsContext.libraryId===libraryId){liveSettings=actual;renderSharedStatus(actual);}else libraryChanged();}catch{}
    }
    return;
  }
  if(result.settings.settingsContext.libraryId!==libraryId){libraryChanged();return;}
  const taskEdited=Object.keys(taskChanges).length>0;
  if(taskEdited){
    try{
      const saved=await saveTaskModels(taskConfig,taskChanges);
      if(turn!==formEpoch)return;
      taskConfig=saved;
      invalidateHarnessProbe();
    }catch{
      if(turn!==formEpoch)return;
      invalidateHarnessProbe();
      markSettings('Conflict','资料库已保存，本机模型未能确认。请重新读取设置后再试。');
      renderSharedStatus();return;
    }
  }
  rememberModelNames();
  populateSettings(result.settings);ui.updateHint();
  callBridge('setWakeWordEnabled',result.settings.wakeWordEnabled);
  if(result.settings.headsetMicEnabled)callBridge('requestBluetoothPermission');
  ui.closeSheets();
  window.dispatchEvent(new Event('workspace-bindings-saved'));
  ui.toast((taskEdited?'设置已保存，已确认本机模型。':'设置已保存到资料库，同步状态以对端确认为准。')+(recognised?' '+recognised:''));
}

export function testTts() {
  const voice = ui.els.voiceSelect.value;
  const apiKey = ui.els.apiKeyInput.value.trim();
  ui.toast('正在测试朗读，请确认媒体音量已打开');
  callBridge('previewVoice', uid(), apiKey, voice);
}

export function clearAudioCache() {
  const result = callBridge('clearAudioCache');
  refreshAppInfo();
  ui.toast(typeof result === 'string' && result ? result : '音频缓存未全部清除，请重试');
}

export function clearChatHistory() {
  if (!clearArmed) {
    clearArmed = true;
    ui.els.clearHistory.textContent = '再点一次确认清空';
    clearTimeout(clearTimer);
    clearTimer = setTimeout(() => {
      clearArmed = false;
      ui.els.clearHistory.textContent = '清空聊天记录';
    }, 3500);
    ui.toast('再点一次即可清空本机聊天记录');
    return;
  }
  clearTimeout(clearTimer);
  clearArmed = false;
  ui.els.clearHistory.textContent = '清空聊天记录';
  if (!clearStoredHistory()) {
    ui.toast('聊天记录清理未完成，请重试');
    return;
  }
  state.messages = [];
  ui.renderAll();
  ui.closeSheets();
  ui.toast('聊天记录已清空');
}

export function shareDiagnostics() {
  callBridge('shareDiagnostics');
}
