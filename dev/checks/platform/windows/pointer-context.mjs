import assert from 'node:assert/strict';
import {spawnSync} from 'node:child_process';
import {mkdtempSync,rmSync} from 'node:fs';
import {tmpdir} from 'node:os';
import {join} from 'node:path';
import {test} from 'node:test';
import {fileURLToPath} from 'node:url';
import {readDocumentedMachine} from '../../support/model/documented-machine.mjs';

test('Mouse crop requires explicit confirmation', {
  skip: process.platform !== 'win32' && 'requires Windows WPF',
}, async () => {
  const dir=mkdtempSync(join(tmpdir(),'reduction-pen-check-'));
  const fx=join(process.env.WINDIR,'Microsoft.NET/Framework64/v4.0.30319');
  const exe=join(dir,'PointerCheck.exe');
  const source=p=>fileURLToPath(new URL(p,import.meta.url));
  try {
    const build=spawnSync(join(fx,'csc.exe'),['/nologo','/target:exe','/platform:x64','/codepage:65001','/utf8output','/out:'+exe,
      ...['WPF/PresentationCore.dll','WPF/PresentationFramework.dll','WPF/WindowsBase.dll','System.Xaml.dll','System.Web.Extensions.dll','System.Drawing.dll'].map(f=>'/r:'+join(fx,f)),
      source('../../../../platform/windows/native/pet-annotation-media.cs'),source('../../../../platform/windows/native/pet-annotation.cs'),source('../../../../platform/windows/native/pet-m6-input.cs'),
      source('./PointerCheck.cs'),source('./NativeTestDesktop.cs')],{encoding:'utf8',windowsHide:true,timeout:25000});
    if(build.error)throw build.error;
    assert.equal(build.status,0,build.stdout+build.stderr);
    const result=spawnSync(exe,[],
      {cwd:dir,encoding:'utf8',windowsHide:true,timeout:24000});
    if(result.error)throw result.error;
    assert.equal(result.status,0,result.stdout+result.stderr);
    const trace=result.stdout.trim().split(/\r?\n/).filter(line=>line.startsWith('MP')).map(line=>{
      const [event,state]=line.split(' ');
      return {event,state};
    });
    const {machine}=await readDocumentedMachine(new URL('../../../../docs/platform/windows/mouse-context.md',import.meta.url),
      {section:'单帧预览',labels:{MP01:'打开指针取景',MP02:'插件未启用',MP03:'框选',MP04:'确认范围',MP05:'丢弃预览',MP06:'确认发送',MP07:'松开语音键',MP08:'关闭'}});
    assert.equal(machine.verifyCoverage([trace]).length,8);
  } finally {rmSync(dir,{recursive:true,force:true});}
});
