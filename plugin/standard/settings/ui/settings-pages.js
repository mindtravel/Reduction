import { importArxiv, importPaperHelper, pendingPaperHelperImport, retryPaperHelperImport } from '../../plugins/paperhelper-import.js';
import { bindPhoneAudio, bindToolPlugins, readWorkspaceHarnesses, resetHarnessReads } from './tool-plugins.js';

const sheet=document.getElementById('settingsSheet');
const body=sheet.querySelector('.sheet-body');
const general=document.createElement('section');
general.append(...body.children);
const devices=general.querySelector('#settingsPc')?.closest('fieldset');
if (devices) devices.append(...general.querySelectorAll('[data-phone-audio],[data-audio-computer]'));
const connectAccounts=document.createElement('section');
connectAccounts.id='connectAccounts';
connectAccounts.className='connect-accounts';
connectAccounts.hidden=true;
connectAccounts.setAttribute('aria-labelledby','connectAccountsTitle');
connectAccounts.innerHTML=`<h2 id="connectAccountsTitle">连接账号</h2>
  <div class="connect-account-list" role="list" data-connect-list></div>`;
const plugins=document.createElement('section');
const authors=document.createElement('section');
plugins.innerHTML=`<fieldset class="catalog-switch" aria-label="插件分类">
  <label><input type="radio" name="pluginGroup" value="all" aria-controls="interactionPlugins toolPlugins agentPlugins" checked><span>全部</span></label>
  <label><input type="radio" name="pluginGroup" value="interaction" aria-controls="interactionPlugins"><span id="pluginsInteraction">交互</span></label>
  <label><input type="radio" name="pluginGroup" value="tools" aria-controls="toolPlugins"><span id="pluginsTools">工具</span></label>
  <label><input type="radio" name="pluginGroup" value="agent" aria-controls="agentPlugins"><span id="pluginsAgent">Agent</span></label>
</fieldset>
<section class="catalog-group" id="interactionPlugins" data-catalog-group="interaction" aria-labelledby="pluginsInteraction">
  <section class="catalog-card" data-windows-microphones hidden>
    <h3><label for="windowsMicrophone">麦克风</label></h3>
    <div class="catalog-actions">
      <select id="windowsMicrophone" aria-describedby="windowsMicrophoneStatus" disabled></select>
      <button type="button" class="catalog-action" data-refresh-microphones>刷新麦克风列表</button>
    </div>
    <p id="windowsMicrophoneStatus" role="status"></p>
  </section>
</section>
<section class="catalog-group" id="toolPlugins" data-catalog-group="tools" aria-labelledby="pluginsTools">
  <p data-phone-plugins hidden>桌面工具由配对电脑管理。</p>
  <section id="nativeTools" aria-label="常用工具">
    <h3 class="catalog-label">常用工具</h3>
    <section class="catalog-card">
      <details class="catalog-info"><summary class="catalog-heading">
        <span class="catalog-icon catalog-paper" aria-hidden="true"></span><h3>PaperHelper</h3>
      </summary><p class="catalog-description">将 PaperHelper 归档的原文、译本、对照 PDF 和阅读笔记导入卡片。</p>
      <div data-arxiv-import hidden>
        <label class="field">arXiv 编号或官方链接<input type="text" maxlength="160" placeholder="1706.03762" data-arxiv-id></label>
        <p class="catalog-description">下载原文并将论文文字交给已配置的模型翻译。</p>
        <button type="button" class="catalog-action" data-arxiv-read>下载并中英对照</button>
      </div></details>
      <div class="catalog-actions"><a class="catalog-tag" href="https://github.com/csdiyfree/PaperHelper" target="_blank" rel="noopener noreferrer">GitHub ↗</a><button type="button" class="catalog-action" data-import-paper>导入论文目录</button></div>
      <input type="file" webkitdirectory multiple hidden data-paper-files>
      <p role="status" data-import-status></p><a data-open-paper hidden>打开卡片</a>
    </section>
  </section>
  <section id="privacyTools" aria-label="导出隐私"><h3 class="catalog-label">导出隐私</h3></section>
</section>
<section class="catalog-group" id="agentPlugins" data-catalog-group="agent" aria-labelledby="pluginsAgent">
  <section class="catalog-card" id="summaryMemorySettings" data-platform="desktop">
    <h3>对话摘要</h3>
    <label class="switch-row"><span>切掉之前留摘要</span><input id="summaryBeforeCut" type="checkbox" /></label>
    <label class="field"><span>摘要文件夹</span><input id="summaryFolder" maxlength="40" placeholder="助手记忆" /></label>
  </section>
</section>
<p data-plugin-status role="status"></p>
<button type="button" class="secondary-btn" data-retry-plugins hidden>重新读取</button>
<button type="button" class="catalog-install" data-install-capability>安装扩展包</button>
<input type="file" accept=".json,application/json" hidden data-capability-file>`;
authors.innerHTML=`<h2><a href="https://github.com/mindtravel/Reduction" target="_blank" rel="noopener noreferrer">Reduction</a></h2>
<p>用语音让AI辅助一切</p>
<p><a href="https://ai.7-sunday.com/Reduction/" target="_blank" rel="noopener noreferrer">Reduction 官网 · 功能演示与下载 ↗</a></p>
<h2>开发团队</h2><h2>北京大学数据结构实验室</h2>
<h2>朋友的项目</h2>
<h3><a href="https://github.com/csdiyfree/PaperHelper" target="_blank" rel="noopener noreferrer">PaperHelper</a> by csdiyfree</h3>
<p>本地论文阅读器，中英双语对照，AI功能，苹果可用</p>
<h3><a href="https://github.com/TomRita999/MixHarness" target="_blank" rel="noopener noreferrer">MixHarness</a> by TomRita999</h3>
<p>让 Gemini 和 GPT 在同一个本地会话里分工，协作开发、验证和撰写报告的跨平台桌面工作台。</p>`;
plugins.querySelector('[data-windows-microphones]').before(general.querySelector('#skinPlugin'));
const research=general.querySelector('#researchSettings');
const desktop=document.documentElement.classList.contains('desktop-client');
if(desktop && research)plugins.querySelector('#nativeTools').append(research);
const catalogGroups=plugins.querySelectorAll('[data-catalog-group]');
plugins.querySelector('.catalog-switch').onchange=event=>{
  const selected = event.target.value;
  for(const group of catalogGroups)group.hidden=selected!=='all' && group.dataset.catalogGroup!==selected;
};
plugins.querySelector('[data-phone-plugins]').hidden=desktop;
const refreshPlugins=bindToolPlugins(plugins,research,desktop,connectAccounts);
if (!desktop) bindPhoneAudio(general,sheet);
if (desktop) {
  const syncHarness=()=>{
    if(sheet.classList.contains('hidden'))return;
    if(!plugins.hidden||desktop)refreshPlugins();
    else if(!general.hidden)readWorkspaceHarnesses();
  };
  window.addEventListener('reduction-task-harness-changed',()=>{
    resetHarnessReads(true);
    syncHarness();
  });
  window.addEventListener('focus',syncHarness);
}
const microphones=plugins.querySelector('[data-windows-microphones]');
const microphone=microphones.querySelector('select');
const microphoneStatus=microphones.querySelector('[role="status"]');
const refreshMicrophones=microphones.querySelector('button');

