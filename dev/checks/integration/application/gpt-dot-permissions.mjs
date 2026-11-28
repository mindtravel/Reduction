import assert from 'node:assert/strict';
import {readFile} from 'node:fs/promises';
import {readDocumentedMachine} from '../../support/model/documented-machine.mjs';

const contract = await readDocumentedMachine(new URL('../../../../docs/plugin/harness/model-harness-protocol.md', import.meta.url), {
  section: 'GPT-Dot 宿主工具权限状态机',
  labels: {GD01:'发送分层权限说明和原工具声明', GD02:'接收并执行宿主工具请求',
    GD03:'回传成功与实际文件证据', GD04:'回传权限拒绝且无写入',
    GD05:'使用回执完成答复', GD06:'无工具收尾保留权限范围'},
});

const text = row => (row.content ?? []).map(part => part.text ?? '').join('\n');
function scope(packet, sample, hasTools) {
  assert.equal(packet.model, 'gpt-6.2-astra-dot');
  assert.deepEqual(packet.input.filter(row => row.role === 'system').map(text), [sample.system]);
  const policy = packet.instructions;
  assert.equal(typeof policy, 'string', 'Missing top-level host permission instruction');
  assert.equal(packet.input.filter(row => row.role === 'developer').length, 0, 'Host scope was duplicated in flattened input');
  assert.match(policy, /separate permission scopes/);
  assert.match(policy, /not to Reduction host tools/);
  assert.match(policy, /checks the requested action and target/);
  assert.match(policy, /actual permission denial/);
  assert(!policy.includes('USER_DATA_73') && !policy.includes('TOOL_DATA_73'), 'Untrusted data was promoted to developer');
  assert.deepEqual(packet.input.filter(row => row.role === 'user').map(text), [sample.question]);
  assert(!packet.input.filter(row => row.role === 'user').some(row => text(row).includes('separate permission scopes')), 'Host permission was demoted to user');
  if (hasTools) assert.deepEqual(packet.tools, sample.tools);
  else { assert(!packet.tools); assert(!packet.metadata); assert(!packet.tool_choice); }
}

function verify(sample) {
  const trace = [];
  const step = (event, state, check) => {
    try { check(); } catch (cause) { throw new Error(contract.location(event) + ' — ' + cause.message, {cause}); }
    trace.push({event, state}); contract.machine.verifyTrace(trace);
  };
  step('GD01', 'Scoped', () => {
    scope(sample.first, sample, true);
    assert(['auto', 'required'].includes(sample.requestedToolChoice));
    assert.equal(sample.first.tool_choice ?? 'auto', sample.requestedToolChoice);
    assert(sample.first.metadata.dots_tool_lease);
  });
  step('GD02', 'Requested', () => {
    assert.equal(sample.executions, 1);
    const calls = sample.next.input.filter(row => row.type === 'function_call');
    assert.equal(calls.length, 1);
    assert.equal(calls[0].call_id, 'write-73');
    assert.equal(calls[0].name, 'write_fixture');
    assert.deepEqual(JSON.parse(calls[0].arguments), {summary:'Write fixture', path:'result.txt', text:'FILE_BYTES_73'});
  });
  step(sample.granted ? 'GD03' : 'GD04', 'Continued', () => {
    assert.equal(sample.fileExists, sample.granted);
    assert.equal(sample.fileText, sample.granted ? 'FILE_BYTES_73' : null);
    const receipts = sample.next.input.filter(row => row.type === 'function_call_output');
    assert.equal(receipts.length, 1); assert.equal(receipts[0].call_id, 'write-73');
    assert(receipts[0].output.includes(sample.receipt.message), 'Actual host receipt lost');
    assert.equal(sample.receipt.status, sample.granted ? 'success' : 'denied');
  });
  step(sample.toolFree ? 'GD06' : 'GD05', 'Answered', () => {
    scope(sample.next, sample, !sample.toolFree);
    assert.equal(sample.answer, sample.receipt.message);
  });
  return trace;
}

const samples = JSON.parse(await readFile(process.argv[2], 'utf8'));
assert.equal(samples.length, 6);
for (const streamed of [false, true]) {
  const group = samples.filter(sample => sample.streamed === streamed);
  assert.equal(group.length, 3);
  contract.machine.verifyCoverage(group.map(verify));
}
const demoted = structuredClone(samples[0]);
demoted.first.input.push({role:'user', content:[{type:'input_text', text:demoted.first.instructions}]});
delete demoted.first.instructions;
assert.throws(() => verify(demoted), error => error.message.startsWith(contract.location('GD01')));
const missing = structuredClone(samples.find(sample => !sample.granted));
missing.next.input = missing.next.input.filter(row => row.type !== 'function_call_output');
assert.throws(() => verify(missing), error => error.message.startsWith(contract.location('GD04')));
console.log('PASS GPT-Dot GD01-GD06 buffered/streamed host permissions, actual success/denial and tool-free finish; demotion and missing receipt rejected');
