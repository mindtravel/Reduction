// One resident Windows development preview. Its Java child always owns the same loopback port.
import {spawn, spawnSync} from 'node:child_process';
import {createHash, randomUUID} from 'node:crypto';
import fs from 'node:fs';
import f from 'node:fs/promises';
import net from 'node:net';
import path from 'node:path';
import {fileURLToPath, pathToFileURL} from 'node:url';
import {setTimeout as delay} from 'node:timers/promises';
import {parseArgs} from 'node:util';

const script = fileURLToPath(import.meta.url);
const launcherRepo = path.resolve(path.dirname(script), '../..');
const port = 18881;
const url = 'http://127.0.0.1:' + port;
const state = path.join(process.env.LOCALAPPDATA, 'ReductionDevPreview');
const {values: args} = parseArgs({options: {
  source: {type:'string'}, profile: {type:'string'}, action: {type:'string', default:'start'},
  distribution: {type:'string'}, installation: {type:'string'}, java: {type:'string'},
  'no-open': {type:'boolean'}, resident: {type:'boolean'},
}});
const read = p => f.readFile(p, 'utf8');
const json = async p => JSON.parse((await read(p)).replace(/^\uFEFF/, ''));
const cfgFile = path.join(state, 'preview-settings.json');
const logFile = path.join(state, 'preview.log');
async function optional(p, reader) {
  try { return await reader(p); } catch (e) { if (e.code !== 'ENOENT') throw e; }
}
async function write(p, bytes) {
  await f.mkdir(path.dirname(p), {recursive:true});
  const tmp = p + '.' + randomUUID() + '.tmp';
  try { await f.writeFile(tmp, bytes); await f.rename(tmp, p); }
  finally { await f.rm(tmp, {force:true}); }
}
const cfg = await optional(cfgFile, json) ?? {};
const repo = await f.realpath(args.source ?? launcherRepo);
const profileTemplate = path.join(repo,'dev/local/profile-template');
function requireProfileTemplate() {
  const required = ['integrations.json','workflow/tools.json','workflow/workspaces.json','settings.json'];
  const missing = required.filter(rel => !fs.existsSync(path.join(profileTemplate,rel)));
  if (missing.length) throw Error('配置模板缺失：'+profileTemplate+' 缺少 '+missing.join('、')+
    '。请把 dev/local/profile-template.example 复制为 dev/local/profile-template 并填写凭据。');
  return profileTemplate;
}
let profile = args.profile ?? cfg.profile ?? (await optional(path.join(state, 'current-import-profile.txt'), read))?.trim() ?? 'desktop';
if (!/^[a-z0-9][a-z0-9_-]{0,62}$/i.test(profile)) throw Error('Invalid preview profile');
let home = path.join(state, profile);
const syncDesktop = cfg.preset === "desktop-snapshot";
const install = await optional(args.installation ?? path.join(process.env.LOCALAPPDATA,'Reduction','installation.json'), json);
const jdk = cfg.buildEnvironment?.JAVA_HOME ?? process.env.JAVA_HOME;
const java = args.java ?? cfg.java ?? (jdk ? path.join(jdk,'bin','java.exe') : 'java.exe');
const dist = path.resolve(args.distribution ?? path.join(repo,'platform/windows/build/install/reduction'));
const pipe = '\\\\.\\pipe\\reduction-dev-' + createHash('sha256').update(state.toLowerCase()).digest('hex').slice(0,20);
let snapshotReady = !syncDesktop;
let status = {url, source:repo, profile, phase:'starting', snapshotReady};
function info(phase, detail='') {
  status = {url, source:repo, profile, phase, detail, snapshotReady};
  console.log(new Date().toISOString(), phase, detail);
}
function run(command, argv, options={}) {
  return new Promise((resolve,reject) => {
    const p = spawn(command, argv, {cwd:repo, windowsHide:true, stdio:'inherit', ...options});
    p.once('error', reject);
    p.once('exit', (code, signal) => code === 0 ? resolve() : reject(Error(command + ' exited ' + (code ?? signal))));
  });
}
async function existing() {
  return new Promise((resolve,reject) => {
    const s = net.connect(pipe);
    let result = '';
    s.setTimeout(1500, () => s.destroy(Error('Preview supervisor timed out')));
    s.on('error', e => ['ENOENT','ECONNREFUSED'].includes(e.code) ? resolve(null) : reject(e));
    s.on('data', chunk => {result += chunk;});
    s.on('end', () => {try {resolve(JSON.parse(result));} catch(e){reject(e);}});
  });
}

