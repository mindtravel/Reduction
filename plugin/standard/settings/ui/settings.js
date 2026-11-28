import { createTextField } from '../../components/text-field.js';
import { MODEL_PROFILES, modelResolution, pairedApiRoute } from '../../core/settings-defaults.js';
import { decodeAppInfo } from "../../core/host-payload.js";
import { callBridge } from '../../core/bridge.js';
import { clearHistory as clearStoredHistory } from '../chat/history-store.js';
import { loadSettings, saveSettings as persistSettings, settingsNeedConfiguration } from './settings-store.js';
import { state, uid } from '../../core/state.js';
import * as ui from '../../ui/ui.js';
import { openPromptLibrary, promptLibraryValue } from './prompt-library.js';
import { registerUpdateBlocker } from '../chat/update-install.js';

const field = id => document.getElementById(id);
const roleSelectors = {assistant: 'assistantProfile', chief: 'chiefProfile', staff: 'staffPlugin'};
const rolePanels = Array.from(document.querySelectorAll('[data-model-role]'));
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
  }
}
renderRoleSelectors();
window.addEventListener('reduction-model-catalog', () => {
  if (roleModels) for (const panel of rolePanels) captureRole(panel.dataset.modelRole);
  renderRoleSelectors();
  if (roleModels) for (const panel of rolePanels) showRole(panel);
});
const petLongPress = /** @type {HTMLSelectElement} */ (field('petLongPress'));
let roleModels;
let openedSettings;
let savedForm;
function settingsFormSnapshot() {
  const fields = [...ui.els.settingsSheet.querySelectorAll('input, select, textarea')]
    .filter(field => !['skinSelect', 'languageSelect', 'petLongPress'].includes(field.id))
    .map(field => [field.id, field.type, field.value, field.checked]);
  return JSON.stringify([fields, roleModels, promptLibraryValue()]);
}
export function updateInstallBlockReason() {
  return savedForm !== undefined && settingsFormSnapshot() !== savedForm
    ? '设置中有未保存的修改，请先保存，或重新打开设置放弃修改，再安装更新' : null;
}
registerUpdateBlocker(updateInstallBlockReason);

function loadPetGestures() {
  const raw = callBridge('getPetLongPressSettings');
  field('petGestureSettings').hidden = raw === undefined;
  if (raw === undefined) return;
  const { selected, options } = JSON.parse(raw);
  petLongPress.replaceChildren(...options.map(({ id, label }) => new Option(label, id)));
  petLongPress.value = selected;
}

petLongPress.addEventListener('change', () => {
  if (callBridge('setPetLongPress', petLongPress.value) === true) return;
  loadPetGestures();
  ui.toast('桌宠手势保存失败');
});

function captureRole(role) {
  const draft = roleModels[role];
  if (!MODEL_PROFILES[draft.plugin] || !draft[draft.plugin]) return;
  draft[draft.plugin] = {
    ...draft[draft.plugin],
    baseUrl: field(role + 'Base').value.trim(), model: field(role + 'Model').value.trim(), key: field(role + 'Key').value.trim()
  };
}

function roleStatus(panel) {
  const role = panel.dataset.modelRole;
  const draft = roleModels[role];
  const config = draft[draft.plugin];
  const status = panel.querySelector('.plugin-status');
  const profile = MODEL_PROFILES[draft.plugin];
  const resolution = modelResolution(role, draft);
  const route = resolution.route;
  if (route === 'desktop' || route === 'check') {
    const name = document.createElement('span');
    name.translate = false;
    name.textContent = config.model;
    status.translate = true;
    status.replaceChildren(name, ' · ', route === 'desktop' ? '配对电脑' : '发送时核验配对电脑');
    return;
  }
  const model = config && resolution.localReady ? resolution.model : '';
  status.translate = !model;
  status.textContent = resolution.reason === 'host_unavailable' ? '暂时无法读取模型配置'
    : !resolution.known ? '此设备未安装所选模型' : profile?.model ? profile.label : model || '待配置';
  if (profile?.provider === 'gpt-dot' && !document.documentElement.classList.contains('desktop-client')) {
    status.textContent += ' · 经已授权的配对电脑';
  }
}

function showRole(panel) {
  const role = panel.dataset.modelRole;
  const draft = roleModels[role];
  const selector = field(roleSelectors[role]);
  selector.querySelector('[data-unavailable]')?.remove();
  if (!MODEL_PROFILES[draft.plugin]) {
    const unavailable = new Option(draft.plugin + (pairedApiRoute(role, draft) ? '（配对电脑）' : '（未安装）'), draft.plugin);
    unavailable.disabled = true;
    unavailable.dataset.unavailable = '';
    selector.append(unavailable);
  }
  selector.value = draft.plugin;
  const config = MODEL_PROFILES[draft.plugin] && draft[draft.plugin];
  panel.querySelector('[data-model-api]').classList.toggle('hidden', !config);
  field(role + 'Base').value = config?.baseUrl || '';
  field(role + 'Model').value = config?.model || '';
  field(role + 'Key').value = config?.key || '';
  roleStatus(panel);
}

