import assert from 'node:assert/strict';
import {readFile} from 'node:fs/promises';
import {readDocumentedMachine} from '../../../support/model/documented-machine.mjs';
const report=JSON.parse(await readFile(process.argv[2],'utf8'));
assert.equal(report.actualEncryptedSync,true);
const {machine}=await readDocumentedMachine(new URL('../../../../../docs/plugin/standard/settings/shared-model-settings.md',import.meta.url),{
  section:'保存与同步的状态',labels:{SC01:'保存角色',SC02:'双库确认',SC03:'拒绝过期草稿',SC04:'离线同角色冲突',SC05:'拒绝未解决冲突',SC06:'选择整份配置并同步',SC07:'提取旧配置',SC08:'保留执行环境边界',SC09:'读取损坏记录',SC10:'拒绝覆盖损坏记录',SC11:'拒绝提交后切库回执',SC12:'显式读取整份候选',SC13:'拒绝过期冲突选择'}
});
for(const trace of report.traces)for(const row of trace)assert.equal(row.verified,true,row.event);
const traces=report.traces.map(t=>t.map(({event,state})=>({event,state})));
const coverage=machine.verifyCoverage(traces);
const broken=structuredClone(traces);broken[0].find(x=>x.event==='SC04').state='Synced';
assert.throws(()=>machine.verifyCoverage(broken),/SC04/);
assert.throws(()=>machine.verifyCoverage(traces.filter(t=>!t.some(x=>x.event==='SC09'))),/SC09/);
console.log(JSON.stringify({contract:'shared-model-settings',coverage,negativeControls:2}));
