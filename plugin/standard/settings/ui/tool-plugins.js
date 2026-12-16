import { callBridge } from '../../core/bridge.js';
import { renderText } from '../../rendering/text.js';
import { DESKTOP_DEFAULTS } from '../../core/settings-template.js';

const mikaId = 'mika-phone';
const mikaDefaultUrl = `http://127.0.0.1:${
  Number.isSafeInteger(DESKTOP_DEFAULTS?.mikaPhonePort) &&
  DESKTOP_DEFAULTS.mikaPhonePort >= 1024 && DESKTOP_DEFAULTS.mikaPhonePort <= 65535
    ? DESKTOP_DEFAULTS.mikaPhonePort : 8765}`;
const penAutoStartLabel = 'M6 落笔自动启动';
const desktopClient = document.documentElement.classList.contains('desktop-client');

let taskModels = [];
window.addEventListener('reduction-task-models', ({detail}) => {
  taskModels = Array.isArray(detail?.models) ? detail.models : [];
});

const subscriptionGuides = {
  'codex-subscription': {
    install: [
      '安装官方 Codex CLI，使本机有可用的 codex.exe。',
      '启动 Reduction 前，把环境变量 REDUCTION_CODEX_EXE 设为这个 codex.exe 的完整路径。',
      '重新打开 Reduction，再点「检查连接」。',
    ],
    loginCommand: 'codex login',
    purpose: '用电脑上已登录的 ChatGPT 订阅做助手或执行模型。',
  },
};

export function isConnectEntry(item) {
  if (!item) return false;
  return Boolean(item.accountMode) || item.keyRequired === true || Boolean(item.provider);
}

function subscriptionDefaultModel(item, models = taskModels) {
  const candidates = (models || []).filter(entry =>
    entry && entry.provider === item.provider && entry.installed !== false);
  return candidates.find(entry => entry.defaultModel && entry.model === entry.defaultModel)
    || candidates.find(entry => entry.roleDefault) || candidates[0] || null;
}

/** The visible account state and its one primary action, derived only from catalog and status data. */
export function connectStatus(item, account, models = taskModels) {
  if (item.provider) {
    if (item.installed !== true) {
      return {state:'not-installed', text:'未安装', action:'check', label:'检查连接'};
    }
    const model = subscriptionDefaultModel(item, models);
    const login = model?.login || 'unknown';
    if (login === 'signed_out' || login === 'wrong_auth') {
      return {state:'login-required', text:'需要登录', action:'check', label:'我已登录，重新检查'};
    }
    if (login === 'ready' && (!model || model.available !== false)) {
      return {state:'ready', text:'已就绪', action:'use-as-model', label:'用它做助手模型'};
    }
    const reason = (model && model.available === false ? model.reason : '') || item.reason
      || (login === 'unknown' ? '登录状态待确认' : '当前模型不可用');
    return {state:'unavailable', text:'不可用：' + reason, action:'check', label:'检查连接'};
  }
  if (item.installed !== true) {
    return {state:'not-installed', text:'未安装', action:'install', label:'安装'};
  }
  if (item.keyRequired && !item.keyConfigured) {
    return {state:'key-required', text:'需要填写密钥', action:'fill-key', label:'填写密钥'};
  }
  const state = account?.state || {identity:'unknown', health:'unknown'};
  const busy = Boolean(account?.pending || state.busy);
  if (item.accountMode === 'login') {
    if (['required', 'cancelled', 'changed'].includes(state.identity)) {
      return {state:'login-required', text:'需要登录', action:'login', label:'登录', busy};
    }
    if (state.identity === 'ready') {
      if (['offline', 'failed'].includes(state.health)) {
        return {state:'unavailable', text:'不可用：连接失败，请检查服务', action:'check', label:'检查连接', busy};
      }
      if (state.health === 'expired') {
        return {state:'unavailable', text:'不可用：需要重新验证', action:'check', label:'检查连接', busy};
      }
      if (state.health === 'ready') {
        return {state:'ready', text:'已就绪', action:'check', label:'检查连接', busy};
      }
      return {state:'unavailable', text:'不可用：连接状态待确认', action:'check', label:'检查连接', busy};
    }
    return {state:'unavailable',
      text:'不可用：' + (account?.error ? '状态暂时不可用' : '登录状态待确认'),
      action:'check', label:'检查连接', busy};
  }
  if (item.accountMode === 'connection') {
    if (['ready', 'completed'].includes(state.health)) {
      return {state:'ready', text:'已就绪', action:'check', label:'检查连接', busy};
    }
    if (['offline', 'failed'].includes(state.health)) {
      return {state:'unavailable', text:'不可用：连接失败，请检查服务', action:'check', label:'检查连接', busy};
    }
    return {state:'unavailable',
      text:'不可用：' + (account?.error ? '状态暂时不可用' : '连接状态待确认'),
      action:'check', label:'检查连接', busy};
  }
  return {state:'ready', text:'已就绪', action:'check', label:'检查连接', busy};
}

let lastConnectSummary = null;
export function readConnectSummary() { return lastConnectSummary; }

/** Main-page hint data: reads the same catalog, harness and account endpoints once, without acting. */
export async function refreshConnectSummary() {
  if (!desktopClient) return lastConnectSummary;
  try {
    const headers = {'Content-Type':'application/json','X-Reduction':'1'};
    const pluginsReply = await fetch('/chief/tool-plugins', {method:'POST', headers, body:'{}', cache:'no-store'});
    if (!pluginsReply.ok) throw Error();
    const pluginData = await pluginsReply.json();
    if (!Array.isArray(pluginData?.plugins)) throw Error();
    const harnessReply = await fetch('/task-harness', {method:'POST', headers, body:'{}', cache:'no-store'});
    if (!harnessReply.ok) throw Error();
    const harness = await harnessReply.json();
    const models = Array.isArray(harness?.configuration?.models) ? harness.configuration.models : [];
    taskModels = models;
    const entries = [...pluginData.plugins];
    for (const tool of harness?.configuration?.tools || []) {
      if (!tool || typeof tool.id !== 'string') continue;
      entries.push({id:'local-'+tool.id, kind:'agent', name:tool.name || tool.id,
        mark:(tool.name || tool.id).slice(0,2), readOnly:true, enabled:Boolean(tool.enabled),
        installed:tool.installed === true, provider:tool.provider || '',
        available:tool.available, reason:tool.reason || '',
        purpose:tool.provider ? (subscriptionGuides[tool.provider]?.purpose || '本机订阅账号') : '',
        description:tool.provider ? '本机订阅账号' : '本机程序'});
    }
    const connect = entries.filter(isConnectEntry);
    const accounts = new Map();
    await Promise.all(connect.filter(item => item.mcp && item.installed === true && item.accountMode).map(async item => {
      try {
        const response = await fetch('/chief/mcp-account', {method:'POST', cache:'no-store',
          headers:{'Content-Type':'application/json','X-Reduction':'1'},
          body:JSON.stringify({id:item.id, action:'status'})});
        if (!response.ok) throw Error();
        const next = await response.json();
        accounts.set(item.id, {state:{identity:next.identity || 'unknown', health:next.health || 'unknown',
          busy:Boolean(next.busy), waiting:Boolean(next.waiting)}, pending:false, error:false});
      } catch {
        accounts.set(item.id, {state:{identity:'unknown', health:'unknown', busy:false, waiting:false},
          pending:false, error:true});
      }
    }));
    const rows = connect.map(item => {
      const status = connectStatus(item, accounts.get(item.id), models);
      return {id:item.id, name:item.name, state:status.state, text:status.text,
        action:status.action, label:status.label};
    });
    lastConnectSummary = {rows, total:rows.length, ready:rows.filter(row => row.state === 'ready').length};
    window.dispatchEvent(new CustomEvent('reduction-connect-summary', {detail:lastConnectSummary}));
    return lastConnectSummary;
  } catch {
    lastConnectSummary = null;
    window.dispatchEvent(new CustomEvent('reduction-connect-summary', {detail:null}));
    return null;
  }
}

