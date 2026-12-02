import savedApi from '../../support/desktop/saved-api-fixture.cjs';
import assert from 'node:assert/strict';
import {createHash, randomUUID} from 'node:crypto';
import {once} from 'node:events';
import {mkdtemp, readFile, realpath, rm} from 'node:fs/promises';
import {createServer} from 'node:http';
import {homedir, tmpdir} from 'node:os';
import {join} from 'node:path';
import {setTimeout as delay} from 'node:timers/promises';
import test from 'node:test';
import hostFixture from '../../support/desktop/isolated-host.cjs';
import settingsFixture from '../../support/desktop/settings-fixture.cjs';
import {readDocumentedMachine} from '../../support/model/documented-machine.mjs';

const spec = new URL('../../../../docs/platform/windows/pen-annotation.md', import.meta.url);
const skillFile = new URL('../../../../plugin/skill/pen-annotation/SKILL.md', import.meta.url);
const defaultPng = new URL('../../../fixtures/pen-annotation-seven.png', import.meta.url);
const deviceId = 'pen-input';
const skillId = 'pen-annotation';
const labels = {
  PEN01: '确认圈图与口述',
  PEN02: '重复确认同一草稿',
  PEN03: '收到对应答复',
  PEN04: '转写失败',
  PEN05: '保留原图并补字',
  PEN06: '缺少已启用的设备或 Skill',
};

// Valid mono PCM16. The loopback ASR recognises this fixture by its bytes.
function syntheticWav() {
  const samples = 3200;
  const wav = Buffer.alloc(44 + samples * 2);
  wav.write('RIFF');
  wav.writeUInt32LE(wav.length - 8, 4);
  wav.write('WAVEfmt ', 8);
  wav.writeUInt32LE(16, 16);
  wav.writeUInt16LE(1, 20);
  wav.writeUInt16LE(1, 22);
  wav.writeUInt32LE(16000, 24);
  wav.writeUInt32LE(32000, 28);
  wav.writeUInt16LE(2, 32);
  wav.writeUInt16LE(16, 34);
  wav.write('data', 36);
  wav.writeUInt32LE(samples * 2, 40);
  for (let i = 0; i < samples; i++) wav.writeInt16LE(Math.round(4000 * Math.sin(i / 8)), 44 + i * 2);
  return wav;
}

async function until(observe, description) {
  const end = Date.now() + 20000;
  do {
    const value = await observe();
    if (value) return value;
    await delay(50);
  } while (Date.now() < end);
  assert.fail('Timed out: ' + description);
}

