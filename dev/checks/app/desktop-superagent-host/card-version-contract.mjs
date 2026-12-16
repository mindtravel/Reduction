import assert from 'node:assert/strict';
import {readFile} from 'node:fs/promises';
import {readDocumentedMachine} from '../../support/model/documented-machine.mjs';

const traces = JSON.parse(await readFile(process.argv[2], 'utf8'));
const {machine} = await readDocumentedMachine(
  new URL('../../../../docs/plugin/standard/cards/card-page-mode.md', import.meta.url),
  {section: '任务改卡片的版本', labels: {
    TW01: '按读取时的版本提交修改',
    TW02: '任务基于旧版本写，过期拒绝且原卡未变',
    TW03: '按提示重新读取当前版本后再改',
    TW04: '按读取时的版本插图并导入附件'
  }});
const coverage = machine.verifyCoverage(traces);
assert.throws(() => machine.verifyTrace([{event: 'TW02', state: 'Saved'}]), /TW02/);
assert.throws(() => machine.verifyCoverage(traces.filter(trace => !trace.some(step => step.event === 'TW03'))), /TW03/);
assert.throws(() => machine.verifyCoverage(traces.filter(trace => !trace.some(step => step.event === 'TW04'))), /TW04/);
console.log(JSON.stringify({status: 'passed', coverage}));
