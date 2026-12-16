import assert from 'node:assert/strict';
import {readFile} from 'node:fs/promises';
import {readDocumentedMachine} from '../../support/model/documented-machine.mjs';

const contract = await readDocumentedMachine(new URL('../../../../docs/plugin/standard/cards/card-lookup.md', import.meta.url), {
  section: '卡片查询与只读状态图',
  labels: {CL01:'搜索候选', CL02:'读取唯一身份', CL03:'多候选返回选择', CL04:'按候选ID读取',
    CL05:'未找到返回元数据空表', CL06:'授权变化拒绝', CL07:'同名改动保持ID', CL08:'按旧名字读取只指出当前名字'},
});
const traces = JSON.parse(await readFile(process.argv[2], 'utf8'));
contract.machine.verifyCoverage(traces);
const invalid = structuredClone(traces.find(trace => trace.some(step => step.event === 'CL03')));
invalid[0].state = 'Read';
assert.throws(() => contract.machine.verifyTrace(invalid), /CL03/);
assert.throws(() => contract.machine.verifyCoverage(traces.filter(trace => !trace.some(step => step.event === 'CL06'))), /CL06/);
console.log('PASS CL01-CL07 candidate metadata, stable identity, scoped read and rejected ambiguous-read observation');
