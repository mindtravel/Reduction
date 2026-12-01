import {repositoryRoot} from '../../support/repository.cjs';
import { DatabaseSync } from 'node:sqlite';
import { fixtureCards, phoneCards } from '../../support/card-write-fixture.cjs';
// Run from WSL with ANDROID_SDK_ROOT and JAVA_HOME pointing to the build toolchain.
// Owns a temporary API 35 AVD, paired SSH endpoint and desktop profile.
import assert from 'node:assert/strict';
import fs from 'node:fs/promises';
import {spawn, execFileSync} from 'node:child_process';
import {createHash, randomUUID} from 'node:crypto';
import net from 'node:net';
import http from 'node:http';
import os from 'node:os';
import path from 'node:path';
import {fileURLToPath} from 'node:url';
import {setTimeout as delay} from 'node:timers/promises';

const root = repositoryRoot(import.meta.url);
const dotOnly=process.argv.includes('--dot-only');
const cardDeleteSync=process.argv.includes('--card-delete-sync');
const largeLibrary=process.argv.includes('--large-library');
const astraDelegation=process.argv.includes('--astra-delegation');
const ordinaryAstra=process.argv.includes('--astra-ordinary-ssh');
if(ordinaryAstra)assert(astraDelegation,'--astra-ordinary-ssh requires --astra-delegation');
const liveDot=process.argv.includes('--live-dot');
const windowsDesktop=process.argv.includes('--windows-desktop');
if(astraDelegation)assert(!liveDot && !dotOnly && !windowsDesktop,'--astra-delegation uses only synthetic upstreams and its isolated desktop');
if (windowsDesktop) assert(largeLibrary || (liveDot && dotOnly), '--windows-desktop needs the live Dot or large library check');
if (liveDot) assert(dotOnly, '--live-dot needs an isolated --dot-only session');
const controlOnly=dotOnly || astraDelegation || process.argv.includes('--control-only');
const checkControl = controlOnly || process.argv.includes('--check-control');
const upgradeOnly = process.argv.includes('--upgrade-only');
if (upgradeOnly) assert(process.env.REDUCTION_UPGRADE_FROM_APK, 'Set REDUCTION_UPGRADE_FROM_APK for --upgrade-only');
const checkRelay = checkControl || process.argv.includes('--check-relay');
const sdk = process.env.ANDROID_SDK_ROOT;
assert(sdk && process.env.JAVA_HOME, 'Set ANDROID_SDK_ROOT and JAVA_HOME');
const cache = await fs.realpath(path.join(os.homedir(), '.cache'));
const lab = await fs.mkdtemp(path.join(cache, 'reduction-sync-test-'));
const env = {...process.env, ANDROID_AVD_HOME:path.join(lab,'avds'), REDUCTION_CONFIG_DIR:path.join(lab,'config'),
  REDUCTION_DATA_DIR:path.join(lab,'data'), REDUCTION_ROOT:root};
