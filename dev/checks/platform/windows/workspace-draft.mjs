import assert from 'node:assert/strict';
import {readFile} from 'node:fs/promises';
import {readDocumentedMachine} from '../../support/model/documented-machine.mjs';

const document = new URL('../../../../docs/plugin/harness/windows-workspace-sandbox.md', import.meta.url);
const {machine} = await readDocumentedMachine(document, {
  section: '工单草稿目录',
  labels: {
    WD01: '登记独立草稿', WD02: '父目录未获授权', WD03: '写自己的草稿',
    WD04: '拒绝写相邻工单', WD05: '撤销父目录',
  },
});
const traces = JSON.parse(await readFile(process.argv[2], 'utf8'));
machine.verifyCoverage(traces);
assert.throws(() => machine.verifyCoverage(traces.slice(1)), /\[WD02\]/);
console.log('PASS Windows ticket drafts WD01–WD05');
