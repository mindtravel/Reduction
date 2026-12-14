import {importSource} from '../../support/browser/source-modules.mjs';
import assert from 'node:assert/strict';
import test from 'node:test';
import {readFile} from 'node:fs/promises';
import path from 'node:path';
import {fileURLToPath} from 'node:url';
import {execFile} from 'node:child_process';
import {promisify} from 'node:util';
import {readDocumentedMachine} from '../../support/model/documented-machine.mjs';
const {prepareUpdateInstall} = await importSource('js/features/chat/update-install.js');
const {ComposerDrafts} = await importSource('js/features/chat/composer-drafts.js');

const labels = {
  U01:'联网打开应用', U02:'已是当前版本', U03:'发现适用补丁', U04:'发现跨版本更新', U05:'补丁缺失或校验失败',
  U06:'补丁重建并校验成功', U07:'网络中断', U08:'恢复网络并重新打开', U09:'整包校验通过', U10:'整包校验失败',
  U11:'请求系统安装', U12:'返回旧版且安装未完成', U13:'重开后读到新版本',
  U14:'未请求安装时保持可用', U15:'忙碌或草稿未就绪时暂缓安装', U16:'校验期间变忙或退到后台',
};

const feedbackLabels = {
  MF01:'手动检查', MF02:'手动检查成功且无可用更新', MF03:'再次检查',
  MF04:'自动检查无可用更新', MF05:'检查失败', MF06:'重试检查',
  MF07:'手动检查没有已配对电脑', MF08:'读回已验证安装包',
  MF09:'再次检查可用安装包', MF10:'手动加入在途检查', MF11:'自动检查开始',
};
const feedbackIds = ['manual-equal', 'manual-lower', 'manual-before-auto', 'auto-after-manual',
  'manual-again', 'manual-error', 'auto-error', 'manual-recovered', 'ready-restored',
  'ready-rechecked', 'ready-network-fallback', 'no-channel', 'joined-current', 'joined-error', 'joined-ready'];
const updateEvidence = process.env.REDUCTION_UPDATE_EVIDENCE_DIR ||
  fileURLToPath(new URL('../../../../platform/android/build/reports/update-controller/testReleaseUnitTest', import.meta.url));
const updateTestTask = process.env.REDUCTION_UPDATE_TEST_TASK || ':platform:android:testReleaseUnitTest';

async function nativeReceipt(name, producer) {
  const report = JSON.parse(await readFile(path.join(updateEvidence, name), 'utf8'));
  assert.equal(report.schema, 1, name + ' schema');
  assert.equal(report.producer, producer, name + ' producer');
  assert.equal(report.testTask, updateTestTask, name + ' must belong to the requested native test task');
  return report;
}

