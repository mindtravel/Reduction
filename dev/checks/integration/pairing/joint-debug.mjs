import {repositoryRoot} from '../../support/repository.cjs';
// One Windows entry point for a fresh build, isolated desktop, physical USB phone and their real sync codec.
import assert from 'node:assert/strict';
import {createHash, randomUUID} from 'node:crypto';
import {spawn} from 'node:child_process';
import {createReadStream} from 'node:fs';
import fs from 'node:fs/promises';
import path from 'node:path';
import {fileURLToPath} from 'node:url';
import {checkJointSync} from './joint-sync.mjs';

const repo = repositoryRoot(import.meta.url);
const cli = process.argv.slice(2);
let configPath = fileURLToPath(new URL('./joint-debug.json', import.meta.url)), reuse = false, stop = false, only, buildId;
while (cli.length) {
  const option = cli.shift();
  if (option === '--reuse-build') reuse = true;
  else if (option === '--build' && cli.length) buildId=cli.shift();
  else if (option === '--stop') stop = true;
  else if (option === '--config' && cli.length) configPath = path.resolve(cli.shift());
  else if (option === '--only' && cli.length) only = cli.shift().split(',');
  else throw Error('Usage: node dev/checks/integration/pairing/joint-debug.mjs [--config file] [--reuse-build | --build id] [--only check,check] [--stop]');
}
assert(!(buildId && reuse),'Select a build ID or reuse the current build');
if(buildId) assert(/^[\w-]+$/.test(buildId),'Build ID must be the name of a verified sibling build');
const cfg = JSON.parse(await fs.readFile(configPath,'utf8'));
const known = ['frontend','windows-logo','android-runtime','android-logo','usb-link','two-way-sync'];
function displayLocalTime() {
  return new Date().toLocaleTimeString('zh-CN',{hour12:false});
}
const selected = only || cfg.checks;
assert(cfg.schema === 1 && Array.isArray(selected) && selected.length &&
  selected.every(id => known.includes(id)) && new Set(selected).size === selected.length, 'Invalid checks in joint-debug configuration');
assert.equal(cfg.connection.transport,'usb-reverse');
for (const value of [cfg.connection.windowsPort,cfg.connection.phonePort]) {
  assert(Number.isInteger(value) && (value===0 || (value>=1024 && value<=65535)), 'Invalid USB link port');
}
assert(Number.isInteger(cfg.connection.requestTimeoutMs) && cfg.connection.requestTimeoutMs>0 && cfg.connection.requestTimeoutMs<=120000);
const expand = value => value.replace(/%([^%]+)%/g, (_, key) => {
  assert(process.env[key], 'Missing path environment variable ' + key);
  return process.env[key];
});
const work = path.resolve(expand(cfg.workspace));
const lockPath=path.join(work,'joint-debug.lock');
if (stop) {
  const owner=await fs.readFile(lockPath,'utf8').then(JSON.parse).catch(error=>{
    if (error.code==='ENOENT') return null;
    throw error;
  });
  if (owner) {
    assert(/^[\w-]+$/.test(owner.run) && Number.isInteger(owner.pid),'Invalid run lock');
    process.kill(owner.pid,0); // Check liveness; only the owning runner acts on the request.
    const dir=path.join(work,'runs',owner.run);
    await fs.writeFile(path.join(dir,'stop.request'),'stop\n');
    console.log('Stop requested. Cleanup is recorded in',path.join(dir,'report.json'));
  } else console.log('No joint debug run is active.');
  process.exit(0);
}
const runId = new Date().toISOString().replace(/[:.]/g,'-') + '-' + randomUUID().slice(0,8);
const output = path.join(work,'runs',runId);
await fs.mkdir(output,{recursive:true});
const report = {schema:1, startedAt:new Date().toISOString(),config:configPath,checks:selected,stages:[],status:'running'};
const reportPath = path.join(output,'report.json');
const save = async (file, value) => {
  const temp=file+'.'+runId+'.tmp';
  await fs.writeFile(temp,JSON.stringify(value,null,2) + '\n');
  await fs.rename(temp,file);
};
await save(reportPath,report);
console.log('Joint debug:',output);
const profile = cfg.windows, android = cfg.android;
const powershell = expand(profile.powershell), java = expand(profile.java);
const environment = {...process.env, CHROME_PATH:expand(profile.browser), REDUCTION_TEST_BROWSER:expand(profile.browser),
  REDUCTION_TEST_JAVA:java, REDUCTION_TEST_PYTHON:expand(profile.python)};
