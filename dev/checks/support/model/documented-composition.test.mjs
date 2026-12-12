import assert from 'node:assert/strict';
import {mkdtemp, writeFile, rm} from 'node:fs/promises';
import {tmpdir} from 'node:os';
import path from 'node:path';
import test from 'node:test';
import {readDocumentedMachine} from './documented-machine.mjs';
import {compareTraces} from './ui-contract-traces.mjs';

const lines = [
  '# Fixture', '## Save', '```mermaid', 'stateDiagram-v2',
  'state "Ready" as Ready', 'state "Saved" as Saved', '[*] --> Ready',
  'Ready --> Ready: S01 retry', 'Ready --> Saved: S02 commit', 'Saved --> [*]', '```',
];
const options = {section:'Save', labels:{S01:'retry', S02:'commit'}};
async function document(t, source = lines.join('\n')) {
  const root = await mkdtemp(path.join(tmpdir(), 'reduction-composition-'));
  t.after(() => rm(root, {recursive:true, force:true}));
  const filename = path.join(root, 'contract.md');
  await writeFile(filename, source);
  return readDocumentedMachine(filename, options);
}

test('document adapter composes with independent history-sensitive traces and preserves the first wrong edge', async t => {
  const {machine} = await document(t);
  const model = {initial:false, actions:saved => saved ? [] : ['S01', 'S02'],
    step:(_, action) => action === 'S02', maxDepth:3};
  const result = await compareTraces(model, {
    observe:saved => saved ? 'Saved' : 'Ready',
    replay:async trace => {
      // Independent fake storage loses a commit after a retry. The action IDs
      // come from the document, but actual states come from the storage result.
      let persisted = false, retried = false;
      const observed = trace.map(event => {
        if (event === 'S01') retried = true;
        if (event === 'S02' && !retried) persisted = true;
        return {event, state:persisted ? 'Saved' : 'Ready'};
      });
      if (trace.includes('S01') && trace.includes('S02')) {
        assert.throws(() => machine.verifyTrace(observed), /contract\.md:9 \[S02\].*expected Saved, observed "Ready"/);
      } else machine.verifyTrace(observed);
      return persisted ? 'Saved' : 'Ready';
    },
  });
  assert.equal(result.checked, 7);
  assert.deepEqual(result.failures.map(failure => failure.trace), [['S01', 'S02'], ['S01', 'S01', 'S02']]);
});

test('document failure locations track inserted prose and CRLF without changing operation identity', async t => {
  const source = ['Introduction.', '', ...lines].join('\r\n');
  const {machine, location} = await document(t, source);
  assert.match(location('S02'), /contract\.md:11 \[S02\]/);
  assert.throws(() => machine.verifyCoverage([[{event:'S02', state:'Saved'}]]), /contract\.md:10 \[S01\].*Unobserved/);
});

for (const [name, transform, expected] of [
  ['unclosed fence', text => text.slice(0, text.lastIndexOf('```')), /Incomplete state diagram/],
  ['second diagram', text => text + '\n```mermaid\nstateDiagram-v2\n```', /Expected one state diagram/],
  ['duplicate heading', text => text + '\n## Save', /Duplicate section heading/],
  ['changed operation meaning', text => text.replace('S02 commit', 'S02 discard'), /\[S02\].*No matching test action/],
  ['outgoing terminal action', text => text.replace('Ready --> Ready: S01', 'Saved --> Ready: S01'), /\[S01\].*Outgoing transition from terminal/],
]) test('document parser rejects ' + name + ' before any observed trace is accepted', async t => {
  await assert.rejects(document(t, transform(lines.join('\n'))), expected);
});
