import { decodePcInfo } from '../../core/host-payload.js';
import { callBridge } from '../../core/bridge.js';
import { createWorkspaceClient } from '../../core/workspace-client.js';
import { androidInvitation } from '../settings/phone-invitation.js';
import { saveSettings } from '../settings/settings-store.js';
import { state, uid } from '../../core/state.js';
import * as ui from '../../ui/ui.js';

let pcRequestId = null;
let fromSettings = false;
let pairing = null;
let commandArmed = false;
let commandTimer = null;

let pcStatusTimer = null;
const accountConnectionStatus = new Map([
  ['account-connected', '已通过账户连接电脑'],
  ['account-connecting', '正在通过账户连接电脑…'],
  ['account-retry', '账户连接暂未完成，应用会重试。'],
  ['account-disconnected', '请重新登录已配对的账户。']
]);

if (!document.documentElement.classList.contains('desktop-client')) {
  androidInvitation(createWorkspaceClient(false).api);
}

function privateText(text) {
  const span = document.createElement('span');
  span.translate = false;
  span.textContent = text;
  return span;
}

function refreshPcConnection() {
  refreshLibraryState();
}

export function refreshLibraryState(connection) {
  // Legacy connectivity is an interface capability, never a flag in a status receipt.
  const legacyBridge = !!window.Android && typeof window.Android.pcConnectionStatus === 'undefined';
  let detail;
  try { detail = JSON.parse(callBridge('pcConnectionStatus')); } catch (_) {}
  const rawStatus = callBridge('pcLibraryStatus');
  let status;
  if (typeof rawStatus === 'string') {
    try { status = JSON.parse(rawStatus); } catch (_) {}
  }
  const library = status?.state ?? callBridge('pcLibraryState');
  const current = callBridge('pcState');
  const accountState = accountConnectionStatus.has(connection) || accountConnectionStatus.has(current);
  let transport = detail?.state ?? (accountState ? current ?? connection : current ?? connection);
  if (!document.documentElement.classList.contains('desktop-client') && !legacyBridge && ['connected','account-connected'].includes(transport) &&
      (!Number.isFinite(detail?.checkedAt) || !(detail.validForMs > 0))) transport = 'checking';
  const labels = {
    connected: legacyBridge ? '电脑已连接' : '电脑服务已验证', checking: '正在检查电脑服务…', connecting: '正在连接电脑…',
    'pairing-required': '请配对个人库', 'authorization-required': '请在电脑授权这台手机',
    unavailable: '电脑服务不可用', stopped: '电脑连接已停止', disconnected: '电脑未连接'
  };
  const label = labels[transport] ?? accountConnectionStatus.get(transport);
  const route = detail?.transport === 'ssh' ? (detail.sshConnected ? 'SSH 会话已建立 · ' : 'SSH 未连接 · ') :
    detail?.transport === 'account' ? '账户连接 · ' : '';
  const verified = transport === 'connected' && Number.isFinite(detail?.checkedAt) ?
    ' · ' + new Date(detail.checkedAt).toLocaleTimeString() : '';
  if (label) ui.setPcStatus(route + label + verified, transport === 'connected' ? 'ok' : undefined);
  ui.setPcConnection(transport, detail);
  const showProgress = !transport || !['disconnected','stopped','account-disconnected'].includes(transport);
  ui.setPcLibraryState(library && !showProgress ? 'waiting' : library, showProgress ? status : null);
  return transport;
}

if (!document.documentElement.classList.contains('desktop-client') && typeof window.Android?.pcConnectionStatus === 'function') {
  setInterval(() => { if (!document.hidden) refreshLibraryState(); }, 1000);
  document.addEventListener('visibilitychange', () => {
    if (!document.hidden) { ui.setPcConnection('checking'); refreshLibraryState(); }
  });
}

function updateMode() {
  const syncOnly = ui.els.pcUserInput.value.trim() === 'reduction-sync';
  for (const node of [ui.els.pcCommandInput.closest('label'), ui.els.pcRunCommand, document.getElementById('pcPublish')]) {
    if (node) node.classList.toggle('hidden', syncOnly);
  }
}
ui.els.pcUserInput.addEventListener('input', updateMode);

