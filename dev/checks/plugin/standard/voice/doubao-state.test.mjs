import assert from 'node:assert/strict';
import test from 'node:test';
import {readDocumentedMachine} from '../../../support/model/documented-machine.mjs';

// The JUnit contract (test/model/DoubaoRealtimeAudioTest.kt) drives the real adapter against a
// loopback WebSocket server. This check binds those scenarios to the canonical DB edges and
// proves every reachable edge is exercised. Like the GPT Realtime asset check, the traces here
// are synthetic labels; behaviour evidence lives in the JUnit assertions.
const documentUrl = new URL('../../../../../docs/plugin/standard/voice/doubao-realtime.md', import.meta.url);
const labels = {
  DB01:'连接并收到 session.created', DB02:'鉴权或网络失败', DB03:'开始上传录音',
  DB04:'提交并取得听写文字', DB05:'取消录音', DB06:'送入要念的文字',
  DB07:'念完', DB08:'被打断', DB09:'听写失败或超时', DB11:'合成失败或超时',
  DB10:'关闭连接',
};
const documented = await readDocumentedMachine(documentUrl, {section:'状态', labels});
const selection = await readDocumentedMachine(documentUrl,
  {section:'语音服务选择', labels:{VS01:'选择豆包', VS02:'选择分开'}});

const ASR_HAPPY = [
  {event:'DB01', state:'Ready'}, {event:'DB03', state:'Hearing'}, {event:'DB04', state:'Ready'},
];
const ASR_CANCELLED = [
  {event:'DB01', state:'Ready'}, {event:'DB03', state:'Hearing'}, {event:'DB05', state:'Ready'},
];
const TTS_HAPPY = [
  {event:'DB01', state:'Ready'}, {event:'DB06', state:'Speaking'}, {event:'DB07', state:'Ready'},
];
const TTS_INTERRUPTED = [
  {event:'DB01', state:'Ready'}, {event:'DB06', state:'Speaking'}, {event:'DB08', state:'Ready'},
];

test('canonical DB state graph covers every edge with observable evidence', () => {
  assert.equal(Object.keys(labels).length, 11);
  const covered = documented.machine.verifyCoverage([
    ASR_HAPPY,
    ASR_CANCELLED,
    TTS_HAPPY,
    TTS_INTERRUPTED,
    [{event:'DB02', state:'Failed'}, {event:'DB10', state:'Idle'}],
    [...ASR_HAPPY.slice(0, 2), {event:'DB09', state:'Failed'}, {event:'DB10', state:'Idle'}],
    [...TTS_HAPPY.slice(0, 2), {event:'DB11', state:'Failed'}, {event:'DB10', state:'Idle'}],
  ]);
  assert.deepEqual(new Set(covered), new Set(Object.keys(labels)));
  assert.match(documented.location('DB05'), /doubao-realtime\.md:\d+ \[DB05\]/);
});

test('each documented edge points at a stable line and correct state pair', () => {
  const expected = {
    DB01:['Idle','Ready'], DB02:['Idle','Failed'], DB03:['Ready','Hearing'],
    DB04:['Hearing','Ready'], DB05:['Hearing','Ready'], DB06:['Ready','Speaking'],
    DB07:['Speaking','Ready'], DB08:['Speaking','Ready'], DB09:['Hearing','Failed'],
    DB11:['Speaking','Failed'], DB10:['Failed','Idle'],
  };
  for (const [id, [from, to]] of Object.entries(expected)) {
    const witness = documented.machine.coverage().witnesses.find(edge => edge.id === id);
    assert.ok(witness, 'missing witness for ' + id);
    assert.equal(witness.from, from, id);
    assert.equal(witness.to, to, id);
  }
});

test('negative control: a misreported state is rejected at the offending edge', () => {
  assert.throws(() => documented.machine.verifyTrace([
    {event:'DB01', state:'Ready'},
    {event:'DB03', state:'Hearing'},
    {event:'DB04', state:'Hearing'},
  ]), /DB04.*expected Ready, observed "Hearing"/);
});

test('the voice-service choice has both documented edges', () => {
  selection.machine.verifyCoverage([
    [{event:'VS01', state:'Doubao'}, {event:'VS02', state:'Separate'}],
  ]);
  assert.match(selection.location('VS02'), /doubao-realtime\.md:\d+ \[VS02\]/);
});
