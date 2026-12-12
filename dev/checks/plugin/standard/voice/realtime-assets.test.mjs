import assert from 'node:assert/strict';
import {readFile} from 'node:fs/promises';
import test from 'node:test';
import {readDocumentedMachine} from '../../../support/model/documented-machine.mjs';

// This checks test assets and synthetic model traces, never a production implementation.
const fixtureUrl = new URL('../../../../../plugin/standard/voice/test/realtime/wire-fixtures.json', import.meta.url);
const documentUrl = new URL('../../../../../docs/plugin/standard/voice/gpt-realtime.md', import.meta.url);
const catalog = JSON.parse(await readFile(fixtureUrl, 'utf8'));
const labels = {
  RT01:'开启并通过配置校验', RT02:'配置无效拒绝开启', RT03:'配置回显确认',
  RT04:'连接鉴权或配置失败', RT05:'用户开始录音', RT06:'上传当前采集帧',
  RT07:'用户结束并提交', RT08:'输入提交确认后请求回答', RT09:'接收当前回答音频与转写',
  RT10:'完整回答给出待执行工具', RT11:'授权执行并回送工具结果', RT12:'工具无效或授权已撤销',
  RT13:'完整回答已保存并等待播完', RT14:'实际播放完成', RT15:'用户取消录音',
  RT16:'用户取消已提交输入', RT17:'用户打断回答', RT18:'用户取消工具阶段',
  RT19:'用户停止余音', RT20:'连接中关闭', RT21:'关闭或切回旧模式',
  RT22:'资源释放已确认', RT23:'释放后显式重新开启', RT24:'空闲连接或设备失败',
  RT25:'采集中设备或传输失败', RT26:'提交失败或超时', RT27:'响应协议或保存失败',
  RT28:'播放失败', RT29:'失败后关闭资源', RT30:'迟到事件保持关闭',
  RT31:'关闭后事件不复活', RT32:'旧回答事件被隔离', RT33:'工具执行结果无法确认',
  RT34:'当前输入取消已确认', RT35:'当前回答停止与截断已确认', RT36:'取消输入中关闭会话',
  RT37:'停止回答中关闭会话', RT38:'输入取消无法确认', RT39:'播放位置或截断无法确认',
  RT40:'迟到输入事件被隔离', RT41:'迟到回答事件被隔离', RT42:'无音频结束不提交',
};
const options = {section:'实时语音会话状态机', labels};
const documented = await readDocumentedMachine(documentUrl, options);

function pcm(base64) {
  assert.match(base64, /^(?:[A-Za-z0-9+/]{4})*(?:[A-Za-z0-9+/]{2}==|[A-Za-z0-9+/]{3}=)?$/,
    'canonical base64 required');
  const bytes = Buffer.from(base64, 'base64');
  assert.equal(bytes.toString('base64'), base64, 'base64 must round-trip');
  assert.equal(bytes.length % 2, 0, 'PCM16 sample boundary');
  return bytes;
}

function validateAssets(value) {
  const e = value.events;
  assert.equal(value.kind, 'synthetic_protocol_fixture_catalog');
  assert.equal(value.model, 'gpt-realtime-2.1');
  assert.equal(value.url, 'wss://api.openai.com/v1/realtime?model=gpt-realtime-2.1');
  assert.deepEqual(value.format, {type:'audio/pcm',rate:24000,channels:1,bitsPerSample:16,
    signed:true,endianness:'little',container:'none'});
  const session = e.sessionUpdate.session;
  assert.equal(session.type, 'realtime');
  assert.deepEqual(session.output_modalities, ['audio']);
  assert.equal(session.audio.input.turn_detection, null);
  for (const side of ['input','output']) {
    assert.deepEqual(session.audio[side].format, {type:'audio/pcm',rate:24000});
  }
  for (const field of ['modalities','input_audio_format','output_audio_format','voice','temperature']) {
    assert.equal(Object.hasOwn(session, field), false, 'no old beta session field: ' + field);
  }
  assert.equal(e.responseCreated.type, 'response.created');
  assert.equal(e.audioDelta20ms.type, 'response.output_audio.delta');
  assert.equal(e.audioDone.type, 'response.output_audio.done');
  assert.equal(e.functionArgumentsDone.type, 'response.function_call_arguments.done');
  assert.equal(e.itemTruncate10ms.type, 'conversation.item.truncate');
  assert.equal(e.responseCancelled.response.status, 'cancelled');
  assert.equal(e.responseFailed.response.status, 'failed');
  assert.equal(e.responseIncomplete.response.status, 'incomplete');
  for (const key of ['response_id','item_id','output_index','content_index']) {
    assert.ok(Object.hasOwn(e.audioDelta20ms, key), 'missing correlation field: ' + key);
    assert.equal(e.audioDelta20ms[key], e.audioDone[key]);
  }
  const input = pcm(e.inputAppend200ms.audio);
  const output = pcm(e.audioDelta20ms.delta);
  assert.equal(input.length, 9600);
  assert.equal(input.length / 48, 200);
  assert.equal(output.length, 960);
  assert.equal(output.length / 48, 20);
  assert.equal(e.itemTruncate10ms.audio_end_ms, 240 * 1000 / 24000, 'truncate uses 240 played frames');
  assert.notEqual(e.itemTruncate10ms.audio_end_ms, output.length / 48, 'received is not played');
  assert.equal(e.itemTruncate10ms.item_id, e.audioDelta20ms.item_id);
  assert.equal(e.itemTruncate10ms.content_index, e.audioDelta20ms.content_index);
  assert.equal(e.functionArgumentsDone.call_id, e.toolOutput.item.call_id);
  assert.deepEqual(JSON.parse(e.functionArgumentsDone.arguments), {card_id:'fixture-card'});
  assert.equal(JSON.parse(e.toolOutput.item.output).found, true);
  assert.equal(e.configError.error.event_id, e.invalidSessionUpdate.event_id);
  assert.notEqual(e.configError.event_id, e.invalidSessionUpdate.event_id);
}

