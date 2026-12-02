import {repositoryRoot} from '../../support/repository.cjs';
import assert from 'node:assert/strict';
import {createHash, randomUUID} from 'node:crypto';
import {createServer} from 'node:https';
import {createServer as reservePort} from 'node:net';
import {execFile, spawn} from 'node:child_process';
import {once} from 'node:events';
import {open, copyFile, mkdir, mkdtemp, readFile, readdir, rm, writeFile} from 'node:fs/promises';
import {tmpdir} from 'node:os';
import path from 'node:path';
import {fileURLToPath} from 'node:url';
import {setTimeout as delay} from 'node:timers/promises';
import {parseArgs, promisify} from 'node:util';
import {readDocumentedMachine} from '../../support/model/documented-machine.mjs';

// Run on Linux/WSL with a local Android API 35 Google APIs image, KVM and the configured Gradle toolchain.
// The generated certificate is trusted only by the two debug builds in the isolated build directory.
const repo = repositoryRoot(import.meta.url);
const exec = promisify(execFile);
const {values} = parseArgs({options:{sdk:{type:'string'}, output:{type:'string'}, scenario:{type:'string',multiple:true}}});
const sdk = path.resolve(values.sdk || process.env.ANDROID_HOME || process.env.ANDROID_SDK_ROOT || '');
const packageName = 'com.mindtravel.deepseekassistant.debug';
const versions = [{name:'9.0.1',code:900001},{name:'9.0.2',code:900002}];
const allScenarios = ['patch','fallback','resume','corrupt','cancel'];
const scenarios = values.scenario || allScenarios;
assert(scenarios.length && new Set(scenarios).size === scenarios.length && scenarios.every(name => allScenarios.includes(name)));
assert(values.output,'Pass --output with a new or empty evidence directory');
const evidence = path.resolve(values.output);
await mkdir(evidence,{recursive:true});
assert.equal((await readdir(evidence)).length,0,'Use a new or empty evidence directory');
assert(process.platform === 'linux','Run this test in Linux or WSL');
const work = await mkdtemp(path.join(tmpdir(),'ru-'));
const journal = {status:'running', scenarios:[], versions};
const documented = await readDocumentedMachine(new URL('../../../../docs/platform/android/update.md',import.meta.url),{
  section:'更新状态机', labels:{
    U01:'联网打开应用', U02:'已是当前版本', U03:'发现适用补丁', U04:'发现跨版本更新', U05:'补丁缺失或校验失败',
    U06:'补丁重建并校验成功', U07:'网络中断', U08:'恢复网络并重新打开', U09:'整包校验通过', U10:'整包校验失败',
    U11:'请求系统安装', U12:'返回旧版且安装未完成', U13:'重开后读到新版本',
    U14:'未请求安装时保持可用', U15:'忙碌或草稿未就绪时暂缓安装', U16:'校验期间变忙或退到后台',
  },
});
const sha = bytes => createHash('sha256').update(bytes).digest('hex');
const asset = version => 'Reduction-v' + version.name + '.apk';
const patchName = 'patch-' + versions[0].code + '-' + versions[1].code + '.bin';
const adbPath = path.join(sdk,'platform-tools/adb');
let emulator, adb, shell, server, emulatorClosed, adbPort, adbServer, adbServerClosed, adbServerPort;
const save = () => writeFile(path.join(evidence,'report.json'),JSON.stringify(journal,null,2)+'\n');
await save();

async function invoke(executable, args, options = {}) {
  const {stdout} = await exec(executable,args,{cwd:repo,timeout:30000,maxBuffer:16*1024*1024,...options});
  return stdout;
}

async function until(label, probe, ms = 90000) {
  const end = Date.now()+ms;
  let previous;
  while(Date.now()<end) {
    try { const value = await probe(); if (value) return value; }
    catch (error) { previous = error; }
    await delay(450);
  }
  throw new Error('Timed out waiting for '+label+(previous ? ': '+previous.message : ''));
}

async function free(port) {
  const socket = reservePort();
  await new Promise((resolve,reject) => socket.once('error',reject).listen(port,'127.0.0.1',resolve));
  const number = socket.address().port;
  await new Promise(resolve => socket.close(resolve));
  return number;
}

