import savedApi from '../../support/desktop/saved-api-fixture.cjs';
import submitReply from '../../support/model/submit-reply-packet.cjs';
// Drives Reduction's computer version end to end in a headless browser, against a stand-in
// The fixture model runs locally. Build the Linux or WSL host with dev/maintenance/start-wsl.sh first.
import http from 'node:http';
import { randomUUID } from 'node:crypto';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { spawn } from 'node:child_process';
import { createRequire } from 'node:module';
const require = createRequire(new URL('../../package.json', import.meta.url));
const puppeteer = require('puppeteer-core');

const root = path.resolve(path.dirname(new URL(import.meta.url).pathname), '../../../..');
const executable = process.env.REDUCTION_TEST_EXECUTABLE || ['wsl','linux']
  .map(platform=>path.join(root,'platform',platform,'build/install/reduction/bin/reduction'))
  .find(candidate=>fs.existsSync(candidate));
if (!executable) throw Error('Build the Linux or WSL desktop distribution, or pass REDUCTION_TEST_EXECUTABLE');
const home = fs.mkdtempSync(path.join(os.tmpdir(), 'reduction-desktop-'));
const asked = { chat: [], tts: [], asr: 0, credentials:[] };

// The stand-in: answers a chat with a tool call and then words, speech with a tone, recognition with text.
const model = http.createServer((req, res) => {
  const chunks = [];
  req.on('data', (c) => chunks.push(c));
  req.on('end', () => {
    const body = Buffer.concat(chunks);
    asked.credentials.push(req.headers.authorization === 'Bearer sk-test-key');
    if (req.url === '/chat/completions') {
      const request = JSON.parse(body.toString());
      asked.chat.push(request);
      res.writeHead(200, { 'content-type': 'text/event-stream' });
      const last = request.messages[request.messages.length - 1];
      const send = (delta, finish) => res.write('data: ' + JSON.stringify({ choices: [{ delta, finish_reason: finish || null }] }) + '\n\n');
      if (last.role === 'user' && last.content.includes('记')) {
        send({ tool_calls: [{ index: 0, id: 'c1', function: { name: 'patch_cards', arguments: JSON.stringify({ summary: '记到备忘卡片', patch: '*** Add Card: 备忘\nPurpose: 零碎待办\n+- 买电池' }) } }] });
        send({}, 'tool_calls');
      } else {
        const answer = last.role === 'tool' ? '记好了，放在备忘卡片里。' : '你好，我在电脑上。';
        send(submitReply.delta(randomUUID(), answer, answer));
        send({}, 'tool_calls');
      }
      res.end('data: [DONE]\n\n');
    } else if (req.url === '/v1/tools/tts') {
      asked.tts.push(JSON.parse(body.toString()).text);
      const pcm = Buffer.alloc(24000 * 2 * 0.3);
      for (let i = 0; i < pcm.length / 2; i++) pcm.writeInt16LE(Math.round(900 * Math.sin(i * 0.11)), i * 2);
      res.writeHead(200, { 'content-type': 'application/octet-stream' });
      res.end(pcm);
    } else if (req.url === '/v1/tools/asr') {
      asked.asr++;
      res.writeHead(200, { 'content-type': 'application/json' });
      res.end(JSON.stringify({ text: '这是说出来的话，完毕。' }));
    } else {
      res.writeHead(404); res.end('{}');
    }
  });
}).listen(8791);

const app = spawn(executable, ['8792'], {
  env: { ...process.env, HOME: home, JAVA_OPTS: '-Duser.home=' + home, DEEPSEEK_API_KEY: '' }
});
let log = '';
app.stdout.on('data', (d) => { log += d; });
app.stderr.on('data', (d) => { log += d; });
await new Promise((resolve) => { const t = setInterval(() => { if (log.includes('已启动')) { clearInterval(t); resolve(); } }, 100); setTimeout(resolve, 20000); });