function showTaskModels(configuration) {
  window.dispatchEvent(new CustomEvent('reduction-task-models',{detail:configuration}));
}

function element(tag, className, text) {
  const node = document.createElement(tag);
  if (className) node.className = className;
  if (text !== undefined) node.textContent = text;
  return node;
}

let readingHarness,modelEpoch=0;
export function resetHarnessReads(){
  modelEpoch++;
  readingHarness=undefined;
}
export function readWorkspaceHarnesses(){
  const epoch=modelEpoch;
  return readingHarness ??= readHarness(epoch).finally(()=>{if(epoch===modelEpoch)readingHarness=undefined;});
}

async function readHarness(epoch) {
  try {
    const response = await fetch('/task-harness', {
      method:'POST', headers:{'Content-Type':'application/json','X-Reduction':'1'}, body:'{}', cache:'no-store',
    });
    if (!response.ok) throw Error();
    const value = await response.json();
    if(epoch!==modelEpoch)return [];
    if (!Array.isArray(value.providers) || value.providers.some(item =>
      typeof item.id !== 'string' || typeof item.label !== 'string')) throw Error();
    const ids = new Set(value.providers.map(item => item.id));
    if (ids.size !== value.providers.length || !ids.has(value.kind) ||
        value.active !== null && !ids.has(value.active)) throw Error();
    const {roles,tools=[]}=value.configuration || {};
    const unresolved=Array.isArray(value.configuration?.models)&&!roles;
    showTaskModels(unresolved?null:value.configuration || {});
    const harnesses=value.providers.map(({id, label}) => ({
      id, kind:'harness', name:label, mark:'SA', readOnly:true,
      description:desktopClient?'按文件夹编排任务、分配任务，并把结果送回原对话。':'按工作区编排任务、分配任务，并把结果送回原对话。',
      availability:value.active === id ? '已运行' : value.kind === id ? '已选用，尚未启动' : '可选用',
      enabled:value.active === id,
    }));
    for(const tool of tools){
      const selected=Object.entries(roles || {}).filter(([,role])=>tool.provider && role.provider===tool.provider);
      const jobs=selected.map(([id])=>id==='assistant'?'分配任务':'执行').join('、');
      const models=[...new Set(selected.map(([,role])=>role.model))];
      const reason=tool.reason||'';
      const unavailable=tool.installed===false||tool.available===false;
      const status=!tool.installed?(reason||'未配置 Windows 程序'):tool.available===false?(reason||'所选程序不可用'):tool.enabled?'已配置':'未启用';
      const active=selected.length && selected.every(([,role])=>role.configured);
      harnesses.push({id:'local-'+tool.id,kind:'agent',name:tool.name,mark:tool.name.slice(0,2),readOnly:true,
        availability:unavailable?(reason||'所选程序不可用'):jobs?(active?jobs+' · '+models.join(' / '):'所选程序不可用'):status,
        description:(jobs?'当前任务模型用于'+jobs+'。':'')+'独立命令行委托'+status+'，执行前核对授权和登录。',
        provider:tool.provider||'',installed:tool.installed===true,available:tool.available,
        reason:tool.reason||'',
        purpose:tool.provider?(subscriptionGuides[tool.provider]?.purpose||'本机订阅账号'):'',
        enabled:Boolean(active || tool.enabled)});
    }
    return harnesses;
  } catch { if(epoch===modelEpoch)showTaskModels(null); }
  return [];
}

function catalogGroup(item) {
  if (item.kind === 'harness' || item.kind === 'agent' || item.id === mikaId) return 'agent';
  if (item.kind === 'device' || item.id === 'pen-annotation') return 'interaction';
  if (item.kind === 'privacy') return 'privacy';
  return 'native';
}

function mikaSettings(change = {action:'status'}) {
  const raw = callBridge('mikaPhoneSettings', JSON.stringify(change));
  if (raw === undefined) return null;
  const state = JSON.parse(raw);
  if (!state || typeof state.enabled !== 'boolean' || typeof state.configured !== 'boolean') {
    throw Error('无法读取 Mika 的连接设置');
  }
  return state;
}

function audioStatusText(snapshot) {
  const {bluetooth,music,state,owner,input}=snapshot;
  if (typeof bluetooth!=='boolean' || typeof music!=='boolean') throw Error('缺少音频状态');
  const use={WAKE:'唤醒监听中',TURN:'对话录音中',PUSH_TO_TALK:'按住录音中',OVERLAY:'浮窗录音中',REALTIME:'实时语音中'};
  const source={phone:'手机麦克风',bluetooth:'蓝牙麦克风',external:'外接麦克风'};
  const idle={IDLE:'麦克风空闲',ENDED:'麦克风已释放',WAITING:'等待麦克风',CHECKING:'准备录音',RELEASING:'正在释放麦克风',UNRELEASED:'麦克风未释放'};
  return [bluetooth?'蓝牙已连接':'蓝牙未连接',music?'媒体播放中':'无媒体播放',
    state==='ACTIVE'?use[owner]||'正在采集':idle[state]||'麦克风状态未知',
    state==='ACTIVE' && source[input]].filter(Boolean).join(' · ');
}