async function buildApks(url) {
  const resources = path.join(work,'resources');
  await mkdir(path.join(resources,'raw'),{recursive:true});
  await mkdir(path.join(resources,'xml'));
  await copyFile(path.join(work,'tls.pem'),path.join(resources,'raw/update_e2e_certificate.pem'));
  await writeFile(path.join(resources,'xml/network_security_config.xml'),`<network-security-config>
  <base-config cleartextTrafficPermitted="false"/>
  <domain-config>
    <domain includeSubdomains="false">localhost</domain>
    <trust-anchors><certificates src="@raw/update_e2e_certificate"/></trust-anchors>
  </domain-config>
</network-security-config>\n`);
  const init = path.join(work,'e2e.gradle');
  await writeFile(init,`gradle.beforeProject { p ->
    if (p.rootProject.name == 'Reduction') {
        def name = p.path == ':' ? 'root' : p.path.substring(1).replace(':', '-')
        p.layout.buildDirectory.set(new File(System.getenv('REDUCTION_E2E_WORK'), 'build/' + name))
        if (p.path == ':platform:android') p.plugins.withId('com.android.application') {
            p.android.sourceSets.getByName('debug').res.srcDir(new File(System.getenv('REDUCTION_E2E_WORK'), 'resources'))
        }
    }
}\n`);
  const log = await open(path.join(evidence,'build.log'),'w');
  try {
    for(const version of versions) {
      const mode = process.env.REDUCTION_E2E_GRADLE_OFFLINE === '1' ? ['--offline'] : [];
      const child = spawn('bash',['-c',String.raw`set -eu
. dev/build/env.sh
export ANDROID_USER_HOME="$REDUCTION_E2E_WORK/android-home"
init="$1"; manifest="$2"; version="$3"; code="$4"; shift 4
exec "$GRADLE" "$@" --console=plain --max-workers=2 -Pkotlin.incremental=false -Pkotlin.compiler.execution.strategy=in-process --project-cache-dir "$REDUCTION_E2E_WORK/project-cache" --init-script "$init" \
  -PupdateManifestUrl="$manifest" -PappVersionName="$version" -PappVersionCode="$code" :platform:android:assembleDebug`,
        'update-e2e',init,url,version.name,String(version.code),...mode],{cwd:repo,env:{...process.env,REDUCTION_E2E_WORK:work},stdio:['ignore',log.fd,log.fd]});
      const [code] = await once(child,'exit');
      assert.equal(code,0,'Debug APK build failed. See '+path.join(evidence,'build.log'));
      version.apk = path.join(work,asset(version));
      const output = path.join(work,'build/platform-android/outputs/apk/debug');
      const metadata = JSON.parse(await readFile(path.join(output,'output-metadata.json'),'utf8'));
      assert.equal(metadata.applicationId,packageName,'Unexpected debug install identity');
      assert.equal(metadata.elements?.length,1,'Expected one debug APK output');
      const built = metadata.elements[0];
      assert.equal(built.versionCode,version.code,'Debug build ignored the scenario version');
      assert.equal(built.versionName,version.name,'Debug build ignored the scenario version name');
      version.buildMetadata = {applicationId:metadata.applicationId,versionCode:built.versionCode,
        versionName:built.versionName,outputFile:built.outputFile};
      assert.equal(path.basename(built.outputFile),built.outputFile,'APK output must remain in its variant directory');
      await copyFile(path.join(output,built.outputFile),version.apk);
      version.sha256 = sha(await readFile(version.apk));
      await mkdir(path.join(evidence,'apks'),{recursive:true});
      version.evidenceApk = path.join(evidence,'apks',asset(version));
      await copyFile(version.apk,version.evidenceApk);
    }
  } finally { await log.close(); }
  await invoke('python3',['-B','dev/release/make_update.py','--from',versions[0].apk,'--from-code',String(versions[0].code),
    '--to',versions[1].apk,'--to-code',String(versions[1].code),'--to-name',versions[1].name],{timeout:180000});
}