async function updateMicrophones(id) {
  if (!desktop || refreshMicrophones.disabled) return;
  refreshMicrophones.disabled = microphone.disabled = true;
  microphoneStatus.textContent = id ? '正在保存麦克风选择…' : '正在读取麦克风列表…';
  try {
    const response = await fetch('/capture/v2/microphones', {
      method:'POST', headers:{'X-Reduction':'1', 'Content-Type':'application/json'},
      body:JSON.stringify(id ? {id} : {}), cache:'no-store'
    });
    if (response.status === 404) { microphones.hidden = true; return; }
    if (!response.ok) throw Error();
    const {selected, devices} = await response.json();
    if (typeof selected !== 'string' || !selected || !Array.isArray(devices) ||
        devices.some(d => !d || typeof d.id !== 'string' || !d.id || typeof d.name !== 'string' || !d.name) ||
        !devices.some(d => d.id === 'system')) throw Error();
    const previous = Array.from(microphone.options).find(option => option.value === selected);
    const options = devices.map(device => {
      const option = new Option(device.id === 'system' ? '系统默认' : device.name, device.id);
      if (device.id !== 'system') option.translate = false;
      return option;
    });
    const offline = !devices.some(d => d.id === selected);
    if (offline) {
      const missing = previous || new Option('上次选择的麦克风', selected);
      missing.disabled = true;
      options.push(missing);
    }
    microphone.replaceChildren(...options);
    microphone.value = selected;
    microphone.disabled = false;
    microphoneStatus.textContent = offline ? '所选麦克风未连接。请重新连接或选择其他输入。'
      : id && selected !== id ? '选择未保存，已显示当前麦克风。'
      : id ? '下次录音将使用所选麦克风。' : '';
    microphones.hidden = false;
  } catch {
    microphone.selectedIndex = -1;
    microphoneStatus.textContent = id ? '未能确认麦克风选择，请刷新列表。' : '无法读取麦克风列表，请刷新重试。';
    microphones.hidden = false;
  } finally {
    refreshMicrophones.disabled = false;
  }
}
refreshMicrophones.onclick = () => updateMicrophones();
microphone.onchange = () => updateMicrophones(microphone.value);
general.querySelector('[data-audio-computer]')?.addEventListener('click',()=>{
  plugins.querySelector('input[name=pluginGroup][value=interaction]').click();
  select(1);
  microphones.scrollIntoView({block:'nearest'});
});

