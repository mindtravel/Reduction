import assert from 'node:assert/strict';
import {readFile} from 'node:fs/promises';
import {readDocumentedMachine} from '../../support/model/documented-machine.mjs';
assert.equal(process.argv[2],'--trace');
const report=JSON.parse(await readFile(process.argv[3],'utf8'));
assert.equal(report.schema,1); assert.equal(report.contract,'card-component-operations');
const traces=report.scenarios.map(({records})=>records.map(({event,state,evidence})=>{
  assert(evidence && typeof evidence.storedBody==='string' && Array.isArray(evidence.attachments));
  return {event,state};
}));
const {machine}=await readDocumentedMachine(new URL('../../../../plugin/standard/cards/format/component-operations.md',import.meta.url),{
  section:'组件提交状态',labels:{
    CO01:'正式工具保存隐私包裹',CO02:'正式工具保存单层解除',CO03:'合法嵌套媒体组已保存',
    CO04:'权限拒绝且卡库未变',CO05:'过期引用拒绝且卡库未变',CO06:'非本卡媒体拒绝且卡库未变',
    CO07:'单行私密备注修改保留边界',CO08:'裸图片定位与移动保留原件',
  }
});
const coverage=machine.verifyCoverage(traces);
assert.throws(()=>machine.verifyCoverage(traces.filter(trace=>!trace.some(row=>row.event==='CO06'))),/CO06/);
assert.throws(()=>machine.verifyTrace([{event:'CO04',state:'Saved'}]),/CO04/);
console.log(JSON.stringify({contract:report.contract,scenarios:traces.length,coverage}));