async function startEmulator() {
  const avdName = 'ReductionUpdateE2E-'+randomUUID().slice(0,8);
  const avd = path.join(work,avdName+'.avd');
  await mkdir(avd);
  await writeFile(path.join(work,avdName+'.ini'),`avd.ini.encoding=UTF-8\npath=${avd}\ntarget=android-35\n`);
  await writeFile(path.join(avd,'config.ini'),[
    'avd.ini.encoding=UTF-8','image.sysdir.1=system-images/android-35/google_apis/x86_64/',
    'abi.type=x86_64','hw.cpu.arch=x86_64','hw.cpu.ncore=2','hw.lcd.width=780','hw.lcd.height=1688',
    'hw.lcd.density=320','hw.ramSize=2048','hw.keyboard=yes','hw.gpu.enabled=yes','hw.mainKeys=no',
    'tag.id=google_apis','disk.dataPartition.size=2048M','hw.audioInput=no','hw.camera.back=none','hw.camera.front=none',
  ].join('\n')+'\n');
  for (let candidate = 5560; candidate < 5586; candidate+=2) {
    try { await free(candidate); await free(candidate+1); adbPort = candidate; break; } catch (error) {
      if(error.code!=='EADDRINUSE') throw error;
    }
  }
  assert(adbPort,'No isolated emulator console port is available');
  adbServerPort = await free(0);
  const adbHome = path.join(work,'adb-home');
  await mkdir(adbHome,{recursive:true});
  const adbEnvironment = {...process.env,HOME:adbHome,ANDROID_ADB_SERVER_PORT:String(adbServerPort),
    ADB_SERVER_SOCKET:'tcp:127.0.0.1:'+adbServerPort,ANDROID_USER_HOME:adbHome,ADB_VENDOR_KEYS:'',
    ADB_LOCAL_TRANSPORT_MAX_PORT:'0',ADB_MDNS:'0',ADB_USB:'0',ADB_MDNS_AUTO_CONNECT:'',ADB_TRACE:''};
  const adbLog = await open(path.join(evidence,'adb-server.log'),'w');
  adbServer = spawn(adbPath,['-L','tcp:'+adbServerPort,'--one-device',avdName+'-no-usb','server','nodaemon'],
    {env:adbEnvironment,stdio:['ignore',adbLog.fd,adbLog.fd]});
  adbServerClosed = once(adbServer,'close');
  await adbLog.close();
  await until('owned ADB server listener',async()=> {
    assert.equal(adbServer.exitCode,null,'Owned ADB server exited');
    try { await free(adbServerPort); return false; } catch(error) {
      if(error.code === 'EADDRINUSE') return true;
      throw error;
    }
  });
  journal.device = {avdName,serial:'emulator-'+adbPort,consolePort:adbPort,
    adbServerPort,adbServerPid:adbServer.pid,sdk,adbPath};
  journal.device.adbServerStatus = await invoke(adbPath,['-P',String(adbServerPort),'server-status'],{env:adbEnvironment});
  assert(journal.device.adbServerStatus.includes(path.join(adbHome,'.android','adbkey')),
    'Owned ADB server did not use its private keystore');
  assert(!journal.device.adbServerStatus.includes('mdns_enabled: true'),'Owned ADB must not discover remote devices');
  const log = await open(path.join(evidence,'emulator.log'),'w');
  emulator = spawn(path.join(sdk,'emulator/emulator'),['-avd',avdName,'-port',String(adbPort),'-no-window','-no-audio',
    '-no-boot-anim','-no-snapshot','-gpu','swangle','-no-metrics'],{env:{...adbEnvironment,ANDROID_AVD_HOME:work,ANDROID_EMULATOR_HOME:path.join(work,'emulator-home'),ANDROID_HOME:sdk,
    ANDROID_SDK_ROOT:sdk},stdio:['ignore',log.fd,log.fd]});
  emulatorClosed = once(emulator,'close');
  await log.close();
  journal.device.emulatorPid = emulator.pid;
  const device = (...args) => {
    assert.equal(adbServer.exitCode,null,'Owned ADB server exited');
    return invoke(adbPath,['-P',String(adbServerPort),'-s','emulator-'+adbPort,...args],{env:adbEnvironment});
  };
  await until('owned emulator boot',async()=>{
    assert.equal(emulator.exitCode,null,'Emulator exited before boot');
    const name = (await device('emu','avd','name')).split(/\r?\n/)[0];
    return name === avdName && (await device('shell','getprop','sys.boot_completed')).trim() === '1';
  },240000);
  adb = device;
  shell = (...args) => adb('shell',...args);
  await shell('input','keyevent','KEYCODE_WAKEUP');
  await shell('wm','dismiss-keyguard');
}