test('圈画设备与批注 Skill 经真实宿主发送一条图文消息', {timeout:120000}, async () => {
  const {machine} = await readDocumentedMachine(spec, {section:'确认与答复', labels});
  const png = await readFile(process.env.REDUCTION_TEST_ANNOTATION_PNG || defaultPng);
  const wav = syntheticWav();
  const skill = await readFile(skillFile, 'utf8');
  const instruction = skill.split(/\r?\n/).find(line => /[\u4e00-\u9fff]/.test(line) && line.length > 15 && !/^(#|---|\w+:)/.test(line));
  assert.ok(instruction, 'The Skill resource must contain an annotation instruction');
  const spoken = '红圈里写的是几？';
  const typed = '转写失败后的手写说明：红圈中的数字是多少？';
  const ordinary = '下一条是普通文字消息。';
  const seen = [];
  let asrCalls = 0, ordinaryCalls = 0, failAsr = false, providerError;
  function answerModel(res, answer) {
    const response = {id:'resp_' + randomUUID(), status:'completed',
      output:[{type:'message', role:'assistant', content:[{type:'output_text', text:answer}]}]};
    res.writeHead(200, {'Content-Type':'text/event-stream'});
    res.end('data: ' + JSON.stringify({type:'response.completed', response}) + '\n\n');
  }

  const api = createServer(async (req, res) => {
    try {
      const chunks = [];
      for await (const part of req) chunks.push(part);
      const bytes = Buffer.concat(chunks);
      if (req.url === '/v1/tools/tts') {
        // Updating speech settings can prime the host's voice cues.
        res.writeHead(200, {'Content-Type':'application/octet-stream'}).end(Buffer.alloc(3200));
        return;
      }
      if (req.url === '/v1/tools/asr') {
        asrCalls++;
        assert.equal(req.headers.authorization, 'Bearer synthetic-voice-key');
        assert.ok(bytes.includes(wav), 'ASR must receive the fixture audio bytes');
        res.writeHead(failAsr ? 401 : 200, {'Content-Type':'application/json'});
        res.end(JSON.stringify(failAsr ? {error:{message:'fixture rejection'}} : {text:spoken}));
        return;
      }
      assert.equal(req.url, '/v1/responses');
      const body = JSON.parse(bytes.toString());
      assert.equal(body.model, 'gpt-6.2-astra-dot');
      const latest = body.input.filter(row => row.role === 'user').at(-1);
      const texts = latest.content.filter(part => part.type === 'input_text').map(part => part.text);
      const images = latest.content.filter(part => part.type === 'input_image');
      const privileged = body.input.filter(row => row.role === 'developer' || row.role === 'system');
      const withSkill = JSON.stringify([body.instructions, ...privileged]).includes(instruction.trim());
      if (texts.length === 1 && texts[0] === ordinary) {
        assert.equal(withSkill, false, 'Annotation instructions must end with the annotation turn');
        assert.equal(images.length, 0);
        ordinaryCalls++;
        return answerModel(res, '普通消息已收到。');
      }
      assert.equal(images.length, 1, 'Exactly one crop belongs to this user message');
      assert.equal(images[0].image_url, 'data:image/png;base64,' + png.toString('base64'));
      assert.ok(withSkill, 'The active Skill must reach this turn');
      assert.equal(texts.length, 1);
      // The chat pipeline appends the persisted image reference after the authored question.
      assert.equal(texts[0].split('\n')[0], seen.length === 0 ? spoken : typed);
      assert.ok(!texts[0].includes(instruction.trim()));
      const answer = '圈中的是 7。批注 ' + (seen.length + 1);
      seen.push({answer, finish:() => answerModel(res, answer)});
    } catch (error) {
      providerError = error;
      res.writeHead(400).end('unexpected fixture request');
    }
  });
  api.listen(0, '127.0.0.1');
  await once(api, 'listening');
  const origin = 'http://127.0.0.1:' + api.address().port;
  // The Windows JDK opens a Unix-domain socket in USERPROFILE. Use a short,
  // private profile outside the redirected Windows Temp directory.
  const parent = process.platform === 'win32' ? homedir() : tmpdir();
  const home = await mkdtemp(join(await realpath(parent), 'rd-pen-'));
  let host;
  try {
    const openHost = () => hostFixture.open(home, undefined, {...process.env, HOME:home, USERPROFILE:home,
      CODEX_HOME:join(home,'.codex')});
    host = await openHost();
    await savedApi.saveLocalApi(host.post.bind(host),'dot',origin+'/v1/responses');
    await savedApi.saveAudio(host.post.bind(host),origin,'synthetic-voice-key');
    const annotation = request => host.post('/pet/annotation', request);
    const available = () => annotation({action:'available'});
    const enable = (id, enabled) => host.post('/chief/tool-plugins', {id, enabled});
    const setAutoStart = autoStart => host.post('/chief/tool-plugins', {id:deviceId, autoStart});
    const penSettings = async () => {
      const catalog = await host.post('/chief/tool-plugins', {});
      return catalog.plugins.find(plugin => plugin.id === deviceId);
    };
    const settings = JSON.parse(await host.call('loadSettings', []));
    delete settings.modelSettings;
    settings.apiKey = 'synthetic-voice-key';
    settings.autoSpeak = false;
    settings.roleModels.assistant.plugin = 'dot-astra';
    assert.equal(await settingsFixture.saveSettings(host.call.bind(host), settings), true);
    const clip = {png:png.toString('base64'), wav:wav.toString('base64')};
    const confirm = (id, payload = clip) => annotation({action:'submit', id, ...payload});
    const state = id => annotation({action:'status', id});
    const traces = [];
    const observed = async (id, wanted) => until(async () => {
      if (providerError) throw providerError;
      const receipt = await state(id);
      assert.equal(receipt.id, id);
      if (receipt.state === 'error') assert.fail(JSON.stringify(receipt));
      return receipt.state === wanted && receipt;
    }, wanted);
    const modelReceived = count => until(() => {
      if (providerError) throw providerError;
      return seen.length === count;
    }, 'image + text at model');

    assert.deepEqual(await available(), {enabled:false, autoStart:false}, 'A fresh profile must opt in');
    await assert.rejects(setAutoStart(true), /HTTP 4\d\d/);
    assert.equal((await penSettings()).autoStart, false, 'A missing plugin must block auto-start');
    for (const [on, off] of [[deviceId, skillId], [skillId, deviceId]]) {
      await enable(on, true);
      await enable(off, false);
      assert.equal((await annotation({action:'available'})).enabled, false);
      await assert.rejects(confirm(randomUUID()), /HTTP 403/);
      assert.equal(asrCalls, 0);
      assert.equal(seen.length, 0);
      traces.push([{event:'PEN06', state:'Denied'}]);
    }
    await enable(deviceId, true);
    await enable(skillId, true);
    assert.deepEqual(await available(), {enabled:true, autoStart:false});
    await setAutoStart(true);
    assert.deepEqual(await available(), {enabled:true, autoStart:true});
    assert.equal((await penSettings()).autoStart, true);
    await host.close();
    host = await openHost();
    assert.deepEqual(await available(), {enabled:true, autoStart:true}, 'Auto-start must survive host restart');
    for (const id of [deviceId, skillId]) {
      await enable(id, false);
      assert.deepEqual(await available(), {enabled:false, autoStart:false});
      await enable(id, true);
      assert.deepEqual(await available(), {enabled:true, autoStart:false}, 'Revocation must require a new opt-in');
      await setAutoStart(true);
    }
    await setAutoStart(false);
    assert.deepEqual(await available(), {enabled:true, autoStart:false}, 'Manual annotation must stay available');
    assert.equal(asrCalls, 0);
    assert.equal(seen.length, 0);

    const first = randomUUID();
    await confirm(first);
    await modelReceived(1);
    assert.equal(asrCalls, 1);
    await confirm(first);
    assert.equal(asrCalls, 1);
    seen[0].finish();
    assert.equal((await observed(first, 'done')).text, seen[0].answer);
    assert.equal((await confirm(first)).state, 'done');
    assert.equal(seen.length, 1);
    traces.push([{event:'PEN01', state:'Sent'}, {event:'PEN02', state:'Sent'}, {event:'PEN03', state:'Answered'}]);

    failAsr = true;
    const second = randomUUID();
    await confirm(second);
    await observed(second, 'needs-text');
    assert.equal(seen.length, 1, 'A failed ASR cannot create a chat turn');
    await confirm(second, {png:clip.png, text:typed});
    await modelReceived(2);
    assert.equal(asrCalls, 2, 'Supplying text must not retranscribe');
    seen[1].finish();
    assert.equal((await observed(second, 'done')).text, seen[1].answer);
    assert.equal((await state(first)).text, seen[0].answer, 'Late polling must keep the original reply');
    traces.push([{event:'PEN04', state:'Recoverable'}, {event:'PEN05', state:'Sent'}, {event:'PEN03', state:'Answered'}]);
    await host.close();
    host = await openHost();
    assert.equal((await confirm(first)).text, seen[0].answer, 'A retry after restart must recover the same answer');
    assert.equal(asrCalls, 2);
    assert.equal(seen.length, 2);
    const history = JSON.parse(await host.call('loadHistory', []));
    assert.deepEqual(history.filter(row => row.role === 'user').map(row => row.content), [spoken, typed].map(text=>text+'\n［附件：圈画.png］'));
    assert.deepEqual(history.filter(row => row.role === 'assistant').map(row => row.content), seen.map(call => call.answer));
    for (const row of history.filter(row => row.role === 'user')) {
      assert.equal(row.attachments.length, 1, 'The user message must retain its image');
      const attachment = row.attachments[0];
      const original = await fetch(host.base + '/message-original/' + row.id + '/' + attachment.id);
      assert.equal(original.status, 200);
      assert.equal(original.headers.get('content-type'), 'image/png');
      assert.deepEqual(Buffer.from(await original.arrayBuffer()), png);
    }
    assert.equal(await host.call('submitText', [ordinary]), true);
    await until(async () => {
      if (providerError) throw providerError;
      return JSON.parse(await host.call('loadHistory', [])).some(row => row.content === '普通消息已收到。');
    }, 'ordinary reply without annotation Skill');
    assert.equal(ordinaryCalls, 1);
    assert.deepEqual(machine.verifyCoverage(traces).sort(), Object.keys(labels).sort());
    assert.throws(() => machine.verifyTrace([{event:'PEN04',state:'Sent'}]), /PEN04/);
    assert.equal(providerError, undefined);
    console.log('PASS ' + seen.length + ' correlated annotations, ' + asrCalls + ' ASR calls, PEN01–PEN06, PNG ' +
      createHash('sha256').update(png).digest('hex'));
  } finally {
    if (host) await host.close();
    api.closeAllConnections();
    await new Promise(resolve => api.close(resolve));
    assert.equal(await realpath(home), home, 'The isolated profile must still resolve to the directory we created');
    await rm(home, {recursive:true, force:true, maxRetries:3, retryDelay:100});
  }
});