export function bindPhoneAudio(general,sheet) {
  const details=general.querySelector('[data-phone-audio]');
  if (!details) return;
  const status=details.querySelector('[data-audio-status]');
  const warning=details.querySelector('[data-audio-warning]');
  const help=details.querySelector('[data-audio-policy]');
  const controls=[...details.querySelectorAll('[data-audio-group]')];
  const settings=change=>JSON.parse(callBridge('capabilitySettings',JSON.stringify(change)));
  let timer,generation;
  function options(change={}) {
    const catalog=settings(change);
    for (const control of controls) {
      const group=control.dataset.audioGroup;
      const items=catalog.filter(item=>item.local && item.deviceProvider===group);
      const current=items.find(item=>item.enabled);
      control.replaceChildren(...items.map(item=>new Option(item.name,item.id)));
      if (!current) control.prepend(new Option('由扩展提供或暂不可用',''));
      control.value=current?.id||'';
      control.disabled=!items.length;
      if (group==='recording-priority') help.textContent=current?.description||'';
    }
  }
  for (const control of controls) control.onchange=()=>{
    warning.hidden=true;
    const id=control.value;
    try {
      options({id,enabled:true});
      if (control.value===id) return;
    } catch {
      try { options(); } catch { control.disabled=true;control.replaceChildren(); }
    }
    warning.textContent='选择未保存，请检查设备。';
    warning.hidden=false;
  };
  function refresh() {
    clearTimeout(timer);
    if (!details.open || document.hidden || general.hidden || sheet.classList.contains('hidden')) {
      generation=undefined;
      status.textContent='';
      return;
    }
    try {
      const snapshot=settings({action:'audioStatus'});
      status.textContent=audioStatusText(snapshot);
      if (generation===undefined || generation!==snapshot.generation) options();
      generation=snapshot.generation;
    } catch {
      generation=undefined;
      status.textContent='音频状态暂不可用';
      help.textContent='';
      for (const control of controls) {control.disabled=true;control.replaceChildren();}
    }
    timer=setTimeout(refresh,3000);
  }
  details.addEventListener('toggle',refresh);
  document.addEventListener('visibilitychange',refresh);
  const observer=new MutationObserver(refresh);
  observer.observe(sheet,{attributes:true,attributeFilter:['class']});
  observer.observe(general,{attributes:true,attributeFilter:['hidden']});
}

