import { decodePcInfo } from '../../core/host-payload.js';
import { callBridge } from '../../core/bridge.js';
import { createWorkspaceClient } from '../../core/workspace-client.js';
import { androidInvitation } from '../settings/phone-invitation.js';
import { saveSettings } from '../settings/settings-store.js';
import { state, uid } from '../../core/state.js';
import * as ui from '../../ui/ui.js';
import { deviceStatus } from '../../ui/device-status.js';

const showConnection = deviceStatus(document.getElementById('settingsPc'));

let pcRequestId = null;
let fromSettings = false;
let pairing = null;
let librarySnapshot;
let connectionSnapshot = {};
if (!document.documentElement.classList.contains('desktop-client')) {
  androidInvitation(createWorkspaceClient(false).api);
}

function readConnection() {
  try { return JSON.parse(callBridge('pcConnectionStatus')); } catch (_) { return undefined; }
}

function readLibrary() {
  const rawStatus = callBridge('pcLibraryStatus');
  let status;
  if (typeof rawStatus === 'string') {
    try { status = JSON.parse(rawStatus); } catch (_) {}
  }
  const library = status?.state ?? callBridge('pcLibraryState');
  librarySnapshot = {library, status};
  return librarySnapshot;
}

function renderConnection(detail, connection) {
  const transport = ui.setPcConnection(detail?.state ?? callBridge('pcState') ?? connection, detail);
  connectionSnapshot = {detail, transport};
  const labels = {
    connected: '电脑服务已验证', checking: '正在检查电脑服务…', connecting: '正在连接电脑…',
    'pairing-required': '请配对个人库', 'authorization-required': '请在电脑授权这台手机',
    unavailable: '电脑服务不可用', stopped: '电脑连接已停止', disconnected: '电脑未连接'
  };
  const label = labels[transport];
  const route = detail?.transport === 'ssh' ? (detail.sshConnected ? 'SSH 会话已建立 · ' : 'SSH 未连接 · ') :
    detail?.transport === 'relay' ? '转接 · ' : '';
  const verified = transport === 'connected' && Number.isFinite(detail?.checkedAt) ?
    ' · ' + new Date(detail.checkedAt).toLocaleTimeString() : '';
  if (label) ui.setPcStatus(route + label + verified, transport === 'connected' ? 'ok' : undefined);
  showConnection(label || '查看连接');
  return transport;
}

function renderLibrary(library, status, transport = connectionSnapshot.transport) {
  const showProgress = !transport || !['disconnected','stopped'].includes(transport);
  ui.setPcLibraryState(library && !showProgress ? 'waiting' : library, showProgress ? status : null);
}

export function refreshLibraryState() {
  const {library, status} = readLibrary();
  renderLibrary(library, status);
}

export function refreshConnectionState(connection) {
  const detail = readConnection();
  const transport = renderConnection(detail, connection);
  const snapshot = librarySnapshot ?? readLibrary();
  renderLibrary(snapshot.library, snapshot.status, transport);
  return transport;
}

export function refreshAll(connection) {
  const detail = readConnection();
  const transport = renderConnection(detail, connection);
  const {library, status} = readLibrary();
  renderLibrary(library, status, transport);
  return transport;
}

if (!document.documentElement.classList.contains('desktop-client') && typeof window.Android?.pcConnectionStatus === 'function') {
  setInterval(() => { if (!document.hidden) refreshConnectionState(); }, 1000);
  document.addEventListener('visibilitychange', () => {
    if (!document.hidden) { ui.setPcConnection('checking'); refreshAll(); }
  });
}

let panelCheckGeneration = 0;
let panelTimers = [];
function cancelPanelChecks() {
  panelCheckGeneration++;
  for (const timer of panelTimers) clearTimeout(timer);
  panelTimers = [];
}

export function openPc() {
  cancelPanelChecks();
  fromSettings = !ui.els.settingsSheet.classList.contains('hidden');
  const close = ui.els.closePc;
  close.textContent = fromSettings ? '←' : '×';
  close.setAttribute('aria-label', fromSettings ? '返回设置' : '关闭');
  close.title = fromSettings ? '返回设置' : '关闭';
  ui.els.pcHostInput.value = state.settings.pcHost || '';
  ui.els.pcPortInput.value = state.settings.pcPort || 22;
  ui.els.pcUserInput.value = state.settings.pcUser || '';
  document.getElementById('pcHostFingerprint').value = '';
  ui.openSheet(ui.els.pcSheet, ui.els.pcBackdrop);
  ui.els.pcSheet.scrollTop = 0;
  ui.els.pcSheet.dispatchEvent(new Event('reduction-pc-open'));
  refreshAll();
  const generation = panelCheckGeneration;
  for (const delay of [1500, 4000, 8000]) {
    panelTimers.push(setTimeout(() => {
      if (generation === panelCheckGeneration && !ui.els.pcSheet.classList.contains('hidden')) refreshAll();
    }, delay));
  }
}

