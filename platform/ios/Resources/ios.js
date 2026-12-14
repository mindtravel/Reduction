import { DEFAULT_SETTINGS } from './js/core/settings-template.js';
import { projectStandalone } from './plugins/card/privacy.js';
import { cardMediaPath } from './js/core/card-media.js';

document.documentElement.classList.add('ios-client');
function call(method, ...args) {
  const request = new XMLHttpRequest();
  request.open('POST', '/bridge/' + method, false);
  request.setRequestHeader('X-Reduction', '1');
  request.setRequestHeader('Content-Type', 'application/json');
  request.send(JSON.stringify(args));
  if (request.status !== 200) throw Error(method + ' 连接失败');
  const reply = JSON.parse(request.responseText);
  if (reply.error) throw Error(reply.error);
  return reply.result ?? undefined;
}

// 键盘和工具栏下方显示的是原生窗口，使用浏览器计算出的实际输入栏底色。
function syncSurface() {
  const root = document.documentElement;
  const style = getComputedStyle(root);
  const bar = getComputedStyle(document.querySelector('.composer'));
  const color = bar.backgroundColor === 'rgba(0, 0, 0, 0)' ? getComputedStyle(document.body).backgroundColor : bar.backgroundColor;
  const rgb = color.match(/^rgb\((\d+),\s*(\d+),\s*(\d+)\)$/);
  if (!rgb) throw Error('无法读取输入栏背景色');
  call('applySurface',...rgb.slice(1).map(Number),style.colorScheme === 'dark');
}
new MutationObserver(syncSurface).observe(document.documentElement,{attributes:true,attributeFilter:['data-skin']});
document.addEventListener('DOMContentLoaded',syncSurface);

const methods = ('loadAppearance setAppearance loadHistory clearHistory listCards readCard readCardForPhone cardPurpose ' +
  'cardWriteScope cardEditorSnapshot submitCardWrite deleteCardFolder resolveCardLink listTrashedCards stageCardAttachment releaseCardAttachment ' +
  'cardSuggestions addCardSuggestion resolveCardSuggestion canShareCard ' +
  'saveCardPage cardPages articleTemplate memoView setMemoDone askForNotifications requestMicPermission hasMicPermission ' +
  'beginCapture submitCapture discardCapture submitText submitPictures submitVoice speak previewVoice stopSpeaking clearAudioCache ' +
  'pcState pcLibraryState pcConnectionStatus pcConfirmHostKey pcConnected pcConnect pcInfo pcPublicKey copyText vibrate getAppInfo voiceState updateState updateVersion ' +
  'floatingCard floatCard setWakeWordEnabled').split(' ');
