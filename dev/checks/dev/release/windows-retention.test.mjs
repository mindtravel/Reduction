import test from 'node:test';
import assert from 'node:assert/strict';
import {createHash} from 'node:crypto';
import {existsSync, mkdirSync, mkdtempSync, rmSync, writeFileSync} from 'node:fs';
import {tmpdir} from 'node:os';
import {join, resolve} from 'node:path';
import {execFileSync} from 'node:child_process';
import {fileURLToPath} from 'node:url';
import {readDocumentedMachine} from '../../support/model/documented-machine.mjs';

const root = fileURLToPath(new URL('../../../../', import.meta.url));
const diagram = await readDocumentedMachine(resolve(root,'docs/dev/release-workflow.md'), {
  section:'Windows 旧程序包回收', labels:{WR01:'受保护或归属不明', WR02:'旧包归属已确认',
    WR03:'校验通过并移除', WR04:'校验或移除失败'}
});
const sha = s=>createHash('sha256').update(s).digest('hex');

test('WR01–WR04 only retire verified, unused copies after a sealed activation', {skip:process.platform!=='win32'}, t=>{
  const home = mkdtempSync(join(tmpdir(),'retention-'));
  t.after(()=>rmSync(home,{recursive:true,force:true}));
  const install = join(home,'Reduction-beta');
  const env = {...process.env,LOCALAPPDATA:home};
  delete env.PSModulePath;
  const shell = (...args)=>execFileSync('powershell.exe',['-NoProfile','-NonInteractive','-ExecutionPolicy','Bypass',...args],
    {env,encoding:'utf8',input:JSON.stringify(records)});
  const records = [];
  function bundle(n,code=n) {
    const id='1.0.'+n+'-'+String(n).padStart(32,'0');
    const dir=join(install,'bundles',id);
    const files={};
    for(const [name,data] of Object.entries({'release-id.txt':id,'lib/desktop.jar':'java','shell/ReductionPet.exe':'shell','card-runtime/helper':'ok'})){
      mkdirSync(resolve(dir,name,'..'),{recursive:true});
      writeFileSync(join(dir,name),data);files[name]=sha(data);
    }
    const manifest=JSON.stringify({schema:2,channel:'beta',releaseId:id,sourceVersion:sha(id),
      personalLibraryRecovery:1,publicRelayRecovery:1,files});
    writeFileSync(join(dir,'release-manifest.json'),manifest);
    const record={releaseId:id,manifestSha256:sha(manifest),code};
    records.push(record);
    return {id,dir,record,cache:join(install,'repair-cache',id+'-card.zip')};
  }
  const old=bundle(1), previous=bundle(2), current=bundle(3), trial=bundle(4,0), newer=bundle(5);
  const changed=bundle(6,0),unknown=bundle(7,0),active=bundle(8,0),badCache=bundle(9,0),linked=bundle(10,0);
  records.splice(records.indexOf(unknown.record),1);
  writeFileSync(join(changed.dir,'extra'),'keep');
  mkdirSync(join(install,'repair-cache'));
  writeFileSync(badCache.cache,'unrecognized');
  const outside=join(home,'external');
  mkdirSync(outside);writeFileSync(join(outside,'keep'),'keep');
  env.RETENTION_SCRIPT=join(root,'dev/release/windows-retention.ps1');
  env.OLD=old.dir;env.CACHE=old.cache;env.LINK=join(linked.dir,'junction');env.TARGET=outside;
  shell('-Command',`$ErrorActionPreference='Stop'
    Add-Type -AssemblyName System.IO.Compression.FileSystem
    [IO.Compression.ZipFile]::CreateFromDirectory((Join-Path $env:OLD 'card-runtime'),$env:CACHE)
    New-Item -ItemType Junction -Path $env:LINK -Target $env:TARGET | Out-Null`);
  const run=()=>shell('-Command',`$running='${active.id}'; & $env:RETENTION_SCRIPT beta ${current.id} ${current.record.manifestSha256}`);
  const receipt=join(install,'installation.json');
  writeFileSync(receipt,JSON.stringify({Package:previous.record}));
  run();assert.ok(existsSync(old.dir));
  writeFileSync(receipt,JSON.stringify({Package:current.record}));
  mkdirSync(join(install,'.activation-recovery'));
  run();assert.ok(existsSync(old.dir));
  rmSync(join(install,'.activation-recovery'),{recursive:true});
  const output=run();
  for(const p of [previous,current,newer,unknown,active,changed,badCache,linked])assert.ok(existsSync(p.dir),p.id);
  assert.ok(existsSync(join(outside,'keep')) && existsSync(badCache.cache));
  assert.ok(!existsSync(old.dir)&&!existsSync(old.cache)&&!existsSync(trial.dir),output);
  assert.ok(output.includes(changed.id) && output.includes(old.id));
  diagram.machine.verifyCoverage([
    [{event:'WR01',state:existsSync(previous.dir)?'Kept':'Removed'}],
    [{event:'WR02',state:output.includes(old.id)?'Eligible':'Kept'},{event:'WR03',state:existsSync(old.dir)?'Kept':'Removed'}],
    [{event:'WR02',state:output.includes(changed.id)?'Eligible':'Kept'},{event:'WR04',state:existsSync(changed.dir)?'Warned':'Removed'}]
  ]);
});