const deviceEnv = {...environment, ADB_LIBUSB:android.usbBackend === 'libusb' ? '1' : '0'};
const adbPath = expand(android.adb), port = String(android.port);
const packageId = 'com.mindtravel.deepseekassistant.debug', testId = packageId + '.test';
let serial, build, artifacts, appHash, testHash, installedTestHere = false;
let activeLog, activeStage, interrupted, unwinding = false;
let voiceBaseline, phoneTouched = false, cleaningPhone=false;
function stopTree(child) {
  if (!child?.pid || child.exitCode!==null || child.signalCode!==null) return;
  if (process.platform==='win32') {
    const killer=spawn('taskkill.exe',['/PID',String(child.pid),'/T','/F'],{stdio:'ignore',windowsHide:true});
    killer.once('error',()=>child.kill());
  } else child.kill('SIGTERM');
}
function requestStop(signal) {
  if (interrupted || unwinding) return;
  interrupted=signal; report.interrupted=signal;
  console.log('Stopping after the current step and verifying cleanup.');
  // Allow owning fixtures to run their finally blocks. For phone UI work, ending the debug
  // process releases instrumentation and lets the host command return through its normal cleanup.
  if (serial && phoneTouched && !cleaningPhone && ['android-runtime','android-logo','two-way-sync'].includes(activeStage)) {
    const child=spawn(adbPath,['-P',port,'-s',serial,'shell','am','force-stop','--user','current',packageId],
      {env:deviceEnv,stdio:'ignore',windowsHide:true});
    child.on('error',()=>{});
  }
}
for (const signal of ['SIGINT','SIGTERM']) process.on(signal,()=>requestStop(signal));

function run(exe, args, {env=environment, silent=false, timeout=900_000} = {}) {
  return new Promise((resolve,reject) => {
    const child = spawn(exe,args,{cwd:repo,env,windowsHide:true,stdio:['ignore','pipe','pipe']});
    let tail = '', stderr = '', timedOut = false;
    const timer = setTimeout(()=>{ timedOut=true; stopTree(child); },timeout);
    for (const [stream, isError] of [[child.stdout,false],[child.stderr,true]]) {
      stream.setEncoding('utf8');
      stream.on('data',chunk=>{
        if (!silent && activeLog) activeLog.write(chunk);
        if (isError) stderr=(stderr+chunk).slice(-8000);
        else tail=(tail+chunk).slice(-262144);
      });
    }
    child.once('error',error=>{clearTimeout(timer); reject(error);});
    child.once('close',code=>{
      clearTimeout(timer);
      if (code === 0 && !timedOut) resolve(tail);
      else reject(Error(path.basename(exe) + (timedOut?' timed out':' exited ' + code) +
        (silent ? '' : '\n' + (stderr || tail).trim().slice(-1500))));
    });
  });
}
const usb = (args,opts={}) => run(adbPath,['-P',port,'-s',serial,...args],{env:deviceEnv,...opts});
const guard = (mode, state, owned=false) => run(process.execPath,['dev/checks/platform/android/android-voice-guard.mjs',
  mode,'--adb',adbPath,'--port',port,'--serial',serial,'--package',packageId,'--state',state,
  ...(owned?['--cleanup-owned']:[])]);