for (const panel of rolePanels) {
  const role = panel.dataset.modelRole;
  panel.querySelector('[data-model-api]').addEventListener('input', () => {
    captureRole(role);
    roleStatus(panel);
  });
  field(roleSelectors[role]).addEventListener('change', event => {
    captureRole(role);
    roleModels[role].plugin = event.target.value;
    if (event.target.value.startsWith('ext-')) roleModels[role][event.target.value] ??= {baseUrl:'', model:'', key:''};
    showRole(panel);
  });
}

let clearArmed = false;
let clearTimer = null;

const directoryList = document.getElementById('agentDirectories');

const desktopFolders = document.documentElement.classList.contains('desktop-client');
let choosingFolder = false;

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

function addDirectory({ path = '', writable = false, projectId = '' } = {}, workspace = false) {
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

  const access = document.createElement('select');
  access.setAttribute('aria-label', '目录权限');
  access.add(new Option('只读', 'read'));
  access.add(new Option('读写', 'write'));
  access.value = writable ? 'write' : 'read';

  const remove = document.createElement('button');
  remove.type = 'button';
  remove.className = 'secondary-btn';
  remove.textContent = '移除';
  remove.addEventListener('click', () => row.remove());

  const project = createTextField();
  project.placeholder = workspace ? '工作区标识' : '工作区标识（可选）';
  project.required = workspace;
  input.required = workspace;
  project.setAttribute('aria-label', '工作区标识');
  project.value = projectId;

  project.className = 'directory-project';
  if (desktopFolders) row.append(input, project, access, remove);
  else row.append(input, access, project, remove);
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

function directoriesFromForm() {
  const entries = [];
  const seen = new Set();
  const projects = new Set();
  for (const row of directoryList.children) {
    const input = row.querySelector('[data-bound-path]');
    const raw = (desktopFolders ? '' : input.value.trim()) || input.dataset.boundPath || '';
    if (!raw && input.required) {
      ui.toast('请输入工作区目录'); input.focus(); return null;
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
      ui.toast('请输入工作区标识'); project.focus(); return null;
    }
    if (projectId && projects.has(projectId)) {
      ui.toast('每个项目只能绑定一个工作目录');
      project.focus();
      return null;
    }
    projects.add(projectId);
    entries.push({path: savedPath, writable: row.querySelector('select').value === 'write', projectId});
  }
  return entries;
}

export function openSettings() {
  state.settings = loadSettings();
  openedSettings = JSON.parse(JSON.stringify(state.settings));
  if (settingsNeedConfiguration) ui.toast('现有设置无法读取，请重新配置并保存');
  document.getElementById('assistantName').value = state.settings.assistantName || '';
  document.getElementById('wakePhrase').value = state.settings.wakePhrase || '';
  ui.els.apiKeyInput.value = state.settings.apiKey || '';
  roleModels = JSON.parse(JSON.stringify(state.settings.roleModels));
  rolePanels.forEach(showRole);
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
  ui.els.opencodeEnabledInput.checked = state.settings.opencodeEnabled === true;
  ui.els.opencodeWriteInput.checked = state.settings.opencodeWriteEnabled === true;
  ui.els.opencodeSessionInput.value = state.settings.opencodeSessionId || '';
  ui.els.pcProjectInput.value = state.settings.pcProject ?? '';
  loadPetGestures();
  directoryList.replaceChildren();
  state.settings.agentDirectories.forEach(entry => addDirectory(entry));

  refreshAppInfo();
  savedForm = settingsFormSnapshot();
  ui.openSheet(ui.els.settingsSheet, ui.els.settingsBackdrop);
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
    calculatorEnabled: state.settings.calculatorEnabled,
    wakeWordEnabled: ui.els.wakeWordInput.checked,
    bargeInEnabled: ui.els.bargeInInput.checked,
    headsetMicEnabled: ui.els.headsetMicInput.checked,
    opencodeEnabled: ui.els.opencodeEnabledInput.checked,
    opencodeWriteEnabled: ui.els.opencodeWriteInput.checked,
    opencodeSessionId: ui.els.opencodeSessionInput.value.trim(),
    pcProject: ui.els.pcProjectInput.value.trim(),
    pcHost: state.settings.pcHost || '',
    pcPort: state.settings.pcPort || 22,
    pcUser: state.settings.pcUser || ''
  };
}

export function saveSettingsForm() {
  const next = currentSettingsFromForm();
  if (!next) return;
  const result = persistSettings(next, openedSettings);
  if (!result.ok) {
    ui.toast('保存失败');
    return;
  }
  state.settings = result.settings;
  savedForm = settingsFormSnapshot();
  ui.updateHint();
  callBridge('setWakeWordEnabled', result.settings.wakeWordEnabled);
  if (result.settings.headsetMicEnabled) callBridge('requestBluetoothPermission');
  ui.closeSheets();
  window.dispatchEvent(new Event('workspace-bindings-saved'));
  ui.toast(next.wakeWordEnabled ? '免按住模式已开启，正在加载唤醒词' : '设置已保存');
}

export function testTts() {
  const voice = ui.els.voiceSelect.value;
  const apiKey = ui.els.apiKeyInput.value.trim();
  if (voice !== 'android-system' && !apiKey) {
    ui.toast('所选朗读声音需要配置语音 API Key');
    return;
  }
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
