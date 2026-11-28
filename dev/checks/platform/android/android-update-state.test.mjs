import assert from 'node:assert/strict';
import test from 'node:test';
import {readFile} from 'node:fs/promises';
import path from 'node:path';
import {fileURLToPath} from 'node:url';
import {readDocumentedMachine} from '../../support/model/documented-machine.mjs';
import {prepareUpdateInstall} from '../../../../build/generated/webAssets/js/features/chat/update-install.js';
import {ComposerDrafts} from '../../../../build/generated/webAssets/js/features/chat/composer-drafts.js';

const labels = {
  U01:'联网打开应用', U02:'已是当前版本', U03:'发现适用补丁', U04:'发现跨版本更新', U05:'补丁缺失或校验失败',
  U06:'补丁重建并校验成功', U07:'网络中断', U08:'恢复网络并重新打开', U09:'整包校验通过', U10:'整包校验失败',
  U11:'请求系统安装', U12:'返回旧版且安装未完成', U13:'重开后读到新版本',
  U14:'未请求安装时保持可用', U15:'忙碌或草稿未就绪时暂缓安装', U16:'校验期间变忙或退到后台',
};

test('production controller observations follow the documented install deferral edges', async () => {
  const model = await readDocumentedMachine(new URL('../../../../docs/platform/android/update.md',import.meta.url),{section:'更新状态机',labels});
  const evidence = process.env.REDUCTION_UPDATE_EVIDENCE_DIR || fileURLToPath(new URL('../../../../platform/android/build/reports/update-controller',import.meta.url));
  const report = JSON.parse(await readFile(path.join(evidence,'controller.json'),'utf8'));
  assert.equal(report.status,'passed');
  for (const id of ['U14','U15','U16']) assert(report.transitions.some(row=>row.event===id), model.location(id));
  model.machine.verifyTrace(report.transitions);
  assert.equal(report.explicitInstallCalls,2);
});

test('install preparation preserves ordinary text through a new composer instance', () => {
  const values = new Map();
  const storage = {getItem:key=>values.get(key)??null,setItem:(key,value)=>values.set(key,value),removeItem:key=>values.delete(key)};
  const original = new ComposerDrafts(storage);
  const words = '尚未发送的文字\n第二行保持原样';
  assert.equal(prepareUpdateInstall({saveDraft:()=>original.edit(words)}),null);
  assert.equal(new ComposerDrafts(storage).text,words);
});

test('memory-only attachments, loading and failed draft writes postpone installation without deleting anything', () => {
  const attachments = [{name:'image.png',base64:'kept-original'}];
  let saves = 0;
  assert.match(prepareUpdateInstall({attachments,saveDraft:()=>saves++}),/附件/);
  assert.equal(attachments[0].base64,'kept-original');
  assert.equal(saves,0);
  assert.match(prepareUpdateInstall({loading:true,saveDraft:()=>saves++}),/附件/);
  assert.match(prepareUpdateInstall({saveDraft:()=>{throw new Error('storage full');}}),/无法保存/);
});


test('resource publication observations follow the documented pinned-page edges', async () => {
  const model = await readDocumentedMachine(new URL('../../../../docs/platform/android/update.md',import.meta.url),{
    section:'界面资源状态机', labels:{A01:'下载界面资源',A02:'准备失败后保留原资源',A03:'完整验证后发布新目录',A04:'旧页面继续读取固定资源',A05:'新页面选用已发布资源'}
  });
  const evidence = process.env.REDUCTION_UPDATE_EVIDENCE_DIR || fileURLToPath(new URL('../../../../platform/android/build/reports/update-controller',import.meta.url));
  const report = JSON.parse(await readFile(path.join(evidence,'assets.json'),'utf8'));
  assert.equal(report.status,'passed');
  model.machine.verifyCoverage([report.transitions]);
});