const astraFixture=astraDelegation ? await (await import('./astra-delegation.mjs')).createAstraFixture(lab,env) : null;
const owned = new Set();
function run(file, args, input) {
  return execFileSync(file, args, {env, input, encoding:'utf8', stdio:['pipe','pipe','pipe'], timeout:120000}).trim();
}
async function start(file, args, label) {
  const log = await fs.open(path.join(lab,label+'.log'),'a');
  try {
    const child = spawn(file,args,{env,stdio:['ignore',log.fd,log.fd]});
    owned.add(child);
    child.once('exit',()=>owned.delete(child));
    return child;
  } finally { await log.close(); }
}
async function stop(child) {
  if (!child || child.exitCode !== null || child.signalCode !== null) return;
  const done = new Promise(resolve=>child.once('exit',resolve));
  child.kill();
  for(let i=0;i<20 && child.exitCode===null && child.signalCode===null;i++) await delay(200);
  if(child.exitCode===null && child.signalCode===null) child.kill('SIGKILL');
  await done;
}
async function port() {
  const server = net.createServer();
  await new Promise(resolve=>server.listen(0,'127.0.0.1',resolve));
  const value = server.address().port;
  await new Promise(resolve=>server.close(resolve));
  return value;
}
async function until(label, fn, seconds=90) {
  let reason = '';
  for(const end=Date.now()+seconds*1000;Date.now()<end;){
    try { const v=await fn(); if(v) return v; } catch(e) { reason=e.message.split('\n')[0]; }
    await delay(850);
  }
  throw Error(label+' timed out '+reason);
}
async function waitForPdfTransfer(label, finished, progress) {
  const start = Date.now();
  let last = -1, advanced = start, reason = '';
  // A progressing 7 MiB SSH transfer gets up to ten minutes; a stopped transfer gets 140 seconds.
  while (Date.now()-start < 600_000 && Date.now()-advanced < 140_000) {
    try {
      if (await finished()) return;
      const offset = await progress();
      if (offset > last) { last = offset; advanced = Date.now(); }
    } catch (error) { reason = error.message.split('\n')[0]; }
    await delay(850);
  }
  throw Error(label+' timed out; last progress '+last+', idle ms '+(Date.now()-advanced)+' '+reason);
}
const hash = bytes=>createHash('sha256').update(bytes).digest('hex');
const hubPort = await port(), sshPort = await port();
const host = 'http://127.0.0.1:'+hubPort;
let sshRelay, windowsFixture;
const dotRequests = [];
const answerAttempts = [];
let finishDotReply;
const dotFixture = checkControl && !liveDot && !astraDelegation ? http.createServer(async (req, res) => {
  try {
    assert.equal(req.url, '/v1/responses');
    assert.equal(req.method, 'POST');
    const parts = [];
    for await (const part of req) parts.push(part);
    const body = JSON.parse(Buffer.concat(parts).toString('utf8'));
    assert(['gpt-6.2-astra-dot', 'gpt-6.2-sol-dot'].includes(body.model));
    const latest = body.input.findLast(item => item.role === 'user')?.content.find(part => 'text' in part)?.text;
    if (latest === '手机扩展验收') {
      const tool = 'ext_phone_parity';
      assert(body.tools?.some(spec => spec.name === tool));
      const result = body.input.findLast(item => item.type === 'function_call_output' && item.call_id === 'ext-call');
      if (result) assert.equal(result.output,'[验收]');
      const item = result ? {type:'message',content:[{type:'output_text',text:'扩展已返回。是否记录验收？'}]} :
        {type:'function_call',call_id:'ext-call',name:tool,arguments:JSON.stringify({text:'验收',summary:'检查已授权的扩展'})};
      res.writeHead(200, {'Content-Type':'text/event-stream'});
      res.end('data: '+JSON.stringify({type:'response.completed',response:{output:[item]}})+'\n\n');
      return;
    }
    let question;
    if (latest?.startsWith('{')) question = JSON.parse(latest).question;
    if (question === '核对隔离验收样本' || question?.includes('用户答复：采用样本乙')) {
      const isAnswer = question.includes('用户答复：');
      if (isAnswer) answerAttempts.push(body.model);
      res.writeHead(200, {'Content-Type':'text/event-stream'});
      if (isAnswer && answerAttempts.length === 1) {
        res.flushHeaders();
        return; // The test restarts this desktop while the upstream request is outstanding.
      }
      const text = isAnswer ? '已记录样本乙。' : '使用哪份验收样本？';
      res.end('data: ' + JSON.stringify({type:'response.completed',response:{output:[
        {type:'message',content:[{type:'output_text',text}]}
      ]}}) + '\n\n');
      return;
    }
    assert(body.input.some(item => item.role === 'user' && item.content.some(part => part.text === 'fixture connectivity check')));
    dotRequests.push(body.model);
    const response = {type:'response.completed', response:{output:[
      {type:'message', content:[{type:'output_text', text:'relayed ' + body.model}]}
    ]}};
    res.writeHead(200, {'Content-Type':'text/event-stream'});
    res.write('data: '+JSON.stringify({type:'response.output_text.delta',delta:'relayed '})+'\n\n');
    if (dotOnly) await new Promise(resolve => {
      const timeout = setTimeout(resolve, 20_000);
      finishDotReply = () => { clearTimeout(timeout); resolve(); };
    });
    else await delay(800);
    res.end('data: ' + JSON.stringify(response) + '\n\n');
  } catch (error) {
    res.writeHead(400).end(String(error));
  }
}) : null;
if (dotFixture) {
  await new Promise(resolve => dotFixture.listen(0, '127.0.0.1', resolve));
  env.REDUCTION_DOT_RESPONSES_URL = 'http://127.0.0.1:' + dotFixture.address().port + '/v1/responses';
}
async function openSshRelay() {
  let online = true;
  const sockets = new Set();
  const server = net.createServer(phone => {
    if (!online) {
      phone.destroy();
      return;
    }
    const desktop = net.createConnection(sshPort, '127.0.0.1');
    function close() {
      for (const socket of [phone, desktop]) {
        sockets.delete(socket);
        socket.destroy();
      }
    }
    for (const socket of [phone, desktop]) {
      sockets.add(socket);
      socket.on('error', close);
      socket.once('close', close);
    }
    phone.pipe(desktop).pipe(phone);
  });
  await new Promise((resolve, reject) => {
    server.once('error', reject);
    server.listen(0, '127.0.0.1', resolve);
  });
  function disconnect() {
    online = false;
    for (const socket of sockets) socket.destroy();
  }
  return {
    port: server.address().port,
    disconnect,
    resume() { online = true; },
    async close() {
      disconnect();
      await new Promise(resolve => server.close(resolve));
    }
  };
}
async function desktop(method,args) {
  const res = await fetch(host+'/bridge/'+method,{method:'POST',headers:{'X-Reduction':'1','Content-Type':'application/json'},body:JSON.stringify(args)});
  assert.equal(res.status,200);
  return (await res.json()).result;
}
async function startDesktop(library=path.join(lab,'lib')) {
  if (windowsDesktop) {
    const {windowsDotDesktop}=await import('../../support/pairing/windows-dot-desktop.mjs');
    windowsFixture=await windowsDotDesktop({lab,root,hubPort,libraryOnly:largeLibrary});
    if(!largeLibrary) {
      await until('isolated Windows desktop listening',async()=> (await fetch(host,{signal:AbortSignal.timeout(3000)})).ok);
      return;
    }
    const ready=async()=>(await fetch(host+'/personal/health',{headers:{'X-Reduction':'1'},signal:AbortSignal.timeout(3000)})).ok;
    try {
      await until('isolated Windows desktop listening',ready,45);
    } catch(error) {
      if(!windowsFixture.running()) await windowsFixture.restart();
      await until('isolated Windows personal library became ready',ready,90);
    }
    return;
  }
  const jvm = await start(path.join(env.JAVA_HOME,'bin/java'),[...(largeLibrary?['-Xmx256m']:[]),'-Duser.home='+lab,'-cp',path.join(library,'*'),
    'com.mindtravel.reduction.desktop.MainKt',String(hubPort)],'desktop');
  await until('desktop listening',async()=> (await fetch(host)).ok);
  return jvm;
}
// A one-page PDF with padding before xref. All offsets are ASCII byte offsets.
function pdf(label) {
  let body='%PDF-1.4\n%'+label+'\n';
  const offsets=[0];
  for(const obj of ['<< /Type /Catalog /Pages 2 0 R >>','<< /Type /Pages /Kids [3 0 R] /Count 1 >>',
    '<< /Type /Page /Parent 2 0 R /MediaBox [0 0 300 300] /Resources << >> >>']){
    offsets.push(body.length); body+=offsets.length-1+' 0 obj\n'+obj+'\nendobj\n';
  }
  body+=('%'+'x'.repeat(126)+'\n').repeat(57344);
  const xref=body.length;
  body+='xref\n0 4\n0000000000 65535 f \n'+offsets.slice(1).map(n=>String(n).padStart(10,'0')+' 00000 n \n').join('');
  return body+'trailer\n<< /Size 4 /Root 1 0 R >>\nstartxref\n'+xref+'\n%%EOF\n';
}
const packageName='com.mindtravel.deepseekassistant.debug', avdName='reduction_sync_'+path.basename(lab).split('-').at(-1).toLowerCase();
const adbPath=path.join(sdk,'platform-tools/adb');
let serial, debuggerPort, grpcPort;
const petUi=process.argv.includes('--pet-ui');
const petAudio=petUi || process.argv.includes('--pet-audio');
const petDock = petUi || process.argv.includes('--pet-dock');
const settingsUi=process.argv.includes('--settings-ui');
const skinSyncOnly = process.argv.includes('--skin-sync');
const adb=(...args)=>run(adbPath,['-s',serial,...args]);
async function connectDebugger(url) {
  const socket = new WebSocket(url);
  await new Promise((resolve,reject)=>{
    socket.onopen=resolve;
    socket.onerror=()=>reject(Error('WebView connection failed'));
  });
  let seq=0;
  const pending=new Map();
  socket.onmessage=event=>{
    const msg=JSON.parse(event.data);
    const call=pending.get(msg.id);
    if(!call)return;
    clearTimeout(call.timer);
    pending.delete(msg.id);
    const err=msg.error || msg.result.exceptionDetails;
    if(err)call.reject(Error(call.operation + ': ' + (err.exception?.description || err.text || err.message)));
    else call.resolve(msg.result.result.value);
  };
  socket.onclose=()=>{
    for(const call of pending.values()){clearTimeout(call.timer);call.reject(Error('WebView closed'));}
    pending.clear();
  };
  return expression=>new Promise((resolve,reject)=>{
    if(socket.readyState!==WebSocket.OPEN){reject(Error('WebView closed'));return;}
    const id=++seq;
    const timer=setTimeout(()=>{pending.delete(id);reject(Error('WebView evaluation timed out'));},25000);
    const operation = expression.match(/\bAndroid\.([\w$]+)/)?.[1] ?? 'WebView evaluation';
    pending.set(id,{resolve,reject,timer,operation});
    socket.send(JSON.stringify({id,method:'Runtime.evaluate',params:{expression,returnByValue:true,awaitPromise:true}}));
  });
}
async function openPhone() {
  adb('shell','am','start','-n',packageName+'/com.mindtravel.reduction.ui.activity.MainActivity');
  let pid='';
  return until('main Android WebView',async()=>{
    const activePid=adb('shell','pidof',packageName);
    if(!activePid)return false;
    if(activePid!==pid){
      if(debuggerPort) { try {adb('forward','--remove','tcp:'+debuggerPort);} catch {} }
      debuggerPort=adb('forward','tcp:0','localabstract:webview_devtools_remote_'+activePid);
      pid=activePid;
    }
    const tabs=await (await fetch('http://127.0.0.1:'+debuggerPort+'/json/list')).json();
    const tab=tabs.find(t=>t.url.includes('appassets.androidplatform.net/assets/index.html'));
    if(!tab)return false;
    const local=new URL(tab.webSocketDebuggerUrl);
    local.host='127.0.0.1:'+debuggerPort;
    const evaluate=await connectDebugger(local.href);
    if(await evaluate('typeof Android === "object" && document.readyState === "complete"')){
      await delay(1500);
      if(await evaluate('typeof Android.pcPublicKey === "function"'))return evaluate;
    }
    return false;
  });
}
const quoted=JSON.stringify;
const card=id=>'<html><body><p><a data-attachment="media:'+id+'">PDF</a></p></body></html>';
async function preparePhone() {
  await fs.mkdir(env.ANDROID_AVD_HOME);
  env.TMPDIR = path.join(lab,'tmp');
  await fs.mkdir(env.TMPDIR,{mode:0o700});
  run(path.join(sdk,'cmdline-tools/latest/bin/avdmanager'),['create','avd','-n',avdName,'-k','system-images;android-35;google_apis;x86_64','-d','pixel_5'],'no\n');
  const active=run(adbPath,['devices']);
  const emulatorPort=Array.from({length:16},(_,i)=>5572+i*2).find(n=>!active.includes('emulator-'+n));
  assert(emulatorPort);
  serial='emulator-'+emulatorPort;
  if(petAudio)grpcPort=await port();
  const deviceOptions=petAudio?['-read-only','-grpc',String(grpcPort),'-grpc-use-token']:['-no-audio'];
  await start(path.join(sdk,'emulator/emulator'),['-avd',avdName,'-port',String(emulatorPort),'-no-snapshot','-no-window','-cores','2','-memory','2048',...deviceOptions,'-feature','-Vulkan','-gpu','software'],'emulator');
  await until('disposable Android boot',()=>adb('shell','getprop','sys.boot_completed')==='1',240);
  assert.equal(adb('emu','avd','name').split('\n')[0].trim(),avdName);
  await until('disable emulator external radios',()=>{
    adb('shell','cmd','connectivity','airplane-mode','enable');
    adb('shell','svc','wifi','disable');
    return adb('shell','settings','get','global','airplane_mode_on')==='1';
  },90);

}

