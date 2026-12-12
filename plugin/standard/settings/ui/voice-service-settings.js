// One desktop choice of speech provider. The host owns the value; this view only submits it.
// It has no button of its own: the settings page's single save action persists this choice too,
// so pressing the page's "保存" can never silently drop the voice-service record.
const voiceServiceSelect = document.getElementById('voiceServiceSelect');
const available = Boolean(voiceServiceSelect) && document.documentElement.classList.contains('desktop-client');

let persistChoice = async () => true;
let voiceEdited = () => false;

if (available) {
  const status = document.getElementById('voiceServiceStatus');
  const key = document.getElementById('doubaoApiKey');
  const voice = document.getElementById('doubaoVoice');
  const clear = document.getElementById('clearDoubaoKey');
  const panel = document.querySelector('[data-voice-service-panel="doubao"]');
  const separate = document.querySelectorAll('[data-voice-separate]');
  let saved, busy = false, clearRequested = false;

  function apply(service) {
    const doubao = service === 'doubao';
    voiceServiceSelect.value = doubao ? 'doubao' : 'separate';
    for (const row of separate) row.hidden = doubao;
    panel.hidden = !doubao;
  }
  function refresh() {
    voiceServiceSelect.disabled = key.disabled = voice.disabled = busy;
    if (clear) clear.disabled = busy || !saved?.doubaoCredentialSet;
  }
  function render(record) {
    saved = record;
    document.documentElement.dataset.voiceService = record.service;
    apply(record.service);
    key.value = '';
    key.placeholder = record.doubaoCredentialSet ? '已保存，留空保留' : '未配置';
    voice.value = record.doubaoVoice || '';
    clearRequested = false;
    if (clear) clear.hidden = !record.doubaoCredentialSet;
    status.textContent = '已读取保存值';
    refresh();
  }
  async function request(body) {
    const response = await fetch('/chief/voice-service-settings', {method: 'POST',
      headers: {'Content-Type': 'application/json', 'X-Reduction': '1'}, cache: 'no-store',
      body: JSON.stringify(body)});
    const value = await response.json();
    if (!response.ok || !value.ok) throw Error(value.error || '语音服务设置操作失败');
    return value;
  }
  async function read() {
    if (busy) return;
    busy = true; refresh();
    try { render(await request({action: 'read'})); }
    catch (error) { status.textContent = error.message || '读取语音服务设置失败'; }
    finally { busy = false; refresh(); }
  }
  function changed() {
    if (!saved) return true;
    return voiceServiceSelect.value !== saved.service
      || voice.value.trim() !== (saved.doubaoVoice || '')
      || clearRequested || Boolean(key.value);
  }
  /** True once the person touched this block; an untouched block never takes part in a save. */
  function edited() {
    if (!saved) return voiceServiceSelect.value !== 'separate' || Boolean(key.value) || Boolean(voice.value.trim()) || clearRequested;
    return changed();
  }
  async function persist() {
    // Saving an unrelated setting must not depend on this service being readable.
    if (!edited()) return true;
    if (!saved) { await read(); }
    if (!saved) throw Error('读取语音服务设置失败，未保存');
    if (!changed()) return true;
    if (busy) throw Error('正在读取语音服务设置，请稍后重试');
    const change = {action: 'save', revision: saved.revision, service: voiceServiceSelect.value,
      doubaoVoice: voice.value.trim(),
      credentialAction: clearRequested ? 'clear' : key.value ? 'replace' : 'keep'};
    if (change.credentialAction === 'replace') change.credential = key.value;
    busy = true; refresh();
    try {
      const value = await request(change);
      if (value.revision !== saved.revision + 1) throw Error('未收到匹配的语音服务回执');
      render(value);
      status.textContent = '语音服务已保存';
      return true;
    } catch (error) {
      status.textContent = error.message || '保存语音服务失败';
      throw error;
    } finally { busy = false; refresh(); }
  }
  voiceServiceSelect.onchange = () => {
    apply(voiceServiceSelect.value);
    if (saved) status.textContent = '修改尚未保存';
  };
  key.oninput = () => { clearRequested = false; };
  if (clear) clear.onclick = () => {
    clearRequested = true;
    key.value = '';
    status.textContent = '移除豆包密钥将在保存后生效';
  };
  const sheet = document.getElementById('settingsSheet');
  if (sheet) new MutationObserver(() => {
    if (!sheet.classList.contains('hidden')) read();
  }).observe(sheet, {attributes: true, attributeFilter: ['class']});
  refresh();
  // The conversation page needs the same choice to decide whether the recorder needs the
  // separate speech key and whether release shows "识别中". Read once at startup too.
  read();
  persistChoice = persist;
  voiceEdited = edited;
}

/** True when the person changed this block; an untouched block takes no part in a save. */
export function voiceServiceEdited() {
  return voiceEdited();
}

/** Called by the settings page's single save action before the shared settings are written. */
export async function persistVoiceService() {
  return persistChoice();
}