const digest = async file => {
  const hash = createHash('sha256');
  for await (const chunk of createReadStream(file)) hash.update(chunk);
  return hash.digest('hex');
};
const readJson = async file => JSON.parse((await fs.readFile(file,'utf8')).replace(/^\uFEFF/,''));
async function stage(id, action) {
  const dir=path.join(output,id);
  await fs.mkdir(dir);
  const item={id,status:'running',startedAt:new Date().toISOString(),log:id+'/run.log'};
  activeStage=id;
  report.stages.push(item);
  await save(reportPath,report);
  console.log(displayLocalTime(),'Starting',id);
  const start=Date.now();
  const handle=await fs.open(path.join(dir,'run.log'),'wx');
  const log=handle.createWriteStream();
  activeLog=log;
  try {
    const evidence=await action(dir);
    item.evidence=evidence ? path.relative(output,evidence).split(path.sep).join('/') : undefined;
    item.status='passed';
  } catch (error) {
    item.status='failed'; item.error=error.message;
    log.write(error.message+'\n');
  } finally {
    activeLog=null;
    await new Promise(resolve=>{log.once('close',resolve);log.end();});
    item.durationMs=Date.now()-start;
    item.finishedAt=new Date().toISOString();
    await save(reportPath,report);
    console.log(id,item.status);
  }
  return item.status==='passed';
}
const ps = (script, args) => run(powershell,['-NoProfile','-File',path.join(repo,script),...args]);
const wsl = args => run('wsl.exe',['-d',cfg.build.distribution,'--exec',...args]);
const posix = async value => (await wsl(['wslpath','-a',value])).trim();
async function selectBuild() {
  const pointer=path.join(work,'current.json');
  let id = buildId || runId;
  if (reuse) {
    id=(await readJson(pointer)).id;
    assert(/^[\w-]+$/.test(id),'Invalid build ID in current.json');
  }
  build=path.join(work,'builds',id);
  if(!reuse && !buildId){
    await fs.mkdir(path.dirname(build),{recursive:true});
    const source=(await posix(repo)).replace(/\/$/,'');
    await wsl(['bash',source+'/dev/checks/integration/pairing/build-joint-debug.sh',await posix(build),source]);
  }
  artifacts={app:path.join(build,'android/app.apk'),test:path.join(build,'android/test.apk'),lib:path.join(build,'desktop/lib')};
  const manifest=await readJson(path.join(build,'manifest.json'));
  assert(manifest.schema===1 && manifest.status==='verified' && /^[a-f0-9]{64}$/.test(manifest.sourceVersion),'Invalid build receipt');
  assert.equal(manifest.android.app.package,packageId);
  assert.equal(manifest.android.test.targetPackage,packageId);
  assert.deepEqual(manifest.android.app.certificateSha256,manifest.android.test.certificateSha256);
  [appHash,testHash]=await Promise.all([digest(artifacts.app),digest(artifacts.test)]);
  assert.equal(appHash,manifest.android.app.sha256);
  assert.equal(testHash,manifest.android.test.sha256);
  const files=await fs.readdir(artifacts.lib);
  assert.deepEqual(files.map(name=>'desktop/lib/'+name).sort(),Object.keys(manifest.desktop.files).sort());
  for(const name of files) assert.equal(await digest(path.join(artifacts.lib,name)),manifest.desktop.files['desktop/lib/'+name],name);
  assert.equal(manifest.desktop.jarSha256,manifest.desktop.files['desktop/lib/desktop.jar']);
  report.build={id,reused:reuse || Boolean(buildId),sourceVersion:manifest.sourceVersion,appSha256:appHash,testSha256:testHash,desktopJarSha256:manifest.desktop.jarSha256};
  environment.REDUCTION_TEST_LIBRARY=artifacts.lib;
  if(!reuse) await save(pointer,{id});
  return path.join(build,'manifest.json');
}
async function checkUsb(dir) {
  await run(adbPath,['-P',port,'start-server'],{env:deviceEnv});
  const deviceList=await run(adbPath,['-P',port,'devices','-l'],{env:deviceEnv,silent:true});
  serial=android.serial==='auto-usb'
    ? (await run(adbPath,['-P',port,'-d','get-serialno'],{env:deviceEnv,silent:true}).catch(()=>'' )).trim()
    : android.serial;
  const entries=deviceList.split(/\r?\n/).map(line=>line.trim().split(/\s+/));
  const row=entries.find(cols=>cols[0]===serial && cols[1]==='device');
  assert(row && (row.some(col=>col.startsWith('usb:')) || android.serial==='auto-usb') && !/^emulator-|:|\._adb/.test(serial),
    'An authorized physical USB phone is required. Unlock the phone and allow USB debugging.');
  assert.notEqual((await usb(['shell','getprop','ro.kernel.qemu'])).trim(),'1');
  const info={manufacturer:(await usb(['shell','getprop','ro.product.manufacturer'])).trim(),
    model:(await usb(['shell','getprop','ro.product.model'])).trim(),sdk:(await usb(['shell','getprop','ro.build.version.sdk'])).trim()};
  report.device=info;
  const user=(await usb(['shell','am','get-current-user'])).trim();
  assert(/^\d+$/.test(user));
  const result=path.join(dir,'device.json'); await save(result,info); return result;
}
async function preparePackages(dir) {
  const user=(await usb(['shell','am','get-current-user'])).trim();
  assert(/^\d+$/.test(user));
  const state=path.join(dir,'voice.json');
  await guard('before',state);
  voiceBaseline=state;
  for (const [id,apk,hash] of [[packageId,artifacts.app,appHash],[testId,artifacts.test,testHash]]) {
    if (id===testId && !selected.some(check=>check==='android-logo' || check==='two-way-sync')) continue;
    const sig=await run(expand(android.aapt),['dump','badging',apk],{silent:true});
    assert(sig.startsWith("package: name='"+id+"'"),'Unexpected APK identity');
    async function installedHash() {
      const packages=await usb(['shell','pm','list','packages','--user',user,id],{silent:true});
      if(!packages.split(/\r?\n/).includes('package:'+id)) return null;
      const where=await usb(['shell','pm','path','--user',user,id],{silent:true});
      const base=where.split(/\r?\n/).find(line=>/^package:\/data\/app\/[\w~.=/+-]+\/base\.apk$/.test(line));
      assert(base,'Could not locate installed base APK');
      return (await usb(['shell','sha256sum',base.slice(8)],{silent:true})).split(/\s+/)[0];
    }
    const before=await installedHash();
    if(before!==hash) {
      if(id===testId && before) throw Error('A different instrumentation package is installed. Finish its run before starting this one.');
      console.log('Installing',id,'on',report.device.model);
      if (interrupted) throw Error('Cancelled before installation');
      phoneTouched=true;
      if(id===testId && !before) installedTestHere=true;
      const reply=await usb(['install','-r',...(id===testId?['-t']:[]),'--user',user,apk]);
      assert(/^Success\s*$/m.test(reply),'Package installer did not report success');
      assert.equal(await installedHash(),hash,'Installed APK mismatch');
    }
  }
  return voiceBaseline;
}
const isPhoneCheck=id=>['usb-link','android-runtime','android-logo','two-way-sync'].includes(id);
let lock;
try { lock=await fs.open(lockPath,'wx'); }
catch(error){
  if(error.code!=='EEXIST') throw error;
  const owner=await readJson(lockPath).catch(()=>null);
  throw Error('Joint debug lock already exists: ' + lockPath + (owner ? ' (PID '+owner.pid+', run '+owner.run+')' : ''));
}
await lock.writeFile(JSON.stringify({pid:process.pid,run:runId}));
const stopMonitor=setInterval(()=>fs.access(path.join(output,'stop.request')).then(()=>requestStop('stop.request')).catch(()=>{}),400);
stopMonitor.unref();
const checkPaths={
  'usb-link': async dir=>{
    await checkJointSync({adb:args=>usb(args,{timeout:30000}),java,library:artifacts.lib,output:dir,connection:cfg.connection,linkOnly:true});
    return path.join(dir,'report.json');
  },
  frontend: async dir=>{
    const dest=path.join(dir,'evidence');
    await run(process.execPath,['dev/checks/integration/ui-pipeline.mjs','--output',dest]);
    const file=path.join(dest,'report.json'); assert.equal((await readJson(file)).status,'passed'); return file;
  },
  'windows-logo': async dir=>{
    const dest=path.join(dir,'evidence');
    await ps('dev/checks/platform/windows/skin-logo-windows.ps1',['-LibraryPath',artifacts.lib,'-OutputDirectory',dest,'-JavaExe',java,
      ...(profile.shellDirectory?['-ShellDirectory',expand(profile.shellDirectory)]:[])]);
    const file=path.join(dest,'report.json'); assert.equal((await readJson(file)).status,'passed'); return file;
  },
  'android-runtime': async dir=>{
    await ps('dev/checks/platform/android/android-device-sample.ps1',['-AdbPath',adbPath,'-AdbPort',port,'-Serial',serial,'-AaptPath',expand(android.aapt),
      '-ApkSignerJar',expand(android.apksigner),'-JavaPath',java,'-ApkPath',artifacts.app,'-ApkSha256',appHash,'-PackageName',packageId,
      '-ActivityName','com.mindtravel.reduction.platform.android.ui.activity.MainActivity','-OutputDirectory',dir,
      '-LaunchTimeoutSeconds',String(android.contentTimeoutSeconds),'-SampleOnly']);
    const runs=(await fs.readdir(dir,{withFileTypes:true})).filter(entry=>entry.isDirectory());
    assert.equal(runs.length,1); const file=path.join(dir,runs[0].name,'evidence.json');
    assert.equal((await readJson(file)).status,'passed');return file;
  },
  'android-logo': async dir=>{
    const dest=path.join(dir,'evidence');
    await run(expand(profile.python),['dev/checks/platform/android/ui-webview.py','--case','skin-appearance','--installed-usb','--serial',serial,
      '--adb',adbPath,'--adb-port',port,'--apk',artifacts.app,'--test-apk',artifacts.test,'--output',dest]);
    const file=path.join(dest,'report.json'); const data=await readJson(file); assert.equal(data.status,'passed');
    assert(data.samples.length>=5 && data.samples.every(sample=>sample.logo),'Missing actual header captures'); return file;
  },
  'two-way-sync': async dir=>{
    await checkJointSync({adb:args=>usb(args,{silent:true,timeout:250000}),java,library:artifacts.lib,output:dir,connection:cfg.connection});
    return path.join(dir,'report.json');
  }
};
try {
  const built=await stage('build',selectBuild);
  // The phone and desktop UI own their windows while each check runs. Preserve the requested order.
  let phoneReady, packagesReady;
  for (const id of selected) {
    const phoneCheck=isPhoneCheck(id);
    if (interrupted) { report.stages.push({id,status:'blocked',reason:interrupted}); continue; }
    if (built && phoneCheck && phoneReady===undefined) phoneReady=await stage('usb',checkUsb);
    if (!built || (phoneCheck && !phoneReady)) { report.stages.push({id,status:'blocked',reason:built?'usb':'build'}); continue; }
    if (interrupted) { report.stages.push({id,status:'blocked',reason:interrupted}); continue; }
    if (!phoneCheck || id==='usb-link') { await stage(id,checkPaths[id]); continue; }
    if (packagesReady===undefined) packagesReady=await stage('packages',preparePackages);
    if (!packagesReady || interrupted) { report.stages.push({id,status:'blocked',reason:interrupted || 'packages'}); continue; }
    let voiceClosed=true;
    await stage(id,async dir=>{
      const state=path.join(dir,'voice-lifecycle.json');
      await guard('before',state);
      phoneTouched=true;
      try { return await checkPaths[id](dir); }
      finally {
        cleaningPhone=true;
        try { await guard('after',state,true); }
        catch(error) { voiceClosed=false; throw error; }
        finally { cleaningPhone=false; }
      }
    });
    if (!voiceClosed) phoneReady=false;
  }
  if (!interrupted && selected.includes('android-logo') && selected.includes('windows-logo')) {
    const ids = ['android-logo','windows-logo'];
    if (ids.every(id => report.stages.some(s=>s.id===id && s.status==='passed'))) {
      await stage('joint-logo',async dir=>{
        await run(expand(profile.python),['dev/checks/integration/pairing/joint-logo.py',
          ...ids.map(id=>path.join(output,id,'evidence')),dir]);
        return path.join(dir,'report.json');
      });
    } else report.stages.push({id:'joint-logo',status:'blocked',reason:'Both client screenshots are required'});
  }
} finally {
  unwinding=true;
  clearInterval(stopMonitor);
  if(installedTestHere) await stage('cleanup-test-package',async()=>{
    // Only remove the instrumentation installed by this run if its bytes still match.
    const present=(await usb(['shell','pm','list','packages',testId],{silent:true})).split(/\r?\n/).includes('package:'+testId);
    if(!present) return;
    const base=(await usb(['shell','pm','path',testId],{silent:true})).trim().replace(/^package:/,'');
    assert(/^\/data\/app\/[\w~.=/+-]+\/base\.apk$/.test(base));
    assert.equal((await usb(['shell','sha256sum',base],{silent:true})).split(/\s+/)[0],testHash);
    assert(/^Success\s*$/m.test(await usb(['uninstall',testId])));
    assert(!(await usb(['shell','pm','list','packages',testId],{silent:true})).split(/\r?\n/).includes('package:'+testId));
  });
  if(voiceBaseline) await stage('cleanup-microphone',async()=>{
    await guard('after',voiceBaseline,phoneTouched);
    return voiceBaseline;
  });
  report.status=!interrupted && report.stages.every(s=>s.status==='passed')?'passed':'failed';
  report.finishedAt=new Date().toISOString();
  await save(reportPath,report);
  await lock.close(); await fs.unlink(lockPath);
}
console.log(report.status.toUpperCase(),reportPath);
if(report.status!=='passed') process.exitCode=1;
