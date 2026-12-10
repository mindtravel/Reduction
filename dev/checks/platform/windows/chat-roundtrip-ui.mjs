import {navigateDocument} from '../../support/browser/journey-navigation.mjs';
import assert from 'node:assert/strict';
import {randomUUID} from 'node:crypto';
import {once} from 'node:events';
import http from 'node:http';
import settingsFixture from '../../support/desktop/settings-fixture.cjs';
import submitReply from '../../support/model/submit-reply-packet.cjs';

// Check rendered glyphs, including clipping and occlusion, independently of the host history.
// A structured assistant bubble shows the spoken summary first and the full answer behind an
// expand control, so the summary and the detail are read separately and both compared exactly.
function visibleConversation(prompt, reply) {
  const rows = [...document.querySelectorAll('#messages .msg-row')];
  if (rows.length !== 2) return false;
  const found = rows.map((row, index) => {
    const bubble = row.querySelector('.bubble');
    const role = row.classList.contains('user') ? 'user' : row.classList.contains('assistant') ? 'assistant' : '';
    if (!bubble || role !== ['user','assistant'][index] ||
        bubble.classList.contains('streaming') || !bubble.checkVisibility({opacityProperty:true, visibilityProperty:true})) return null;
    let content, visible;
    if (role === 'assistant') {
      const speech = bubble.querySelector('.assistant-speech');
      const detail = bubble.querySelector('.assistant-detail');
      if (!speech || !detail || speech.textContent.trim() !== reply || detail.textContent.trim() !== reply) return null;
      content = detail.textContent.trim();
      visible = speech;
    } else {
      content = bubble.innerText.trim();
      if (content !== prompt) return null;
      visible = bubble;
    }
    const text = document.createTreeWalker(visible, NodeFilter.SHOW_TEXT).nextNode();
    if (!text) return null;
    const range = document.createRange();
    range.selectNodeContents(text);
    const box = range.getBoundingClientRect();
    if (box.width < 1 || box.height < 1 || box.left < 0 || box.right > innerWidth ||
        box.top < 0 || box.bottom > innerHeight) return null;
    const hit = document.elementFromPoint(box.left + box.width / 2, box.top + box.height / 2);
    return hit && bubble.contains(hit) ? {role,content} : null;
  });
  return found.every(Boolean) ? found : false;
}

