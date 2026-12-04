import assert from 'node:assert/strict';
import {readFile, writeFile} from 'node:fs/promises';
import path from 'node:path';
import {readDocumentedMachine} from '../../../support/model/documented-machine.mjs';

const [location, output] = process.argv.slice(2);
assert(location && output, 'Use <native JVM evidence directory> <output.json>');
const labels = {SD01:'排队并提交', SD02:'静默注入', SD03:'保存失败', SD04:'重复投递',
  SD05:'步骤采用', SD06:'重复投递', SD07:'重开历史'};
const {machine} = await readDocumentedMachine(new URL('../../../../../docs/plugin/harness/agent-company/superagent-runtime.md', import.meta.url),
  {section:'会话收件箱与已读', labels});
const result = JSON.parse(await readFile(path.join(location,'junit.json'),'utf8'));
assert.equal(result.passed,true);
const cases = ['queued-read-reopen','notice','failed-save'];
const traces = await Promise.all(cases.map(async name => {
  const trace = JSON.parse(await readFile(path.join(location,'session-traces',name+'.json'),'utf8')).trace;
  for (const step of trace) {
    assert(step.proof && Array.isArray(step.proof.persistedRows), 'Missing independent SQL evidence');
    const rows = step.proof.persistedRows.filter(row => row.id === step.proof.messageId);
    assert(rows.length <= 1, 'Delivery was persisted more than once');
    const state = rows.length === 0 ? 'Missing' : rows[0].box === 'history' ? 'Read' : 'Queued';
    assert.equal(step.state,state,'Observation differs from persisted rows');
  }
  machine.verifyTrace(trace);
  return trace;
}));
machine.verifyCoverage(traces);
const altered = structuredClone(traces[0]);
altered.find(row => row.event === 'SD05').state = 'Queued';
assert.throws(() => machine.verifyTrace(altered));
await writeFile(output,JSON.stringify({status:'passed',cases,edges:Object.keys(labels),tamperedAdoptionRejected:true},null,2));
console.log('PASS session delivery state graph: SD01–SD07; altered read acknowledgement rejected');
