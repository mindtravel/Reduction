import assert from 'node:assert/strict';
import {mkdtemp, writeFile, rm} from 'node:fs/promises';
import {tmpdir} from 'node:os';
import path from 'node:path';
import test from 'node:test';
import {readDocumentedMachine} from './documented-machine.mjs';

const markdown = [
  '# Service', '## Overview', '```mermaid', 'flowchart LR', 'A --> B', '```',
  '## Request lifecycle', '```mermaid', 'stateDiagram-v2',
  'state "等待" as Waiting', 'state "已提交" as Done',
  '[*] --> Waiting', 'Waiting --> Waiting: T01 查询<br/>T02 重试',
  'Waiting --> Done: T03 提交', 'Done --> [*]', '```',
].join('\n');
const options = {section:'Request lifecycle', labels:{T01:'查询', T02:'重试', T03:'提交'}};

async function fixture(t, content = markdown) {
  const directory = await mkdtemp(path.join(tmpdir(), 'documented-model-'));
  t.after(() => rm(directory, {recursive:true, force:true}));
  const file = path.join(directory, 'contract.md');
  await writeFile(file, content.replaceAll('\n','\r\n'));
  return readDocumentedMachine(file, options);
}

test('reads the selected chapter and uses the shared checker for real trace coverage', async t => {
  const {machine, location} = await fixture(t);
  const trace = [{event:'T01',state:'Waiting'}, {event:'T02',state:'Waiting'}, {event:'T03',state:'Done'}];
  assert.deepEqual(machine.verifyCoverage([trace]), ['T01','T02','T03']);
  assert.match(location('T02'), /contract\.md:13 \[T02\]/);
  assert.throws(() => machine.verifyTrace([{event:'T03',state:'Waiting'}]),
    /contract\.md:14 \[T03\].*expected Done, observed "Waiting"/);
  assert.throws(() => machine.verifyCoverage([trace.slice(1)]),
    /contract\.md:13 \[T01\].*Unobserved reachable transitions: T01/);
});

test('identifies changed semantics, undeclared states and unreachable additions in the document', async t => {
  await assert.rejects(fixture(t, markdown.replace('T02 重试', 'T02 删除')), /contract\.md:13.*\[T02\]/);
  await assert.rejects(fixture(t, markdown.replace('Waiting --> Done:', 'Waiting --> Missing:')), /contract\.md:14.*T03.*undeclared state/i);
  await assert.rejects(fixture(t, markdown.replace('state "等待"', 'state "遗留" as Orphan\nstate "等待"')),
    /contract\.md:10.*Unreachable states: Orphan/);
  await assert.rejects(fixture(t, markdown.replace('T02 重试', 'T01 查询')), /contract\.md:13.*Duplicate transition T01/);
  await assert.rejects(fixture(t, markdown.replace('Done --> [*]', '')), /contract\.md:11.*Nonterminal states.*Done/);
});
