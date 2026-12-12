import assert from 'node:assert/strict';
import {spawnSync} from 'node:child_process';
import {mkdtempSync,rmSync} from 'node:fs';
import {tmpdir} from 'node:os';
import {join,resolve} from 'node:path';
import {test} from 'node:test';
import {fileURLToPath} from 'node:url';
import {readDocumentedMachine} from '../../support/model/documented-machine.mjs';

const autoStartSpec = new URL('../../../../docs/platform/windows/pen-annotation.md', import.meta.url);
const autoStartLabels = {
  INK01: '忽略悬停和非目标输入',
  INK02: '自动启动未开启时落笔',
  INK03: 'M6 笔尖落笔',
  INK04: '抬笔或再次落笔',
  INK05: '确认图文',
  INK06: '取消并释放录音',
};

test('Windows pen annotation follows its auto-start and confirmation contracts', {
  skip: process.platform !== 'win32' && 'requires Windows WPF',
}, async () => {
  const dir=mkdtempSync(join(tmpdir(),'reduction-pen-check-'));
  const fx=join(process.env.WINDIR,'Microsoft.NET/Framework64/v4.0.30319');
  const exe=join(dir,'PenAnnotationCheck.exe');
  const source=p=>fileURLToPath(new URL(p,import.meta.url));
  try {
    const build=spawnSync(join(fx,'csc.exe'),['/nologo','/target:exe','/platform:x64','/codepage:65001','/utf8output','/out:'+exe,
      ...['WPF/PresentationCore.dll','WPF/PresentationFramework.dll','WPF/WindowsBase.dll','System.Xaml.dll','System.Web.Extensions.dll','System.Drawing.dll'].map(f=>'/r:'+join(fx,f)),
      source('../../../../platform/windows/native/pet-annotation-media.cs'),source('../../../../platform/windows/native/pet-annotation.cs'),source('../../../../platform/windows/native/pet-m6-input.cs'),
      source('./PenAnnotationCheck.cs'),source('./NativeTestDesktop.cs')],{encoding:'utf8',windowsHide:true,timeout:25000});
    if(build.error)throw build.error;
    assert.equal(build.status,0,build.stdout+build.stderr);
    const result=spawnSync(exe,process.env.REDUCTION_TEST_ANNOTATION_PNG?[resolve(process.env.REDUCTION_TEST_ANNOTATION_PNG)]:[],
      {cwd:dir,encoding:'utf8',windowsHide:true,timeout:24000});
    if(result.error)throw result.error;
    assert.equal(result.status,0,result.stdout+result.stderr);
    const observations = result.stdout.split(/\r?\n/).filter(line => line.startsWith('INK_TRACE '));
    assert.equal(observations.length, 1, result.stdout);
    const traces = JSON.parse(observations[0].slice('INK_TRACE '.length));
    const {machine} = await readDocumentedMachine(autoStartSpec, {
      section: 'M6 落笔自动启动',
      labels: autoStartLabels,
    });
    assert.deepEqual(machine.verifyCoverage(traces).sort(), Object.keys(autoStartLabels).sort());
    assert.throws(() => machine.verifyTrace([{event:'INK03', state:'Ready'}]), /INK03/);
  } finally {rmSync(dir,{recursive:true,force:true});}
});