// The library carries tool/device choices. Each host grants its installed packages access locally.
export function bindToolPlugins(section, research, desktop, connectSection = null) {
  const groups = new Map(Array.from(section.querySelectorAll('[data-catalog-group]'),
    group => [group.dataset.catalogGroup, group]));
  for (const key of ['native','privacy']) groups.set(key, section.querySelector('#'+key+'Tools'));
  const message = section.querySelector('[data-plugin-status]');
  const retry = section.querySelector('[data-retry-plugins]');
  const desktopPanel = desktop && window.chrome?.webview;
  const rows = new Map();
  const choiceGroups = new Map();
  let busy = false;
  let known = false;
  let gazeStatus;
  const accountControllers = new Map();
  const connectRows = new Map();
  let connectLoaded = false;
  let pendingLocate = null;

  function accountController(id) {
    let entry = accountControllers.get(id);
    if (!entry) {
      entry = {state:{identity:'unknown',health:'unknown',busy:false,waiting:false},
        pending:false,pendingAction:'',sequence:0,error:false,started:false,listeners:new Set()};
      accountControllers.set(id, entry);
    }
    return entry;
  }

  function paintAccount(id) {
    const entry = accountControllers.get(id);
    if (!entry) return;
    for (const listener of [...entry.listeners]) listener();
  }

  async function refreshAccount(id, action = 'status') {
    const entry = accountController(id);
    const current = ++entry.sequence;
    if (action !== 'status') entry.pending = true;
    entry.pendingAction = action;
    entry.error = false;
    paintAccount(id);
    try {
      const response = await fetch('/chief/mcp-account', {
        method:'POST', cache:'no-store',
        headers:{'Content-Type':'application/json','X-Reduction':'1'},
        body:JSON.stringify({id, action})
      });
      if (!response.ok) throw Error();
      const next = await response.json();
      if (entry.sequence !== current) return;
      entry.pending = false;
      entry.state = {identity:next.identity || 'unknown', health:next.health || 'unknown',
        busy:Boolean(next.busy), waiting:Boolean(next.waiting)};
      paintAccount(id);
    } catch {
      if (entry.sequence !== current) return;
      entry.pending = false;
      entry.error = true;
      paintAccount(id);
    }
  }

  function choiceGroup(item) {
    if (!item.exclusiveGroup || item.kind === 'agent' || item.sharedOnly) return null;
    const section = groups.get(catalogGroup(item));
    const key = catalogGroup(item) + '::' + item.exclusiveGroup;
    let container = choiceGroups.get(key);
    if (!container) {
      container = element('fieldset', 'catalog-choice-group');
      container.dataset.exclusiveGroup = item.exclusiveGroup;
      container.setAttribute('role', 'radiogroup');
      section.append(container);
      choiceGroups.set(key, container);
    }
    return container;
  }

  async function readOrUpdate(change) {
    if (!desktop) {
      const localChange = change?.action || change && (rows.get(change.id)?.local || change.id?.startsWith('ext-'));
      let local;
      try { local = callBridge('capabilitySettings', JSON.stringify(localChange ? change : {})); }
      catch (error) { if (localChange) throw error; }
      if (localChange && !local) throw Error('本机未能保存扩展包设置');
      const additions = local ? JSON.parse(local) : [];
      let mika;
      try { mika = mikaSettings(); } catch { /* Read other plugins even if Mika settings are unavailable. */ }
      const selection = callBridge('publicCardPrivacy', localChange ? '' : change?.id || '');
      if (typeof selection !== 'string') throw Error('无法读取此设备的隐私规则');
      return (await Promise.all(['tool','device','skill','privacy','harness'].map(async kind => {
        const response = await fetch(new URL('../../../plugins/' + kind + '-catalog.json', import.meta.url), {cache:'no-store'});
        if (!response.ok) throw Error('插件清单不可用');
        const items = await response.json();
        if (!Array.isArray(items)) throw Error('插件清单格式无效');
        return items.map(item => item.id === mikaId && mika ? {
          ...item, kind, enabled:mika.enabled, mika,
          description:'从 Reduction 对话交办这部手机上的 Mika 任务，查询进度、回答追问或取消任务。',
        } : {...item,kind,enabled:item.builtIn === true || kind === 'privacy' && item.id === selection});
      }))).flat().concat(additions);
    }
    const url = '/chief/tool-plugins';
    const options = {method:'POST', headers:{'Content-Type':'application/json','X-Reduction':'1'},
      body:JSON.stringify(change || {}), cache:'no-store'};
    const response = await fetch(url, options);
    if (!response.ok) {
      const failure = await response.json().catch(() => ({}));
      const error = new Error(failure.error || '插件清单不可用');
      if (failure.url) error.url = failure.url;
      throw error;
    }
    const data = await response.json();
    const entries = data.plugins;
    if (!Array.isArray(entries) || entries.some(item => typeof item.id !== 'string' ||
        typeof item.name !== 'string' || typeof item.mark !== 'string' || typeof item.description !== 'string' ||
        desktop && typeof item.enabled !== 'boolean') || new Set(entries.map(item => item.id)).size !== entries.length) {
      throw Error('插件清单格式无效');
    }
    const catalog = new Map(entries.map(item => [item.id,item]));
    for (const item of await readWorkspaceHarnesses()) {
      const packagedHermes = item.id === 'hermes' && item.availability === '未接入' && catalog.has('ext-hermes');
      if (!catalog.has(item.id) && !packagedHermes) catalog.set(item.id,item);
    }
    return [...catalog.values()];
  }

  const vectorMarks = new Set(['github','tailscale','mcp-xhs','mcp-rss','mcp-outlook','mcp-demo','card','block-private','redact-private','pen-input','pen-annotation']);
  const repositories = new Map([
    ['mcp-xhs','xpzouying/xiaohongshu-mcp'], ['mcp-cua','trycua/cua'], ['mcp-outlook','Softeria/ms-365-mcp-server'],
    ['mcp-rss','sansan0/TrendRadar'], ['mcp-demo','modelcontextprotocol/servers/tree/main/src/everything'],
    ['tailscale','tailscale/tailscale'], ['card','mindtravel/Reduction/tree/beta/plugin/standard/cards'],
    ['eyetrax','ck-zhang/eyetrax'], ['eyegestures','NativeSensors/EyeGestures'], ['webgazer','brownhci/WebGazer']
  ]);
  const officialMarks = new Set(['zhihu', 'arxiv', 'alphaxiv']);

  function makeMikaConnection(info, row) {
    info.classList.add('plugin-config');
    const form = element('form', 'settings-fields');
    form.innerHTML = `
        <small class="settings-wide settings-help">在 Mika 中打开「设置 → 高级 → 连接电脑 → Wi-Fi / VPN」，点「开启网络访问」，再点「复制令牌」。</small>
        <label class="field settings-wide"><span>本机地址</span><input name="baseUrl" type="url" autocomplete="off" spellcheck="false" required></label>
        <label class="field settings-wide"><span>访问令牌</span><input name="token" type="password" autocomplete="off" spellcheck="false"></label>
        <div class="settings-wide settings-actions">
          <button type="submit" class="secondary-btn" data-mika-save>保存</button>
          <button type="button" class="secondary-btn" data-mika-check>检查连接</button>
          <button type="button" class="secondary-btn" data-mika-clear>清除连接</button>
        </div>
        <p class="settings-wide" role="status" data-mika-status></p>`;
    info.append(form);
    const url = /** @type {HTMLInputElement} */ (form.querySelector('[name=baseUrl]'));
    const token = /** @type {HTMLInputElement} */ (form.querySelector('[name=token]'));
    const save = /** @type {HTMLButtonElement} */ (form.querySelector('[data-mika-save]'));
    const check = /** @type {HTMLButtonElement} */ (form.querySelector('[data-mika-check]'));
    const clear = /** @type {HTMLButtonElement} */ (form.querySelector('[data-mika-clear]'));
    const status = form.querySelector('[data-mika-status]');
    row.mikaForm = {url,token,save,check,clear,status};
    form.onsubmit = event => {
      event.preventDefault();
      const key = token.value.trim();
      void updateMika(row, {action:'save',baseUrl:url.value.trim(), ...(key ? {token:key} : {})});
    };
    check.onclick = () => void updateMika(row, {action:'check'});
    clear.onclick = () => void updateMika(row, {action:'clear'});
    form.oninput = controls;
  }

  function renderMika(row, state, replaceInputs = false) {
    const form = row.mikaForm;
    if (replaceInputs || !row.mikaState || form.url.value === row.mikaState.baseUrl) {
      form.url.value = state.baseUrl || mikaDefaultUrl;
    }
    if (replaceInputs) form.token.value = '';
    form.token.placeholder = state.configured ? '已保存，留空保留' : '';
    form.status.textContent = state.error || state.message || (state.checking ? '正在检查连接…' : '');
    row.mikaState = {...state, baseUrl:state.baseUrl || mikaDefaultUrl};
    row.enabled = state.enabled;
  }

  async function updateMika(row, change) {
    if (busy) return;
    busy = true;
    const status = row.mikaForm.status;
    controls();
    try {
      let state = mikaSettings(change);
      if (!state) throw Error('Mika 设置不可用');
      renderMika(row, state, !state.error && ['save','clear'].includes(change.action));
      const deadline = Date.now() + 15000;
      while (change.action === 'check' && state.checking && Date.now() < deadline) {
        await new Promise(resolve => setTimeout(resolve, 500));
        state = mikaSettings();
        if (!state) throw Error('Mika 设置不可用');
        renderMika(row, state);
      }
      if (state.checking) status.textContent = '检查连接超时，请重试。';
      else if (!state.error && !state.message) {
        if (change.action === 'save') status.textContent = '连接已保存。';
        if (change.action === 'clear') status.textContent = '连接已清除。';
      }
    } catch (error) {
      status.textContent = error.message || 'Mika 设置操作失败。';
    } finally {
      busy = false;
      controls();
    }
  }

  function bindAccount(info, row, item) {
    const group = element('div','settings-actions');
    const text = element('p','catalog-description','待确认');
    text.setAttribute('role','status');
    const buttons = new Map();
    const needsLogin = item.accountMode === 'login';
    const entry = accountController(item.id);
    function paint() {
      const state = entry.state;
      const identity = {ready:'已登录',required:'需要登录',unknown:'登录待确认',
        changed:'账号已变化',cancelled:'登录已取消'}[state.identity] || '待确认';
      const health = {offline:'连接失败，请检查服务',ready:'连接正常',expired:'需要重新验证'}[state.health] || '待检查';
      text.textContent = entry.pending || state.busy
        ? (state.waiting || entry.pending && entry.pendingAction === 'login' ? '请在登录窗口完成验证' : '正在检查连接…')
        : entry.error ? '状态暂时不可用，请重试'
        : [needsLogin ? identity : '', health].filter(Boolean).join(' · ');
      for (const [name,button] of buttons) {
        button.hidden = name==='cancel' ? !(entry.pending || state.busy) : (entry.pending || state.busy) || (name==='login' && state.identity==='ready');
        button.disabled = entry.pending || state.busy;
      }
      if (entry.pending || state.busy) { const cancel = buttons.get('cancel'); if (cancel) { cancel.hidden = false; cancel.disabled = false; } }
    }
    for (const [name,label] of [['check','检查连接'],['login','登录'],['logout','退出登录'],['cancel','取消']]) {
      if (!needsLogin && ['login','logout'].includes(name)) continue;
      const button = element('button','secondary-btn',label);
      button.type='button';
      button.hidden=name==='cancel';
      button.onclick=()=>{
        if (name==='logout' && !window.confirm('退出本机的'+item.name+'账号？')) return;
        void refreshAccount(item.id, name);
      };
      group.append(button);
      buttons.set(name,button);
    }
    info.append(text,group);
    info.addEventListener('toggle',()=>{ if(info.open && !entry.pending) refreshAccount(item.id); });
    row.refreshAccount=()=>{ if(info.open && !entry.pending) refreshAccount(item.id); };
    row.accountListener?.();
    entry.listeners.add(paint);
    row.accountListener=()=>entry.listeners.delete(paint);
    paint();
  }

  function focusPluginField(id) {
    const safe = String(id).replace(/["\\]/g, '');
    const card = section.querySelector('[data-tool-plugin="' + safe + '"]');
    if (!card) return false;
    const info = card.querySelector('details.catalog-info');
    if (info && !info.open) info.querySelector('summary')?.click();
    const input = card.querySelector('input[name=key]');
    if (!input || input.disabled) return false;
    card.scrollIntoView({block:'center'});
    card.dataset.located = 'true';
    input.focus({preventScroll:true});
    return document.activeElement === input;
  }
  function locatePluginField(id) {
    document.getElementById('settings-page-tab-1')?.click();
    const toolsRadio = section.querySelector('input[name="pluginGroup"][value="tools"]');
    if (toolsRadio && !toolsRadio.checked) toolsRadio.click();
    if (focusPluginField(id)) return;
    let attempts = 0;
    const timer = setInterval(() => {
      if (focusPluginField(id) || ++attempts > 40) clearInterval(timer);
    }, 50);
  }

  function copyCommand(text) {
    if (typeof window.Android?.copyText === 'function') {
      callBridge('copyText', text);
      return true;
    }
    if (navigator.clipboard?.writeText) {
      navigator.clipboard.writeText(text).catch(() => {});
      return true;
    }
    return false;
  }

  function connectAliases(item) {
    return [item.id, item.name, item.provider,
      String(item.id || '').replace(/^mcp-/, ''), String(item.id || '').replace(/^local-/, '')]
      .filter(Boolean).join('|');
  }

  function paintConnectRow(id) {
    const row = connectRows.get(id);
    const item = row?.item;
    if (!row || !item) return;
    const entry = item.mcp && item.accountMode ? accountController(id) : null;
    const status = connectStatus(item, entry);
    row.element.dataset.connectState = status.state;
    row.element.dataset.connectAliases = connectAliases(item);
    row.name.textContent = item.name;
    row.purpose.textContent = item.purpose || item.description || '';
    const pending = Boolean(entry && (entry.pending || entry.state.busy));
    row.status.textContent = pending
      ? (entry.pendingAction === 'login' || entry.state.waiting ? '请在登录窗口完成验证' : '正在检查连接…')
      : status.text;
    row.primary.textContent = status.label;
    row.primary.dataset.connectAction = status.action;
    row.primary.disabled = pending;
    const guide = item.provider ? subscriptionGuides[item.provider] : null;
    const model = item.provider ? subscriptionDefaultModel(item) : null;
    const guideKey = [guide ? status.state : '', model?.login || '', model?.reason || ''].join('|');
    if (row.guideKey !== guideKey) {
      row.guideKey = guideKey;
      renderConnectSteps(row, item, status, guide, model);
    }
  }

  function renderConnectSteps(row, item, status, guide, model) {
    row.steps.replaceChildren();
    if (!guide) { row.steps.hidden = true; return; }
    if (status.state === 'not-installed') {
      row.steps.hidden = false;
      row.steps.dataset.guide = 'install';
      const list = element('ol', 'connect-steps-list');
      for (const line of guide.install) list.append(element('li', '', line));
      row.steps.append(element('p', 'connect-steps-title', '安装步骤'), list);
    } else if (status.state === 'login-required') {
      row.steps.hidden = false;
      row.steps.dataset.guide = 'login';
      row.steps.append(element('p', '', model?.login === 'wrong_auth'
        ? '当前登录方式不是 ChatGPT。请先在命令行退出其他登录方式，再执行：'
        : '在电脑的命令行执行下面的命令，按提示用 ChatGPT 登录：'));
      const line = element('div', 'connect-command');
      const command = element('code', '', guide.loginCommand);
      command.dataset.loginCommand = '';
      const copy = element('button', 'catalog-action', '复制命令');
      copy.type = 'button';
      copy.dataset.copyCommand = '';
      const copied = element('span', 'connect-copied');
      copied.setAttribute('role', 'status');
      copy.onclick = () => {
        if (copyCommand(guide.loginCommand)) copied.textContent = '已复制';
      };
      line.append(command, copy, copied);
      row.steps.append(line);
    } else {
      row.steps.hidden = true;
    }
  }

  function renderConnectAccounts(entries) {
    if (!connectSection) return;
    const list = connectSection.querySelector('[data-connect-list]');
    const items = entries.filter(isConnectEntry);
    connectSection.hidden = items.length === 0;
    const seen = new Set();
    for (const item of items) {
      let row = connectRows.get(item.id);
      if (!row) {
        const root = element('section', 'connect-account');
        root.dataset.connectId = item.id;
        root.setAttribute('role', 'listitem');
        const main = element('div', 'connect-account-main');
        const name = element('h3', 'connect-account-name');
        name.setAttribute('translate', 'no');
        const purpose = element('p', 'connect-account-purpose');
        const status = element('p', 'connect-account-status');
        status.setAttribute('role', 'status');
        main.append(name, purpose, status);
        const actions = element('div', 'connect-account-actions');
        const primary = element('button', 'catalog-action connect-primary');
        primary.type = 'button';
        primary.dataset.connectAction = '';
        primary.onclick = () => {
          const current = row.item;
          if (!current) return;
          const entry = current.mcp && current.accountMode ? accountController(current.id) : null;
          performConnectAction(current, connectStatus(current, entry));
        };
        actions.append(primary);
        const steps = element('div', 'connect-account-steps');
        steps.hidden = true;
        root.append(main, actions, steps);
        row = {element:root, name, purpose, status, primary, steps, item:null, guideKey:'', listener:null};
        const entry = accountController(item.id);
        row.listener = () => paintConnectRow(item.id);
        entry.listeners.add(row.listener);
        connectRows.set(item.id, row);
        list.append(root);
      }
      row.item = item;
      seen.add(item.id);
      paintConnectRow(item.id);
      if (item.mcp && item.installed === true && item.accountMode) {
        const entry = accountController(item.id);
        if (!entry.started) { entry.started = true; void refreshAccount(item.id, 'status'); }
      }
    }
    for (const [id, row] of connectRows) {
      if (seen.has(id)) continue;
      accountControllers.get(id)?.listeners.delete(row.listener);
      row.element.remove();
      connectRows.delete(id);
    }
    connectLoaded = true;
    if (pendingLocate !== null) {
      const target = pendingLocate;
      pendingLocate = null;
      if (!locateConnectRow(target)) locateConnectRow('connect');
    }
  }

  function performConnectAction(item, status) {
    if (status.action === 'install') {
      void update({action:'install-mcp', id:item.id});
    } else if (status.action === 'fill-key') {
      locatePluginField(item.id);
    } else if (status.action === 'use-as-model') {
      const model = subscriptionDefaultModel(item);
      window.dispatchEvent(new CustomEvent('reduction-settings-open-at', {detail:{
        role:'assistant', provider:item.provider, model:model?.model || ''
      }}));
    } else if (item.provider) {
      void update();
    } else if (item.mcp && item.accountMode) {
      void refreshAccount(item.id, status.action === 'login' ? 'login' : 'check');
    } else {
      void update();
    }
  }

  function locateConnectRow(target) {
    if (!connectSection || connectSection.hidden) return false;
    const list = connectSection.querySelector('[data-connect-list]');
    const rows = [...(list?.querySelectorAll('[data-connect-id]') || [])];
    const raw = String(target || '').trim();
    if (!raw || ['connect', 'connections', '连接账号'].includes(raw.toLowerCase())) {
      connectSection.scrollIntoView({block:'nearest'});
      const first = rows[0]?.querySelector('[data-connect-action]');
      (first || connectSection).focus?.({preventScroll:true});
      return true;
    }
    const compact = value => value.toLowerCase().replace(/\s+/g, '');
    const needle = compact(raw);
    const tokens = new Set([needle, compact(raw.replace(/^mcp-/, '')), compact(raw.replace(/^local-/, ''))]);
    const row = rows.find(candidate => {
      const aliases = (candidate.dataset.connectAliases || '').split('|')
        .filter(Boolean).map(compact);
      return aliases.some(alias => tokens.has(alias) || alias === needle ||
        alias.includes(needle) || needle.includes(alias));
    });
    if (!row) return false;
    for (const other of rows) delete other.dataset.located;
    row.dataset.located = 'true';
    row.scrollIntoView({block:'center'});
    const action = row.querySelector('[data-connect-action]');
    if (action) action.focus({preventScroll:true});
    else { row.tabIndex = -1; row.focus({preventScroll:true}); }
    return true;
  }

  window.addEventListener('reduction-settings-open-at', event => {
    const detail = event.detail;
    if (typeof detail !== 'string') return;
    if (detail === 'roles' || detail.startsWith('role:')) return;
    if (!detail || detail === 'connect') {
      if (connectLoaded) locateConnectRow('connect');
      else pendingLocate = 'connect';
      return;
    }
    if (connectLoaded && locateConnectRow(detail)) return;
    if (connectLoaded) { locateConnectRow('connect'); return; }
    pendingLocate = detail;
  });

  function bindKey(card, info, row, item) {
    const status = element('p','catalog-description mcp-key-status', item.keyConfigured ? '密钥已保存' : '需要填写密钥');
    status.setAttribute('role','status');
    card.append(status);
    info.classList.add('plugin-config');
    const form = element('form','settings-fields mcp-key-form');
    const field = element('label','field settings-wide');
    field.append(element('span','','服务密钥'));
    const input = element('input');
    input.type = 'password';
    input.name = 'key';
    input.autocomplete = 'off';
    input.spellcheck = false;
    input.placeholder = item.keyConfigured ? '已保存，留空保留' : '填写密钥';
    field.append(input);
    const actions = element('div','settings-wide settings-actions');
    const save = element('button','secondary-btn','保存密钥');
    save.type = 'submit';
    const clear = element('button','text-btn','清除密钥');
    clear.type = 'button';
    clear.hidden = !item.keyConfigured;
    actions.append(save,clear);
    form.append(field,actions);
    info.append(form);
    row.keyForm = {input,save,clear,status};
    form.onsubmit = event => {
      event.preventDefault();
      const value = input.value.trim();
      if (!value) { status.textContent = '请填写密钥'; return; }
      void updateKey(row,{action:'save',id:item.id,key:value});
    };
    clear.onclick = () => void updateKey(row,{action:'clear',id:item.id});
  }

  async function updateKey(row, change) {
    if (busy) return;
    busy = true;
    controls();
    try {
      const response = await fetch('/chief/mcp-key', {
        method:'POST', cache:'no-store', headers:{'Content-Type':'application/json','X-Reduction':'1'},
        body:JSON.stringify(change)
      });
      if (!response.ok) {
        const failure = await response.json().catch(() => ({}));
        throw Error(failure.error || '密钥保存失败');
      }
      render(await readOrUpdate());
    } catch (error) {
      row.keyForm.status.textContent = error.message || '密钥保存失败';
    } finally {
      busy = false;
      controls();
    }
  }

  function makeRow(item) {
    const credentials = desktop && item.id === 'alphaxiv' && research;
    const card = credentials || element('section', 'catalog-card');
    let heading, icon, description;
    if (credentials) {
      heading = card.querySelector('#alphaXivTitle');
      icon = card.querySelector('.catalog-icon');
      description = card.querySelector('.catalog-description');
    } else {
      const info = element('details', 'catalog-info');
      const title = element('summary', 'catalog-heading');
      icon = element('span', 'catalog-icon catalog-tool');
      icon.setAttribute('aria-hidden','true');
      heading = element('h3');
      description = element('p','catalog-description');
      title.append(icon,heading);
      info.append(title,description);
      card.append(info);
    }
    if ((vectorMarks.has(item.id) || officialMarks.has(item.id)) && icon.tagName !== 'IMG') {
      const image = element('img', 'catalog-icon catalog-brand');
      image.onerror = () => { icon.textContent = item.mark; image.replaceWith(icon); };
      image.src = new URL('../../../plugins/icons/' + item.id + (vectorMarks.has(item.id) ? '.svg' : '.png'), import.meta.url).href;
      image.alt = '';
      icon.replaceWith(image);
    }
    const actions = element('div','catalog-actions');
    const repository = !item.package && repositories.get(item.id);
    if (repository || item.mcp) {
      const tag = element(repository ? 'a' : 'span', 'catalog-tag', item.mcp ? 'MCP' : 'GitHub');
      if (item.mcp) tag.dataset.mcp = '';
      if (repository) {
        tag.href = 'https://github.com/' + repository;
        tag.target = '_blank';
        tag.rel = 'noopener noreferrer';
        tag.title = item.name + ' · GitHub';
        tag.setAttribute('aria-label', tag.title);
        tag.append(' ↗');
      }
      actions.append(tag);
    }
    card.dataset.toolPlugin = item.id;
    card.dataset.kind = item.kind;
    const info = card.querySelector('.catalog-info');
    info.after(actions);
    const row = {card,heading,icon,description};
    if (item.availability) {
      row.availability = element('span','catalog-availability',item.availability);
      actions.append(row.availability);
    }
    if (!item.package && item.setupUrl) {
      const guide = element('a','catalog-action','安装与连接指南');
      guide.href = item.setupUrl;
      guide.target = '_blank';
      guide.rel = 'noopener noreferrer';
      actions.append(guide);
    }
    if (item.mika) makeMikaConnection(info, row);
    if (desktop && item.mcp && item.installed !== true) {
      row.install = element('button','catalog-action mcp-install','安装');
      row.install.type = 'button';
      row.install.setAttribute('aria-label','安装 ' + item.name);
      row.install.onclick = () => update({action:'install-mcp',id:item.id});
      actions.append(row.install);
      row.installStatus = element('p','catalog-description mcp-install-status','');
      row.installStatus.setAttribute('role','status');
      card.append(row.installStatus);
    } else if (desktop && item.mcp && item.accountMode) {
      bindAccount(info,row,item);
    }
    if (desktop && item.mcp && item.installed === true && item.keyRequired) {
      bindKey(card, info, row, item);
    }
    if (item.exclusiveGroup && item.kind !== 'agent' && !item.sharedOnly) {
      row.radio = element('input','catalog-choice-radio');
      row.radio.type = 'radio';
      row.radio.name = 'plugin-exclusive:' + item.exclusiveGroup;
      row.radio.value = item.id;
      row.radio.setAttribute('aria-label', item.name);
      row.radio.onchange = () => {
        if (row.radio.checked) update({id:item.id, enabled:true,
          ...(item.package ? {manifestDigest:item.manifestDigest} : {})});
      };
      actions.append(row.radio);
    } else {
      const selectionSwitch = item.package || item.mika || item.kind === 'privacy' && !item.builtIn;
      if (!item.readOnly && !item.builtIn && !item.sharedOnly && selectionSwitch &&
          (desktop || item.package || item.local || item.mika)) {
        row.toggle = element('button','catalog-action tool-plugin-switch');
        row.toggle.type = 'button';
        row.toggle.setAttribute('role','switch');
        row.toggle.onclick = () => item.mika ? updateMika(row, {action:'toggle', enabled:!row.enabled})
          : update({id:item.id, enabled:!row.enabled, ...(item.package ? {manifestDigest:item.manifestDigest} : {})});
        actions.append(row.toggle);
      }
    }
    if (item.package && !item.sharedOnly) {
      const remove = element('button','catalog-action','卸载');
      remove.type = 'button';
      remove.onclick = () => { if (window.confirm('卸载 ' + item.name + '？')) update({action:'uninstall',id:item.id}); };
      actions.append(remove);
      if (item.exclusiveGroup) {
        row.revoke = element('button','catalog-action','撤销本机授权');
        row.revoke.type = 'button';
        row.revoke.onclick = () => update({id:item.id,enabled:false,manifestDigest:item.manifestDigest});
        actions.append(row.revoke);
      }
    }
    if (item.kind === 'device' && item.cameraDebug === true) {
      if (desktopPanel) {
        const camera = element('button', 'catalog-action', '摄像头调试');
        camera.type = 'button';
        camera.onclick = () => document.querySelector('[aria-controls="cameraDebugSettings"]')?.click();
        actions.append(camera);
        row.camera = camera;
      }
      row.runtime = element('p', 'catalog-description gaze-plugin-status');
      row.runtime.hidden = true;
      row.runtime.setAttribute('role', 'status');
      if (desktopPanel && item.deviceProvider === 'native-gaze') {
        row.setup = element('button', 'catalog-action gaze-plugin-setup', '安装运行环境');
        row.setup.type = 'button';
        row.setup.hidden = true;
        row.setup.setAttribute('aria-label', '安装 ' + item.name + ' 运行环境');
        row.setup.onclick = () => desktopPanel.postMessage('gaze:setup:' + item.id);
        actions.append(row.setup);
      }
      card.append(row.runtime);
    }
    if (desktop && item.id === 'pen-input' && typeof item.autoStart === 'boolean') {
      const label = element('label','switch-row');
      row.autoStartInput = element('input');
      row.autoStartInput.type = 'checkbox';
      row.autoStartInput.dataset.penAutoStart = '';
      row.autoStartInput.onchange = () => update({id:item.id,autoStart:row.autoStartInput.checked});
      label.append(element('span','',penAutoStartLabel),row.autoStartInput);
      const help = element('p','catalog-description','开启后，在其他应用用 M6 落笔也会打开圈画并开始本地录音。');
      help.id = 'pen-auto-start-help';
      row.autoStartInput.setAttribute('aria-describedby', help.id);
      info.append(label,help);
    }
    if (item.package) {
      const sharedAction = (action) => update({action,id:item.id,version:item.libraryVersion,digest:item.libraryDigest});
      if (item.libraryVersion && (item.sharedOnly || item.libraryVersion > item.version)) {
        const acquire = element('button','catalog-action', item.supported === false ? '此设备不支持' :
          item.sharedOnly ? '从个人库安装' : '从个人库更新至 v'+item.libraryVersion);
        acquire.type = 'button';
        acquire.disabled = item.supported === false;
        acquire.onclick = () => sharedAction(item.sharedOnly ? 'install-shared' : 'update-shared');
        actions.append(acquire);
      }
      if (item.libraryVersion) {
        const forget = element('button','catalog-action','移除库中副本');
        forget.type = 'button';
        forget.onclick = () => { if (window.confirm('从个人库移除 ' + item.name + ' 的共享副本？')) sharedAction('forget-shared'); };
        actions.append(forget);
      }
    }
    (choiceGroup(item) || groups.get(catalogGroup(item))).append(card);
    return row;
  }

  function controls() {
    retry.disabled = busy;
    for (const row of rows.values()) {
      if (row.radio) {
        row.radio.disabled = busy || !known || row.sharedOnly;
        if (!busy && known) row.radio.checked = row.enabled;
      }
      if (row.toggle) {
        row.toggle.disabled = busy || !known || (row.kind === 'privacy' && !row.packaged || row.requiredSelection || row.id?.startsWith('system-')) && row.enabled;
        if (row.mikaForm) {
          const {url,token,save,check,clear} = row.mikaForm;
          const state = row.mikaState;
          const dirty = url.value.trim() !== state.baseUrl || token.value !== '';
          url.disabled = token.disabled = save.disabled = busy || !known;
          check.disabled = busy || !known || !state.configured || dirty;
          clear.disabled = busy || !known || (!state.configured && !state.error);
          row.toggle.disabled ||= !row.enabled && !state.configured;
        }
        if (known) row.toggle.setAttribute('aria-checked', String(row.enabled));
        else row.toggle.removeAttribute('aria-checked');
        const available = row.locallyEnabled && !row.enabled;
        row.toggle.textContent = known ? (row.enabled ? '已启用' : available ? '切换至此提供方' : '已停用') : '状态待确认';
        if (row.revoke) {
          row.revoke.hidden = !known || !available;
          row.revoke.disabled = busy || row.revoke.hidden;
        }
      }
      if (row.install) {
        row.install.disabled = busy || !known;
        if (busy && row.install.textContent === '安装') row.install.textContent = '正在安装…';
        else if (!busy && row.install.textContent === '正在安装…') row.install.textContent = '安装';
      }
      if (row.keyForm) {
        row.keyForm.input.disabled = row.keyForm.save.disabled = busy || !known;
        row.keyForm.clear.disabled = busy || !known || row.keyForm.clear.hidden;
      }
      if (row.camera) row.camera.hidden = !known || !row.enabled;
      if (row.autoStartInput) {
        row.autoStartInput.checked = row.autoStart === true;
        row.autoStartInput.indeterminate = !known;
        row.autoStartInput.disabled = busy || !known;
      }
      if (row.setup) {
        row.setup.hidden = !known || !row.enabled;
        row.setup.disabled = busy || row.setup.hidden;
      }
    }
  }

  function renderGazeStatus() {
    for (const [id, row] of rows) {
      if (!row.runtime) continue;
      const state = row.enabled && gazeStatus?.id === id ? gazeStatus : null;
      const text = row.enabled ? state?.message || '等待摄像头权限与校准' : '';
      row.runtime.textContent = text;
      row.runtime.hidden = !text;
      row.runtime.dataset.availability = state?.state || 'unverified';
    }
  }

  function render(entries) {
    const current = new Set();
    for (const item of entries) {
      if (!desktop && item.local && ['microphone','recording-priority'].includes(item.deviceProvider)) continue;
      let row = rows.get(item.id);
      const revision = [item.kind,Boolean(item.mcp),Boolean(item.installed),item.accountMode || '',Boolean(item.keyRequired),Boolean(item.keyConfigured),item.sharedOnly,item.version,item.manifestDigest,item.libraryDigest,item.supported,
        Boolean(item.mika),typeof item.autoStart,Boolean(item.readOnly),Boolean(item.availability),item.exclusiveGroup || '',Boolean(item.cameraDebug)].join('|');
      if (row && revision !== row.revision) { row.accountListener?.(); row.card.remove(); rows.delete(item.id); row = null; }
      row ??= makeRow(item);
      row.revision = revision;
      row.heading.textContent = item.id === 'mcp-demo' ? '回声测试' : item.name;
      if (row.availability) row.availability.textContent = item.availability;
      let description = item.description + (item.package ? ' · v' + item.version + (item.sharedOnly ? ' · 个人库副本' : '') : '');
      if (item.kind === 'privacy') description += ' 所选规则随个人库同步。';
      if (item.versionConflict) description += ' 库中同版本内容不同，更新需要更高版本号。';
      renderText(row.description, description);
      row.packaged = item.package;
      row.locallyEnabled = item.locallyEnabled;
      row.requiredSelection = item.requiredSelection;
      row.sharedOnly = item.sharedOnly;
      row.local = item.local;
      row.id = item.id;
      if (row.icon.tagName !== 'IMG') row.icon.textContent = item.mark;
      if (row.toggle) row.toggle.setAttribute('aria-label', item.name+' 启用状态');
      if (row.radio) row.radio.setAttribute('aria-label', item.name);
      row.enabled = item.enabled;
      if (row.keyForm) {
        row.keyForm.status.textContent = item.keyConfigured ? '密钥已保存' : '需要填写密钥';
        row.keyForm.clear.hidden = !item.keyConfigured;
        row.keyForm.input.placeholder = item.keyConfigured ? '已保存，留空保留' : '填写密钥';
      }
      row.installed = item.installed;
      row.refreshAccount?.();
      row.autoStart = item.autoStart;
      if (item.mika) renderMika(row, item.mika);
      row.kind = item.kind;
      current.add(item.id);
      rows.set(item.id,row);
    }
    for (const [id,row] of rows) {
      if (!current.has(id)) { row.accountListener?.(); row.card.remove(); rows.delete(id); }
    }
    for (const [key, container] of choiceGroups) {
      if (!container.querySelector('.catalog-card')) { container.remove(); choiceGroups.delete(key); }
    }
    known = true;
    renderConnectAccounts(entries);
    if (desktop) {
      if (gazeStatus && !rows.get(gazeStatus.id)?.enabled) gazeStatus = undefined;
      renderGazeStatus();
      window.dispatchEvent(new CustomEvent('reduction-plugins-updated', {detail:entries}));
    }
  }

  function setMessage(text, url) {
    message.replaceChildren(text || '');
    if (url) {
      const link = element('a','catalog-action','下载 Node.js');
      link.href = url;
      link.target = '_blank';
      link.rel = 'noopener noreferrer';
      message.append(' ', link);
    }
  }
  async function update(change) {
    if (busy) return;
    busy = true;
    const field = typeof change?.autoStart === 'boolean' ? 'autoStart' : 'enabled';
    const value = change?.[field];
    const name = field === 'autoStart' ? penAutoStartLabel : change && (change.manifest?.name || rows.get(change.id)?.heading.textContent || '');
    const saved = name+'已'+(value?'启用':'停用');
    const lifecycle = change?.action;
    retry.hidden = true;
    setMessage(change ? (lifecycle === 'install-mcp' ? '正在安装'+name+'…' : '正在保存'+name+'设置…') : '正在读取插件清单…');
    controls();
    try {
      render(await readOrUpdate(change));
      const changedRow = change && rows.get(change.id);
      if (change?.action === 'install-mcp' && changedRow?.installed !== true) throw Error('安装结果未确认');
      if (change && !lifecycle && (changedRow?.[field] !== value ||
          changedRow?.packaged && changedRow.locallyEnabled !== value)) throw Error('插件状态未生效');
      setMessage(lifecycle === 'install-mcp' ? name + '已安装'
        : lifecycle ? (lifecycle === 'forget-shared' ? name + '的库中副本已移除' :
          lifecycle === 'uninstall' ? name + '已从本机卸载' : name + '已安装，可启用')
        : change ? saved : '');
    } catch (error) {
      known = false;
      if (change) {
        try { render(await readOrUpdate()); } catch { /* The retry button reads the host again. */ }
      }
      if (change?.action === 'install-mcp') {
        const row = rows.get(change.id);
        if (row?.installStatus) row.installStatus.textContent = '安装失败：' + (error?.message || '未知原因');
        setMessage((name || '插件') + '安装失败：' + (error?.message || '未知原因'), error?.url);
        retry.hidden = known;
      } else if (lifecycle) {
        setMessage('扩展包操作失败。' + (error?.message || ''));
        retry.hidden = known;
      } else if (known) {
        setMessage(rows.get(change.id)?.[field] === value
          ? saved : name+'设置未保存，已显示当前状态。');
      } else {
        setMessage(change ? '保存结果未能确认，请重新读取。' : '无法读取插件清单，请重试。');
        retry.hidden = false;
      }
    } finally {
      busy = false;
      controls();
    }
  }
  const file = section.querySelector('[data-capability-file]');
  const install = section.querySelector('[data-install-capability]');
  if (install && file) {
    install.onclick = () => file.click();
    file.onchange = async () => {
      const selected = file.files[0];
      file.value = '';
      if (!selected) return;
      try {
        if (selected.size > 65536) throw Error('扩展包文件过大');
        const manifest = JSON.parse(await selected.text());
        await update({action:rows.has(manifest.id) && !rows.get(manifest.id).sharedOnly ? 'update' : 'install', manifest});
      } catch (error) { message.textContent = error.message; }
    };
  }
  retry.onclick = () => update();
  if (desktop) window.addEventListener('reduction-gaze-status', ({detail}) => {
    if (!detail || typeof detail.id !== 'string' || typeof detail.message !== 'string') return;
    if (known && !rows.get(detail.id)?.enabled) return;
    gazeStatus = detail;
    renderGazeStatus();
  });
  return () => update();
}