async function checkSettingsUi() {
  let phone = await openPhone();
  async function openSettings() {
    await phone('document.getElementById("settingsBtn").click()');
    await until('settings open', () => phone('!!document.getElementById("settingsSheet").getClientRects().length'));
  }
  async function language(code) {
    await phone(`(() => {
      const select = document.getElementById('languageSelect');
      select.value = ${JSON.stringify(code)};
      select.dispatchEvent(new Event('change', { bubbles: true }));
    })()`);
  }
  const roleLabels = () => phone('Array.from(document.querySelectorAll("[data-model-role] > summary strong"), label => label.textContent.trim())');
  await openSettings();
  const original = await phone('document.getElementById("autoSpeakInput").checked');
  await phone(`(() => {
    const box = document.getElementById('autoSpeakInput');
    for (let p = box.parentElement; p; p = p.parentElement) if (p.tagName === 'DETAILS') p.open = true;
    box.labels[0].click();
    document.getElementById('assistantName').value = '中文 fixture';
  })()`);
  assert.equal(await phone('document.getElementById("autoSpeakInput").checked'), !original);
  await language('en');
  await until('English settings', () => phone('document.getElementById("settingsTitle").textContent.trim() === "Settings"'));
  assert.deepEqual(await roleLabels(), ['Assistant · Reporting and chat', 'Chief · Workspace management', 'Staff · Execution']);
  assert.equal(await phone('document.getElementById("assistantName").value'), '中文 fixture');
  assert.equal(await phone('document.getElementById("petLongPress").value'), 'show-tools');
  assert.deepEqual(await phone('Array.from(document.getElementById("petLongPress").options, option => option.value)'),
    (await phone('JSON.parse(Android.getPetLongPressSettings())')).options.map(option=>option.id));
  await phone(`(() => {
    const choice = document.getElementById('petLongPress');
    choice.value = 'open-card';
    choice.dispatchEvent(new Event('change', { bubbles:true }));
  })()`);
  assert.equal(await phone('JSON.parse(Android.getPetLongPressSettings()).selected'), 'open-card');
  assert.equal(await phone('Android.setPetLongPress("unknown")'), false);
  const beforeAudition = await phone('JSON.parse(Android.loadSettings())');
  assert(await phone('!!document.querySelector("#voiceSelect option[value=android-system]")'));
  await phone(`(() => {
    const voice = document.getElementById('voiceSelect');
    const saved = voice.value;
    voice.value = 'android-system';
    document.getElementById('testTts').click();
    voice.value = saved;
  })()`);
  assert.deepEqual(await phone('JSON.parse(Android.loadSettings())'), beforeAudition);
  assert.equal(await phone('document.getElementById("assistantName").value'), '中文 fixture');
  console.log('PASS Android voice audition preserved the saved settings and unsaved name');
  await phone('document.getElementById("saveSettings").click()');
  await until('Android saved the name and voice preference', () => phone(`(() => {
    const saved = JSON.parse(Android.loadSettings());
    return saved.autoSpeak === ${!original} && saved.assistantName === '中文 fixture';
  })()`));
  adb('shell', 'am', 'force-stop', packageName);
  phone = await openPhone();
  assert.equal(await phone('JSON.parse(Android.loadSettings()).assistantName'), '中文 fixture', 'Saved name after Android restart');
  await openSettings();
  assert.equal(await phone('document.documentElement.lang'), 'en');
  assert.equal(await phone('document.getElementById("petLongPress").value'), 'open-card');
  console.log('PASS Android pet gesture preference changed immediately, rejected an invalid action and survived restart');
  assert.equal(await phone('document.getElementById("assistantName").value'), '中文 fixture');
  assert.equal(await phone('document.getElementById("autoSpeakInput").checked'), !original);
  await language('zh');
  await until('Chinese settings', () => phone('document.getElementById("settingsTitle").textContent.trim() === "设置"'));
  assert.deepEqual(await roleLabels(), ['助手 · 汇报和对话', '主管 · 总管工作区', '员工 · 执行']);
  assert.equal(await phone('JSON.parse(Android.loadAppearance()).language.value'), 'zh');
  console.log('PASS Android settings switched Chinese and English, preserved the typed name and saved the voice toggle across activity restart');

  async function openSkinPlugin() {
    await until('Android plugin tab mounted', () => phone('Boolean(document.getElementById("settings-page-tab-1"))'));
    assert.equal(await phone('document.querySelectorAll("#skinSelect").length'), 1);
    assert.equal(await phone('Boolean(document.querySelector("#settings-page-0 #skinSelect"))'), false);
    await phone('document.getElementById("settings-page-tab-1").click()');
    await phone('document.querySelector("#settings-page-1 input[value=tools]").click()');
    await until('PaperHelper visible under Tools', () => phone('Boolean(document.querySelector("[data-import-paper]")?.getClientRects().length)'));
    await phone('document.querySelector("#settings-page-1 input[value=interaction]").click()');
    await until('Skin picker visible under Interaction', () => phone('Boolean(document.getElementById("skinSelect")?.getClientRects().length)'));
  }
  const chooseSkin = value => phone(`(() => {
    const select = document.getElementById('skinSelect');
    select.value = ${JSON.stringify(value)};
    select.dispatchEvent(new Event('change', { bubbles: true }));
  })()`);
  const rawSkin = () => phone('JSON.parse(Android.loadAppearance()).skin?.value');
  const appearanceView = () => phone(`({
    applied: document.documentElement.dataset.skin,
    selected: document.getElementById('skinSelect').value,
    missing: !document.getElementById('skinStatus').hidden
  })`);
  await openSkinPlugin();
  await phone('document.querySelector("#settings-page-1 input[value=tools]").click()');
  await until('Android public export profiles loaded', () => phone('Boolean(document.querySelector(\'[data-tool-plugin="block-private"] [role="switch"]\'))'));
  const privateSource = '<p>公开</p><card-private>只给作者</card-private>';
  assert.equal(await phone('Android.projectPublicCard('+JSON.stringify(privateSource)+')'), '<p>公开</p>');
  await phone('document.querySelector(\'[data-tool-plugin="block-private"] [role="switch"]\').click()');
  await until('Android export policy saved', () => phone('Android.publicCardPrivacy("") === "block-private"'));
  assert(await phone('(() => {try { Android.projectPublicCard('+JSON.stringify(privateSource)+'); return false; } catch { return true; }})()'));
  await phone('document.querySelector("#settings-page-1 input[value=interaction]").click()');
  await chooseSkin('minimal');
  await until('installed White Theme applied by Android settings', async () =>
    await rawSkin() === 'minimal' && (await appearanceView()).applied === 'minimal');
  const choices = await phone('Array.from(document.getElementById("skinSelect").options,option=>option.value)');
  for (const unsupported of ['sea-salt', 'aurora', 'future-skin']) {
    assert(!choices.includes(unsupported));
    await chooseSkin(unsupported);
    assert.equal(await rawSkin(), 'minimal', 'Android settings must not store an uninstalled theme');
    assert.equal((await appearanceView()).applied, 'minimal');
  }

  for (const retired of ['sea-salt', 'aurora']) {
    // A bridge fixture supplies a historical preference, as an older paired device can.
    assert.equal(await phone('Android.setAppearance("skin",'+JSON.stringify(retired)+')'), true);
    await until('retired preference displays Letter Paper without adding a choice', async () => {
      const view = await appearanceView();
      return view.applied === 'letter-paper' && view.selected === 'letter-paper' && !view.missing;
    });
    assert.equal(await rawSkin(), retired, 'theme fallback must preserve the historical raw value');
  }

  assert.equal(await phone('Android.setAppearance("skin", "future-skin")'), true);
  await until('unavailable paired skin keeps the selection and displays Letter Paper', async () => {
    const view = await appearanceView();
    return view.applied === 'letter-paper' && view.selected === 'future-skin' && view.missing;
  });
  adb('shell', 'am', 'force-stop', packageName);
  phone = await openPhone();
  await openSettings();
  await openSkinPlugin();
  assert.equal(await phone('Android.publicCardPrivacy("")'), 'block-private');
  assert.equal(await rawSkin(), 'future-skin');
  assert.deepEqual(await appearanceView(), {applied:'letter-paper', selected:'future-skin', missing:true});
  assert.equal(await phone('document.querySelector("#skinSelect option[value=future-skin]").disabled'), true);
  console.log('PASS Android Plugins owns the theme picker; retired history and an unavailable theme remain intact');
}
async function checkPairedAppearance(phone) {
  assert.equal(await desktop('setAppearance',['skin','classic']),true);
  await until('bundled Black Theme synced from desktop to Android',()=>phone(`(
    JSON.parse(Android.loadAppearance()).skin?.value === 'classic' &&
    document.documentElement.dataset.skin === 'classic'
  )`),90);
  assert.equal(await phone('Android.setAppearance("skin", "future-skin")'),true);
  await until('unavailable skin ID synced from Android to desktop',async()=>
    JSON.parse(await desktop('loadAppearance',[])).skin?.value === 'future-skin',90);
  await until('Android retained the unavailable skin with the Letter Paper fallback',()=>phone(`(
    JSON.parse(Android.loadAppearance()).skin?.value === 'future-skin' &&
    document.documentElement.dataset.skin === 'letter-paper'
  )`));
  console.log('PASS paired Android and desktop exchanged a bundled theme and preserved an unavailable selection');
  const before = JSON.parse(await phone('Android.loadSettings()')).roleModels.chief.dsh;
  const original = JSON.parse(await desktop('loadSettings', []));
  const config = structuredClone(original);
  config.roleModels.chief.plugin = 'dsh';
  config.roleModels.chief.dsh = {baseUrl:'https://desk-fixture.invalid/v1',model:'portable-fixture',key:'desktop-only-fixture'};
  assert(await desktop('saveSettings', [JSON.stringify({original,settings:config})]));
  const remote = await until('portable role choice and model name reached Android', async () => {
    const role = JSON.parse(await phone('Android.loadSettings()')).roleModels.chief;
    return role.plugin === 'dsh' && role.dsh.model === 'portable-fixture' && role.dsh;
  },90);
  assert.equal(remote.baseUrl,before.baseUrl);
  assert.equal(remote.key,before.key);
  assert.equal(await phone('Android.publicCardPrivacy("block-private")'),'block-private');
  await until('Android privacy choice reached the desktop', async () => {
    const response = await fetch(host+'/chief/tool-plugins',{method:'POST',headers:{'X-Reduction':'1'},body:'{}'});
    const value = await response.json();
    return value.plugins?.some(p => p.id === 'block-private' && p.enabled);
  },90);
  const local = JSON.parse(await desktop('loadSettings', []));
  assert.equal(local.roleModels.chief.dsh.key,'desktop-only-fixture');
  console.log('PASS role choice, model name and privacy profile synchronized; each device kept its own endpoint and credential');
}