const errors = [];
const check = (name, ok, detail) => { console.log((ok ? 'ok   ' : 'FAIL ') + name + (ok ? '' : ' ' + JSON.stringify(detail))); if (!ok) errors.push(name); };
const browser = await puppeteer.launch({ executablePath: process.env.CHROME_PATH || '/usr/bin/google-chrome', headless: 'new',
  args: ['--no-sandbox', '--disable-dev-shm-usage', '--use-fake-ui-for-media-stream', '--use-fake-device-for-media-stream', '--autoplay-policy=no-user-gesture-required'] });
const page = await browser.newPage();
page.on('pageerror', (e) => errors.push('page error: ' + e));
await page.setViewport({ width: 1280, height: 860 });
const wait = (ms) => new Promise((resolve) => setTimeout(resolve, ms));
const text = (sel) => page.evaluate((s) => document.querySelector(s)?.textContent || '', sel);

try {
  await page.goto('http://127.0.0.1:8792/', { waitUntil: 'networkidle2' });
  await wait(2200);
  // Sound the page is asked to play is counted, to know that speech really reaches it.
  await page.evaluate(() => {
    window.__played = 0;
    const create = AudioContext.prototype.createBufferSource;
    AudioContext.prototype.createBufferSource = function () { window.__played++; return create.call(this); };
  });

  // A request from another site has no way to give orders.
  const foreign = await page.evaluate(async () => (await fetch('/bridge/loadSettings', { method: 'POST', body: '[]' })).status);
  check('orders without the page\'s header are refused', foreign === 403, foreign);

  // No key yet: the settings sheet is offered; confirm the saved value through the current bridge.
  if (await page.$eval('#settingsSheet', e=>e.classList.contains('hidden'))) await page.click('#settingsBtn');
  await page.waitForSelector('#settingsSheet:not(.hidden)');
  await page.$eval('#advancedSettings', e=>{e.open=true;});
  await page.type('#apiKeyInput', 'sk-test-key');
  await page.$eval('#assistantBase',e=>{e.value='http://127.0.0.1:8791';e.dispatchEvent(new Event('input',{bubbles:true}));});
  await page.type('#assistantKey','sk-test-key');
  await page.click('#saveSettings');
  await wait(300);
  await savedApi.saveAudio(savedApi.postTo('http://127.0.0.1:8792'),'http://127.0.0.1:8791','sk-test-key');
  const persisted = await page.evaluate(async () => {
    const response = await fetch('/bridge/loadSettings',{method:'POST',headers:{'X-Reduction':'1'},body:'[]'});
    return JSON.parse((await response.json()).result);
  });
  check('the key is saved in current settings', persisted.apiKey === 'sk-test-key' &&
    !fs.existsSync(path.join(home, '.config/reduction/settings.json')));

  // A typed question: answered, shown, and spoken through the browser.
  if (process.argv.includes('--saved-endpoints')) {
    const origin='http://127.0.0.1:8792';
    const post=savedApi.postTo(origin);
    await post('/bridge/previewVoice',[randomUUID(),'ignored-form-draft','tide']);
    await post('/bridge/submitText',['你好']);
    const owner=await post('/capture/v2/owners',{protocol:2,ownerId:randomUUID(),kind:'Page'});
    const captureId=randomUUID(),lease={ownerId:owner.ownerId,epoch:owner.epoch,token:owner.token};
    let sequence=0;
    const command=(action,extra={})=>post('/capture/v2/commands',{...lease,commandId:randomUUID(),sequence:++sequence,action,captureId,...extra});
    await command('Begin',{source:'BrowserStream',purpose:'Chat'});
    const ticket=(await command('PrepareSend',{resourceStopped:true})).capture.ticket;
    const wav=Buffer.alloc(3244);
    wav.write('RIFF');wav.writeUInt32LE(3236,4);wav.write('WAVEfmt ',8);wav.writeUInt32LE(16,16);
    wav.writeUInt16LE(1,20);wav.writeUInt16LE(1,22);wav.writeUInt32LE(16000,24);wav.writeUInt32LE(32000,28);
    wav.writeUInt16LE(2,32);wav.writeUInt16LE(16,34);wav.write('data',36);wav.writeUInt32LE(3200,40);
    const upload=await fetch(origin+'/capture/v2/audio/'+ticket,{method:'PUT',headers:{'Content-Type':'audio/wav','X-Reduction':'1','X-Capture-Owner':lease.ownerId,'X-Capture-Token':lease.token,'X-Capture-Epoch':lease.epoch},body:wav});
    check('local host accepted generated WAV',upload.ok);await command('CommitSend');
    for(let i=0;i<100&&!(asked.chat.length&&asked.tts.length&&asked.asr);i++)await wait(100);
    check('saved model, ASR and TTS endpoints received the expected credentials',asked.chat.length>0 && asked.tts.length>0 &&
      asked.asr===1 && asked.credentials.every(Boolean));
  } else {
  await page.click('#micBtn');
  await page.type('#textInput', '你好');
  await page.keyboard.press('Enter');
  await wait(2500);
  const bubbles = await page.evaluate(() => {
    const user=[...document.querySelectorAll('.msg-row.user .bubble')].map(b=>b.textContent.trim());
    const bubble=[...document.querySelectorAll('.msg-row.assistant .bubble')].at(-1);
    return {user, speech:bubble?.querySelector('.assistant-speech')?.textContent.trim(),
      detail:bubble?.querySelector('.assistant-detail')?.textContent.trim()};
  });
  check('a typed question is answered', bubbles.user.join('|') === '你好' &&
    bubbles.speech === '你好，我在电脑上。' && bubbles.detail === '你好，我在电脑上。', bubbles);
  check('the answer is spoken in the browser', asked.tts.some((t) => t.includes('我在电脑上')) && await page.evaluate(() => window.__played) > 0, asked.tts);
  const system = asked.chat[0].messages[0].content;
  check('the assistant knows it is on a computer', system.includes('运行在电脑上') && system.includes('patch_cards'));
  await wait(1200);
  check('the page hears that speaking is over', (await text('#status')).trim() === '', await text('#status'));

  // A tool call: one line in the stream, and the card exists afterwards.
  await page.type('#textInput', '记一下买电池');
  await page.keyboard.press('Enter');
  await wait(3000);
  check('a tool call shows as one line', (await text('.tool-line .tool-summary')) === '记到备忘卡片' && await page.evaluate(() => !!document.querySelector('.tool-line.done')));
  await page.click('#tabCards');
  await wait(300);
  const names = await page.evaluate(() => Array.from(document.querySelectorAll('#cardList .card-row')).map((r) => r.textContent));
  check('the card the assistant wrote is listed, with the task ledger', names.includes('备忘') && names.includes('任务账本'), names);
  check('cards are kept on this computer', fs.readdirSync(path.join(home, '.local/share/reduction/cards')).filter((f) => f.endsWith('.md')).length === 2);
  await page.evaluate(() => Array.from(document.querySelectorAll('#cardList .card-row')).find((r) => r.textContent === '任务账本').click());
  check('the task ledger cannot be edited', await page.evaluate(() => document.getElementById('cardEdit').classList.contains('hidden') && document.getElementById('cardBody').textContent.includes('程序直接写入')));
  await page.click('#cardBack');
  // A picture and a recording: kept by the app, shown and playable in the card, on the computer too.
  const media = await page.evaluate(async () => {
    const png = 'iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8BQDwAEhQGAhKmMIQAAAABJRU5ErkJggg==';
    const picture = window.Android.stageCardAttachment('whiteboard.png','image/png',png);
    const sound = window.Android.stageCardAttachment('note.wav','audio/wav',btoa('RIFF....WAVEfmt '));
    const write = {scope:window.Android.cardWriteScope(), operationId:crypto.randomUUID(), action:'create',
      path:'相册/白板', purpose:'图和录音', content:'<html><body><figure><img alt="白板" data-attachment="media:'+picture+'"></figure><figure><audio controls data-attachment="media:'+sound+'"></audio></figure></body></html>'};
    const created = JSON.parse(window.Android.submitCardWrite(JSON.stringify(write)));
    if (created.status !== 'created') throw Error('媒体样卡未保存');
    window.Native.onCardsChanged('');
    window.Native.onOpenCard(created.cardId);
    await new Promise((resolve) => setTimeout(resolve, 600));
    const doc = document.querySelector('#cardBody iframe')?.contentDocument;
    const image = doc?.querySelector('img');
    const audio = doc?.querySelector('audio');
    let refused = false;
    try { window.Android.stageCardAttachment('', 'image/png', png); } catch { refused = true; }
    return { folder: !!document.querySelector('#cardList .card-folder'), loaded: !!image && image.naturalWidth === 1, audio: !!audio && audio.getAttribute('src') === '/card-media/file/' + sound, refused };
  });
  check('a card shows its picture and plays its recording', media.folder && media.loaded && media.audio && media.refused, media);
  await page.click('#cardBack');
  await page.click('#tabStream');

  // Holding the microphone button: recorded here, recognised, and sent as a question.
  const before = asked.chat.length;
  await page.evaluate(() => document.getElementById('voiceBtn').click());
  const mic = await page.evaluate(() => { const r = document.getElementById('micBtn').getBoundingClientRect(); return { x: r.x + r.width / 2, y: r.y + r.height / 2 }; });
  await page.mouse.move(mic.x, mic.y);
  await page.mouse.down();
  await wait(1800);
  await page.mouse.up();
  await wait(3000);
  const said = await page.evaluate(() => Array.from(document.querySelectorAll('.msg-row.user .bubble')).map((b) => b.textContent.trim()).pop());
  check('holding the microphone button asks by voice', asked.asr === 1 && said === '这是说出来的话' && asked.chat.length > before, { asr: asked.asr, said });

  // The wide-screen layout, and what only a phone can do is not offered.
  const layout = await page.evaluate(() => ({ width: document.querySelector('.app').getBoundingClientRect().width, pc: getComputedStyle(document.getElementById('pcBtn')).display }));
  check('the page sits in one column on a wide screen', layout.width <= 822 && layout.pc === 'none', layout);
  await page.screenshot({ path: '/tmp/desktop-check.png' });

  await (await import('../../plugin/standard/ui/pdf-edit-geometry.mjs')).verifyPdfEditingGeometry(browser,'http://127.0.0.1:8792');
  await (await import('../../plugin/standard/ui/card-directory-interactions.mjs')).verifyCardDirectory(browser,'http://127.0.0.1:8792');

  // History survives a restart of the page.
  await page.reload({ waitUntil: 'networkidle2' });
  await wait(2000);
  check('the conversation is still there after reloading', (await page.evaluate(() => document.querySelectorAll('.msg-row').length)) >= 6);
  }
} catch (error) {
  errors.push(String(error));
}
await browser.close();
app.kill();

