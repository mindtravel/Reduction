import assert from 'node:assert/strict';
import test, {after} from 'node:test';
import {installPreviewCardWrites} from '../../../support/browser/card-write-fixture.mjs';
import {readDocumentedMachine} from '../../../support/model/documented-machine.mjs';
import {openPreview} from '../../../support/browser/browser-fixture.mjs';
import {previewSettings} from '../../../support/browser/settings-fixture.mjs';

const summary = '结论已经确认。请你决定是否继续。';
const spoken = '结论已确认，等你决定要不要继续。';
const response = '\r\n# 完整正文\r\n\r\n    indented code\r\n\r\n公式 $x^2$ 与 [资料](https://example.invalid/source)。\r\n';
const message = (extra = {}) => ({id:'speech-menu-result', role:'assistant', at:1, content:response, ...extra});

// One browser per suite, one isolated browser context per conversation.
let browserFixture;
after(async () => { await browserFixture?.close(); });

async function fixture(t, entry, componentOnly = false) {
  const preview = browserFixture ??= await openPreview();
  const page = await preview.newPage();
  t.after(() => page.browserContext().close());
  await page.setViewport({width:1050,height:900});
  await page.evaluateOnNewDocument(({settings, history}) => {
    const f = window.speechMenuFixture = {history, spoken:[], copied:[], loadHistoryCalls:0, loadDelayMs:0};
    window.Android = {
      loadSettings:() => JSON.stringify(settings), loadHistory:() => {
        f.loadHistoryCalls++;
        const until = performance.now() + f.loadDelayMs;
        while (performance.now() < until) {}
        return JSON.stringify(f.history);
      },
      listCards:() => '[]', hasMicPermission:() => true, chatPageState:() => true,
      recordChatDraft:() => true, acknowledgeChatRender:() => true,
      speak:(_id, text) => { f.spoken.push(text); }, copyText:text => { f.copied.push(text); },
    };
    Object.defineProperty(navigator, 'clipboard', {configurable:true,
      value:{writeText:async text => { f.copied.push(text); }}});
  }, {settings:previewSettings({autoSpeak:false}), history:componentOnly ? [] : [entry]});
  if (entry.id === 'workspace-result-links') {
    await page.evaluateOnNewDocument(() => {
      window.__cards = {'工程/改名后': {id:'verified-id', purpose:'', text:'<p>原卡内容</p>'}};
    });
    await page.evaluateOnNewDocument(installPreviewCardWrites);
  }
  await page.goto(preview.origin + '/?capture=1', {waitUntil:'load'});
  // The interaction deadline starts after cold navigation, as in the stream fixture.
  page.setDefaultTimeout(5000);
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

test('speech-regression: reply card links appear below the reply only when present', async t => {
  const withCards = await fixture(t, message({speech:summary, spoken, cards:[
    {title:'报告卡',href:'#card=row-card'},{title:'重复卡',href:'#card=row-card'}
  ]}));
  const listed = await withCards.page.$eval('#messages .bubble .reply-card-links', row => ({
    text: row.textContent, hrefs: [...row.querySelectorAll('a')].map(a => a.getAttribute('href'))
  }));
  assert.deepEqual(listed, {text:'报告卡', hrefs:['#card=row-card']});
  const withoutCards = await fixture(t, message({speech:summary+'\n\n[正文链接](#card=row-card)', spoken}));
  assert.equal(await withoutCards.page.$('.reply-card-links'), null);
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

test('speech-regression: speaking is only a projection of the host playing id', async t => {
  const f = await fixture(t, message({speech:summary, spoken}), true);
  const observed = await f.page.evaluate(async () => {
    const {state} = await import('/js/core/state.js');
    const descriptor = Object.getOwnPropertyDescriptor(state, 'speaking');
    const initial = state.speaking;
    window.Native.onTtsStart('line-1');
    const started = state.speaking;
    window.Native.onTtsDone('other-line');
    const afterOther = state.speaking;
    window.Native.onTtsDone('line-1');
    const finished = state.speaking;
    return {initial, started, afterOther, finished, hasSetter: typeof descriptor?.set === 'function'};
  });
  assert.deepEqual(observed, {initial:false, started:true, afterOther:true, finished:false, hasSetter:false});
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

test('verified delivery cards open from a collapsed summary after reload', async t => {
  const diagram = await readDocumentedMachine(new URL('../../../../../docs/plugin/harness/agent-company/superagent-conversation-delivery.md', import.meta.url),
    {section:'工单摘要中的卡片入口', labels:{LK01:'本轮读到已核实卡片', LK02:'无可用卡片', LK03:'重载对话', LK04:'点击卡名', LK05:'卡片已删除'}});
  const {page} = await fixture(t, message({id:'workspace-result-links', spoken,
    speech:summary+'\n\n[工程/原名](#card=verified-id)\n\n[另一张](#card=missing-id)'}));
  const link = '.assistant-speech a[href="#card=verified-id"]';
  await page.waitForSelector(link, {visible:true});
  assert.equal(await page.$eval('.bubble-expand', el => el.getAttribute('aria-expanded')), 'false', diagram.location('LK01'));
  await page.reload({waitUntil:'load'});
  await page.waitForSelector('#splash', {hidden:true});
  await page.waitForSelector(link, {visible:true});
  await page.click('.assistant-speech a[href="#card=missing-id"]');
  await page.waitForFunction(() => document.body.innerText.includes('这张卡片已删除或链接无法定位'));
  await page.click(link);
  await page.waitForSelector('#cardBody', {visible:true});
  await page.waitForFunction(() => [...document.querySelectorAll('#cardBody iframe')].some(frame =>
    frame.contentDocument?.body?.innerText.includes('原卡内容')));
  const plain = await fixture(t, message({speech:summary, spoken}));
  assert.equal(await plain.page.$('.assistant-speech a.card-link'), null, diagram.location('LK02'));
  diagram.machine.verifyCoverage([[{event:'LK01',state:'Linked'}, {event:'LK03',state:'Linked'},
    {event:'LK05',state:'Linked'}, {event:'LK04',state:'Open'}], [{event:'LK02',state:'Plain'}]]);
});

test('pet opens only the saved reply, including after switching pages', async t => {
  const diagram = await readDocumentedMachine(new URL('../../../../../docs/platform/windows/pet-reply.md', import.meta.url),
    {section:'从摘要打开原回复', labels:{PR01:'显示已保存的摘要',PR02:'按消息标识展开',PR03:'消息已移除',PR04:'再次定位',PR05:'无额外正文'}});
  const {page} = await fixture(t, message({speech:summary, spoken}));
  const open = id => page.evaluate(id => window.dispatchEvent(new CustomEvent('reduction-open-reply',{detail:id})), id);
  await page.evaluate(() => {
    const history = window.speechMenuFixture.history;
    history.unshift({...history[0],id:'other',content:'另一条正文'});
    history.push({...history[0],id:'short',content:history[0].speech});
    window.Native.onHistoryChanged();
    document.getElementById('tabCards').click();
    window.__expandLongTasks = [];
    window.__expandObserver = new PerformanceObserver(list => {
      for (const entry of list.getEntries()) window.__expandLongTasks.push(entry.duration);
    });
    window.__expandObserver.observe({type:'longtask', buffered:true});
    window.speechMenuFixture.loadHistoryCalls = 0;
    window.speechMenuFixture.loadDelayMs = 150;
  });
  for (const edge of ['PR02','PR04']) {
    await open('speech-menu-result');
    await page.waitForSelector('.assistant-detail:not(.hidden)', {visible:true});
    await page.evaluate(() => new Promise(requestAnimationFrame));
    assert.deepEqual(await page.$$eval('.assistant-detail:not(.hidden)', nodes => nodes.map(n=>n.id)),
      ['assistant-detail-speech-menu-result'], diagram.location(edge));
  }
  const expandObservation = await page.evaluate(() => ({
    longTasks: window.__expandLongTasks.slice(), loadHistoryCalls: window.speechMenuFixture.loadHistoryCalls
  }));
  assert.equal(expandObservation.loadHistoryCalls, 0, 'Expanding must use the current conversation snapshot instead of a synchronous history read');
  assert.ok(Math.max(0, ...expandObservation.longTasks) <= 100,
    'Expanding must not leave a main-thread long task over 100 ms: ' + JSON.stringify(expandObservation.longTasks));
  assert.equal(await page.$$eval('.bubble-expand',nodes=>nodes.length),2,diagram.location('PR05'));
  await page.evaluate(()=>{window.speechMenuFixture.history.splice(1,1);window.Native.onHistoryChanged();});
  await open('speech-menu-result');
  await page.waitForFunction(()=>document.body.innerText.includes('这条回复已不在当前对话中'));
  assert.equal(await page.$('#assistant-detail-other:not(.hidden)'),null,diagram.location('PR03'));
  const preview={event:'PR01',state:'Preview'};
  diagram.machine.verifyCoverage([[preview,{event:'PR02',state:'Open'},{event:'PR04',state:'Open'}],
    [preview,{event:'PR03',state:'Missing'}],[{event:'PR05',state:'Plain'}]]);
});
