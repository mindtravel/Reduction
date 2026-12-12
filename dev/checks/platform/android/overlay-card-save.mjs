import assert from 'node:assert/strict';
import {readFile} from 'node:fs/promises';
import {readDocumentedMachine} from '../../support/model/documented-machine.mjs';

// OverlayCardEditorTest writes this report after driving the production native
// controller against an isolated PersonalStore. The evidence belongs to those
// observations; this adapter never generates successful business receipts.
// {schema:1, contract:'android-overlay-card-save', producer:'OverlayCardEditorTest',
//  scenarios:[{id:'...', records:[{event:'FO01', state:'Waiting', evidence:{...}}]}]}
// Each evidence object carries actual draft/request/receipt/store observations
// for the edge described in card-management.md. Kotlin assertions verify the
// observed bytes; this adapter verifies their documented order and edge coverage.
const args = process.argv.slice(2);
assert(args.length === 2 && args[0] === '--trace',
  'Usage: node dev/checks/platform/android/overlay-card-save.mjs --trace <JUnit trace.json>');
const report = JSON.parse(await readFile(args[1], 'utf8'));
assert.equal(report.schema, 1, 'Unsupported overlay save trace schema');
assert.equal(report.contract, 'android-overlay-card-save');
assert.equal(report.producer, 'OverlayCardEditorTest', 'Expected the native controller test report');
assert(Array.isArray(report.scenarios) && report.scenarios.length, 'No observed overlay save scenarios');
const names = new Set();
const traces = report.scenarios.map(scenario => {
  assert(typeof scenario.id === 'string' && scenario.id && !names.has(scenario.id), 'Missing or repeated scenario ID');
  names.add(scenario.id);
  assert(Array.isArray(scenario.records) && scenario.records.length, `${scenario.id}: no observed transitions`);
  for (const record of scenario.records) {
    assert(record && typeof record.event === 'string' && typeof record.state === 'string',
      `${scenario.id}: malformed observed transition`);
    assert(record.evidence && typeof record.evidence === 'object' && !Array.isArray(record.evidence) &&
      Object.keys(record.evidence).length, `${scenario.id} ${record.event}: missing implementation evidence`);
  }
  return scenario.records.map(({event, state}) => ({event, state}));
});
const {machine} = await readDocumentedMachine(new URL('../../../../docs/data/storage/card-management.md', import.meta.url), {
  section: 'Android 浮窗保存状态',
  labels: {
    FO01: '保存请求已持久化',
    FO02: '确认保存且无后续改动',
    FO03: '未取得有效回执',
    FO04: '原请求重试',
    FO05: '写入被拒保留草稿',
    FO06: '本机持久化失败停止提交',
    FO07: '保存前卡库变化停止提交',
    FO08: '重开后恢复原请求',
    FO09: '等待期间新文字持久化',
    FO10: '应用原回执后仍有新草稿',
    FO11: '重开后恢复草稿',
    FO12: '卡库变化保留原请求',
    FO13: '提交时卡库变化保留原请求',
    FO14: '原请求记录失败停止重试',
  },
});
const coverage = machine.verifyCoverage(traces);
assert.throws(() => machine.verifyCoverage(traces.map(trace => trace.filter(step => step.event !== 'FO08'))),
  /FO08/, 'The checker must reject missing reopen evidence');
console.log(JSON.stringify({contract: report.contract, scenarios: names.size, coverage}));