async function checkSync() {
  let jvm=await startDesktop();
  let phone=await openPhone();
  console.log('Android task page and native bridge ready.');
  const key=await phone('Android.pcPublicKey()');
  assert.match(key,/^ssh-(rsa|ed25519) [A-Za-z0-9+/=]+(?: [^\r\n]+)?$/);
  await fs.writeFile(path.join(lab,'android.pub'),key+'\n',{mode:0o600});
  const hostKey=path.join(lab,'host');
  run('ssh-keygen',['-qt','ecdsa','-b','256','-N','','-f',hostKey]);
  const blob=(await fs.readFile(hostKey+'.pub','utf8')).split(' ')[1];
  const pin='SHA256:'+createHash('sha256').update(Buffer.from(blob,'base64')).digest('base64').replace(/=+$/,'');
  const user=largeLibrary || (astraDelegation && !ordinaryAstra) ? 'reduction-sync' : os.userInfo().username;
  if(largeLibrary) {
    const relay=fileURLToPath(new URL('../../support/pairing/large-library-relay.py',import.meta.url));
    await fs.copyFile(relay,path.join(lab,'forward.py'));
    await start('python3',['-B',relay,'--serve',lab,String(hubPort)],'private-relay');
    await until('isolated production ciphertext relay listening',()=>fs.stat(path.join(lab,'relay.port')));
  } else {
    await fs.copyFile((astraDelegation && process.env.REDUCTION_TEST_SYNC_FORWARDER) ||
      new URL('../../support/pairing/sync-fixture-forward.py',import.meta.url),path.join(lab,'forward.py'));
  }
  const modelRelay=fileURLToPath(new URL('../../support/pairing/model-relay-ssh-fixture.py',import.meta.url));
  const command=ordinaryAstra?'"'+modelRelay+'" --command':'"'+lab+'/forward.py"';
  if (dotOnly) await fs.writeFile(path.join(lab,'dot-only'),'');
  await fs.writeFile(path.join(lab,'sshd.conf'),['Port '+sshPort,'ListenAddress 127.0.0.1','HostKey "'+hostKey+'"',
    'AuthorizedKeysFile "'+lab+'/android.pub"','PidFile "'+lab+'/sshd.pid"','PasswordAuthentication no','KbdInteractiveAuthentication no',
    'UsePAM no','PermitTTY no','DisableForwarding yes','AllowUsers '+user,
    'ForceCommand /usr/bin/python3 '+command+' "'+lab+'" '+hubPort,''].join('\n'));
  if(largeLibrary) {
    await start(process.env.REDUCTION_TEST_PARAMIKO_PYTHON || 'python3',
      [modelRelay,lab,String(sshPort),String(hubPort),user],'sshd');
  } else if(astraDelegation && !ordinaryAstra){
    await start(process.env.REDUCTION_TEST_PARAMIKO_PYTHON || 'python3',
      [modelRelay,lab,String(sshPort),String(hubPort),user],'sshd');
  }else await start('/usr/sbin/sshd',['-D','-e','-f',path.join(lab,'sshd.conf')],'sshd');
  sshRelay = await openSshRelay();
  async function pairPhone(phonePort=sshPort) {
    await until('Android connection UI mounted',()=>phone('typeof window.Native?.onPcError==="function"'));
    await until('test SSH listener',()=>new Promise(resolve=>{
      const socket = net.connect(sshPort,'127.0.0.1');
      socket.once('connect',()=>{socket.destroy();resolve(true);});
      socket.once('error',()=>resolve(false));
    }));
    adb('reverse','tcp:'+phonePort,'tcp:'+sshRelay.port);
    const fields={pcHostInput:'127.0.0.1',pcPortInput:phonePort,pcUserInput:user,pcHostFingerprint:pin};
    await phone('(()=>{for(const [k,v] of Object.entries('+quoted(fields)+')) document.getElementById(k).value=v;document.getElementById("pcPair").click()})()');
    await until('verified host saved by pairing UI',async()=>await phone('JSON.parse(Android.loadSettings()).pcPort')===phonePort);
    await phone('Android.pcConnect()');
  }
  if(cardDeleteSync){
    await fs.writeFile(path.join(lab,'card-delete-sync'),'');
    const {checkCardDeleteSync}=await import('./card-delete-sync.mjs');
    await checkCardDeleteSync({phone,openPhone,pairPhone,desktop,until,host,lab,adb,adbPath,serial,packageName,sshRelay,
      restartDesktop:async()=>{await stop(jvm);jvm=await startDesktop();}});
    return;
  }
  if(largeLibrary) {
    const {checkLargeLibrary}=await import('./large-library-transfer.mjs');
    const stateReader=fileURLToPath(new URL('../../support/pairing/large-library-state.py',import.meta.url));
    await checkLargeLibrary({phone,openPhone,pairPhone,desktop,host,until,sshRelay,lab,adb,adbPath,serial,packageName,
      desktopState:()=>windowsFixture ? windowsFixture.largeLibraryState() :
        JSON.parse(run('python3',['-B',stateReader,path.join(lab,'data','personal.sqlite3')])),
      async restartDesktop() {
        if(windowsFixture) {
          await windowsFixture.restart();
          await until('restarted Windows personal library',async()=>(await fetch(host+'/personal/health',{headers:{'X-Reduction':'1'},signal:AbortSignal.timeout(3000)})).ok,100);
        } else {
          await stop(jvm);
          jvm=await startDesktop();
        }
      }});
    return;
  }
  if (astraDelegation || process.argv.includes('--check-invitation')) {
    await fs.writeFile(path.join(lab,'require-invitation'),'');
    const workspace=path.join(lab,'invite-workspace');
    await fs.mkdir(workspace);
    const cfg=JSON.parse(await desktop('loadSettings',[]));
    cfg.opencodeEnabled=true;
    cfg.agentDirectories=[{projectId:'invite-only',path:workspace,writable:false}];
    assert(await desktop('saveSettings',[JSON.stringify(cfg)]));
    await pairPhone();
    await until('pinned SSH ready',()=>phone('Android.pcConnected()'));
    const invitation=await fetch(host+'/chief/phone-invitation',{method:'POST',
      headers:{'X-Reduction':'1','Content-Type':'application/json'},body:JSON.stringify({action:'create'})});
    assert.equal(invitation.status,200);
    const {code}=await invitation.json(); assert.match(code,/^[0-9a-f]{32}$/);
    await phone('(()=>{document.getElementById("libraryInvitationCode").value='+quoted(code)+';document.getElementById("joinDesktopLibrary").click()})()');
    await until('one-time code joined the library',async()=>(await phone('document.getElementById("joinDesktopStatus").textContent')).startsWith('已连接这台电脑'));
    const paired=await fetch(host+'/chief/phone-assistant-settings',{method:'POST',
      headers:{'X-Reduction':'1','Content-Type':'application/json'},body:JSON.stringify({action:'status'})});
    assert.equal((await paired.json()).paired,true);
    assert(await fixtureCards(desktop).put('Join witness', 'fixture', '<p>unique invitation witness</p>'));
    await until('sealed sync after invitation',async()=>(await phone('Android.readCard("Join witness")')).includes('unique invitation witness'),100);
    console.log('PASS Android redeemed a desktop invitation over pinned SSH without direct pairing, authorized the Assistant and synchronized the original.');
    if(astraDelegation)await astraFixture.verify({phone,until,host,desktop,user, restartDesktop:async library=>{
      await stop(jvm);jvm=await startDesktop(library);
    }});
    return;
  }
  if (process.argv.includes('--offline-rename')) {
    await pairPhone();
    await checkOfflineRename(phone);
    if (checkRelay) await checkTaskProbe();
    return;
  }
  if (controlOnly) {
    await pairPhone();
    await until('sealed personal pairing active',()=>fs.stat(path.join(lab,'events.jsonl')),120);
    await checkTaskProbe();
    if (dotOnly) {
      const {checkPhoneDot} = await import('./phone-dot.mjs');
      await checkPhoneDot({phone, until, host, liveDot, sshRelay, dotRequests, liveEvidence:windowsFixture, finishDotReply:()=>finishDotReply(),
        async answerAfterRestart(send) {
          if(!liveDot) {
            async function packageAction(input) {
              const response = await fetch(host+'/chief/tool-plugins',{method:'POST',headers:{'X-Reduction':'1'},body:JSON.stringify(input)});
              assert.equal(response.status,200);
            }
            await packageAction({action:'install',manifest:{apiVersion:1,id:'ext-phone-parity',version:1,kind:'tool',name:'Parity',
              description:'Synthetic tool',provider:{tool:'ext_phone_parity',before:'[',after:']'}}});
            await packageAction({id:'ext-phone-parity',enabled:true});
            const extensionReply=await send('手机扩展验收');
            assert.equal(extensionReply.text,'扩展已返回。是否记录验收？',extensionReply.error);
          }
          const project = 'dot-fixture';
          const workspace = windowsFixture ? await windowsFixture.createWorkspace(project) : path.join(lab, project);
          if(!windowsFixture) await fs.mkdir(workspace);
          const settings = JSON.parse(await desktop('loadSettings', []));
          settings.agentDirectories = [{projectId:project, path:workspace, writable:false}];
          settings.roleModels.chief.plugin = 'dot-sol';
          settings.autoSpeak = false;
          assert(await desktop('saveSettings', [JSON.stringify(settings)]));
          assert(await phone('(() => {const s=JSON.parse(Android.loadSettings());s.roleModels.chief.plugin="dot-sol";return Android.saveSettings(JSON.stringify(s));})()'));
          const request = liveDot
            ? '核对隔离验收样本。你需要我来选样本，现在请只问“使用哪份验收样本？”。等我回答后，请只用一句话确认样本名称。'
            : '核对隔离验收样本';
          const asked = await send('@' + project + ' ' + request);
          assert.match(asked.text||'',liveDot ? /样本[^。]*[？?]/ : /^使用哪份验收样本？$/,asked.error);
          const questions = async () => {
            const response = await fetch(host+'/chief/questions',{method:'POST',headers:{'X-Reduction':'1'},body:'{}'});
            assert.equal(response.status,200);
            return response.json();
          };
          const q = await until('phone question reached the desktop', async () =>
            (await questions()).find(row => row.project === project && row.subject === 'mention' && row.text.includes('样本')));
          if(!liveDot) {
            await until('ordinary phone Assistant recorded its question under the shared grant', async () =>
              (await questions()).some(row => row.project === '' && row.subject === 'chat' && row.text === '是否记录验收？'));
            console.log('PASS paired phone used the desktop-authorized extension and saved its Assistant question through the sealed connection');
          }
          const answer = {project,order:q.order,version:q.version,decision:'input',note:'采用样本乙'};
          const submit = () => phone('new Promise(resolve=>{const id=crypto.randomUUID();const receive=e=>{if(e.detail.id===id){window.removeEventListener("reduction-task-read",receive);resolve(JSON.parse(e.detail.payload));}};window.addEventListener("reduction-task-read",receive);Android.taskRead(id,"answer",'+JSON.stringify(JSON.stringify(answer))+');})');
          const existing = new Set(JSON.parse(await desktop('loadHistory',[])).map(row=>row.id));
          if(windowsFixture) await windowsFixture.armAnswerCut();
          assert((await submit()).value.ok);
          if(windowsFixture) {
            await until('live Dot accepted the persisted answer before restart',()=>windowsFixture.answerHeld(),210);
            await windowsFixture.restart();
            await until('restarted isolated Windows desktop',async()=>(await fetch(host+'/personal/health',{headers:{'X-Reduction':'1'},signal:AbortSignal.timeout(3000)})).ok,100);
          } else {
            await until('desktop started the saved answer', () => answerAttempts.length === 1);
            await stop(jvm);
            jvm = await startDesktop();
          }
          const isReply = row => !existing.has(row.id) && row.role==='assistant' &&
            (liveDot ? row.content.includes('样本乙') : row.content==='已记录样本乙。');
          const history = await until('same answer completed after desktop restart', async () => {
            const rows = JSON.parse(await desktop('loadHistory', []));
            return rows.some(isReply) && rows;
          },210);
          assert.equal(history.filter(row => row.id === 'answer-'+q.version && row.content === answer.note).length,1);
          assert.equal(history.filter(isReply).length,1);
          assert(!(await questions()).some(row => row.version === q.version && !row.answered));
          assert((await submit()).value.ok);
          if(windowsFixture) {
            const audited=await windowsFixture.events();
            const attempts=audited.filter(e=>e.phase==='answer' && e.event==='upstream' && e.status===200);
            assert.deepEqual(attempts.map(e=>e.model),['gpt-6.2-sol-dot','gpt-6.2-sol-dot']);
            assert(audited.some(e=>e.phase==='question' && e.event==='upstream' && e.status===200));
            assert.equal(JSON.parse(await desktop('loadHistory',[])).filter(isReply).length,1);
          } else assert.deepEqual(answerAttempts,['gpt-6.2-sol-dot','gpt-6.2-sol-dot']);
          console.log('PASS paired Android answered the GPT-Dot question once; desktop recovered the interrupted reply under the same question after restart');
        }
      });
      return;
    }
    await controlFlow();
    return;
  }
  if (skinSyncOnly) {
    await pairPhone();
    await checkPairedAppearance(phone);
    return;
  }
  await fs.writeFile(path.join(lab,'trace-sync-stages'),'');
  const marker = 'Verified pairing before the PDF samples';
  assert(await fixtureCards(desktop).put('Pairing receipt', 'fixture', marker));
  await pairPhone();
  await until('phone read desktop preflight card over sealed exchange', async () =>
    (await phone('Android.readCard("Pairing receipt")')).includes(marker),140);
  console.log('PASS initial sealed exchange delivered the preflight card to Android');
  sshRelay.disconnect();
  await until('phone disconnected before independent writes', () => phone('!Android.pcConnected()'),90);
  const peerPdf=pdf('desktop'), phonePdf=pdf('phone');
  const peerId=await desktop('stageCardAttachment',['desktop.pdf','application/pdf',Buffer.from(peerPdf).toString('base64')]);
  assert.match(peerId,/^[0-9a-f]{32}$/);
  assert.equal(await fixtureCards(desktop).put('Desktop paper', 'fixture', card(peerId)),true);
  const phoneId=await phone("Android.stageCardAttachment('phone.pdf','application/pdf',btoa(("+pdf.toString()+")('phone')))");
  assert.match(phoneId,/^[0-9a-f]{32}$/);
  assert.equal(await phoneCards(phone).put('Phone paper', 'fixture', card(phoneId)),true);
  const suggestion={id:randomUUID(),quote:'PDF',before:'',after:'',note:'核对原文页码'};
  const originalPhoneCard=await phone('Android.readCard("Phone paper")');
  assert.equal(await phone('Android.addCardSuggestion("Phone paper",'+quoted(JSON.stringify(suggestion))+')'),suggestion.id);
  await fs.writeFile(path.join(lab,'cut-card.json'),JSON.stringify({title:'Phone paper',attachment:phoneId,hash:hash(phonePdf)}));
  await fs.writeFile(path.join(lab,'drop-once'),'');
  sshRelay.resume();
  await phone('Android.pcConnect()');
  console.log('Filesystem fault armed for the first commit containing the Android PDF; reconnecting.');
  const db = new DatabaseSync(path.join(lab,'data','personal.sqlite3'),{readOnly:true});
  try {
    const stored = db.prepare("SELECT next FROM transfer_objects WHERE scope='from-phone' AND hash=?");
    const expected = hash(phonePdf);
    await waitForPdfTransfer('lost reply after committed library',
      () => fs.access(path.join(lab,'offline')).then(()=>true, err=>{if (err.code==='ENOENT') return false; throw err;}),
      () => stored.get(expected)?.next ?? 0);
  } finally { db.close(); }
  const cutRows = (await fs.readFile(path.join(lab,'sync-stages.jsonl'),'utf8')).trim().split('\n').map(JSON.parse);
  const cuts = cutRows.filter(row=>row.result==='committed-reply-dropped');
  assert.equal(cuts.length,1);
  assert.equal(cuts[0].route,'exchange');
  assert(Number(cuts[0].after)>Number(cuts[0].before));
  assert((await desktop('readCard',['Phone paper'])).includes(phoneId));
  assert.equal(await phone('Android.readCard("Desktop paper")'),'');
  const committedFile=await fetch(host+'/card-media/file/'+phoneId);
  assert.equal(committedFile.status,200);
  assert.equal(hash(Buffer.from(await committedFile.arrayBuffer())),hash(phonePdf));
  console.log('PASS lost reply after SQLite sequence',cuts[0].before,'->',cuts[0].after,'and verified original',phonePdf.length,hash(phonePdf));
  adb('reverse','--remove','tcp:'+sshPort);
  adb('shell','am','force-stop',packageName);
  adb('forward','--remove','tcp:'+debuggerPort);
  await stop(jvm); jvm=await startDesktop();
  phone=await openPhone();
  assert.equal(await fixtureCards(desktop).put('Desktop offline', 'fixture', 'offline-desktop'),true);
  assert.equal(await phoneCards(phone).put('Phone offline', 'fixture', 'offline-phone'),true);
  await fs.rename(path.join(lab,'offline'),path.join(lab,'resumed'));
  adb('reverse','tcp:'+sshPort,'tcp:'+sshRelay.port);
  await phone('Android.pcConnect()');
  await waitForPdfTransfer('offline edits on both devices', async()=> (await desktop('readCard',['Phone offline'])).includes('offline-phone') &&
    (await phone('Android.readCard("Desktop offline")')).includes('offline-desktop'), async () => {
      const lines = (await fs.readFile(path.join(lab,'sync-stages.jsonl'),'utf8')).split('\n').slice(0,-1);
      return lines.map(JSON.parse).reduce((sum,row)=>sum+(row.route==='parts' && row.resumed ? row.responseBytes || 0 : 0),0);
    });
  await until('desktop PDF',async()=> (await fetch(host+'/card-media/file/'+phoneId,{method:'GET'})).ok,120);
  const received=Buffer.from(await (await fetch(host+'/card-media/file/'+phoneId)).arrayBuffer());
  assert.equal(hash(received),hash(phonePdf));
  const checkPhone='(async()=>{const r=await fetch("/card-media/file/'+peerId+'",{cache:"no-store"});if(!r.ok)return "";const a=await r.arrayBuffer();return Array.from(new Uint8Array(await crypto.subtle.digest("SHA-256",a)),v=>v.toString(16).padStart(2,"0")).join("")})()';
  await until('Android PDF hash',async()=> await phone(checkPhone)===hash(peerPdf),120);
  const trace=(await fs.readFile(path.join(lab,'events.jsonl'),'utf8')).trim().split('\n').map(JSON.parse);
  assert(trace.some(e=>!e.resumed && e.length>0));
  assert(trace.some(e=>e.resumed && e.length>0));
  console.log('PASS signed SSH pairing, lost reply, restart, offline edits, PDF SHA-256 in both directions',received.length,peerPdf.length);
  await checkPairedAppearance(phone);
  await until('annotation after reconnect', async()=>{
    const notes=JSON.parse(await desktop('cardSuggestions',['Phone paper']));
    return notes.find(note=>note.id===suggestion.id && note.note===suggestion.note);
  });
  assert.equal(await desktop('resolveCardSuggestion',['Phone paper',suggestion.id]),true);
  await until('resolved annotation on phone', async()=>JSON.parse(await phone('Android.cardSuggestions("Phone paper")')).length===0);
  assert.equal(await desktop('readCard',['Phone paper']),originalPhoneCard);
  assert.equal(await phone('Android.readCard("Phone paper")'),originalPhoneCard);
  console.log('PASS card annotation survived reconnect and resolved across devices while both card documents stayed byte-identical');
  await checkOfflineRename(phone);
  if(checkRelay)await checkTaskProbe();
  if(checkControl)await controlFlow();
  async function controlFlow(){
    const workspace=path.join(lab,'control-workspace');
    await fs.mkdir(workspace);
    const settings=JSON.parse(await desktop('loadSettings',[]));
    settings.opencodeEnabled=true;
    settings.agentDirectories=[{projectId:'desktop-witness',path:workspace,writable:false}];
    assert(await desktop('saveSettings',[JSON.stringify(settings)]));
    const {checkModelRoute}=await import('./model-route.mjs');
    await checkModelRoute(phone,adb,until,{project:'desktop-witness',host,lab,desktop,sshRelay,dotRequests,checkLiveDot:false,
      changeRoute:async()=>{await pairPhone(await port());await until('alternate SSH route connected',()=>phone('Android.pcConnected()'));},
      seedOrder:async render=>{const {checkOrderMaterials}=await import('./order-materials.mjs');await checkOrderMaterials(render,until,lab,workspace);},
      restartPhone:async()=>{adb('shell','am','force-stop',packageName);return openPhone();}});
  }
}
async function checkOfflineRename(phone) {
  const title = 'Offline rename fixture';
  assert(await fixtureCards(desktop).put(title, 'fixture', '<p>body without an embedded PDF</p>'));
  assert(await fixtureCards(desktop).put('B', 'independent', '<p>independent B</p>'));
  const directory = JSON.parse(await desktop('listCards',[]));
  const id = directory.find(card=>card.name===title).id;
  const b = directory.find(card=>card.name==='B').id;
  await until('stable card IDs on phone',()=>phone('JSON.parse(Android.listCards()).some(c=>c.id==='+quoted(id)+')'));
  sshRelay.disconnect();
  const bytes = Buffer.from('%PDF-1.4\nfixture unembedded original\n%%EOF\n');
  const name = 'source.pdf';
  assert(await desktop('attachCardFile',[id,name,bytes.toString('base64')]));
  const readMount = () => run('python3',['-c', [
    'import pathlib,sqlite3,sys',
    'db=sqlite3.connect(pathlib.Path(sys.argv[1]).as_uri()+"?mode=ro",uri=True)',
    'rows=db.execute("SELECT id FROM attachments WHERE owner_id=? AND filename=?",(sys.argv[2],sys.argv[3])).fetchall()',
    'assert len(rows)==1',
    'print(rows[0][0])'
  ].join('\n'),path.join(lab,'data','personal.sqlite3'),id,name]);
  const attachmentId = readMount();
  assert.match(attachmentId,/^[0-9a-f]{32}$/);
  const originalUrl = '/card-media/file/'+attachmentId;
  assert.equal((await phoneCards(phone).move(id, 'B')).status,'path_conflict','an occupied destination must retain its own card');
  assert.equal(await phone('JSON.parse(Android.listCards()).find(c=>c.id==='+quoted(id)+').name'),title);
  assert((await phone('Android.readCard('+quoted(b)+')')).includes('independent B'));
  assert.equal((await phoneCards(phone).move(id, 'C')).status, 'moved');
  sshRelay.resume();
  await phone('Android.pcConnect()');
  await until('desktop retained C and independent B by ID',async()=>{
    const rows=JSON.parse(await desktop('listCards',[]));
    return rows.some(c=>c.id===id && c.name==='C') && rows.some(c=>c.id===b && c.name==='B');
  },150);
  const phoneHash = () => phone('(async()=>{const r=await fetch('+quoted(originalUrl)+',{cache:"no-store"});if(!r.ok)return "";const a=await r.arrayBuffer();return Array.from(new Uint8Array(await crypto.subtle.digest("SHA-256",a)),v=>v.toString(16).padStart(2,"0")).join("")})()');
  await until('unembedded original reaches renamed Android card',async()=>await phoneHash()===hash(bytes),100);
  const nextSkin = JSON.parse(await desktop('loadAppearance',[])).skin?.value === 'classic' ? 'minimal' : 'classic';
  await phone('Android.setAppearance("skin",'+quoted(nextSkin)+')');
  await until('second personal exchange',async()=>JSON.parse(await desktop('loadAppearance',[])).skin?.value===nextSkin,100);
  assert.equal(readMount(),attachmentId);
  assert.equal(hash(Buffer.from(await (await fetch(host+originalUrl)).arrayBuffer())),hash(bytes));
  assert((await desktop('readCard',[b])).includes('independent B'));
  assert((await phone('Android.readCard('+quoted(b)+')')).includes('independent B'));
  assert.equal(await phoneHash(),hash(bytes));
  console.log('PASS occupied B refused, stable ID move to C, independent B and unembedded PDF hash after two actual SSH exchanges');
}