function refreshPluginPage() {
  refreshPlugins();
  updateMicrophones();
}
const cameraDebug = desktop && window.chrome?.webview ? document.createElement('section') : null;
if (cameraDebug) {
  cameraDebug.id = 'cameraDebugSettings';
  cameraDebug.innerHTML = `
    <h2>摄像头</h2>
    <div class="gaze-debug-fields">
      <label for="gazeDebugDevice">摄像头设备</label>
      <select id="gazeDebugDevice" data-gaze-device><option value="">系统默认摄像头</option></select>
      <div class="gaze-debug-actions">
        <button type="button" class="catalog-action" data-gaze-device-refresh disabled>刷新设备</button>
        <button type="button" class="catalog-action" data-gaze-preview-start disabled>预览摄像头</button>
        <button type="button" class="catalog-action" data-gaze-preview-stop disabled>关闭预览</button>
      </div>
    </div>
    <p role="status" data-gaze-preview-status>摄像头预览已关闭</p>
    <div class="gaze-debug-preview">
      <label><input type="checkbox"> 原尺寸预览</label>
      <div class="gaze-preview-scroll">
        <video class="gaze-debug-video" data-gaze-video aria-label="本地摄像头画面" autoplay muted playsinline hidden></video>
      </div>
    </div>
    <h2>眼动调试</h2>
    <div class="gaze-debug-fields">
      <label for="gazeDebugProvider">眼动插件</label>
      <select id="gazeDebugProvider" data-gaze-provider disabled>
        <option value="">停用眼动插件</option>
      </select>
      <div class="gaze-debug-actions">
        <button type="button" class="catalog-action" data-gaze-start disabled>开始校准</button>
        <button type="button" class="catalog-action" data-gaze-test disabled>全屏眼动测试</button>
        <button type="button" class="catalog-action" data-gaze-stop disabled>停止眼动</button>
      </div>
      <label class="switch-row">
        <span>桌面常驻显示结果</span>
        <input type="checkbox" data-gaze-show-result disabled />
      </label>
    </div>
    <p role="status" data-gaze-debug-status>眼动调试已停止</p>`;
}
const pages = cameraDebug ? [general, plugins, cameraDebug, authors] : [general, plugins, authors];
const labels = cameraDebug ? ['常规', '插件', '摄像头调试', '作者'] : ['常规', '插件', '作者'];
const tabs=document.createElement('nav');
tabs.className='settings-page-tabs';tabs.setAttribute('role','tablist');tabs.setAttribute('aria-label','设置页面');
body.before(tabs);tabs.before(connectAccounts);body.append(...pages);
const buttons=pages.map((page,i)=>{
  const tab=document.createElement('button');
  tab.type='button';tab.id='settings-page-tab-'+i;tab.textContent=labels[i];
  if (!page.id) page.id='settings-page-'+i;
  page.className='settings-page';page.setAttribute('role','tabpanel');
  page.setAttribute('aria-labelledby',tab.id);tab.setAttribute('role','tab');tab.setAttribute('aria-controls',page.id);
  tab.onclick=()=>select(i);tabs.append(tab);return tab;
});
function select(index){
  pages.forEach((page,i)=>{
    page.hidden=i!==index;buttons[i].tabIndex=i===index?0:-1;
    buttons[i].setAttribute('aria-selected',String(i===index));
  });
  body.scrollTop=0;
  if(index===1)refreshPluginPage();
  else if(index===0 && desktop && !sheet.classList.contains('hidden'))readWorkspaceHarnesses();
}
new MutationObserver(()=>{
  if(sheet.classList.contains('hidden')){resetHarnessReads();return;}
  if(!plugins.hidden)refreshPluginPage();
  else if(desktop && !general.hidden){refreshPlugins();readWorkspaceHarnesses();}
}).observe(sheet,{attributes:true,attributeFilter:['class']});
tabs.onkeydown=event=>{
  const i=buttons.indexOf(event.target);
  if(i<0)return;
  const count = buttons.length;
  const dest = {ArrowRight:(i+1)%count,ArrowLeft:(i+count-1)%count,Home:0,End:count-1}[event.key];
  if(dest===undefined)return;
  event.preventDefault();select(dest);buttons[dest].focus();
};
select(0);
const input=plugins.querySelector('[data-paper-files]');
const button=plugins.querySelector('[data-import-paper]');
const status=plugins.querySelector('[data-import-status]');
const link=plugins.querySelector('[data-open-paper]');
const download=plugins.querySelector('[data-arxiv-read]');
const identifier=plugins.querySelector('[data-arxiv-id]');
plugins.querySelector('[data-arxiv-import]').hidden=!desktop;
function refreshImportButton() {
  button.textContent = pendingPaperHelperImport() ? '重试上次导入' : '导入论文目录';
  download.disabled=!!pendingPaperHelperImport();
}
async function runImport(work, message, autoOpen=false) {
  if(button.disabled)return;
  link.hidden=true;button.disabled=download.disabled=identifier.disabled=true;status.textContent=message;
  try{
    const { id, name, reused, comparison } = await work();
    let pendingComparison=comparison;
    status.textContent=(reused?'已有论文卡 ':'已导入 ')+name;link.href='#card='+encodeURIComponent(id);link.hidden=false;
    link.onclick=async event=>{
      event.preventDefault();
      const [{openDocument},{closeSheets}]=await Promise.all([import('../cards/cards.js'),import('../../ui/ui.js')]);
      closeSheets();openDocument({ kind: 'card', name: id }, pendingComparison ? { pdfComparison:pendingComparison } : undefined);
      pendingComparison=null;
    };
    if(autoOpen && !sheet.classList.contains('hidden') && !plugins.hidden && download.getClientRects().length)link.click();
  }catch(error){status.textContent=error.message;}
  finally{button.disabled=identifier.disabled=false;refreshImportButton();}
}
refreshImportButton();
download.onclick=()=>runImport(()=>importArxiv(identifier.value),'正在下载 arXiv 原文…',true);
identifier.onkeydown=event=>{
  if(event.key==='Enter' && !event.isComposing){event.preventDefault();download.click();}
};
button.onclick=()=>pendingPaperHelperImport() ? runImport(retryPaperHelperImport, '正在核对上次导入…') : input.click();
input.onchange=()=>{
  const files=[...input.files];input.value='';if(!files.length)return;
  return runImport(() => importPaperHelper(files), '正在读取论文目录…');
};