async function installed(expected) {
  const dump = await shell('dumpsys','package',packageName);
  assert.match(dump,new RegExp('versionCode='+expected.code+'\\b'));
  assert.match(dump,new RegExp('versionName='+expected.name.replaceAll('.','\\.')+'\\b'));
  const file = (await shell('pm','path',packageName)).trim().split(/\r?\n/).find(line=>/^package:[^\s]*\/base\.apk$/.test(line));
  assert(file,'Cannot resolve installed base.apk');
  const digest = (await shell('sha256sum',file.slice('package:'.length))).split(' ')[0];
  assert.equal(digest,expected.sha256,'Installed bytes differ from the manifest');
  const packages = await shell('pm','list','packages','-U','--user','0',packageName);
  const entry = packages.split(/\r?\n/).find(line=>line.startsWith('package:'+packageName+' uid:'));
  assert(entry,'Cannot read the installed application UID');
  const uid = Number(entry.split(' uid:')[1].trim());
  assert(Number.isSafeInteger(uid) && uid > 0,'Invalid installed application UID');
  const permissions = Object.fromEntries([...dump.matchAll(/^\s*([\w.]+): granted=(true|false)\b/gm)]
    .map(([,name,granted])=>[name,granted==='true']).sort(([a],[b])=>a.localeCompare(b)));
  assert(Object.keys(permissions).length,'Package permission readback is empty');
  const observation = {scenario:mode,applicationId:packageName,user:0,uid,versionCode:expected.code,
    versionName:expected.name,apkSha256:digest,permissions};
  journal.installations ??= [];
  journal.installations.push(observation);
  observation.packageDump = path.join(evidence,mode+'-package-'+journal.installations.length+'.txt');
  await writeFile(observation.packageDump,dump);
  return digest;
}

async function debugEvaluate(expression) {
  const pid = (await shell('pidof',packageName)).trim().split(/\s+/)[0];
  assert.match(pid,/^\d+$/);
  const port = (await adb('forward','tcp:0','localabstract:webview_devtools_remote_'+pid)).trim();
  let socket;
  try {
    const response = await fetch('http://127.0.0.1:'+port+'/json',{signal:AbortSignal.timeout(3000)});
    const target = (await response.json()).find(item=>item.type==='page'&&item.url!=='about:blank');
    assert(target,'No active debug WebView');
    socket = new WebSocket(target.webSocketDebuggerUrl);
    await new Promise((resolve,reject)=> {
      socket.addEventListener('open',resolve,{once:true});
      socket.addEventListener('error',reject,{once:true});
      setTimeout(()=>reject(new Error('WebView did not open')),3000).unref();
    });
    return await new Promise((resolve,reject)=> {
      socket.addEventListener('message',event=> {
        const reply = JSON.parse(event.data);
        if(reply.id !== 1) return;
        if(reply.error || reply.result?.exceptionDetails) reject(new Error(JSON.stringify(reply)));
        else resolve(reply.result.result.value);
      });
      socket.send(JSON.stringify({id:1,method:'Runtime.evaluate',params:{expression,returnByValue:true}}));
      setTimeout(()=>reject(new Error('WebView did not respond')),4000).unref();
    });
  } finally {
    socket?.close();
    await adb('forward','--remove','tcp:'+port);
  }
}