// ── with the computer's own loudspeakers and microphone ───────────────────
// Only where the audio tools are installed (platform/wsl/install.sh). A short, quiet tone is really played.
const tools = process.env.REDUCTION_AUDIO_DIR || path.join(os.homedir(), '.local/share/reduction/audio');
if (!process.argv.includes('--saved-endpoints') && fs.existsSync(path.join(tools, 'usr/bin/pacat'))) {
  log = '';
  const own = spawn(executable, ['8793'], {
    env: { ...process.env, JAVA_OPTS: '-Duser.home=' + home, REDUCTION_AUDIO_DIR: tools, DEEPSEEK_API_KEY: '' }
  });
  own.stdout.on('data', (d) => { log += d; });
  await new Promise((resolve) => { const t = setInterval(() => { if (log.includes('已启动')) { clearInterval(t); resolve(); } }, 100); setTimeout(resolve, 20000); });
  check('the computer\'s own sound devices are used', log.includes('这台电脑自己的设备'), log);
  const seen = [];
  const stream = await fetch('http://127.0.0.1:8793/events');
  (async () => { const reader = stream.body.getReader(); const text = new TextDecoder(); for (;;) { const { done, value } = await reader.read(); if (done) break; for (const line of text.decode(value).split('\n')) if (line.startsWith('data: ')) seen.push({ at: Date.now(), ...JSON.parse(line.slice(6)) }); } })().catch(() => {});
  const order = (method, args) => fetch('http://127.0.0.1:8793/bridge/' + method, { method: 'POST', headers: { 'X-Reduction': '1' }, body: JSON.stringify(args) }).then((r) => r.json());
  check('the page is told not to use its own', (await order('nativeAudio', [])).result === true);
  await savedApi.saveAudio(savedApi.postTo('http://127.0.0.1:8793'),'http://127.0.0.1:8791','sk-test-key');
  const ttsBefore = asked.tts.length;
  await order('speak', ['s1', '第一句话。第二句话。']);
  await wait(2500);
  const names = seen.map((e) => e.fn || e.signal);
  const begin = seen.find((e) => e.fn === 'onTtsStart'); const end = seen.find((e) => e.fn === 'onTtsDone');
  check('speech goes to the loudspeakers, not to the page', !!begin && !!end && !names.includes('audio') && asked.tts.length > ttsBefore, names);
  check('it is reported finished when it has been heard', !!begin && !!end && end.at - begin.at > 300 && end.at - begin.at < 2000, begin && end && end.at - begin.at);
  const captureRequest = async (route,body) => {
    const response = await fetch('http://127.0.0.1:8793/capture/v2/'+route,{method:'POST',headers:{'X-Reduction':'1','Content-Type':'application/json'},body:JSON.stringify(body)});
    const result = await response.json(); if(!response.ok)throw Error(JSON.stringify(result)); return result;
  };
  async function captureClient(kind) {
    const owner = await captureRequest('owners',{protocol:2,ownerId:randomUUID(),kind});let sequence=0;
    return {
      command:(action,id)=>captureRequest('commands',{ownerId:owner.ownerId,epoch:owner.epoch,token:owner.token,
        commandId:randomUUID(),sequence:++sequence,action,...(id?{captureId:id}:{}),...(action==='Begin'?{source:'HostMicrophone',purpose:'Chat'}:{})}),
      state:async id=>(await captureRequest('owners/'+owner.ownerId+'/renew',{epoch:owner.epoch,token:owner.token})).captures.find(row=>row.id===id),
    };
  }
  async function captureUntil(client,id,state) {
    for(let i=0;i<50;i++){const value=await client.state(id);if(value.state===state)return value;await wait(100);}
    throw Error('Capture did not reach '+state);
  }
  const pageCapture=await captureClient('Page'),pageId=randomUUID(),beforeAsr=asked.asr,beforeChat=asked.chat.length;
  await pageCapture.command('Begin',pageId);await captureUntil(pageCapture,pageId,'Recording');await wait(1200);
  await pageCapture.command('PrepareSend',pageId);await captureUntil(pageCapture,pageId,'Released');await pageCapture.command('CommitSend',pageId);
  await wait(1500);
  const pageText=seen.find(event=>event.fn==='onCaptureText'&&event.args[0]===pageId);
  check('native page transcription carries its submission receipt',asked.asr===beforeAsr+1&&!!pageText);
  await order('submitVoice',[pageText.args[1],pageText.args[2],'[]']);await wait(500);
  check('the page submits the recognized message with its stable receipt',asked.chat.length>beforeChat);
  await pageCapture.command('CloseOwner');
  const pet=()=>fetch('http://127.0.0.1:8793/pet').then(r=>r.json());
  const petCapture=await captureClient('Pet'),petId=randomUUID();
  await petCapture.command('Begin',petId);await captureUntil(petCapture,petId,'Recording');
  const listening=await pet();await wait(1200);const chats=asked.chat.length;
  await petCapture.command('PrepareSend',petId);await captureUntil(petCapture,petId,'Released');await petCapture.command('CommitSend',petId);
  await wait(2500);
  check('the pet records and asks without a page',listening.state==='listening'&&asked.chat.length>chats);
  await petCapture.command('CloseOwner');
  check('capture orders from another site are refused',(await fetch('http://127.0.0.1:8793/capture/v2/owners',{method:'POST'})).status===403);
  own.kill();
} else {
  console.log('skip  own sound devices: audio tools not installed');
}
model.close();
if (errors.length) { console.log('errors:', errors); console.log(log.slice(-1500)); process.exitCode = 1; } else console.log('all checks passed');
process.exit();
