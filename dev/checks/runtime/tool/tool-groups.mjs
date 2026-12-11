import assert from 'node:assert/strict';
import fs from 'node:fs/promises';
import {readDocumentedMachine} from '../../support/model/documented-machine.mjs';

const file = process.argv[2];
assert.ok(file, 'Expected the real ToolAuthorizationTest trace file');

const labels = {
  TG01: '插件注册只读组',
  TG02: '工单接受时得到组',
  TG03: '组已授予且工作区允许',
  TG04: '工作区禁用压过组',
  TG05: '读到旧格式授权',
  TG06: '授权含未知组',
  TG07: '旧格式按能力放行',
  TG08: '旧格式仍受工作区禁用',
};

const {machine} = await readDocumentedMachine(
  new URL('../../../../docs/runtime/tool-groups.md', import.meta.url),
  {section: '授权判定', labels});
const evidence = JSON.parse(await fs.readFile(file, 'utf8'));
assert.ok(Array.isArray(evidence.traces) && evidence.traces.length >= 5, 'Missing real decision traces');

machine.verifyCoverage(evidence.traces);

const tampered = structuredClone(evidence.traces[0]);
tampered.at(-1).state = 'Denied';
assert.throws(() => machine.verifyTrace(tampered), /expected Denied|expected Allowed|observed/);

console.log('PASS TG01–TG08 real tool-group registration, ticket grants and decisions, plus wrong-state negative control');