const api = Object.fromEntries(methods.map(method => [method, (...args) => call(method, ...args)]));
for (const method of ['submitText','submitPictures','submitVoice']) {
  api[method] = async (...args) => {
    const response = await fetch('/bridge/'+method,{method:'POST',
      headers:{'X-Reduction':'1','Content-Type':'application/json'},body:JSON.stringify(args)});
    if (!response.ok) throw Error('消息提交失败');
    const reply = await response.json();
    if (reply.error) throw Error(reply.error);
    return reply.result;
  };
}
api.loadSettings = () => JSON.stringify({...DEFAULT_SETTINGS, ...JSON.parse(call('loadSettings'))});
api.saveSettings = raw => {
  const result = JSON.parse(call('saveSettings', raw, {
    agentEngine: document.getElementById('agentEngineSelect').value,
    opencodeEnabled: document.getElementById('opencodeEnabledInput').checked,
    opencodeWriteEnabled: document.getElementById('opencodeWriteInput').checked
  }));
  if (result.ok) {
    result.settings = {...DEFAULT_SETTINGS, ...result.settings};
  }
  return JSON.stringify(result);
};
api.resolveModelProfile = (role, raw) => {
  const draft = JSON.parse(raw);
  const known = draft.plugin === 'deepseek';
  const localReady = known && role === 'assistant' && Boolean(draft.deepseek?.key || JSON.parse(call('loadSettings')).apiKey);
  return JSON.stringify({version:1, plugin:draft.plugin, known, localReady, model:draft.deepseek?.model || 'deepseek-flash',
    route:localReady ? 'local':'none', reason:role === 'assistant' ? 'api_key' : 'desktop_required'});
};
api.projectPublicCard = source => projectStandalone(source, {
  format:/^\s*(?:<!doctype\s+html|<html)/i.test(source) ? 'html':'markdown', marked:window.marked
});
api.cardComponents = raw => {
  const {attachment} = JSON.parse(raw);
  if (!attachment) return JSON.stringify({error:'请在源码视图中编辑此组件'});
  const {id,name,type,text} = attachment;
  if (!/^[a-f0-9]{32}$/.test(id)) throw Error('附件编号无效');
  const link = document.createElement('a');
  link.dataset.asset = 'a_'+id;
  link.textContent = name;
  const group = type.split('/')[0];
  const block = document.createElement(['image','video','audio'].includes(group) ? 'figure':'section');
  block.setAttribute('data-card-attachment-block','');
  if (block.tagName === 'FIGURE') {
    const media = document.createElement(group === 'image' ? 'img':group);
    media.dataset.asset = link.dataset.asset;
    if (group === 'image') media.alt = name;
    else media.controls = true;
    const caption = document.createElement('figcaption');
    caption.append(link);
    block.append(media,caption);
  } else if (type === 'application/pdf' || /\.pdf$/i.test(name)) {
    block.dataset.pdfGroup = crypto.randomUUID();
    const heading = document.createElement('h3');
    heading.textContent = name;
    const version = document.createElement('p');
    version.dataset.pdfVersion = '';
    version.append(link);
    block.append(heading,version);
  } else {
    block.append(link);
    if (typeof text === 'string') {
      const pre = document.createElement('pre');
      pre.textContent = text;
      block.append(pre);
    }
  }
  const wantsText = text === undefined && (type.startsWith('text/') || /\.(md|txt|csv|json)$/i.test(name));
  return JSON.stringify({html:block.outerHTML,wantsText});
};
api.cardExportFormats = () => JSON.stringify([{format:'png',label:'PNG 长图'}]);
api.exportCard = (id,format) => {
  if (format !== 'png' || !api.canShareCard(id)) return '此卡片不允许公开导出';
  const source = api.readCard(id);
  const title = JSON.parse(api.listCards()).find(entry => entry.id === id).name;
  void exportPNG(source,title).catch(error => window.Native.onError('',error.message));
  return '正在生成长图';
};
async function exportPNG(source,title) {
  const {show,WIDTH} = await import('./js/features/article/article.js');
  const frame = document.createElement('iframe');
  frame.setAttribute('sandbox','allow-same-origin');
  frame.style.cssText = 'position:fixed;left:-10000px;top:0;border:0;height:1px';
  frame.width = String(WIDTH);
  document.body.append(frame);
  try {
    const {height} = await show(frame,source,ref => cardMediaPath(ref) || '');
    call('exportArticle',frame.contentDocument.documentElement.outerHTML,height,title);
  } finally { frame.remove(); }
}
api.publicCardCopy = raw => {
  const request = JSON.parse(raw);
  if (!api.canShareCard(request.card) || request.selection) return JSON.stringify({error:'此内容需要单独核对隐私范围'});
  const source = api.projectPublicCard(request.source);
  const text = /^\s*(?:<!doctype\s+html|<html)/i.test(source) ?
    new DOMParser().parseFromString(source,'text/html').body.textContent.trim() : source;
  return JSON.stringify({text});
};
api.taskRead = (id, action, raw) => {
  queueMicrotask(() => call('taskRead',id,action,raw));
};
window.Android = Object.freeze(api);
const engine = document.createElement('select');
engine.id = 'agentEngineSelect';
engine.add(new Option('Codex','codex'));
engine.add(new Option('OpenCode','opencode'));
const field = document.createElement('label');
field.className = 'field';
field.append('子代理执行器',engine);
const group = document.createElement('fieldset');
group.className = 'settings-group';
const legend = document.createElement('legend');
legend.textContent = '电脑任务';
const fields = document.createElement('div');
fields.className = 'settings-fields';
fields.append(field);
for (const [id,title] of [['opencodeEnabledInput','允许只读分析项目'],['opencodeWriteInput','允许修改代码和执行任务']]) {
  const checkbox = document.createElement('input');
  checkbox.type = 'checkbox';
  checkbox.id = id;
  const label = document.createElement('label');
  label.className = 'switch-row';
  label.append(title,checkbox);
  fields.append(label);
}
group.append(legend,fields);
document.getElementById('autoSpeakInput').closest('fieldset').after(group);
function loadAgentSettings() {
  const settings = JSON.parse(call('localAgentSettings'));
  engine.value = settings.agentEngine;
  for (const id of ['opencodeEnabled','opencodeWriteEnabled']) document.getElementById(id+'Input').checked = settings[id];
}
loadAgentSettings();
document.getElementById('settingsBtn').addEventListener('click',loadAgentSettings);
const notice = document.createElement('small');
notice.className = 'settings-help';
notice.textContent = '对话、所选图片和主动录制的语音会发送给 DeepSeek。';
document.getElementById('apiKeyInput').closest('label').after(notice);
document.addEventListener('DOMContentLoaded', () => {
  if (window.ReductionChatStream) call('pageReady');
});