async function checkTaskProbe() {
  const res = await fetch(host+'/personal/health',{headers:{'X-Reduction':'1'}});
  assert.equal(res.status,200);
  const health = await res.json();
  assert.equal(health.protocol,'personal-library-v3');
  assert.deepEqual(Object.keys(health).sort(),['library','protocol']);
  const legacy = await fetch(host+'/sync',{method:'POST',headers:{'X-Reduction':'1'},body:'{}'});
  assert.equal(legacy.status,426);
  console.log('PASS read-only personal library health and explicit upgrade response');
}

async function checkOfflinePetAudio(phone) {
  adb('shell','cmd','connectivity','airplane-mode','enable');
  adb('shell','svc','wifi','disable');
  adb('shell','svc','data','disable');
  await until('offline emulator for synthetic ASR',()=>{
    const state=adb('shell','dumpsys','connectivity').split('\n').find(line=>/active default network/i.test(line));
    if(!state || !/Active default network:\s*(none|null)\b/i.test(state))throw Error(state || 'missing connectivity state');
    return true;
  },20);
  assert(await phone('(()=>{const s=JSON.parse(Android.loadSettings());s.apiKey="synthetic-offline-key";s.wakeWordEnabled=false;s.autoSpeak=false;return Android.saveSettings(JSON.stringify(s))})()'));
  try {
    console.log(run('python3',[path.join(root,'dev/checks/platform/android/pet-microphone.py'),'--adb',adbPath,'--serial',serial,'--grpc-port',String(grpcPort),'--check-send-offline']));
  } catch (error) {
    if (error.stdout) console.log(String(error.stdout).trimEnd());
    throw error;
  }
}

