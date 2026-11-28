import assert from 'node:assert/strict';
import {readFile} from 'node:fs/promises';
import {readDocumentedMachine} from '../../support/model/documented-machine.mjs';
assert.equal(process.argv[2], '--trace');
const report = JSON.parse(await readFile(process.argv[3], 'utf8'));
assert.equal(report.schema, 1);
assert.equal(report.contract, 'card-export-commit');
const traces = report.scenarios.map(({records}) => {
  for (const record of records) assert(record.evidence && Object.keys(record.evidence).length);
  return records.map(({event,state}) => ({event,state}));
});
const {machine} = await readDocumentedMachine(new URL('../../../../plugin/standard/cards/format/export-commit.md', import.meta.url), {
  section:'提交状态', labels:{
    EC01:'暂存文件已写入', EC02:'同一库事务完成最终复核', EC03:'并发改稿或撤权等待',
    EC04:'公开文件并释放事务', EC05:'后续卡库修改提交', EC06:'先发生的改稿或撤权使复核失败',
    EC07:'公开动作失败且清理暂存',
  },
});
const coverage = machine.verifyCoverage(traces);
const wrong = structuredClone(traces.find(trace => trace.some(step => step.event === 'EC03')));
wrong.find(step => step.event === 'EC03').state = 'Published';
assert.throws(() => machine.verifyTrace(wrong), /EC03/);
assert.throws(() => machine.verifyCoverage(traces.filter(trace => !trace.some(step => step.event === 'EC06'))), /EC06/);
console.log(JSON.stringify({contract:report.contract,scenarios:traces.length,coverage}));
