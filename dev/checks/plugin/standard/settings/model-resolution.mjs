import assert from 'node:assert/strict';
import {readFile} from 'node:fs/promises';
import {readDocumentedMachine} from '../../../support/model/documented-machine.mjs';
const report=JSON.parse(await readFile(process.argv[2],'utf8'));
assert(Array.isArray(report.traces) && report.traces.length);
const states={local:'Local',desktop:'Paired',check:'Check',none:'Unavailable'};
for(const trace of report.traces) for(const row of trace) {
  assert.equal(row.result.version,1);
  assert.equal(row.state,states[row.result.route]);
  assert.equal(row.result.localReady,row.result.route==='local');
}
const {machine}=await readDocumentedMachine(new URL('../../../../../docs/plugin/standard/settings/model-resolution.md',import.meta.url),{
  section:'状态机', labels:{
    MR01:'补齐本机配置',MR02:'收到匹配的配对角色',MR03:'配对通道存在但目录待核验',MR04:'缺配置或目录不匹配',
    MR05:'清空凭据或模型',MR06:'配对撤销或模型改变',MR07:'收到匹配的最新目录',MR08:'配置无需密钥的兼容服务'
  }
});
const traces=report.traces.map(trace=>trace.map(({event,state})=>({event,state})));
const coverage=machine.verifyCoverage(traces);
const corrupt=structuredClone(traces);corrupt[0][3].state='Local';
assert.throws(()=>machine.verifyTrace(corrupt[0]),/MR02/);
assert.throws(()=>machine.verifyCoverage(traces.map(t=>t.filter(r=>r.event!=='MR08'))),/MR08/);
console.log(JSON.stringify({contract:'model-resolution',coverage}));
