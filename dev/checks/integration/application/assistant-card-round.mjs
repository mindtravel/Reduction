import assert from 'node:assert/strict';
import {readFile} from 'node:fs/promises';
import {readDocumentedMachine} from '../../support/model/documented-machine.mjs';

const contract = await readDocumentedMachine(new URL('../../../../docs/plugin/harness/harness-loop-contract.md', import.meta.url), {
  section: 'Assistant 工具轮次状态机',
  labels: {
    H01: '提交问题并接收首轮请求', H02: '开始执行模型请求的读卡调用',
    H03: '返回可读卡正文', H04: '返回未找到卡片',
    H05: '把正文送入下一轮模型请求', H06: '把未找到结果送入下一轮模型请求',
    H07: '按收到的工具回执生成答复', H08: '显示并保存本轮答复',
  },
});

function receipt(request) {
  const results = request.messages.filter(message => message.role === 'tool');
  assert.equal(results.length, 1, 'second request must contain exactly one TOOL message');
  return results[0];
}

function checkScenario(sample) {
  const trace = [];
  let index = 0;
  const found = sample.target === sample.named || sample.target === sample.other;
  const expectedBody = sample.target === sample.named ? sample.body : sample.privateBody;
  function step(id, kind, observe) {
    const row = sample.events[index++];
    try {
      assert.equal(row?.kind, kind, 'expected ' + kind + ', received ' + (row?.kind ?? 'end of trace'));
      trace.push({event:id, state:observe(row)});
    } catch (cause) {
      throw new Error(contract.location(id) + ' — ' + sample.target + ', observation ' + index + ': ' + cause.message, {cause});
    }
    contract.machine.verifyTrace(trace);
  }
  let turn, toolText, modelText;
  step('H01', 'request', row => {
    assert.equal(sample.submitted, true, 'conversation rejected the user submission');
    assert.ok(row.turn, 'first request has no turn ID');
    turn = row.turn;
    assert.deepEqual(row.messages.filter(m => m.role === 'user').map(m => m.content), [sample.question]);
    assert.ok(!row.messages.some(m => m.role === 'tool'), 'TOOL result was in the first request');
    const wire = JSON.stringify(row);
    for (const marker of [sample.body, sample.privateBody]) assert.ok(!wire.includes(marker), 'card body leaked into first request');
    const readers = row.tools.map(tool => tool.function).filter(tool => tool.name === 'read_card');
    assert.equal(readers.length, 1, 'read_card declaration missing or duplicated');
    assert.deepEqual(readers[0].parameters.required, ['card_ref']);
    assert.deepEqual(Object.keys(readers[0].parameters.properties), ['card_ref']);
    assert.equal(readers[0].parameters.properties.card_ref.type, 'string');
    assert.equal(row.tools.filter(tool => tool.function.name === 'search_cards').length, 1);
    assert.ok(!row.tools.some(tool => tool.function.name === 'send_request'), 'read-only turn unexpectedly requires an orchestrator');
    return 'FirstRequest';
  });
  step('H02', 'onToolStarted', row => {
    const [id, name, , raw] = row.args;
    assert.equal(id, turn);
    assert.equal(name, 'read_card');
    assert.deepEqual(JSON.parse(raw), {card_ref:sample.target});
    return 'Reading';
  });
  step(found ? 'H03' : 'H04', 'onToolFinished', row => {
    const [id, name, , success, text] = row.args;
    assert.equal(id, turn);
    assert.equal(name, 'read_card');
    assert.equal(success, true, 'read lookup should return a structured outcome');
    const result = JSON.parse(text);
    assert.equal(result.status, found ? 'found' : 'not_found');
    if (found) {
      assert.equal(result.text, expectedBody, 'host returned the wrong card body');
      assert.ok(result.card.id && result.card.name === sample.target);
      assert.match(result.revision, /^[a-f0-9]{16}$/);
      assert.match(result.sha256, /^[a-f0-9]{64}$/);
    } else {
      assert.deepEqual(result.cards, []);
      assert.ok(!text.includes(sample.body) && !text.includes(sample.privateBody), 'missing lookup included card content');
    }
    toolText = text;
    return found ? 'Read' : 'Missing';
  });
  step(found ? 'H05' : 'H06', 'request', row => {
    assert.equal(row.turn, turn);
    const calls = row.messages.filter(m => m.role === 'assistant').flatMap(m => m.tool_calls ?? []);
    assert.equal(calls.length, 1, 'expected one preceding Assistant tool call');
    const [call] = calls;
    assert.equal(call.id, sample.callId, 'second request changed the original Assistant call ID');
    assert.equal(call.function.name, 'read_card');
    assert.deepEqual(JSON.parse(call.function.arguments), {card_ref:sample.target});
    const tool = receipt(row);
    assert.equal(row.messages.at(-1), tool, 'TOOL receipt must follow the Assistant tool call');
    assert.equal(row.messages.at(-2)?.tool_calls?.[0], call, 'Assistant call missing immediately before TOOL receipt');
    assert.equal(tool.tool_call_id, sample.callId, 'TOOL receipt belongs to a different call');
    assert.equal(tool.content, toolText, 'T → D lost or changed the host receipt in the second request');
    for (const body of [sample.body, sample.privateBody].filter(body => !found || body !== expectedBody))
      assert.ok(!JSON.stringify(row).includes(body), 'unread card body leaked into the second request');
    return 'NextRequest';
  });
  step('H07', 'onChatToken', row => {
    const [id, text] = row.args;
    assert.equal(id, turn);
    assert.equal(text, '读卡结果：' + toolText, 'model response did not use the received TOOL content');
    modelText = text;
    return 'Answer';
  });
  step('H08', 'onChatDone', row => {
    assert.deepEqual(row.args, [turn, modelText], 'displayed answer differs from the model response');
    assert.deepEqual(sample.history.map(m => [m.role, m.content]), [['user', sample.question], ['assistant', modelText]],
      'reopened conversation differs from the user-visible reply');
    assert.equal(sample.cardsUnchanged, true, 'card store changed during read');
    assert.equal(sample.trashUnchanged, true, 'trash changed during read');
    assert.equal(index, sample.events.length, 'unexpected extra tool, model or UI event after completion');
    return 'Visible';
  });
  return trace;
}

const samples = JSON.parse(await readFile(process.argv[2], 'utf8'));
assert.equal(samples.length, 3, contract.location('H01') + ' — expected three fresh Assistant turns');
const named = samples.find(s => s.target === s.named);
const other = samples.find(s => s.target === s.other);
const missing = samples.find(s => s.target !== s.named && s.target !== s.other);
assert.ok(named && other && missing, contract.location('H04') + ' — need named, unmentioned and missing card cases');
contract.machine.verifyCoverage(samples.map(checkScenario));

// Corrupt only the actual second request, keeping the host receipt and final reply intact.
for (const [sample, edge, corrupt] of [
  [named, 'H05', tool => { tool.content = named.named; }],
  [missing, 'H06', tool => { tool.tool_call_id = named.callId; }],
]) {
  const changed = structuredClone(sample);
  corrupt(receipt(changed.events.filter(row => row.kind === 'request')[1]));
  assert.throws(() => checkScenario(changed), error => error.message.startsWith(contract.location(edge)),
    'corrupted model request must fail at ' + contract.location(edge));
}
