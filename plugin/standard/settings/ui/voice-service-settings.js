// One desktop choice of speech provider. The host owns the value; this view only submits it.
const voiceServiceSelect = document.getElementById('voiceServiceSelect');
if (voiceServiceSelect && document.documentElement.classList.contains('desktop-client')) {
  const status = document.getElementById('voiceServiceStatus');
  const key = document.getElementById('doubaoApiKey');
  const voice = document.getElementById('doubaoVoice');
  const save = document.getElementById('saveVoiceService');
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
    voiceServiceSelect.disabled = key.disabled = voice.disabled = save.disabled = busy;
    save.disabled = busy || !saved;
    if (clear) clear.disabled = busy || !saved?.doubaoCredentialSet;
  }
  function render(record) {
    saved = record;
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
  async function persist() {
    if (busy || !saved) return;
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
    } catch (error) { status.textContent = error.message || '保存语音服务失败'; }
    finally { busy = false; refresh(); }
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
  save.onclick = persist;
  const sheet = document.getElementById('settingsSheet');
  if (sheet) new MutationObserver(() => {
    if (!sheet.classList.contains('hidden')) read();
  }).observe(sheet, {attributes: true, attributeFilter: ['class']});
  refresh();
}
