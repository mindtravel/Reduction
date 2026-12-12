import assert from 'node:assert/strict';
import {spawn,execFileSync} from 'node:child_process';
import {once} from 'node:events';
import {existsSync} from 'node:fs';
import {mkdir,mkdtemp,rm,writeFile} from 'node:fs/promises';
import {createRequire} from 'node:module';
import net from 'node:net';
import {DatabaseSync} from 'node:sqlite';
import os from 'node:os';
import path from 'node:path';
import {setTimeout as delay} from 'node:timers/promises';

const root=process.cwd();
const require=createRequire(path.join(root,'dev/checks/package.json'));
const puppeteer=require('puppeteer-core');
const java=process.env.JAVA_HOME ? path.join(process.env.JAVA_HOME,'bin','java') : 'java';
const desktopPlatform=process.platform==='win32'?'windows':'wsl';
const cp=[path.join(root,'platform',desktopPlatform,'build/install/reduction/lib/*'),
  path.join(root,'dev/checks/integration/desktop-windows/build/classes/kotlin/test')].join(path.delimiter);
const output=path.join(root,'platform',desktopPlatform,'build/reports/desktop-startup');
const sandbox=await mkdtemp(path.join(os.tmpdir(),'desktop-startup-'));
const samples=[];
const browser=await puppeteer.launch({headless:true,executablePath:process.env.REDUCTION_TEST_BROWSER ||
  process.env.CHROME_PATH || '/usr/bin/google-chrome',args:['--no-sandbox']});
async function until(fn,ms=20000) {
  const end=performance.now()+ms;
  do { if(await fn()) return; await delay(40); } while(performance.now()<end);
  throw Error('Timed out waiting for '+fn);
}
async function measure(workspaces) {
  const dir=await mkdtemp(path.join(sandbox,'profile-'));
  const data=path.join(dir,'data');
  const env={...process.env,REDUCTION_ROOT:root,REDUCTION_CONFIG_DIR:path.join(dir,'config'),
    REDUCTION_DATA_DIR:data,REDUCTION_TOOLS_DIR:path.join(dir,'tools'),REDUCTION_STARTUP_METRICS:'1'};
  const args=['-Duser.home='+dir,'-cp',cp];
  execFileSync(java,[...args,'com.mindtravel.reduction.checks.desktopwindows.startup.DesktopStartupFixture',dir,String(workspaces)],{env});
  // This old-format ledger would require conversion if the legacy harness were opened.
  if(workspaces) await writeFile(path.join(data,'agent-runs.json'),'[]');
  const probe=net.createServer();
  probe.listen(0,'127.0.0.1'); await once(probe,'listening');
  const port=probe.address().port;
  await new Promise(resolve=>probe.close(resolve));
  const origin='http://127.0.0.1:'+port;
  const page=await browser.newPage();
  await page.setCacheEnabled(false);
  await page.setRequestInterception(true);
  let painted;
  page.on('request',req=>{
    if(req.url()===origin+'/startup/painted') painted=req;
    else void req.continue();
  });
  let log='';
  const start=performance.now();
  const host=spawn(java,[...args,'com.mindtravel.reduction.app.desktophost.DesktopEntryKt',String(port)],{env,stdio:['ignore','pipe','pipe']});
  host.stdout.on('data',chunk=>{log+=chunk;});host.stderr.on('data',chunk=>{log+=chunk;});
  const exited=once(host,'exit');
  const db=path.join(data,'native-runtime/workspace-bindings.sqlite3');
  try {
    await until(async()=>{ try {return (await fetch(origin+'/index.html',{signal:AbortSignal.timeout(400)})).ok;}catch{return false;} });
    const httpMs=performance.now()-start;
    const navigationMs=performance.now()-start;
    await page.goto(origin,{waitUntil:'domcontentloaded'});
    await page.waitForFunction(()=>performance.getEntriesByName('first-contentful-paint').length>0);
    const paintMs=navigationMs+await page.evaluate(()=>performance.getEntriesByName('first-contentful-paint')[0].startTime);
    await until(()=>!!painted);
    assert(!existsSync(db),'Workspace registry opened before paint acknowledgement');
    assert(!existsSync(path.join(data,'harness.sqlite3')),'Legacy ledger opened on the first screen');
    assert(!/DesktopStartup (refresh|wake|legacyActivity|createSelectedHarness) /.test(log),'Task backend entered the first-screen path');
    await painted.continue();
    await until(()=>log.includes('DesktopStartup startWorkspaceNotifications '));
    assert(existsSync(db),'Workspace recovery did not open its real registry');
    const registry=new DatabaseSync(db,{readOnly:true});
    registry.exec('PRAGMA busy_timeout=5000'); // Recovery writers may briefly hold the registry after first paint.
    try {
      const rows=registry.prepare('SELECT project FROM native_workspace_binding WHERE active=1 ORDER BY project').all();
      assert.deepEqual(rows.map(r=>r.project),['personal',...Array.from({length:workspaces},(_,n)=>'project-'+(n+1))]);
      const machines=registry.prepare('SELECT state_directory FROM native_workspace_machine').all();
      assert.equal(machines.length,workspaces+1);
      for(const {state_directory} of machines){
        const folder=path.join(data,'native-runtime','superagent-workspaces',state_directory);
        await until(()=>['orchestrator.sqlite','sessions.sqlite'].every(file=>existsSync(path.join(folder,file))));
      }
    } finally { registry.close(); }
    await delay(3100);
    const phases=[...log.matchAll(/DesktopStartup (\w+) startNs=(\d+) elapsedNs=(\d+)/g)].map(m=>({name:m[1],ms:Number(m[3])/1e6}));
    for(const name of ['construct','refresh','wake','createSelectedHarness','startWorkspaceNotifications'])
      assert.equal(phases.filter(p=>p.name===name).length,1,'Unexpected count for '+name);
    assert(!phases.some(p=>['periodicRefresh','periodicWake','legacyActivity'].includes(p.name)),'Idle scan or legacy activity initialization');
    return {workspaces,httpMs,paintMs,phases};
  } catch(error) { console.error(log.slice(-5000)); throw error; }
  finally { await page.close();host.kill();await exited; }
}
try {
  for(let i=0;i<3;i++) for(const count of [0,4]) samples.push(await measure(count));
  const median=values=>values.sort((a,b)=>a-b)[1];
  const summary=[0,4].map(workspaces=>{
    const group=samples.filter(s=>s.workspaces===workspaces);
    return {workspaces,httpMs:median(group.map(s=>s.httpMs)),paintMs:median(group.map(s=>s.paintMs)),
      constructMs:median(group.map(s=>s.phases.find(p=>p.name==='construct').ms))};
  });
  console.log(JSON.stringify(summary));
  for(const s of summary){
    assert(s.constructMs<=6000,'Desktop constructor exceeded 6 s');
    assert(s.httpMs<=10000,'HTTP readiness exceeded 10 s');
    assert(s.paintMs<=12000,'First paint exceeded 12 s');
  }
  assert(summary[1].paintMs-summary[0].paintMs<=2000,'Four workspaces added more than 2 s before paint');
} finally {
  await mkdir(output,{recursive:true});await writeFile(path.join(output,'samples.json'),JSON.stringify(samples,null,2));
  await browser.close();await rm(sandbox,{recursive:true,force:true});
}