export function openPc() {
  fromSettings = !ui.els.settingsSheet.classList.contains('hidden');
  const close = ui.els.closePc;
  close.textContent = fromSettings ? '←' : '×';
  close.setAttribute('aria-label', fromSettings ? '返回设置' : '关闭');
  close.title = fromSettings ? '返回设置' : '关闭';
  ui.els.pcHostInput.value = state.settings.pcHost || '';
  ui.els.pcPortInput.value = state.settings.pcPort || 22;
  ui.els.pcUserInput.value = state.settings.pcUser || '';
  updateMode();
  document.getElementById('pcHostFingerprint').value = '';
  ui.openSheet(ui.els.pcSheet, ui.els.pcBackdrop);
  ui.els.pcSheet.scrollTop = 0;
  ui.els.pcSheet.dispatchEvent(new Event('reduction-pc-open'));
  refreshPcConnection();
  clearTimeout(pcStatusTimer);
  const onOpen = pcRequestId;
  for (const delay of [1500, 4000, 8000]) {
    setTimeout(() => { if (onOpen === pcRequestId) refreshPcConnection(); }, delay);
  }
}

export function closePc() {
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

export function runPcCommand() {
  if (!savePcFields()) return;
  const command = ui.els.pcCommandInput.value.trim();
  if (!command) {
    ui.toast('请输入要执行的命令');
    return;
  }
  if (!state.settings.pcHost || !state.settings.pcUser) {
    ui.toast('请填写主机和 SSH 用户');
    return;
  }
  if (!commandArmed) {
    commandArmed = true;
    ui.els.pcRunCommand.textContent = '再点一次执行';
    clearTimeout(commandTimer);
    commandTimer = setTimeout(() => {
      commandArmed = false;
      ui.els.pcRunCommand.textContent = '执行命令';
    }, 4000);
    ui.toast('再点一次确认在电脑上执行');
    return;
  }
  clearTimeout(commandTimer);
  commandArmed = false;
  ui.els.pcRunCommand.textContent = '执行命令';
  pcRequestId = uid();
  ui.setPcStatus('执行中…');
  ui.setPcOutput('');
  callBridge('pcExec', pcRequestId, command);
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
    const status = relay ? '个人资料同步服务可达' : `已连接：${info.hostname || '电脑'}`;
    const diagnostic = relay ? new Date(relay.checkedAt).toLocaleString() : '';
    ui.setPcStatus(status, 'ok');
    ui.setPcOutput(
      `主机：${info.hostname || ''}\n` +
      `系统：${info.os || ''}\n` +
      `用户：${info.user || ''}\n` +
      `时间：${info.time || ''}\n` +
      `Host key：${info.hostKey || ''}` + (diagnostic ? '\n\n'+diagnostic : '')
    );
    ui.toast(relay ? status : '电脑连接成功');
  } catch (error) {
    ui.setPcStatus('返回格式异常', 'err');
  }
}

export function handlePcStatus(id, text) {
  if (id !== pcRequestId) return;
  ui.setPcStatus(text);
}

export function handlePcExec(id, output) {
  if (id !== pcRequestId) return;
  ui.setPcStatus('命令执行完成', 'ok');
  ui.setPcOutput(output ? '' : '（无输出）');
  if (output) ui.els.pcOutput.append(privateText(output));
  ui.toast('命令执行完成');
}

export function handlePcError(id, message) {
  if (id !== pcRequestId) return;
  pairing = null;
  ui.setPcStatus(message || '电脑操作失败', 'err');
  ui.setPcOutput((message || '电脑操作失败')+'\n检查时间：'+new Date().toLocaleString());
  ui.toast(message || '电脑操作失败');
}

export function renderPublication({version, step, log}) {
  const output = document.getElementById('pcPublishOutput');
  output.classList.remove('hidden');
  output.replaceChildren();
  if (version) output.append(privateText(version), step || log ? '\n' : '');
  if (step) output.append(step, log ? '\n' : '');
  if (log) output.append(privateText(log));
}