export function closePc() {
  cancelPanelChecks();
  if (fromSettings) {
    fromSettings = false;
    // Keep the settings form intact when returning from SSH.
    ui.openSheet(ui.els.settingsSheet, ui.els.settingsBackdrop);
    document.getElementById('settingsPc').focus({preventScroll:true});
  } else ui.closeSheets();
}

function pcFields() {
  return {
    pcHost: ui.els.pcHostInput.value.trim(),
    pcPort: Math.max(1, Math.min(65535, Number(ui.els.pcPortInput.value) || 22)),
    pcUser: ui.els.pcUserInput.value.trim()
  };
}

function savePcFields(fields = pcFields()) {
  const result = saveSettings({...state.settings, ...fields}, state.settings);
  if (!result.ok) {
    ui.toast('保存电脑设置失败');
    return false;
  }
  state.settings = result.settings;
  return true;
}

export function pairHost() {
  const fields = pcFields();
  const expected = document.getElementById('pcHostFingerprint').value.trim();
  if (!fields.pcHost || !fields.pcUser || !/^SHA256:[A-Za-z0-9+/]{43}=?$/.test(expected)) {
    ui.toast('请填写 SSH 主机、用户及完整 SHA256 指纹');
    return;
  }
  pcRequestId = uid();
  pairing = {id:pcRequestId, fields};
  ui.setPcStatus('正在核对主机指纹…');
  ui.setPcOutput('');
  callBridge('pcConfirmHostKey', pcRequestId, fields.pcHost, fields.pcPort, fields.pcUser, expected);
}

export function hostVerified(id) {
  if (id !== pcRequestId || pairing?.id !== id) return;
  const fields = pairing.fields;
  pairing = null;
  const current = pcFields();
  if (current.pcHost !== fields.pcHost || current.pcPort !== fields.pcPort || current.pcUser !== fields.pcUser) return;
  if (!savePcFields(fields)) return;
  document.getElementById('pcHostFingerprint').value = '';
  ui.setPcStatus('主机指纹已验证并保存', 'ok');
  callBridge('pcInfo', pcRequestId);
}

export function testPc() {
  if (!savePcFields()) return;
  if (!state.settings.pcHost || !state.settings.pcUser) {
    ui.toast('请填写主机和 SSH 用户');
    return;
  }
  ui.setPcStatus('连接中…');
  ui.setPcOutput('');
  pcRequestId = uid();
  callBridge('pcInfo', pcRequestId);
}

export function copyPublicKey() {
  const key = callBridge('pcPublicKey');
  if (typeof key !== 'string' || !key) {
    ui.toast('生成公钥失败');
    return;
  }
  callBridge('copyText', key);
  ui.setPcOutput(key);
  ui.toast('公钥已复制');
}

export function handlePcInfo(id, json) {
  if (id !== pcRequestId) return;
  try {
    const info = decodePcInfo(JSON.parse(json), 'pcInfo');
    const relay = info.relay;
    const status = relay ? '个人资料同步服务可达' : '已收到主机信息，电脑服务尚未验证';
    const diagnostic = relay ? new Date(relay.checkedAt).toLocaleString() : '';
    ui.setPcStatus(status, relay ? 'ok' : undefined);
    ui.setPcOutput(
      `主机：${info.hostname || ''}\n` +
      `系统：${info.os || ''}\n` +
      `用户：${info.user || ''}\n` +
      `时间：${info.time || ''}\n` +
      `Host key：${info.hostKey || ''}` + (diagnostic ? '\n\n'+diagnostic : '')
    );
    ui.toast(relay ? status : '已收到主机信息');
  } catch (error) {
    ui.setPcStatus('返回格式异常', 'err');
  }
}

export function handlePcStatus(id, text) {
  if (id !== pcRequestId) return;
  ui.setPcStatus(text);
}

export function handlePcError(id, message) {
  if (id !== pcRequestId) return;
  pairing = null;
  ui.setPcStatus(message || '电脑操作失败', 'err');
  ui.setPcOutput((message || '电脑操作失败')+'\n检查时间：'+new Date().toLocaleString());
  ui.toast(message || '电脑操作失败');
}
