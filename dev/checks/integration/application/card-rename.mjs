import assert from 'node:assert/strict';
import {readFile} from 'node:fs/promises';
import {readDocumentedMachine} from '../../support/model/documented-machine.mjs';

const report = JSON.parse(await readFile(process.argv[2], 'utf8'));
const labels = {
  RN01: '按当前版本改名成功',
  RN02: '重名返回已有卡片',
  RN03: '卡片不存在并指出改后的名字',
  RN04: '内置卡或流程提示词卡不许改',
  RN05: '版本已变',
  RN06: '模型改名成功',
  RN07: '模型换文件夹成功',
};
const {machine} = await readDocumentedMachine(
  new URL('../../../../plugin/standard/cards/format/component-operations.md', import.meta.url),
  {section: '卡片改名与换文件夹', labels},
);
const traces = report.scenarios.map((records, index) => records.map(({event, state, evidence}) => {
  assert.ok(evidence && typeof evidence === 'object', `scenario ${index + 1} has no evidence`);
  if (event === 'RN01') {
    assert.equal(evidence.status, 'renamed');
    assert.equal(evidence.from, '原目录/甲');
    assert.equal(evidence.to, '归档/甲');
    assert.equal(evidence.cardId, evidence.stableId);
    assert.equal(evidence.bodyUnchanged, true);
  } else if (event === 'RN02') {
    assert.equal(evidence.status, 'path_conflict');
    assert.equal(evidence.existingPath, '占用/乙');
    assert.equal(evidence.existingCardId, evidence.occupiedId);
    assert.equal(evidence.bothUnchanged, true);
  } else if (event === 'RN03') {
    assert.equal(evidence.status, 'not_found');
    assert.equal(evidence.renamedTo, '归档/甲');
  } else if (event === 'RN04') {
    assert.equal(evidence.status, 'forbidden');
    assert.ok(evidence.reason.length > 0);
    assert.equal(evidence.promptStatus, 'forbidden');
  } else if (event === 'RN05') {
    assert.equal(evidence.status, 'version_conflict');
    assert.equal(evidence.unchanged, true);
  } else if (event === 'RN06' || event === 'RN07') {
    assert.equal(evidence.status, 'renamed');
    assert.equal(evidence.cardId, evidence.stableId);
    assert.equal(evidence.usedReadRevision, true);
  }
  return {event, state};
}));
const coverage = machine.verifyCoverage(traces);
assert.throws(() => machine.verifyCoverage(traces.filter(trace => !trace.some(row => row.event === 'RN02'))), /RN02/);
assert.throws(() => machine.verifyCoverage(traces.filter(trace => !trace.some(row => row.event === 'RN05'))), /RN05/);
assert.throws(() => machine.verifyTrace([{event: 'RN05', state: 'Renamed'}]), /RN05/);
console.log(JSON.stringify({contract: report.contract, scenarios: traces.length, coverage}));