export async function runChatJourney({page, host, viewport, step, captureChat}) {
  const sample = randomUUID().slice(0, 8);
  const prompt = 'Hello ' + sample;
  const reply = 'Received ' + sample;
  const draft = 'New draft ' + sample;
  const edited = prompt + ' edited';
  const editedReply = 'Received edit ' + sample;
  const expected = [{role:'user',content:prompt}, {role:'assistant',content:reply}];
  const modelName = 'chat-ui-fixture';
  // The beta master owns the conversation: it answers through the orchestrator role and refuses
  // to start while the worker role is unconfigured. Drive whichever harness the host actually
  // selected, and read the shape of its prompt rather than assuming the old assistant wire.
  const harness = (await host.post('/task-harness', {})).kind;
  const beta = harness === 'superagent-beta';
  const promptText = content => {
    if (!beta) return content;
    const card = JSON.parse(content);
    assert.equal(card.kind, 'message');
    return card.text;
  };
  let modelRequests = 0, bridgeSubmissions = 0, modelError;
  let historyBeforeReload, historyAfterReload, visibleAfterReload;
  const model = http.createServer(async (req, res) => {
    try {
      modelRequests++;
      assert.equal(req.method, 'POST');
      assert.equal(req.url, '/v1/chat/completions');
      let body = '';
      for await (const part of req) body += part;
      const {model, messages} = JSON.parse(body);
      assert.equal(model, modelName);
      const userMessages = messages.filter(message => message.role === 'user').map(message => message.content);
      if (modelRequests === 1) {
        assert.equal(userMessages.length, 1);
        assert.equal(promptText(userMessages[0]), prompt);
      } else {
        assert.equal(modelRequests, 2);
        assert.equal(promptText(userMessages.at(-1)), edited);
      }
      const content = modelRequests === 1 ? reply : editedReply;
      // The host names only the tool schema and the two answer fields; the product calls submit_reply.
      res.writeHead(200, {'Content-Type':'text/event-stream'}).end(submitReply.frame(randomUUID(), content));
    } catch (error) {
      modelError = error;
      res.writeHead(400).end('Unexpected synthetic model request');
    }
  });
  model.listen(0, '127.0.0.1');
  await once(model, 'listening');
  const observeSubmission = request => {
    if (request.method() === 'POST' && request.url() === host.base + '/bridge/submitText') bridgeSubmissions++;
  };
  page.on('request', observeSubmission);
  const press = selector => viewport.hasTouch ? page.tap(selector) : page.click(selector);
  const send = () => viewport.hasTouch ? press('#sendBtn') : page.keyboard.press('Enter');
  const hostHistory = async () => JSON.parse(await host.call('loadHistory', [])).map(({id,role,content}) => ({id,role,content}));
  const inputValue = () => page.$eval('#textInput', node => node.value);
  async function focusInput() {
    await press('#tabStream');
    if (!(await page.$eval('#textInput', node => node.checkVisibility()))) await press('#micBtn');
    await page.waitForSelector('#textInput', {visible:true});
    await press('#textInput');
    await page.waitForFunction(() => document.activeElement === document.getElementById('textInput'));
  }
  async function historyArrow(direction) {
    // A wrapped line uses native vertical cursor movement until it reaches the visual boundary.
    await page.keyboard.down('Control');
    try { await page.keyboard.press(direction === 'ArrowUp' ? 'Home' : 'End'); }
    finally { await page.keyboard.up('Control'); }
    await page.keyboard.press(direction);
  }
  const readVisible = async () => {
    const handle = await page.waitForFunction(visibleConversation, {timeout:12000}, prompt, reply);
    try { return await handle.jsonValue(); } finally { await handle.dispose(); }
  };
  try {
    await step('E07、E09 从新草稿发送一条消息并回到空输入框', async () => {
      const settings = JSON.parse(await host.call('loadSettings', []));
      settings.autoSpeak = false;
      const api = {model:modelName, baseUrl:'http://127.0.0.1:' + model.address().port + '/v1', key:'fixture-only'};
      // The beta master answers as the orchestrator and the runtime only starts when the worker
      // is configured too, so every role that can carry this turn points at the one fixture.
      for (const role of ['assistant', 'orchestrator', 'worker']) {
        settings.roleModels[role].plugin = 'deepseek';
        settings.roleModels[role].deepseek = {...api};
      }
      assert.equal(await settingsFixture.saveSettings(host.call.bind(host), settings), true);
      assert.deepEqual(await hostHistory(), []);
      await navigateDocument(page, host.base + '/');
      await page.waitForSelector('#splash', {hidden:true});
      await press('#tabStream');
      if (!(await page.$eval('#textInput', element => element.checkVisibility()))) await press('#micBtn');
      await page.waitForSelector('#textInput', {visible:true});
      await page.type('#textInput', prompt);
      assert.equal(await page.$eval('#textInput', node => node.value), prompt);
      await page.waitForFunction(() => !document.getElementById('sendBtn').disabled);
      await send();
      await page.waitForFunction(() => document.getElementById('textInput').value === '' && document.getElementById('sendBtn').disabled);
      // Repeat the same physical gesture against the cleared composer before inspecting history.
      await send();
    });
    await step('等待普通对话回复并与宿主记录逐条比对', async () => {
      try { assert.deepEqual(await readVisible(), expected); } catch (error) { throw modelError || error; }
      historyBeforeReload = await hostHistory();
      assert.deepEqual(historyBeforeReload.map(({role,content}) => ({role,content})), expected);
      assert(historyBeforeReload.every(({id}) => typeof id === 'string' && id.length));
      assert.equal(new Set(historyBeforeReload.map(({id}) => id)).size, 2);
      // The beta master makes exactly one model request per user turn: submit_reply is terminal,
      // and a direct chat message starts no evaluation pass. Each later turn adds exactly one.
      assert.equal(modelRequests, 1);
      assert.equal(bridgeSubmissions, 1);
    });
    await step('刷新后核对相同消息标识、可见正文和发送次数', async () => {
      await navigateDocument(page);
      await page.waitForSelector('#splash', {hidden:true});
      // The previous card steps leave the cards page as the last page; this journey is about chat.
      await press('#tabStream');
      const rendered = await readVisible();
      const ids = await page.evaluate(async () => (await import('/js/core/state.js')).state.messages.map(line => line.id));
      visibleAfterReload = rendered.map((line, index) => ({id:ids[index], ...line}));
      historyAfterReload = await hostHistory();
      assert.deepEqual(visibleAfterReload, historyBeforeReload);
      assert.deepEqual(historyAfterReload, historyBeforeReload);
      assert.equal(await page.$eval('#textInput', node => node.value), '');
      assert.equal(bridgeSubmissions, 1);
      assert.equal(modelRequests, 1);
      if (modelError) throw modelError;
    });
    const original = {prompt,reply,modelRequests,bridgeSubmissions,historyBeforeReload,historyAfterReload,visibleAfterReload};
    if (captureChat) await captureChat();
    await step('E03、E05 从历史副本切回新草稿，刷新后分别恢复两处编辑', async () => {
      await focusInput();
      await page.keyboard.type(draft);
      await historyArrow('ArrowUp');
      assert.equal(await inputValue(), prompt);
      await page.keyboard.type(' edited');
      await historyArrow('ArrowDown');
      assert.equal(await inputValue(), draft);
      await navigateDocument(page);
      await page.waitForSelector('#splash', {hidden:true});
      await press('#tabStream');
      assert.deepEqual(await readVisible(), expected, 'Reload must render the persisted conversation before composer interaction');
      await focusInput();
      assert.equal(await inputValue(), draft, 'Reload must keep the returned-to new draft');
      await historyArrow('ArrowUp');
      assert.equal(await inputValue(), edited, 'The recalled row keeps its own unsent edit');
      assert.deepEqual(await hostHistory(), historyAfterReload);
    });
    const historyEdit = await step('E08、E09 发送历史副本后追加一条，保留原记录并回到空输入框', async () => {
      await send();
      await page.waitForFunction(() => document.getElementById('textInput').value === '');
      try {
        await page.waitForFunction(text => [...document.querySelectorAll('#messages .bubble')].some(bubble =>
          !bubble.classList.contains('streaming') &&
          bubble.querySelector('.assistant-speech')?.textContent.trim() === text &&
          bubble.querySelector('.assistant-detail')?.textContent.trim() === text), {timeout:12000}, editedReply);
      } catch (error) { throw modelError || error; }
      const appended = await hostHistory();
      assert.equal(appended.length, historyAfterReload.length + 2);
      assert.deepEqual(appended.slice(0, historyAfterReload.length), historyAfterReload);
      assert.deepEqual(appended.slice(-2).map(({role,content}) => ({role,content})),
        [{role:'user',content:edited}, {role:'assistant',content:editedReply}]);
      assert(appended.every(row => typeof row.id === 'string' && row.id.trim()));
      assert.equal(new Set(appended.map(row => row.id)).size, appended.length);
      assert.equal(modelRequests - original.modelRequests, 1);
      assert.equal(bridgeSubmissions - original.bridgeSubmissions, 1);
      assert.equal(await inputValue(), '');
      await press('#textInput');
      await historyArrow('ArrowUp');
      assert.equal(await inputValue(), edited, 'Up recalls the newly appended user message');
      await historyArrow('ArrowUp');
      assert.equal(await inputValue(), prompt, 'The original sent row retains its original text');
      await historyArrow('ArrowDown');
      await historyArrow('ArrowDown');
      assert.equal(await inputValue(), '', 'The previous new draft must not reappear after a successful send');
      return {draft, edited, originalId:historyAfterReload[0].id, appendedId:appended.at(-2).id,
        appended, bridgeSubmissions:bridgeSubmissions - original.bridgeSubmissions,
        modelRequests:modelRequests - original.modelRequests};
    });
    return {...original, historyEdit};
  } finally {
    page.off('request', observeSubmission);
    model.closeAllConnections();
    await new Promise(resolve => model.close(resolve));
  }
}
