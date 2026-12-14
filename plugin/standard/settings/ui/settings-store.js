import {callBridge} from '../../core/bridge.js';
import {DEFAULT_SETTINGS} from '../../core/settings-defaults.js';
import {decodeSettings,decodeSettingsSaveReceipt,decodeModelSettingsConflict,decodeSettingsContext} from '../../core/host-payload.js';

export {DEFAULT_SETTINGS};
export let settingsNeedConfiguration=false;
const roles=new Set(['assistant','orchestrator','worker']);
export function settingsFailure(code='unavailable') {
  const messages={
    library_changed:'个人资料库已切换，请保留草稿并重新打开设置。',
    revision_conflict:'模型设置已在其他设备或窗口修改，请保留草稿并重新读取。',
    model_conflict:'模型设置存在同步冲突，请保留草稿并先核对完整配置。',
    invalid_settings:'设置格式无效，草稿已保留。'
  };
  return {version:1,ok:false,code,message:messages[code] ?? '尚未确认保存结果，请保留草稿并重新读取设置。'};
}
export function loadSettings() {
  const raw=callBridge('loadSettings');
  settingsNeedConfiguration=raw==='';
  if(raw===undefined||settingsNeedConfiguration)return {...DEFAULT_SETTINGS};
  return decodeSettings(JSON.parse(raw));
}
export function readSettingsForEdit() {
  const actual=loadSettings();
  if(!actual.settingsContext||!actual.modelSettings)throw Error('Shared settings snapshot unavailable');
  return actual;
}
function scope(context) {
  const expected=decodeSettingsContext(context,'settingsContext');
  const actual=readSettingsForEdit();
  if(actual.settingsContext.libraryId!==expected.libraryId)return settingsFailure('library_changed');
  return {ok:true,actual,expected};
}
function parse(raw,decoder) {
  if(typeof raw!=='string')throw Error('Unconfirmed settings receipt');
  return decoder(JSON.parse(raw));
}
function confirmed(receipt,libraryId) {
  if(!receipt.ok)return settingsFailure(receipt.code);
  if(receipt.settings.settingsContext.libraryId!==libraryId)return settingsFailure('library_changed');
  if(readSettingsForEdit().settingsContext.libraryId!==libraryId)return settingsFailure('library_changed');
  settingsNeedConfiguration=false;
  return receipt;
}
export function saveSettings(settings,original) {
  let validated,base;
  try {validated=decodeSettings(settings);base=decodeSettings(original);}
  catch{return settingsFailure('invalid_settings');}
  try {
    const check=scope(base.settingsContext);
    if(!check.ok)return check;
    const receipt=parse(callBridge('saveSettings',JSON.stringify({original:base,settings:validated})),decodeSettingsSaveReceipt);
    return confirmed(receipt,check.expected.libraryId);
  }catch{return settingsFailure();}
}
export function readModelSettingsConflict(role,original) {
  if(!roles.has(role))return settingsFailure('invalid_settings');
  try {
    const check=scope(original.settingsContext);
    if(!check.ok)return check;
    const context=check.actual.settingsContext;
    const receipt=parse(callBridge('modelSettingsConflict',JSON.stringify({mode:'read',role,settingsContext:context})),decodeModelSettingsConflict);
    if(!receipt.ok)return settingsFailure(receipt.code);
    if(receipt.role!==role)throw Error('Wrong conflict role');
    if(receipt.settingsContext.libraryId!==context.libraryId)return settingsFailure('library_changed');
    const current=scope(context);
    if(!current.ok)return current;
    if(receipt.settingsContext.roleRevisions[role]!==context.roleRevisions[role]||
       current.actual.settingsContext.roleRevisions[role]!==receipt.settingsContext.roleRevisions[role])
      return settingsFailure('revision_conflict');
    return receipt;
  }catch{return settingsFailure();}
}
export function resolveModelSettingsConflict(role,candidateId,context) {
  if(!roles.has(role)||(candidateId!==null&&typeof candidateId!=='string'))return settingsFailure('invalid_settings');
  try {
    const check=scope(context);
    if(!check.ok)return check;
    if(check.actual.settingsContext.roleRevisions[role]!==check.expected.roleRevisions[role])return settingsFailure('revision_conflict');
    const receipt=parse(callBridge('modelSettingsConflict',JSON.stringify({mode:'resolve',role,candidateId,settingsContext:check.expected})),decodeSettingsSaveReceipt);
    return confirmed(receipt,check.expected.libraryId);
  }catch{return settingsFailure();}
}

/** Apply only the role selection, through the existing workspace settings API. */
export async function saveTaskModels(configuration,changes) {
  async function post(path,body) {
    const response=await fetch(path,{method:'POST',headers:{'Content-Type':'application/json','X-Reduction':'1'},
      body:JSON.stringify(body),cache:'no-store'});
    if(!response.ok)throw Error();
    return response.json();
  }
  const {workspace,roles}=configuration;
  async function panel(path,edit) {
    const reply=await post('/chief/panel',{...workspace,path,method:edit?'PUT':'GET',
      ...(edit?{body:JSON.stringify(edit)}:{})});
    if(reply.status!==200)throw Error();
    return JSON.parse(reply.body);
  }
  if(!workspace?.workspaceBinding)throw Error();
  const {blocks}=await panel('settings');
  const plan=Object.entries(changes).map(([role,change])=>{
    const name=role==='assistant'?'eval':'executor';
    const {revision,value}=blocks[name];
    const model=change.selection;
    if(roles[role].locked||revision!==change.revision||workspace.workspaceBinding!==change.workspaceBinding)throw Error();
    if(model&&!configuration.models?.some(entry=>
      entry.installed&&entry.provider===model.provider&&entry.model===model.model))throw Error();
    return {path:'settings/'+name,role,revision,value,model};
  });
  const applied=[];
  try {
    for(const {path,role,revision,value,model} of plan){
      const saved=await panel(path,{revision,value:{...value,model}});
      if(!saved.saved||!Number.isSafeInteger(saved.revision))throw Error();
      applied.push({path,role,value,model,revision:saved.revision});
    }
    const {configuration:actual}=await post('/task-harness',{});
    if(actual?.workspace?.workspaceBinding!==workspace.workspaceBinding)throw Error();
    for(const {role,model,revision} of applied){
      const current=actual.roles[role];
      if(!current||current.revision!==revision||current.override!==!!model||model&&
        (current.provider!==model.provider||current.model!==model.model||!current.configured))throw Error();
    }
    return actual;
  } catch(error) {
    // Each undo uses the saved revision. Never roll back a newer edit.
    for(const {path,value,revision} of applied.reverse())await panel(path,{value,revision}).catch(()=>{});
    throw error;
  }
}