async function tapButton(label, match, timeout) {
  return until(label,async()=>{
    await shell('uiautomator','dump','/sdcard/reduction-update-e2e.xml');
    const xml = await shell('cat','/sdcard/reduction-update-e2e.xml');
    for (const tag of xml.match(/<node\s[^>]+>/g)||[]) {
      const attrs = Object.fromEntries([...tag.matchAll(/([\w-]+)="([^"]*)"/g)].map(([,key,value])=>[key,value]));
      const bounds = /^\[(\d+),(\d+)\]\[(\d+),(\d+)\]$/.exec(attrs.bounds);
      if (!bounds || attrs.enabled!=='true' || !match(attrs,xml)) continue;
      const [,x,y,r,b] = bounds.map(Number);
      await shell('input','tap',String(Math.round((x+r)/2)),String(Math.round((y+b)/2)));
      return attrs;
    }
    return false;
  },timeout);
}

const requests = [];
let offered = false, mode, broke = false, hold = false, patch;
function manifest(version) {
  const result = {versionCode:version.code,versionName:version.name,apk:asset(version),sha256:version.sha256};
  if(offered && ['patch','fallback'].includes(mode)) result.patch = {fromVersionCode:versions[0].code,apk:patchName,sha256:sha(patch)};
  return result;
}

async function runScenario(name,urlPort,filename) {
  const [previous,next] = versions;
  const result = {name,status:'running',requests:[],transitions:[]};
  journal.scenarios.push(result);
  requests.length = 0;
  offered = false; mode = name; broke = false; hold = false;
  async function edge(event,state,observation) {
    const location = documented.location(event);
    try {
      await observation();
      result.transitions.push({event,state,location});
      documented.machine.verifyTrace(result.transitions);
      console.log(name+' '+event+' '+state);
    } catch (error) {
      throw new Error(location+' — '+error.message,{cause:error});
    }
  }
  try {
    // All installations with ADB are the old baseline. Only the visible system installer can install the newer APK.
    await adb('uninstall',packageName).catch(()=>{});
    await adb('install','-g',previous.apk);
    result.oldSha256 = await installed(previous);
    result.installationBefore = journal.installations.at(-1);
    await adb('reverse','tcp:'+urlPort,'tcp:'+urlPort);
    await shell('appops','set',packageName,'REQUEST_INSTALL_PACKAGES','allow');
    result.installAppOpBefore = await shell('appops','get',packageName,'REQUEST_INSTALL_PACKAGES');
    const launch = async () => {
      // A saved skin may replace the enabled launcher alias.
      const launcher = (await shell('cmd','package','resolve-activity','--brief','-a','android.intent.action.MAIN',
        '-c','android.intent.category.LAUNCHER',packageName)).trim().split(/\r?\n/).at(-1);
      assert(launcher.startsWith(packageName+'/'));
      await shell('am','start','-n',launcher);
    };
    await launch();
    await edge('U01','Checking',()=>until('unpaired baseline performs a cold-start check',()=>requests.some(row=>row.target==='/manifest.json')));
    await edge('U02','Idle',async()=>{
      await until('up-to-date state',()=>debugEvaluate('window.Android?.updateState() === "idle"'));
      assert(!requests.some(row=>row.target!== '/manifest.json'),'Up-to-date app requested an artifact');
    });
    const card = 'Update proof '+randomUUID();
    const body = 'original body '+randomUUID();
    const lookUp = 'JSON.parse(Android.listCards()).find(row=>row.name==='+JSON.stringify(card)+')?.id';
    const operationId = randomUUID();
    const created = await until('test card saved by the old app',()=>debugEvaluate(`(() => {
      if(!window.Android) return false;
      if (!(${lookUp})) {
        const request = {scope:Android.cardWriteScope(), operationId:${JSON.stringify(operationId)}, action:'create',
          path:${JSON.stringify(card)}, purpose:'update test', content:${JSON.stringify(body)}};
        if (JSON.parse(Android.submitCardWrite(JSON.stringify(request))).status !== 'created') return false;
      }
      return ${lookUp};
    })()`));
    result.cardId = created;
    const readCard = () => debugEvaluate(`(${lookUp}) && [${lookUp}, Android.readCard(${JSON.stringify(created)})]`);
    const oldCard = await readCard();
    assert.equal(oldCard[0],created);
    assert(oldCard[1].includes(body),'The old app did not persist the test card');
    assert.equal(await debugEvaluate('Android.setAppearance("skin","black_minimal")'),true);
    const readAppearance = () => debugEvaluate('JSON.parse(Android.loadAppearance()).skin.value');
    assert.equal(await readAppearance(),'black_minimal');
    result.dataBefore = {cardId:created,cardContent:oldCard[1],skin:'black_minimal'};
    await shell('am','force-stop',packageName);
    offered = true;
    const start = requests.length;
    await launch();
    await edge('U01','Checking',()=>until('cold start automatically requests the new manifest without a desktop',
      ()=>requests.slice(start).some(row=>row.target==='/manifest.json')));
    const waitForArtifact = target => until('app requests '+target,()=>requests.slice(start).find(row=>row.target===target));
    if(['patch','fallback'].includes(name)) await edge('U03','Patch',()=>waitForArtifact('/'+patchName));
    else await edge('U04','Full',()=>waitForArtifact(filename));
    if(name==='fallback') await edge('U05','Full',async()=>{
      const missing = await waitForArtifact('/'+patchName);
      assert.equal(missing.status,404);
      await waitForArtifact(filename);
    });
    if(name==='resume') {
      await edge('U07','Retry',async()=>{
        await until('first APK stream deliberately lost near 3%',()=>broke);
        await until('app reports interrupted download',()=>debugEvaluate('window.Android?.updateState() === "error"'));
      });
      await shell('am','force-stop',packageName);
      hold = false;
      const resuming = requests.length;
      await launch();
      await edge('U08','Checking',()=>until('reopened app fetched the manifest again',
        ()=>requests.slice(resuming).some(row=>row.target==='/manifest.json')));
      await edge('U04','Full',()=>until('reopened app resumed the APK from a nonzero byte offset',
        ()=>requests.slice(resuming).some(row=>row.target===filename&&row.status===206&&row.offset>0)));
    }
    if(name==='corrupt') {
      await edge('U10','Retry',async()=>{
        const wrongApk = await waitForArtifact(filename);
        assert.equal(wrongApk.status,200);
        assert.equal(wrongApk.contentLength,wrongApk.candidateLength);
        await until('same-length corrupt APK rejected',()=>debugEvaluate('window.Android?.updateState() === "error"'));
        assert.deepEqual(await readCard(),oldCard);
        assert.equal(await installed(previous),result.oldSha256);
        result.installationAfter = journal.installations.at(-1);
        assert.equal(result.installationAfter.uid,result.installationBefore.uid);
        assert.deepEqual(result.installationAfter.permissions,result.installationBefore.permissions);
        result.dataAfter = {cardId:oldCard[0],cardContent:(await readCard())[1],skin:await readAppearance()};
        assert.deepEqual(result.dataAfter,result.dataBefore);
        await shell('uiautomator','dump','/sdcard/reduction-update-e2e.xml');
        const xml = await shell('cat','/sdcard/reduction-update-e2e.xml');
        assert(!/新版本已下载|package="com\.(?:android|google\.android)\.(?:packageinstaller|permissioncontroller)"/.test(xml),
          'Corrupt APK opened an update or installer dialog');
      });
      result.status = 'passed';
      return;
    }
    await edge(name==='patch'?'U06':'U09','Ready',()=>until('app reports verified update ready',
      ()=>debugEvaluate('window.Android?.updateState() === "ready"'),120000));
    await edge('U14','Ready',async()=>{
      assert.equal(await debugEvaluate('Android.updateState()'), 'ready');
      await shell('uiautomator','dump','/sdcard/reduction-update-e2e.xml');
      const xml = await shell('cat','/sdcard/reduction-update-e2e.xml');
      assert(!xml.includes('新版本已下载，是否现在安装'), 'Downloaded update opened a modal prompt');
    });
    const openNativePrompt = () => tapButton('non-modal ready update indicator',({package:p,text,clickable,...attrs})=>
      p===packageName && clickable==='true' && (/updatePill$/.test(attrs['resource-id']) ||
        /^(?:可更新|Update ready)\b|^(?:可更新|软件更新)/i.test(attrs['content-desc'] || text)),30000);
    const tapSystemInstaller = async (labels) => {
      const button = await tapButton('Android system update confirmation',({package:p,text,clickable})=>
        /^(?:com\.(?:android|google\.android)\.(?:packageinstaller|permissioncontroller))$/.test(p) &&
        clickable==='true' && labels.test(text),60000);
      result.installerPackage = button.package;
    };
    let activityCount;
    if(name==='cancel') {
      activityCount = requests.filter(row=>row.target===filename).length;
      assert.equal(activityCount,1,'The first installation needs exactly one APK download');
      await edge('U11','Installing',async()=>{
        await openNativePrompt();
        await tapSystemInstaller(/^(取消|Cancel)$/i);
      });
      await edge('U12','Ready',async()=>{
        assert.equal(await installed(previous),result.oldSha256);
        await launch();
        await until('cancelled installation leaves the verified APK available on reopening',()=>debugEvaluate('window.Android?.updateState() === "ready"'));
        assert.equal(requests.filter(row=>row.target===filename).length,activityCount,'Reopening downloaded the APK again');
      });
    }
    await edge('U11','Installing',async()=>{
      if(name==='cancel') await tapButton('visible home update indicator after cancellation',({package:p,text,clickable,...attrs})=>
        p===packageName && clickable==='true' && (/updatePill$/.test(attrs['resource-id']) ||
          /^(?:可更新|Update ready)\b|^(?:可更新|软件更新)/i.test(attrs['content-desc'] || text)),30000);
      else await openNativePrompt();
      await tapSystemInstaller(/^(安装|更新|Install|Update)$/i);
    });
    await edge('U13','Installed',async()=>{
      await until('new package version installed',async()=>{
        const info = await shell('dumpsys','package',packageName);
        return new RegExp('versionCode='+next.code+'\\b').test(info);
      },90000);
      result.newSha256 = await installed(next);
      result.installationAfter = journal.installations.at(-1);
      assert.equal(result.installationAfter.uid,result.installationBefore.uid,'Upgrade changed the application UID');
      assert.deepEqual(result.installationAfter.permissions,result.installationBefore.permissions,'Upgrade changed permission grants');
      result.installAppOpAfter = await shell('appops','get',packageName,'REQUEST_INSTALL_PACKAGES');
      await shell('am','force-stop',packageName);
      await launch();
      const retained = await until('original card available after cold start',readCard);
      assert.deepEqual(retained,oldCard);
      assert.equal(await readAppearance(),'black_minimal');
      result.cardRetained = true;
      result.appearanceRetained = true;
      result.dataAfter = {cardId:retained[0],cardContent:retained[1],skin:await readAppearance()};
      assert.deepEqual(result.dataAfter,result.dataBefore);
    });
    const transport = requests.slice(start);
    if(name==='patch') {
      assert(transport.some(row=>row.target==='/'+patchName&&row.status===200));
      assert(!transport.some(row=>row.target===filename),'Full APK fallback hid a broken patch');
    } else if(name==='fallback') {
      const rejected = transport.findIndex(row=>row.target==='/'+patchName&&row.status===404);
      const full = transport.findIndex(row=>row.target===filename&&row.status===200);
      assert(rejected>=0&&full>rejected,'App did not fetch the full APK after the patch failure');
    } else if(name==='resume') {
      const cutoff = transport.find(row=>row.target===filename&&row.cutAt);
      const resumed = transport.find(row=>row.target===filename&&row.status===206&&row.offset>0);
      assert(resumed && cutoff && resumed.offset <= cutoff.cutAt,'Range requested bytes beyond the interrupted response');
      assert.equal(resumed.ifRange,'"'+next.sha256+'"','Resume did not bind the installed candidate to its server validator');
    } else {
      assert.equal(requests.filter(row=>row.target===filename).length,activityCount,'Retrying installation downloaded the verified APK twice');
    }
    result.status = 'passed';
  } catch (error) {
    result.status = 'failed';
    result.error = error.message;
    await shell('uiautomator','dump','/sdcard/reduction-update-e2e.xml').catch(()=>{});
    const xml = await shell('cat','/sdcard/reduction-update-e2e.xml').catch(()=>null);
    if(xml) await writeFile(path.join(evidence,name+'-window.xml'),xml);
    const log = await adb('logcat','-d','-t','500').catch(()=>null);
    if(log) await writeFile(path.join(evidence,name+'-logcat.txt'),log);
    throw error;
  } finally {
    result.requests = requests.slice();
    await save();
  }
}

try {
  await invoke('openssl',['req','-x509','-newkey','rsa:2048','-sha256','-noenc','-days','1','-subj','/CN=localhost',
    '-addext','subjectAltName=DNS:localhost','-keyout',path.join(work,'tls.key'),'-out',path.join(work,'tls.pem')]);
  const target = '/'+asset(versions[1]);
  let apk, corruptApk;
  server = createServer({key:await readFile(path.join(work,'tls.key')),cert:await readFile(path.join(work,'tls.pem'))},(req,res)=> {
    const row = {target:req.url, range:req.headers.range || null, ifRange:req.headers['if-range'] || null};
    requests.push(row);
    if(req.url==='/manifest.json') {
      const data = Buffer.from(JSON.stringify(manifest(versions[Number(offered)])));
      row.status=200; res.writeHead(200,{'Content-Type':'application/json','Content-Length':data.length,'Cache-Control':'no-store'}).end(data);
      return;
    }
    if(req.url==='/'+patchName && mode==='fallback') { row.status=404; res.writeHead(404).end(); return; }
    const data = req.url===target ? (mode==='corrupt' ? corruptApk : apk) : req.url==='/'+patchName ? patch : null;
    if(!data) { row.status=404; res.writeHead(404).end(); return; }
    if(hold) { row.status=503; res.writeHead(503).end(); return; }
    const tag = '"'+(req.url===target ? versions[1].sha256 : sha(patch))+'"';
    const range = /^bytes=(\d+)-(\d*)$/.exec(req.headers.range || '');
    const partial = Boolean(range && (!row.ifRange || row.ifRange===tag));
    const offset = partial ? Number(range[1]) : 0;
    if(offset>=data.length) { row.status=416; res.writeHead(416,{'Content-Range':'bytes */'+data.length}).end(); return; }
    const end = partial&&range[2] ? Math.min(data.length-1,Number(range[2])) : data.length-1;
    const headers = {'Content-Type':'application/octet-stream','Content-Length':end-offset+1,'Accept-Ranges':'bytes',ETag:tag};
    row.contentLength=end-offset+1;
    if(req.url===target) row.candidateLength=apk.length;
    if(partial) headers['Content-Range']='bytes '+offset+'-'+end+'/'+data.length;
    row.offset = offset; row.status = partial ? 206 : 200;
    res.writeHead(row.status,headers);
    if(mode==='resume'&&req.url===target&&!broke) {
      hold=true;
      row.cutAt = Math.floor(data.length*0.03);
      res.write(data.subarray(0,row.cutAt),()=>{ broke=true; res.destroy(); });
    } else res.end(data.subarray(offset,end+1));
  });
  server.listen(0,'127.0.0.1');
  await once(server,'listening');
  const port = server.address().port;
  await buildApks('https://localhost:'+port+'/manifest.json');
  apk = await readFile(versions[1].apk);
  corruptApk = Buffer.from(apk);
  corruptApk[corruptApk.length-1] ^= 1;
  patch = await readFile(path.join(work,patchName));
  journal.patch = {file:patchName,bytes:patch.length,sha256:sha(patch)};
  await startEmulator();
  for(const name of scenarios) await runScenario(name,port,target);
  if(scenarios.length===allScenarios.length) {
    // U15/U16 use the deterministic production-controller race tests, whose real events are read below.
    assert(process.env.REDUCTION_UPDATE_EVIDENCE_DIR, 'Set REDUCTION_UPDATE_EVIDENCE_DIR to the UpdateControllerTest report directory');
    const controller = JSON.parse(await readFile(path.join(process.env.REDUCTION_UPDATE_EVIDENCE_DIR,'controller.json'),'utf8'));
    journal.coverage = documented.machine.verifyCoverage([...journal.scenarios.map(row=>row.transitions), controller.transitions]);
  }
  journal.status = 'passed';
} catch(error) {
  journal.status = 'failed';
  journal.error = error.stack;
  process.exitCode = 1;
} finally {
  if (server) { server.closeAllConnections(); server.close(); }
  if (emulator) {
    if (adb) await adb('emu','kill').catch(()=>{});
    if (emulator.exitCode===null && emulator.signalCode===null) emulator.kill('SIGTERM');
    const timer = setTimeout(()=>emulator.kill('SIGKILL'),10000);
    try { await emulatorClosed; } catch {} finally { clearTimeout(timer); }
  }
  if (adbServer) {
    if (adbServer.exitCode===null && adbServer.signalCode===null) adbServer.kill('SIGTERM');
    const timer = setTimeout(()=>adbServer.kill('SIGKILL'),10000);
    try { await adbServerClosed; } catch {} finally { clearTimeout(timer); }
  }
  await rm(work,{recursive:true,force:true});
  await save();
  console.log(journal.status+' '+path.join(evidence,'report.json'));
  if(journal.error) console.error(journal.error);
}