function feedbackTraces(report) {
  assert.equal(report.schema, 1);
  assert.equal(report.producer, 'UpdateControllerTest');
  assert.deepEqual(report.cases.map(row => row.id).sort(), [...feedbackIds].sort());
  const groups = new Map();
  const states = {idle:'Idle', checking:'Checking', 'up-to-date':'Current', ready:'Ready', error:'Failed'};
  for (const row of report.cases) {
    assert.equal(row.installAttempts, 0);
    assert(typeof row.sequence === 'string' && row.sequence);
    const errors = row.events.filter(event => event.wire === 'onUpdateError');
    const emitted = row.events.filter(event => event.wire === 'onUpdateState');
    if (row.id === 'no-channel') {
      assert.equal(row.state, 'idle');
      assert.deepEqual(row.requests, []);
      assert.equal(errors.length, 1);
      assert.match(errors[0].arguments[0], /请先连接电脑/);
    } else {
      assert.equal(row.requests.filter(url => url.endsWith('manifest.json')).length, 1);
      if (row.id.includes('error')) {
        assert.equal(row.state, 'error');
        assert.equal(errors.length, row.manual ? 1 : 0);
        assert(!emitted.some(event => event.arguments[0] === 'up-to-date'), 'An error cannot report no available update');
      } else if (row.id.startsWith('ready-') || row.id === 'joined-ready') {
        assert.equal(row.state, 'ready');
        assert(row.version);
        assert.equal(errors.length, 0);
      } else {
        assert.equal(row.state, row.manual ? 'up-to-date' : 'idle');
        assert(row.channelCode <= row.installedCode);
        assert.equal(errors.length, 0);
        assert.equal(row.requests.filter(url => url.endsWith('.apk')).length, 0);
      }
    }
    if (row.joined) {
      assert.equal(row.joined.state, 'checking');
      assert.equal(row.joined.requests, 1, 'Joined checks must share one HTTP request');
      assert.equal(row.joined.manualRequests, 3);
      assert.equal(row.requests.filter(url => url.endsWith('.apk')).length, row.id === 'joined-ready' ? 1 : 0);
    }
    let group = groups.get(row.sequence);
    if (!group) {
      assert.equal(row.before, 'idle');
      group = {state:'Idle', trace:[]};
      groups.set(row.sequence, group);
    }
    assert.equal(group.state, states[row.before]);
    for (const event of emitted) {
      const wire = event.arguments[0];
      if (wire === 'available' || wire === 'downloading') {
        assert.equal(row.id, 'joined-ready');
        continue; // The APK download path is covered by U03–U10; this subgraph projects completion feedback.
      }
      const next = states[wire];
      assert(next, 'Unknown controller state: ' + wire);
      const edge = {
        'Idle/Checking':row.joined ? 'MF11' : 'MF01',
        'Checking/Current':'MF02', 'Current/Checking':'MF03', 'Checking/Idle':'MF04',
        'Checking/Failed':'MF05', 'Failed/Checking':'MF06',
        'Checking/Ready':'MF08', 'Ready/Checking':'MF09',
      }[group.state + '/' + next];
      assert(edge, group.state + ' -> ' + next);
      group.trace.push({event:edge, state:next});
      group.state = next;
      if (next === 'Checking' && row.joined) {
        for (let i = 0; i < row.joined.manualRequests; i++) group.trace.push({event:'MF10', state:next});
      }
    }
    if (row.id === 'no-channel') group.trace.push({event:'MF07', state:'Idle'});
    assert.equal(group.state, states[row.state], 'Event stream disagrees with controller.state()');
  }
  return [...groups.values()].map(group => group.trace);
}

test('manual update feedback and joined checks follow actual controller receipts', async () => {
  const model = await readDocumentedMachine(new URL('../../../../docs/platform/android/update.md', import.meta.url),
    {section:'手动检查反馈', labels:feedbackLabels});
  const report = await nativeReceipt('manual-feedback.json', 'UpdateControllerTest');
  const traces = feedbackTraces(report);
  model.machine.verifyCoverage(traces);
  const silent = structuredClone(report);
  silent.cases.find(row => row.id === 'manual-equal').state = 'idle';
  assert.throws(() => feedbackTraces(silent));
  const parallel = structuredClone(report);
  parallel.cases.find(row => row.id === 'joined-current').joined.requests = 2;
  assert.throws(() => feedbackTraces(parallel), /one HTTP request/);
  assert.throws(() => model.machine.verifyCoverage(traces.map(trace => trace.filter(row => row.event !== 'MF10'))), /MF10/);
});

test('settings update button renders real controller outcomes and never installs or reloads itself', async () => {
  await nativeReceipt('manual-feedback.json', 'UpdateControllerTest');
  await promisify(execFile)(process.execPath, [
    fileURLToPath(new URL('./android-update-feedback.mjs', import.meta.url)),
    path.join(updateEvidence, 'manual-feedback.json'),
    path.join(updateEvidence, 'feedback-browser'),
  ], {maxBuffer:2 * 1024 * 1024});
});

test('production controller observations follow the documented install deferral edges', async () => {
  const model = await readDocumentedMachine(new URL('../../../../docs/platform/android/update.md',import.meta.url),{section:'更新状态机',labels});
  const report = await nativeReceipt('controller.json', 'UpdateControllerTest');
  assert.equal(report.status,'passed');
  for (const id of ['U14','U15','U16']) assert(report.transitions.some(row=>row.event===id), model.location(id));
  model.machine.verifyTrace(report.transitions);
  assert.equal(report.explicitInstallCalls,2);
});

