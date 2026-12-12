import assert from 'node:assert/strict';
import test from 'node:test';
import {readDocumentedMachine} from '../../../support/model/documented-machine.mjs';

// The JUnit contract (test/model/DoubaoRealtimeTest.kt) drives the real streaming adapter against
// a loopback WebSocket server. This check binds those scenarios to the canonical RTV edges and
// proves every reachable edge is exercised. Behaviour evidence lives in the JUnit assertions.
const documentUrl = new URL('../../../../../docs/plugin/standard/voice/doubao-realtime.md', import.meta.url);
const labels = {
  RTV01:'按下且密钥存在', RTV13:'缺密钥或密钥无效',
  RTV02:'收到 session.created', RTV03:'送出第一段麦克风音频',
  RTV04:'收到 partial（替换当前句暂定文字）', RTV05:'收到 completed（追加定稿，清空暂定）',
  RTV06:'松手，发 session.close', RTV07:'收到尾句 completed 与 session.closed',
  RTV08:'取消录音', RTV16:'取消已提交的录音', RTV09:'连接关闭，未交出任何文字',
  RTV10:'鉴权或网络失败、连接超时', RTV12:'中途断线（已显示的暂定文字作废）',
  RTV11:'定稿超时或服务端 error', RTV14:'连接关闭并提示原因', RTV15:'交付后回到未开始',
};
const documented = await readDocumentedMachine(documentUrl, {section:'实时链路状态机', labels});
const selection = await readDocumentedMachine(documentUrl,
  {section:'语音服务选择', labels:{VS01:'页面保存选择实时语音', VS02:'页面保存选择语音与朗读'}});
const speakLabels = {
  SPK01:'送入一句', SPK02:'收到音频块', SPK03:'打断或播放拒绝', SPK04:'收到 response.done',
  SPK05:'收到 response.canceled', SPK06:'取消后收到 response.done', SPK07:'取消后连接关闭',
  SPK08:'服务端 error', SPK09:'连接关闭或读线程到期', SPK10:'取消后读线程到期',
  SPK11:'说完后回到未开始', SPK12:'被打断后回到未开始', SPK13:'失败后重建连接',
};
const speak = await readDocumentedMachine(documentUrl, {section:'说的链路状态机', labels:speakLabels});

const HAPPY = [
  {event:'RTV01', state:'Connecting'}, {event:'RTV02', state:'Ready'},
  {event:'RTV03', state:'Listening'}, {event:'RTV04', state:'Listening'},
  {event:'RTV05', state:'Listening'}, {event:'RTV06', state:'Finalizing'},
  {event:'RTV07', state:'Done'}, {event:'RTV15', state:'Idle'},
];
const CANCEL_LISTENING = [
  {event:'RTV01', state:'Connecting'}, {event:'RTV02', state:'Ready'},
  {event:'RTV03', state:'Listening'}, {event:'RTV08', state:'Cancelling'},
  {event:'RTV09', state:'Idle'},
];
const CANCEL_FINALIZING = [
  {event:'RTV01', state:'Connecting'}, {event:'RTV02', state:'Ready'},
  {event:'RTV03', state:'Listening'}, {event:'RTV06', state:'Finalizing'},
  {event:'RTV16', state:'Cancelling'}, {event:'RTV09', state:'Idle'},
];

test('canonical RTV graph covers every edge with observable evidence', () => {
  const covered = documented.machine.verifyCoverage([
    HAPPY,
    CANCEL_LISTENING,
    CANCEL_FINALIZING,
    [{event:'RTV13', state:'Failed'}, {event:'RTV14', state:'Idle'}],
    [{event:'RTV01', state:'Connecting'}, {event:'RTV10', state:'Failed'}, {event:'RTV14', state:'Idle'}],
    [...HAPPY.slice(0, 3), {event:'RTV12', state:'Failed'}, {event:'RTV14', state:'Idle'}],
    [...HAPPY.slice(0, 4), {event:'RTV06', state:'Finalizing'}, {event:'RTV11', state:'Failed'},
      {event:'RTV14', state:'Idle'}],
  ]);
  assert.deepEqual(new Set(covered), new Set(Object.keys(labels)));
  assert.match(documented.location('RTV06'), /doubao-realtime\.md:\d+ \[RTV06\]/);
});

