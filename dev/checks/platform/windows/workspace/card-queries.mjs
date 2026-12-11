import assert from 'node:assert/strict';
import {readFile} from 'node:fs/promises';
import {readDocumentedMachine} from '../../../support/model/documented-machine.mjs';

const contract = await readDocumentedMachine(new URL('../../../../../docs/overview/agent-workflow.md', import.meta.url), {
  section:'orchestrator 查询卡片与提交计划', labels:{
    CQ01:'请求查询或读取卡片', CQ02:'返回带调用ID的实际结果', CQ03:'翻页或格式纠正保留卡片依据',
    CQ04:'校验具体目标后提交计划', CQ05:'超过旧查询额度继续请求', CQ06:'使用已取得结果提交计划'
  }
});
const evidence = JSON.parse(await readFile(process.argv[2], 'utf8'));
function verify(value) {
  assert(value.preservedAcrossPages && value.preservedAfterCorrection, contract.location('CQ03'));
  assert.equal(value.continuedQueries, 40, contract.location('CQ05'));
  assert.equal(new Set(value.actualReceiptIds).size, value.continuedQueries, contract.location('CQ05'));
  assert.equal(value.actualReceiptIds.length, value.continuedQueries, contract.location('CQ05'));
  return contract.machine.verifyCoverage(value.traces);
}
const covered = verify(evidence);
assert.throws(() => verify({...evidence,preservedAcrossPages:false}), /CQ03/);
const wrong = structuredClone(evidence);
wrong.traces[1].find(step=>step.event==='CQ05').state='Submitted';
assert.throws(() => verify(wrong), /CQ05/);
console.log(JSON.stringify({workspaceCardQueries:'passed',covered,negativeControls:true}));