const ready = [{event:'RT01',state:'Connecting'},{event:'RT03',state:'Ready'}];
const capturing = [...ready,{event:'RT05',state:'Capturing'}];
const responding = [...capturing,{event:'RT06',state:'Capturing'},
  {event:'RT07',state:'Committing'},{event:'RT08',state:'Responding'}];

test('ASSETS ONLY: GA fixtures have correlation, raw PCM and genuine played-vs-received distinction', () => {
  validateAssets(catalog);
});

test('negative fixture: wrong rate, legacy event, malformed PCM and fake played position are rejected', () => {
  for (const mutate of [
    value => { value.events.sessionUpdate.session.audio.input.format.rate = 16000; },
    value => { value.events.audioDone.type = 'response.audio.done'; },
    value => { value.events.audioDelta20ms.delta = '===='; },
    value => { value.events.itemTruncate10ms.audio_end_ms = 20; },
    value => { delete value.events.audioDelta20ms.item_id; },
    value => { value.events.toolOutput.item.call_id = 'wrong-call'; },
  ]) {
    const broken = structuredClone(catalog);
    mutate(broken);
    assert.throws(() => validateAssets(broken));
  }
});

test('ASSETS ONLY: canonical state graph parses and synthetic happy path separates drain from heard', () => {
  assert.equal(Object.keys(labels).length, 42);
  const trace = [...responding,{event:'RT09',state:'Responding'},
    {event:'RT13',state:'Draining'},{event:'RT14',state:'Ready'}];
  documented.machine.verifyTrace(trace);
  assert.match(documented.location('RT14'), /gpt-realtime\.md:\d+ \[RT14\]/);
});

test('ASSETS ONLY: synthetic cancellation and interruption return to Ready without close', () => {
  documented.machine.verifyTrace([...capturing,{event:'RT15',state:'Cancelling'},
    {event:'RT40',state:'Cancelling'},{event:'RT34',state:'Ready'}]);
  documented.machine.verifyTrace([...capturing,{event:'RT42',state:'Cancelling'},
    {event:'RT34',state:'Ready'}]);
  documented.machine.verifyTrace([...responding,{event:'RT17',state:'Interrupting'},
    {event:'RT41',state:'Interrupting'},{event:'RT35',state:'Ready'}]);
});

test('ASSETS ONLY: synthetic tool success and revoked authorization have different terminal evidence', () => {
  documented.machine.verifyTrace([...responding,{event:'RT10',state:'ToolReady'},
    {event:'RT11',state:'Responding'},{event:'RT13',state:'Draining'},{event:'RT14',state:'Ready'}]);
  documented.machine.verifyTrace([...responding,{event:'RT10',state:'ToolReady'},
    {event:'RT12',state:'Failed'},{event:'RT29',state:'Stopping'},{event:'RT22',state:'Off'}]);
});

test('negative state traces: missing commit ACK and reported-heard-at-generation are rejected', () => {
  assert.throws(() => documented.machine.verifyTrace([...capturing,
    {event:'RT07',state:'Committing'},{event:'RT09',state:'Responding'}]), /RT09|Illegal event/);
  assert.throws(() => documented.machine.verifyTrace([...responding,
    {event:'RT13',state:'Ready'}]), /RT13.*expected Draining/);
  assert.throws(() => documented.machine.verifyTrace([...responding,
    {event:'RT10',state:'ToolReady'},{event:'RT12',state:'Responding'}]), /RT12.*expected Failed/);
});

test('negative state labels: semantic drift is rejected by the existing documented-machine checker', async () => {
  await assert.rejects(readDocumentedMachine(documentUrl, {
    section:options.section, labels:{...labels,RT03:'socket open already means ready'},
  }), /RT03.*No matching test action/);
});
