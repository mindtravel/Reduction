import assert from 'node:assert/strict';
import fs from 'node:fs/promises';
import os from 'node:os';
import path from 'node:path';
import {readDocumentedMachine} from '../../../support/model/documented-machine.mjs';
import {openPreview} from '../../../support/browser/browser-fixture.mjs';
import {previewSettings} from '../../../support/browser/settings-fixture.mjs';

const spec = new URL('../../../../../docs/plugin/standard/chat/chat-composer.md', import.meta.url);
const input = '#textInput';
const labels = {
  E01:'输入文字', E02:'按 ↑ 调出最近一条', E03:'按 ↑ 暂存新草稿，调出最近一条',
  E04:'按 ↑ 或 ↓ 切换，各条分别保留编辑', E05:'按 ↓ 回到底部，有暂存的新草稿',
  E06:'按 ↓ 回到底部，没有新草稿', E07:'发送新消息成功', E08:'发送历史副本成功',
  E09:'清空输入框，开始下一条', E10:'发送新消息失败，保留草稿',
  E11:'发送历史副本失败，保留当前编辑', E12:'删除新草稿的全部文字'
};

const seed = ['买牛奶','买牛奶'].map((content, i) => ({id:'message-' + i, role:'user', at:i+1, content}));
function installHost({seed, settings}) {
  const ledger = 'fixture.hostHistory';
  if (!localStorage.getItem(ledger)) {
    localStorage.setItem(ledger, JSON.stringify(seed));
  }
  window.composerFixture = {reject:false, submissions:[]};
  window.Android = {
    loadSettings:() => JSON.stringify(settings), listCards:() => '[]',
    loadHistory:() => localStorage.getItem(ledger), hasMicPermission:() => true,
    submitText:text => {
      const fixture = window.composerFixture;
      fixture.submissions.push(text);
      if (fixture.reject) return false;
      const lines = JSON.parse(localStorage.getItem(ledger));
      const id = 'turn-' + lines.length;
      lines.push({id, at:lines.length + 1, role:'user', content:text});
      localStorage.setItem(ledger, JSON.stringify(lines));
      window.Native.onReplyBegin(id, text);
      window.Native.onChatDone(id, '收到');
      return true;
    }
  };
}

const destination = process.argv[2];
assert(process.argv.length <= 3, 'Usage: node chat-composer-contract.mjs [evidence-directory]');
const dir = destination ? path.resolve(destination) : await fs.mkdtemp(path.join(os.tmpdir(), 'reduction-composer-'));
await fs.mkdir(dir, {recursive:true});
const report = {status:'running', negativeControl:null, spec:'docs/plugin/standard/chat/chat-composer.md', scenarios:[], covered:[]};
let diagram, preview, page, scene, trace, pending;
const traces = [];

async function scenario(id) {
  await page?.browserContext().close();
  scene = {id, steps:[]}; report.scenarios.push(scene);
  trace = []; traces.push(trace);
  pending = diagram.location() + ' · ' + id + ' · 初始输入框';
  page = await preview.newPage();
  await page.setViewport({width:1050,height:780});
  await page.evaluateOnNewDocument(installHost, {seed, settings:previewSettings()});
  await page.goto(preview.origin + '/?capture=1', {waitUntil:'load'});
  await openInput();
  await expectText('');
  assert.equal(await composerState(), diagram.machine.initial, pending);
}

async function openInput() {
  await page.waitForSelector('#splash', {hidden:true});
  if (!await page.$eval(input, el => el.checkVisibility())) await page.click('#micBtn');
  await page.waitForSelector(input, {visible:true});
  await page.click(input);
}
const text = () => page.$eval(input, el => el.value);
async function expectText(expected) { assert.equal(await text(), expected, pending || scene.id); }
async function replace(value) {
  await page.keyboard.down('Control');
  try { await page.keyboard.press('a'); } finally { await page.keyboard.up('Control'); }
  if (value) await page.keyboard.sendCharacter(value);
  else await page.keyboard.press('Backspace');
}
async function history() { return page.evaluate(() => JSON.parse(window.Android.loadHistory())); }
function composerState() {
  return page.$eval(input, el => {
    const saved = JSON.parse(localStorage.getItem('reduction.chatComposer.v2'))?.payload;
    if (saved?.selected != null) return 'History';
    return el.value.length ? 'Draft' : 'Empty';
  });
}
const operation = id => diagram.location(id) + ' ' + labels[id] + ' · ' + scene.id;
async function reload(expected) {
  const {event:after, state} = trace.at(-1);
  pending = operation(after) + ' · 刷新并恢复输入框';
  await page.reload({waitUntil:'load'}); await openInput(); await expectText(expected);
  const restored = await composerState();
  assert.equal(restored, state, pending);
  scene.steps.push({reloadAfter:after, text:expected, state:restored});
}
async function edge(id, action) {
  pending = operation(id);
  const from = trace.at(-1)?.state ?? diagram.machine.initial;
  // Append is the host acknowledgment. The UI clears in the same event handler.
  if (from !== 'Append') assert.equal(await composerState(), from, pending);
  const state = (await action()) ?? await composerState();
  trace.push({event:id, state});
  diagram.machine.verifyTrace(trace);
  scene.steps.push({id, from, to:state});
}
async function typeEdge(id, value) {
  await edge(id, async () => { await replace(value); await expectText(value); });
}
async function arrow(id, key, expected) {
  await edge(id, async () => { await page.keyboard.press(key); await expectText(expected); });
}
async function submit(id, accepted, click, value) {
  await edge(id, async () => {
    const before = await history();
    const attempts = await page.evaluate(() => window.composerFixture.submissions.length);
    await page.evaluate(reject => { window.composerFixture.reject = reject; }, !accepted);
    if (click) await page.click('#sendBtn'); else await page.keyboard.press('Enter');
    // The page draws the bubble first and calls the host on the next frame.
    await page.waitForFunction(count => window.composerFixture.submissions.length > count, {timeout:15000}, attempts);
    const calls = await page.evaluate(() => window.composerFixture.submissions);
    assert.deepEqual(calls.slice(attempts), [value], pending + ': one submission');
    const after = await history();
    if (accepted) {
      await page.waitForFunction(() => document.getElementById('textInput').value === '' &&
        document.getElementById('sendBtn').disabled, {timeout:15000});
      assert.deepEqual(after.slice(0,-1), before, pending + ': prior messages');
      assert.equal(after.length, before.length + 1);
      assert.equal(after.at(-1).content, value); assert.equal(after.at(-1).role, 'user');
      assert(!before.some(line => line.id === after.at(-1).id));
    } else {
      await page.waitForFunction(text => document.getElementById('textInput').value === text, {timeout:15000}, value);
      assert.deepEqual(after, before); await expectText(value);
    }
    if (after.length === before.length + 1) return 'Append';
  });
  if (accepted) await edge('E09', async () => {
    await expectText(''); assert(await page.$eval('#sendBtn', el => el.disabled));
  });
}