test('paired computer observations follow the documented source edges', async () => {
  const utLabels = {
    UT01:'安装阶段放入文件，最后换清单', UT02:'手机经配对连接读到更大的版本号',
    UT03:'手机已是这一版，不下载', UT04:'经配对连接下载并续传',
    UT05:'电脑连不上，保留已下载部分', UT06:'摘要不符，丢弃并保持当前版本',
    UT07:'交给更新状态机 U06 或 U09',
  };
  const model = await readDocumentedMachine(new URL('../../../../docs/platform/android/update.md', import.meta.url),
    {section:'更新来源状态机', labels:utLabels});
  const report = await nativeReceipt('paired-source.json', 'PairedUpdateSourceTest');
  assert.equal(report.status, 'passed');
  model.machine.verifyCoverage(report.traces.map(row => row.records));
  const byId = new Map(report.traces.map(row => [row.id, row.records]));
  const evidence = id => byId.get(id)[0].evidence;
  for (const id of ['UT02', 'UT03', 'UT04', 'UT05', 'UT06', 'UT07']) assert(byId.has(id), id);
  const transfer = evidence('UT04');
  assert.deepEqual(transfer.http.map(line => Number(line.split(' ')[0])), [200, 200, 200, 206]);
  assert.match(transfer.http.at(-1), /bytes=1000-$/);
  assert.match(transfer.apkSha256, /^[a-f0-9]{64}$/);
  assert.equal(transfer.resumedSha256, transfer.apkSha256);
  assert.match(transfer.patchSha256, /^[a-f0-9]{64}$/);
  assert.equal(evidence('UT02').manifestRequests, 1);
  assert.match(evidence('UT02').pairedHostKey, /fixture-host-key/);
  assert.deepEqual(evidence('UT03').fileRequests, []);
  assert(evidence('UT05').rangeOffsets.includes(1000), 'Resume must start at the retained byte offset');
  assert.equal(evidence('UT05').partialRetained, true);
  assert.equal(evidence('UT05').stateAfterInterrupt, 'idle');
  assert.equal(evidence('UT05').errorEventsAfterInterrupt, 0);
  assert.equal(evidence('UT06').installAttempts, 0);
  assert.equal(evidence('UT07').installAttempts, 0);
});

test('install preparation preserves ordinary text through a new composer instance', () => {
  const values = new Map();
  const storage = {getItem:key=>values.get(key)??null,setItem:(key,value)=>values.set(key,value),removeItem:key=>values.delete(key)};
  const original = new ComposerDrafts(storage);
  const words = '尚未发送的文字\n第二行保持原样';
  assert.equal(prepareUpdateInstall({saveDraft:()=>original.edit(words)}),null);
  assert.equal(new ComposerDrafts(storage).text,words);
});

test('memory-only attachments, loading and failed draft writes postpone installation without deleting anything', () => {
  const attachments = [{name:'image.png',base64:'kept-original'}];
  let saves = 0;
  assert.match(prepareUpdateInstall({attachments,saveDraft:()=>saves++}),/附件/);
  assert.equal(attachments[0].base64,'kept-original');
  assert.equal(saves,0);
  assert.match(prepareUpdateInstall({loading:true,saveDraft:()=>saves++}),/附件/);
  assert.match(prepareUpdateInstall({saveDraft:()=>{throw new Error('storage full');}}),/无法保存/);
});


test('resource publication observations follow the documented pinned-page edges', async () => {
  const model = await readDocumentedMachine(new URL('../../../../docs/platform/android/update.md',import.meta.url),{
    section:'界面资源状态机', labels:{A01:'下载界面资源',A02:'准备失败后保留原资源',A03:'完整验证后发布新目录',A04:'旧页面继续读取固定资源',A05:'新页面选用已发布资源'}
  });
  const report = await nativeReceipt('assets.json', 'WebAssetStoreTest');
  assert.equal(report.status,'passed');
  model.machine.verifyCoverage([report.transitions]);
});