async function checkProfile(directory = home, expected = profile) {
  const base = await f.realpath(state);
  const physical = p => path.join(base,path.relative(state,p)).toLowerCase();
  for (const p of [state,directory,path.join(directory,'data'),path.join(directory,'config')]) {
    const st = await f.lstat(p);
    if (!st.isDirectory() || st.isSymbolicLink() || (await f.realpath(p)).toLowerCase() !== physical(p))
      throw Error('Preview needs a local profile directory: '+p);
  }
  const receipt = await json(path.join(directory,'preview-profile.json'));
  if (receipt.schema !== 1 || receipt.status !== 'ready' || receipt.profile !== expected) throw Error('Invalid preview profile receipt');
  for (const rel of ['data/personal.sqlite3','data/personal.sqlite3-wal','data/personal.sqlite3-shm','config/settings-key.v1']) {
    const p = path.join(directory,rel), st = await optional(p,f.lstat);
    if (st && (!st.isFile() || st.isSymbolicLink() || (await f.realpath(p)).toLowerCase() !== physical(p))) throw Error('Invalid preview file: '+p);
  }
}
async function createProfile(importData) {
  const template = importData ? null : requireProfileTemplate();
  const compatible = spawnSync(java,['-cp',path.join(dist,'lib','*'),
    'com.mindtravel.reduction.app.desktophost.host.DesktopPreviewWorkspaces','--version'],{windowsHide:true,encoding:'utf8'});
  const distribution = compatible.status===0 && compatible.stdout.trim()==='preview-workspaces-v1' ? dist : await buildBackend();
  const argv = ['-cp',path.join(distribution,'lib','*'),'com.mindtravel.reduction.app.desktophost.host.DesktopPreviewProfile',home];
  if (importData) argv.push(install.DataDir,install.ConfigDir);
  await run(java,argv,template ? {env:{...process.env, REDUCTION_PROFILE_TEMPLATE:template}} : {});
}
const liveDir = path.join(state,'live-web');
const marker = 'reduction-preview-version.json';
const client = '<script>(()=>{const version=VERSION;let busy=false;setInterval(async()=>{if(busy)return;busy=true;try{const r=await fetch("/'+marker+'",{cache:"no-store"});if(r.ok&&(await r.json()).version!==version){if(document.querySelector("#openChief.active"))sessionStorage.setItem("rdPreviewTasks","1");location.reload();}}catch{}finally{busy=false;}},750);if(sessionStorage.getItem("rdPreviewTasks"))addEventListener("load",()=>{sessionStorage.removeItem("rdPreviewTasks");document.querySelector("#openChief")?.click();},{once:true});})();</script>';
let webInputs = new Set();
const hashes = new Map();
async function refreshWeb() {
  const entry = path.join(repo,'dev/build/assemble-web-assets.mjs');
  const build = await import(pathToFileURL(entry).href + '?v='+(await f.stat(entry)).mtimeMs);
  const {assets,inputs} = await build.collectWebAssets({root:repo});
  webInputs = new Set([...inputs,'dev/build/web-layout.json','dev/build/assemble-web-assets.mjs'].map(x=>x.replaceAll('\\','/')));
  const version = randomUUID();
  for(const [name,input] of assets) {
    const bytes = name === 'index.html' ? Buffer.from(input.toString().replace('</head>',client.replace('VERSION',JSON.stringify(version))+'</head>')) : input;
    const digest = createHash('sha256').update(bytes).digest('hex');
    if(hashes.get(name)!==digest) { await write(path.join(liveDir,name),bytes); hashes.set(name,digest); }
  }
  for(const name of hashes.keys()) if (!assets.has(name)) { await f.unlink(path.join(liveDir,name)); hashes.delete(name); }
  await write(path.join(liveDir,marker),JSON.stringify({version}));
  return version;
}
function buildEnv() {
  const env={...process.env};
  for(const [name,value] of Object.entries(cfg.buildEnvironment??{})) {
    for(const key of Object.keys(env)) if(key.toLowerCase()===name.toLowerCase()) delete env[key];
    env[name]=value;
  }
  return env;
}
async function syncBuildSource() {
  const mirror = path.join(cfg.buildCache ?? path.join(state,'compiler'),createHash('sha256').update(repo).digest('hex').slice(0,12));
  const root = path.join(mirror,'src');
  const manifest = path.join(mirror,'source-hashes.json');
  await f.mkdir(root,{recursive:true});
  const previous = await optional(manifest,json) ?? {};
  const select = [
    "import sys; from pathlib import Path",
    "sys.path.insert(0, 'dev/release')",
    "from source_archive import git, selected",
    "paths=git(Path.cwd(), 'ls-files','-co','-z','--exclude-standard').decode('utf-8').split(chr(0))",
    "sys.stdout.buffer.write(chr(0).join(p for p in paths if p and selected(p)).encode('utf-8'))",
  ].join('\n');
  const list=spawnSync(cfg.python ?? 'python',['-B','-c',select],{cwd:repo,encoding:'utf8',windowsHide:true,maxBuffer:16*1024*1024});
  if(list.error)throw list.error;
  if(list.status!==0)throw Error('Cannot select preview build inputs: '+list.stderr);
  const next={};
  for(const name of new Set(list.stdout.split('\0').filter(Boolean))) {
    const source=path.join(repo,name), target=path.join(root,name);
    const st=await optional(source,f.lstat);
    if(!st)continue; // A tracked path may be deleted in this worktree.
    if(!st.isFile()||st.isSymbolicLink())throw Error('Invalid source file: '+name);
    const bytes=await f.readFile(source);
    const hash=createHash('sha256').update(bytes).digest('hex');
    if(hash!==previous[name] || !fs.existsSync(target))await write(target,bytes);
    next[name]=hash;
  }
  for(const name of Object.keys(previous))if(!Object.hasOwn(next,name)) {
    const target=path.resolve(root,name);
    if(!target.startsWith(root+path.sep))throw Error('Invalid private build manifest');
    await f.rm(target,{force:true});
  }
  await write(manifest,JSON.stringify(next));
  return root;
}
async function buildBackend(){
  info('building','Compiling desktop changes');
  const cwd=await syncBuildSource();
  await run(process.env.ComSpec, ['/d','/c','gradlew.bat :platform:windows:installDist --console=plain'], {cwd,env:buildEnv()});
  return path.join(cwd,'platform/windows/build/install/reduction');
}
async function stage(distribution = dist) {
  const lib = path.join(distribution,'lib');
  await f.access(path.join(lib,'desktop.jar'));
  const target = path.join(state,'builds','watch-'+randomUUID(),'lib');
  await f.mkdir(path.dirname(target),{recursive:true});
  await f.cp(lib,target,{recursive:true,errorOnExist:true});
  return target;
}
let child, exited, activeLib;
async function stopChild() {
  if(!child) return;
  child.stdin.end();
  let timer;
  try {
    await Promise.race([exited,new Promise((_,reject)=>{timer=setTimeout(()=>reject(Error('Previous Java preview has not stopped')),30000);})]);
  } finally { clearTimeout(timer); }
  child = null;
}
async function startChild(lib) {
  const env={...process.env, ...cfg.runtimeEnvironment, REDUCTION_ROOT:repo};
  delete env.REDUCTION_WINDOWS_PACKAGE_ID;
  delete env.DEEPSEEK_API_KEY;
  delete env.REDUCTION_PREVIEW_DEEPSEEK_API_KEY;
  delete env.REDUCTION_DEV_DEEPSEEK_API_KEY;
  for(const [key,rel] of Object.entries({REDUCTION_CONFIG_DIR:'config',REDUCTION_DATA_DIR:'data',REDUCTION_TOOLS_DIR:'tools',REDUCTION_AUDIO_DIR:'audio',REDUCTION_CARD_READERS_DIR:'tools/card-readers',REDUCTION_CODEX_HOME:'home/codex',CODEX_HOME:'home/codex'})) env[key]=path.join(home,rel);
  if (install?.Library) for(const [name,rel] of Object.entries({REDUCTION_PYTHON:'python/python.exe',REDUCTION_NODE:'node/node.exe',REDUCTION_CARD_PANDOC:'pandoc/pandoc.exe'})){
    const p=path.join(path.dirname(install.Library),'card-runtime',rel); if(fs.existsSync(p)) env[name]??=p;
  }
  const bundle = install?.Library && path.dirname(install.Library);
  const shell = cfg.workspaceShell ?? (env.REDUCTION_WORKSPACE_SUPERVISOR
    ? path.dirname(env.REDUCTION_WORKSPACE_SUPERVISOR) : bundle && path.join(bundle,'shell'));
  const python = env.REDUCTION_WORKSPACE_PYTHON ?? (bundle && path.join(bundle,'card-runtime','python','python.exe'));
  if (!python || !shell || !path.isAbsolute(shell)) throw Error('Preview requires installed Windows Python and an absolute workspace shell directory');
  for (const file of [python,...['workspace_command.py','workspace_stage.py','ReductionWorkspace.exe','busybox.exe'].map(name=>path.join(shell,name))]) {
    if (!(await optional(file, p=>f.stat(p)))?.isFile()) throw Error('Missing preview workspace component: '+file);
  }
  env.REDUCTION_WORKSPACE_PYTHON=python;
  if (install?.Git) env.REDUCTION_GIT ??= install.Git;
  env.REDUCTION_WORKSPACE_SUPERVISOR=path.join(shell,'workspace_command.py');
  const socketDir=path.join(process.env.USERPROFILE,'.rd-sock');
  await f.mkdir(socketDir,{recursive:true});
  const cp=[liveDir,path.join(repo,'app/desktop-host/resources'),path.join(repo,'build/generated/skins/internal'),path.join(lib,'*')].join(path.delimiter);
  // Source-file mode keeps this development-only shutdown hook out of release builds.
  const owner = path.join(state,'toolchains','PreviewOwner.java');
  await write(owner, [
    'class PreviewOwner {',
    '  public static void main(String[] args) throws Exception {',
    '    Thread owner = new Thread(() -> {',
    '      try { while (System.in.read() != -1) {} } catch (java.io.IOException lostOwner) {}',
    '      System.exit(0);',
    '    }, "preview-owner");',
    '    owner.setDaemon(true); owner.start();',
    '    verifyWorkspace();',
    '    com.mindtravel.reduction.app.desktophost.host.DesktopPreviewWorkspaces.main(new String[]{System.getenv("REDUCTION_CONFIG_DIR")});',
    '    com.mindtravel.reduction.app.desktophost.DesktopEntryKt.main(args);',
    '  }',
    '  static void verifyWorkspace() throws Exception {',
    '    var root = java.nio.file.Files.createTempDirectory("reduction-preview-check-");',
    '    try {',
    '      var mount = new org.json.JSONObject().put("path",root.toString()).put("writable",false);',
    '      var request = new org.json.JSONObject().put("cwd",root.toString()).put("mounts",new org.json.JSONArray().put(mount))',
    '        .put("excluded",new org.json.JSONArray()).put("environment",new org.json.JSONObject()).put("timeoutMs",8000)',
    '        .put("argv",new org.json.JSONArray(java.util.List.of("/bin/sh","-c","printf preview-ready")));',
    '      var factory = new com.mindtravel.reduction.platform.windows.WindowsWorkspaceCommandSupervisorFactory();',
    '      var proc = factory.create(scope -> { throw new UnsupportedOperationException(scope); }).start();',
    '      try (var input = proc.getOutputStream()) {',
    '        input.write((request.toString()+System.lineSeparator()).getBytes(java.nio.charset.StandardCharsets.UTF_8)); input.flush();',
    '        if (!proc.waitFor(25,java.util.concurrent.TimeUnit.SECONDS)) throw new IllegalStateException("Preview workspace check timed out");',
    '        if (proc.exitValue()!=0) throw new IllegalStateException("Preview workspace check: "+new String(proc.getErrorStream().readAllBytes(),java.nio.charset.StandardCharsets.UTF_8));',
    '        var receipt=new org.json.JSONObject(new String(proc.getInputStream().readAllBytes(),java.nio.charset.StandardCharsets.UTF_8));',
    '        var output=new String(java.util.Base64.getDecoder().decode(receipt.getString("stdout")),java.nio.charset.StandardCharsets.UTF_8);',
    '        if (receipt.getInt("exitCode")!=0 || !receipt.getBoolean("treeExited") || !output.equals("preview-ready")) throw new IllegalStateException("Preview workspace command failed");',
    '        System.out.println("Preview workspace command verified (pid="+ProcessHandle.current().pid()+")");',
    '      } finally { if (proc.isAlive()) proc.destroyForcibly(); }',
    '    } finally { java.nio.file.Files.deleteIfExists(root); }',
    '  }',
    '}',
  ].join('\n'));
  child=spawn(java,['-Duser.home='+path.join(home,'home'),'-Djdk.net.unixdomain.tmpdir='+socketDir,'-Dfile.encoding=UTF-8','-Djava.net.preferIPv4Stack=true','-cp',cp,owner,String(port)],{cwd:repo,env,stdio:['pipe','inherit','inherit'],windowsHide:true});
  child.stdin.on('error', e=>{if(e.code!=='EPIPE')console.error(e.message);});
  const processStarted=child;
  let failed;
  exited=new Promise(resolve=>{
    processStarted.once('error',e=>{failed=e;resolve();});
    processStarted.once('exit',(code,signal)=>{failed=Error('Java preview exited '+(code??signal));resolve();});
  });
  for(let n=0;n<150;n++){
    if(failed)throw failed;
    try {
      const r=await fetch(url+'/'+marker,{signal:AbortSignal.timeout(700)});
      if(r.ok && (await r.json()).version){activeLib=lib;info('ready',url);return;}
    }catch{}
    await delay(300);
  }
  throw Error('Java preview startup timed out');
}
async function newDesktopSnapshot(lib) {
  const desktop = await json(args.installation ?? path.join(process.env.LOCALAPPDATA,'Reduction','installation.json'));
  if (!desktop.DataDir || !desktop.ConfigDir) throw Error('Desktop installation data and configuration paths are required');
  await checkProfile();
  const id = 'desktop-sync-' + randomUUID();
  const destination = path.join(state,id);
  const cp = ['-cp',path.join(lib,'*')];
  await run(java,[...cp,'com.mindtravel.reduction.app.desktophost.host.DesktopPreviewProfile','--snapshot',destination,desktop.DataDir,desktop.ConfigDir]);
  await checkProfile(destination,id);
  await run(java,[...cp,'com.mindtravel.reduction.app.desktophost.host.DesktopPreviewModelKeys',home,destination]);
  await run(java,[...cp,'com.mindtravel.reduction.app.desktophost.host.DesktopPreviewWorkspaces',path.join(destination,'config')]);
  return {id,destination};
}