let passed=false;
try {
  if (!upgradeOnly && !petAudio && !settingsUi) await fs.cp(process.env.REDUCTION_TEST_LIBRARY || path.join(root,'platform/windows/build/install/reduction/lib'),path.join(lab,'lib'),{recursive:true});
  await fs.copyFile(process.env.REDUCTION_TEST_APK || path.join(root,'platform/android/build/outputs/apk/debug/app-debug.apk'),path.join(lab,'app-debug.apk'));
  if(petDock) {
    await fs.copyFile(path.join(root,'platform/android/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk'),path.join(lab,'instrumentation.apk'));
  }
  await preparePhone();
  const currentApk=path.join(lab,'app-debug.apk');
  if(process.env.REDUCTION_UPGRADE_FROM_APK){
    const {verifyPersonalUpgrade}=await import('../../platform/android/upgrade-personal.mjs');
    const readPrivateFile=name=>execFileSync(adbPath,['-s',serial,'exec-out','run-as',packageName,'cat','files/'+name],{env,maxBuffer:256*1024*1024});
    await verifyPersonalUpgrade({adb,until,openPhone,packageName,avdName,previousApk:process.env.REDUCTION_UPGRADE_FROM_APK,currentApk,lab,readPrivateFile});
  } else adb('install','-g',currentApk);
  if(!upgradeOnly && settingsUi) {
    await checkSettingsUi();
  } else if(!upgradeOnly && (petDock || petAudio)){
    adb('shell','appops','set',packageName,'SYSTEM_ALERT_WINDOW','allow');
    adb('shell','cmd','overlay','enable-exclusive','--category','com.android.internal.systemui.navbar.gestural');
    if (petDock) {
      adb('shell','settings','put','global','animator_duration_scale','4');
      adb('install',path.join(lab,'instrumentation.apk'));
      const receipt=adb('shell','am','instrument','-w','-e','case','pet-dock',packageName+'.test/com.mindtravel.reduction.CardRenderInstrumentation');
      console.log(receipt);
      assert(receipt.includes('Pet docking verified'), 'Pet docking instrumentation failed');
      adb('shell','settings','put','global','animator_duration_scale','1');
    }
    if (petAudio) {
      const phone=await openPhone();
      if (petUi) {
        const {checkPetCapture}=await import('../../platform/android/pet-capture.mjs');
        for(const transitionScale of ['1','2']){
          adb('shell','settings','put','global','transition_animation_scale',transitionScale);
          await checkPetCapture(phone,adb,until,packageName);
          await until('capture foreground service released',()=>!adb('shell','dumpsys','activity','services',packageName+'/com.mindtravel.reduction.ui.overlay.PetCaptureService').includes('isForeground=true'));
        }
        adb('shell','settings','put','global','transition_animation_scale','1');
      }
      await checkOfflinePetAudio(phone);
    }
  } else if(!upgradeOnly) await checkSync();
  passed=true;
} finally {
  if(!passed && debuggerPort && run(adbPath,['devices']).includes(serial+'\tdevice')){
    try { console.error(adb('logcat','-d','-b','crash','-t','24').slice(-3400)); } catch {}
  }
  if(dotFixture){dotFixture.closeAllConnections();await new Promise(resolve=>dotFixture.close(resolve));}
  await astraFixture?.close();
  await sshRelay?.close();
  await windowsFixture?.close();
  await Promise.all([...owned].map(stop));
  const actual=await fs.realpath(lab);
  assert.equal(path.dirname(actual),cache);
  assert(path.basename(actual).startsWith('reduction-sync-test-'));
  if(!passed) {
    for(const file of ['sync-stages.jsonl','sshd.log','desktop.log','desktop.err','emulator.log','dot-events.jsonl',...(largeLibrary?['private-relay.log','parts.jsonl']:[])]){
      const content=await fs.readFile(path.join(actual,file),'utf8').catch(()=>'');
      if(content) {
        const lines=content.replace(/SHA256:[A-Za-z0-9+/=]+/g,'[fixture fingerprint]').trimEnd().split('\n');
        const tail=file==='dot-events.jsonl' ? lines.slice(-24) : file==='desktop.err' ? [...lines.slice(0,2),...lines.filter(l=>/Exception|Caused by|OutOfMemoryError/.test(l)).slice(0,4)] : lines.slice(-4);
        console.error(file+' '+tail.join('\n'));
      }
    }
  }
  await fs.rm(actual,{recursive:true});
}
