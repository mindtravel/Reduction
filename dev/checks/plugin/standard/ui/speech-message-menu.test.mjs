import assert from 'node:assert/strict';
import test from 'node:test';
import {openPreview} from '../../../support/browser/browser-fixture.mjs';
import {previewSettings} from '../../../support/browser/settings-fixture.mjs';

const summary = '结论已经确认。请你决定是否继续。';
const spoken = '结论已确认，等你决定要不要继续。';
const response = '\r\n# 完整正文\r\n\r\n    indented code\r\n\r\n公式 $x^2$ 与 [资料](https://example.invalid/source)。\r\n';
const message = (extra = {}) => ({id:'speech-menu-result', role:'assistant', at:1, content:response, ...extra});

async function fixture(t, entry, componentOnly = false) {
  const preview = await openPreview({sourceAssets:process.env.REDUCTION_TEST_SOURCE_ASSETS === '1'});
  t.after(() => preview.close());
  const page = await preview.newPage();
  page.setDefaultTimeout(5000);
  await page.setViewport({width:1050,height:900});
  await page.evaluateOnNewDocument(({settings, history}) => {
    const f = window.speechMenuFixture = {history, spoken:[], copied:[]};
    window.Android = {
      loadSettings:() => JSON.stringify(settings), loadHistory:() => JSON.stringify(f.history),
      listCards:() => '[]', hasMicPermission:() => true, chatPageState:() => true,
      recordChatDraft:() => true, acknowledgeChatRender:() => true,
      speak:(_id, text) => { f.spoken.push(text); }, copyText:text => { f.copied.push(text); },
    };
    Object.defineProperty(navigator, 'clipboard', {configurable:true,
      value:{writeText:async text => { f.copied.push(text); }}});
  }, {settings:previewSettings({autoSpeak:false}), history:componentOnly ? [] : [entry]});
  await page.goto(preview.origin + '/?capture=1', {waitUntil:'load'});
  await page.waitForFunction(() => Boolean(window.ReductionChatStream)).catch(error => {
    throw new Error('Speech UI startup failed: ' + page.previewErrors.join('; '), {cause:error});
  });
  await page.waitForSelector('#splash', {hidden:true});
  if (componentOnly) {
    // Exercise the real renderer and menu independently; the separate host-history
    // test below guards decoding of the summary and spoken text at the native/Web boundary.
    await page.evaluate(async row => {
      const {state} = await import('/js/core/state.js');
      const ui = await import('/js/ui/ui.js');
      state.messages = [row]; ui.renderAll();
    }, entry);
  }
  await page.waitForSelector('#messages .bubble', {visible:true});
  return {page, async action(kind) {
    await page.click('#messages .bubble', {button:'right'});
    await page.waitForSelector('#messageMenu', {visible:true});
    const selector = kind === 'read' ? '#messageRead' : '#messageCopy';
    if (kind === 'read' && !await page.$eval(selector, node => node.checkVisibility())) {
      return;
    }
    await page.click(selector);
  }, async observations() {
    assert.deepEqual(page.previewErrors, [], 'Speech UI must not throw during decoding or menu actions');
    return page.evaluate(() => ({spoken:window.speechMenuFixture.spoken, copied:window.speechMenuFixture.copied}));
  }};
}

test('speech-regression: a summary with Markdown renders as formatted text, not literal marks', async t => {
  const f = await fixture(t, message({speech:'能看到卡片，但**看不到工作区文件**。', spoken}));
  const view = await f.page.$eval('#messages .bubble .assistant-speech', node => ({
    text: node.textContent, bold: node.querySelector('strong')?.textContent
  }));
  assert.equal(view.bold, '看不到工作区文件');
  assert.equal(view.text.includes('**'), false);
});

test('speech-regression: host history shows the written summary before the full answer', async t => {
  const f = await fixture(t, message({speech:summary, spoken}));
  const view = await f.page.$eval('#messages .bubble', node => ({
    speech: node.querySelector('.assistant-speech')?.textContent.trim(),
    detailHidden: node.querySelector('.assistant-detail')?.classList.contains('hidden'),
    detail: node.querySelector('.assistant-detail')?.textContent,
    label: node.querySelector('.bubble-expand')?.textContent,
    expanded: node.querySelector('.bubble-expand')?.getAttribute('aria-expanded')
  }));
  assert.equal(view.speech, summary);
  assert.equal(view.detailHidden, true);
  assert.match(view.detail, /完整正文/);
  assert.equal(view.label, '展开');
  assert.equal(view.expanded, 'false');
  await f.action('read');
  assert.deepEqual((await f.observations()).spoken, [spoken]);
});

test('speech-regression: a message without a full reply has no expand control', async t => {
  const f = await fixture(t, message({speech:summary, spoken, content:summary}));
  const view = await f.page.$eval('#messages .bubble', node => ({
    speech: node.querySelector('.assistant-speech')?.textContent.trim(),
    expand: Boolean(node.querySelector('.bubble-expand')),
    detail: Boolean(node.querySelector('.assistant-detail'))
  }));
  assert.deepEqual(view, {speech:summary, expand:false, detail:false});
});

test('speech-regression: expanding reveals the full answer and collapsing hides it again', async t => {
  const f = await fixture(t, message({speech:summary, spoken}));
  await f.page.click('.bubble-expand');
  const expanded = await f.page.$eval('#messages .bubble', node => ({
    detailHidden: node.querySelector('.assistant-detail')?.classList.contains('hidden'),
    label: node.querySelector('.bubble-expand')?.textContent,
    aria: node.querySelector('.bubble-expand')?.getAttribute('aria-expanded')
  }));
  assert.equal(expanded.detailHidden, false);
  assert.equal(expanded.label, '收起');
  assert.equal(expanded.aria, 'true');
  await f.page.click('.bubble-expand');
  const collapsed = await f.page.$eval('#messages .bubble .assistant-detail', node => ({
    hidden: node.classList.contains('hidden'),
    label: node.parentElement.querySelector('.bubble-expand')?.textContent
  }));
  assert.equal(collapsed.hidden, true);
  assert.equal(collapsed.label, '展开');
});

test('speech-regression: menu reads spoken and copies exact Markdown response independently', async t => {
  const f = await fixture(t, message({speech:summary, spoken}), true);
  await f.action('read'); await f.action('copy');
  const result = await f.observations();
  assert.deepEqual(result.spoken, [spoken], 'Formula, link and code from response must never enter the read action');
  assert.deepEqual(result.copied, [response], 'Copy must preserve Markdown CRLF and indentation exactly');
});

test('speech-regression: old history without speech falls back to response for manual reading', async t => {
  const f = await fixture(t, message());
  await f.action('read');
  assert.deepEqual((await f.observations()).spoken, [response]);
});

test('speech-regression: explicit empty spoken never falls back to reading the response', async t => {
  const f = await fixture(t, message({speech:summary, spoken:''}), true);
  await f.action('read');
  assert.deepEqual((await f.observations()).spoken, [], 'Present but empty spoken is distinct from an old absent field');
});

test('speech-regression: summary-only refresh updates the menu while preserving response text', async t => {
  const f = await fixture(t, message({speech:summary, spoken}), true);
  const updated = '这是更新后的口播，请确认新的选择。';
  await f.page.evaluate(async row => {
    const {state} = await import('/js/core/state.js');
    const ui = await import('/js/ui/ui.js');
    state.messages = [row]; ui.renderAll();
  }, message({speech:updated, spoken:updated}));
  await f.action('read'); await f.action('copy');
  assert.deepEqual(await f.observations(), {spoken:[updated],copied:[response]});
});