try {
  diagram = await readDocumentedMachine(spec, {section:'接口状态图', labels});
  preview = await openPreview(); report.browser = await preview.browser.version();
  await scenario('restore-bottom-draft-after-reload');
  await typeEdge('E01','明天开会');
  await arrow('E03','ArrowUp','买牛奶');
  await replace('买两盒牛奶');
  await arrow('E05','ArrowDown','明天开会');
  await reload('明天开会');
  assert.deepEqual(await history(), seed);
  assert.deepEqual(page.previewErrors, []);

  // The same operation must fail if the observed return-to-draft state is wrong.
  const wrongReturn = [...trace.slice(0,-1), {event:'E05', state:'History'}];
  assert.throws(() => diagram.machine.verifyTrace(wrongReturn), error =>
    error.message.includes(diagram.location('E05')) && error.message.includes('expected Draft, observed "History"'));
  report.modelControl = {event:'E05', observed:'History', detected:true};

  await scenario('independent-edits-and-reload');
  await typeEdge('E01','明天开会');
  await arrow('E03','ArrowUp','买牛奶');
  await replace('买两盒牛奶');
  await arrow('E04','ArrowUp','买牛奶');
  await replace('买低脂牛奶');
  await reload('买低脂牛奶');
  await arrow('E04','ArrowDown','买两盒牛奶');
  await arrow('E05','ArrowDown','明天开会');
  await reload('明天开会');
  await arrow('E03','ArrowUp','买两盒牛奶');
  await submit('E11',false,true,'买两盒牛奶');
  await submit('E08',true,false,'买两盒牛奶');
  await reload('');
  await arrow('E02','ArrowUp','买两盒牛奶');
  await arrow('E04','ArrowUp','买牛奶');
  await arrow('E04','ArrowUp','买低脂牛奶');
  await replace(''); await arrow('E04','ArrowUp','');
  await arrow('E04','ArrowDown','买牛奶');
  await arrow('E04','ArrowUp','');
  assert.deepEqual((await history()).slice(0,2), seed);
  assert.deepEqual(page.previewErrors, []);

  await scenario('new-message-and-legacy-draft');
  await typeEdge('E01','旧版本的草稿');
  // Simulate the saved format from before ComposerDrafts, then boot the real page.
  await page.$eval(input, el => {
    localStorage.setItem('reduction.chatDraft', el.value);
    localStorage.removeItem('reduction.chatComposer.v1');
    localStorage.removeItem('reduction.chatComposer.v2');
  });
  await reload('旧版本的草稿');
  await typeEdge('E12','');
  await arrow('E02','ArrowUp','买牛奶');
  await arrow('E06','ArrowDown','');
  await typeEdge('E01','本周计划');
  await submit('E10',false,false,'本周计划');
  await reload('本周计划');
  await submit('E07',true,true,'本周计划');
  await arrow('E02','ArrowUp','本周计划');
  await replace('本周计划副本');
  await reload('本周计划副本');
  await arrow('E06','ArrowDown','');
  await reload('');
  assert.deepEqual(page.previewErrors, []);
  pending = diagram.location() + ' · 完整操作覆盖';
  report.covered = diagram.machine.verifyCoverage(traces).sort();
  report.status = 'passed';
} catch (error) {
  report.status = 'failed'; report.operation = pending;
  report.error = [pending, error.stack].filter(Boolean).join('\n');
  if (error.code === 'ERR_ASSERTION') report.comparison = {expected:error.expected, actual:error.actual};
  report.covered = [...new Set(report.scenarios.flatMap(s => s.steps.map(step => step.id).filter(Boolean)))].sort();
  if (page && !page.isClosed()) await page.screenshot({path:path.join(dir,'failure.png')}).catch(()=>{});
  process.exitCode = 1;
} finally {
  await preview?.close();
  await fs.writeFile(path.join(dir,'report.json'),JSON.stringify(report,null,2)+'\n');
}
console.log('Chat composer ' + report.status + ' — ' + dir);
if (report.error) console.error(report.error);