function refreshRequest() {
  return new Promise((resolve,reject)=>{
    const socket=net.connect(pipe+'-refresh');
    let result='';
    socket.once('error',reject);
    socket.on('data',chunk=>{result+=chunk;});
    socket.once('end',()=>{
      try {
        const receipt=JSON.parse(result);
        if(!receipt.ok)throw Error(receipt.error || 'Desktop snapshot failed');
        resolve(receipt);
      } catch(error){reject(error);}
    });
  });
}

async function resident(){
  const server=net.createServer(s=>s.end(JSON.stringify(status)));
  await new Promise((resolve,reject)=>{server.once('error',reject);server.listen(pipe,resolve);});
  let watcher, timer, webTimer, working=false, backend=false;
  let webJob=Promise.resolve();
  const publishWeb=()=>webJob=webJob.catch(()=>{}).then(refreshWeb);
  let refreshServer, refreshJob;
  async function activateSnapshot(lib) {
    info('syncing desktop','Preparing an isolated copy of the installed desktop');
    const old={id:profile,directory:home,lib:activeLib};
    const next=await newDesktopSnapshot(lib);
    await stopChild();
    try {
      profile=next.id;home=next.destination;
      await startChild(lib);
      await publishWeb();
      await write(cfgFile,JSON.stringify({...cfg,source:repo,profile},null,2));
      snapshotReady=true;info('ready',url);
    } catch(error){
      await stopChild();
      profile=old.id;home=old.directory;
      if(old.lib)await startChild(old.lib);
      throw error;
    }
  }
  function refreshFromDesktop() {
    if(!refreshJob)refreshJob=(async()=>{
      while(working)await delay(200);
      working=true;
      try{
        await activateSnapshot(activeLib);
        return {ok:true,profile,url};
      } catch(error){
        info('snapshot failed',error.message);throw error;
      } finally {
        working=false;
        if(backend)timer=setTimeout(drain,250);
      }
    })().finally(()=>{refreshJob=null;});
    return refreshJob;
  }
  function queue(rel){
    const web=webInputs.has(rel)||rel.startsWith('app/desktop-host/resources/');
    const code=!web && (/(\.kt|\.java|\.kts|\.properties)$/.test(rel) || rel.includes('/resources/') || rel.startsWith('plugin/skin/') || rel.startsWith('plugin/harness/superagent/panel/ui/'));
    if(web) {
      clearTimeout(webTimer);
      webTimer=setTimeout(()=>publishWeb().catch(e=>console.error('Web update failed:',e.message)),180);
    }
    if(code) {
      backend=true;
      clearTimeout(timer);timer=setTimeout(drain,350);
    }
  }
  async function drain(){
    if(working)return;
    working=true;
    try{
      while(backend){
          backend=false;
          const built=await buildBackend();
          if(backend)continue;
          const next=await stage(built), previous=activeLib;
          await run(java,['-cp',path.join(next,'*'),'com.mindtravel.reduction.app.desktophost.host.DesktopPreviewWorkspaces',path.join(home,'config')]);
          await stopChild();
          try{await publishWeb();await startChild(next);}
          catch(e){await stopChild();if(previous)await startChild(previous);throw e;}
      }
    }catch(e){info('update failed',e.message);}
    finally{working=false;if(backend)timer=setTimeout(drain,250);}
  }
  try{
    await checkProfile();
    await new Promise((resolve,reject)=>{const s=net.createServer();s.once('error',reject);s.listen(port,'127.0.0.1',()=>s.close(resolve));});
    await f.mkdir(liveDir,{recursive:true});
    const canMap = fs.existsSync(path.join(dist,'lib','desktop.jar')) && spawnSync(java, [
      '-cp',path.join(dist,'lib','*'),'com.mindtravel.reduction.app.desktophost.host.DesktopPreviewWorkspaces',path.join(home,'config')
    ],{cwd:repo,windowsHide:true,stdio:'ignore'}).status===0;
    const probe=canMap && syncDesktop ? spawnSync(java,['-cp',path.join(dist,'lib','*'),
      'com.mindtravel.reduction.app.desktophost.host.DesktopPreviewProfile','--snapshot-version'],
      {cwd:repo,windowsHide:true,encoding:'utf8'}) : null;
    const snapshotApi = !syncDesktop || probe?.status===0 && probe.stdout.trim()==='desktop-snapshot-v1';
    const initialDist = canMap && snapshotApi ? dist : await buildBackend();
    await publishWeb();
    watcher=fs.watch(repo,{recursive:true},(_,name)=>{
      if(!name)return;
      const rel=name.toString().replaceAll('\\','/');
      if(!webInputs.has(rel) && /(^|\/)(\.git|\.gradle|\.cache|node_modules|out|build)(\/|$)/.test(rel.replace(/^dev\/build\//,'dev/')))return;
      if(!/(^|\/)(test|tests|androidTest|testFixtures)(\/|$)/.test(rel))queue(rel);
    });
    working=true;
    const lib=await stage(initialDist);
    await startChild(lib);
    if(syncDesktop){
      try { await activateSnapshot(lib); }
      catch(error) { info('snapshot failed',error.message); }
      refreshServer=net.createServer(socket=>{
        socket.on('error',()=>{});
        refreshFromDesktop().then(result=>socket.end(JSON.stringify(result)),
          error=>socket.end(JSON.stringify({ok:false,error:error.message})));
      });
      await new Promise((resolve,reject)=>{refreshServer.once('error',reject);refreshServer.listen(pipe+'-refresh',resolve);});
    }
    working=false;
    if(!syncDesktop || snapshotReady){backend=true;timer=setTimeout(drain,500);}
    await new Promise(resolve=>{for(const sig of ['SIGINT','SIGTERM'])process.once(sig,resolve);});
  }finally{refreshServer?.close();watcher?.close();clearTimeout(timer);clearTimeout(webTimer);await stopChild();server.close();}
}
if(!['start','status','init','import'].includes(args.action))throw Error('Choose start, status, init or import');
if(args.resident) await resident();
else if(args.action==='init'||args.action==='import') await createProfile(args.action==='import');
else {
  const live=await existing();
  if(live){if((args.action==='start'||args.source)&&live.source.toLowerCase()!==repo.toLowerCase()||args.profile&&live.profile!==profile)throw Error('Another preview source/profile owns '+url);
    if(syncDesktop && args.action==='start'){
      console.log(await refreshRequest());
      if(!args['no-open'])spawnSync('rundll32.exe',['url.dll,FileProtocolHandler',url],{windowsHide:true});
    } else console.log(live);}
  else if(args.action==='status')console.log('Stopped',url);
  else {
    await f.mkdir(state,{recursive:true});
    if(!fs.existsSync(home))await createProfile(false);
    await checkProfile();
    await write(cfgFile,JSON.stringify({...cfg,source:repo,profile},null,2));
    const fd=fs.openSync(logFile,'a');
    const p=spawn(process.execPath,[script,...process.argv.slice(2),'--resident'],{detached:true,windowsHide:true,stdio:['ignore',fd,fd]});
    fs.closeSync(fd);p.unref();
    let ready=false;
    for(let n=0;n<300;n++){
      await delay(500);
      if(p.exitCode!==null)break;
      const state=await existing();
      if(state?.phase==='snapshot failed')throw Error('Desktop snapshot failed. The previous preview profile was kept. See '+logFile);
      if(state && (!syncDesktop || state.snapshotReady) && ['ready','building','update failed'].includes(state.phase)){
        try{const r=await fetch(url+'/'+marker,{signal:AbortSignal.timeout(1200)});if(r.ok && (await r.json()).version){ready=true;break;}}catch{}
      }
    }
    if(!ready)throw Error('Preview has not become ready. See '+logFile);
    console.log(url);
    if(!args['no-open'])spawnSync('rundll32.exe',['url.dll,FileProtocolHandler',url],{windowsHide:true});
  }
}