test('each documented edge points at a stable line and correct state pair', () => {
  const expected = {
    RTV01:['Idle','Connecting'], RTV02:['Connecting','Ready'], RTV03:['Ready','Listening'],
    RTV04:['Listening','Listening'], RTV05:['Listening','Listening'],
    RTV06:['Listening','Finalizing'], RTV07:['Finalizing','Done'],
    RTV09:['Cancelling','Idle'], RTV10:['Connecting','Failed'], RTV11:['Finalizing','Failed'],
    RTV16:['Finalizing','Cancelling'],
    RTV12:['Listening','Failed'], RTV13:['Idle','Failed'], RTV14:['Failed','Idle'],
    RTV15:['Done','Idle'],
  };
  for (const [id, [from, to]] of Object.entries(expected)) {
    const witness = documented.machine.coverage().witnesses.find(edge => edge.id === id);
    assert.ok(witness, 'missing witness for ' + id);
    assert.equal(witness.from, from, id);
    assert.equal(witness.to, to, id);
  }
  const cancel = documented.machine.coverage().witnesses.find(edge => edge.id === 'RTV08');
  assert.ok(cancel);
  assert.equal(cancel.from, 'Listening');
  assert.equal(cancel.to, 'Cancelling');
});

test('negative control: a misreported state is rejected at the offending edge', () => {
  assert.throws(() => documented.machine.verifyTrace([
    {event:'RTV01', state:'Connecting'},
    {event:'RTV02', state:'Ready'},
    {event:'RTV03', state:'Ready'},
  ]), /RTV03.*expected Listening, observed "Ready"/);
});

test('canonical SPK graph covers every speak outcome with observable evidence', () => {
  const covered = speak.machine.verifyCoverage([
    [{event:'SPK01', state:'Speaking'}, {event:'SPK02', state:'Speaking'},
      {event:'SPK04', state:'Done'}, {event:'SPK11', state:'Idle'}],
    [{event:'SPK01', state:'Speaking'}, {event:'SPK03', state:'Cancelling'},
      {event:'SPK05', state:'Interrupted'}, {event:'SPK12', state:'Idle'}],
    [{event:'SPK01', state:'Speaking'}, {event:'SPK03', state:'Cancelling'},
      {event:'SPK06', state:'Interrupted'}, {event:'SPK12', state:'Idle'}],
    [{event:'SPK01', state:'Speaking'}, {event:'SPK03', state:'Cancelling'},
      {event:'SPK07', state:'Interrupted'}, {event:'SPK12', state:'Idle'}],
    [{event:'SPK01', state:'Speaking'}, {event:'SPK08', state:'Failed'}, {event:'SPK13', state:'Idle'}],
    [{event:'SPK01', state:'Speaking'}, {event:'SPK09', state:'Failed'}, {event:'SPK13', state:'Idle'}],
    [{event:'SPK01', state:'Speaking'}, {event:'SPK03', state:'Cancelling'},
      {event:'SPK10', state:'Failed'}, {event:'SPK13', state:'Idle'}],
  ]);
  assert.deepEqual(new Set(covered), new Set(Object.keys(speakLabels)));
  assert.match(speak.location('SPK05'), /doubao-realtime\.md:\d+ \[SPK05\]/);
});

test('the voice-service choice has both documented edges', () => {
  selection.machine.verifyCoverage([
    [{event:'VS01', state:'Realtime'}, {event:'VS02', state:'Separate'}],
  ]);
  assert.match(selection.location('VS02'), /doubao-realtime\.md:\d+ \[VS02\]/);
});
