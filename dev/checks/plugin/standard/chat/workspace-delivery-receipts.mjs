import assert from 'node:assert/strict';
import {readFile, writeFile} from 'node:fs/promises';
import path from 'node:path';
import {readDocumentedMachine} from '../../../support/model/documented-machine.mjs';

const [directory, output] = process.argv.slice(2);
assert(directory && output, 'Use <JVM receipt evidence directory> <output.json>');
const labels = {HR01:'保存正文与身份',HR02:'保存未确认',HR03:'重开或重复回读',
  HR04:'拒绝错身份',HR05:'清空结果',HR06:'确认清空决定',HR07:'回读清空回执'};
const {machine} = await readDocumentedMachine(
  new URL('../../../../../docs/plugin/standard/chat/workspace-delivery-receipts.md', import.meta.url),
  {section:'设备回执状态',labels});
function validate(trace) {
  for (const step of trace) {
    assert(Object.hasOwn(step, 'receipt'), 'Missing committed repository observation');
    if (step.state === 'Saved') {
      assert.deepEqual(Object.keys(step.receipt).sort(), ['displayed','outcome']);
      assert.equal(step.receipt.outcome, 'saved');assert(step.receipt.displayed.trim().length > 0);
    } else if (step.state === 'Cleared') {
      assert.deepEqual(Object.keys(step.receipt).sort(), ['clearedAt','outcome']);
      assert.equal(step.receipt.outcome, 'cleared');assert(step.receipt.clearedAt >= 10);
    } else assert.equal(step.receipt, null);
    if(step.event==='HR04') assert.deepEqual(step.rejectedLookup,{outcome:null,rejected:true});
  }
  machine.verifyTrace(trace);
}
const traces = await Promise.all(['lifecycle','unproven','unseen-clear'].map(async name =>
  JSON.parse(await readFile(path.join(directory, name+'.json'), 'utf8')).trace));
traces.forEach(validate);machine.verifyCoverage(traces);
const missing = structuredClone(traces[0]);delete missing[0].receipt;
assert.throws(()=>validate(missing), /Missing committed/);
const altered = structuredClone(traces[0]);altered[0].state='Pending';
assert.throws(()=>validate(altered));
await writeFile(output, JSON.stringify({passed:true,edges:Object.keys(labels),
  missingObservationRejected:true,alteredObservationRejected:true},null,2));
console.log('PASS: HR01–HR07; missing and altered persistence observations rejected');
