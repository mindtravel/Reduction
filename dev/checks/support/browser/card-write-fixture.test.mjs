import assert from 'node:assert/strict';
import test from 'node:test';
import {openPreview} from './browser-fixture.mjs';
import {installPreviewCardWrites} from './card-write-fixture.mjs';
import {previewSettings} from './settings-fixture.mjs';

const retry = '#cardSaveState button';
const firstBody = '<!doctype html><html><body><p>初版</p></body></html>';
const secondBody = '<!doctype html><html><body><p>第二版</p></body></html>';
const name = '隔离草稿';

test('CARD recovers a lost create receipt only in its original library and saves later changes under the same ID', async () => {
  const preview = await openPreview();
  try {
    const page = await preview.newPage();
    await page.evaluateOnNewDocument(settings => {
      window.__cards = {};
      window.Android = {loadSettings:() => JSON.stringify(settings), loadHistory:() => '[]'};
    }, previewSettings());
    await page.evaluateOnNewDocument(installPreviewCardWrites);
    await page.goto(preview.origin + '/?capture=1', {waitUntil:'load'});

    await page.evaluate(async (title, body) => {
      const {newCard} = await import('/js/features/cards/cards.js');
      const submit = window.Android.submitCardWrite;
      window.Android.submitCardWrite = request => {
        sessionStorage.setItem('fixture.firstWrite', request);
        window.Android.submitCardWrite = submit;
        submit(request);
        throw Error('fixture dropped the receipt after committing');
      };
      newCard();
      document.getElementById('cardNameInput').value = title;
      const text = document.getElementById('cardText');
      text.value = body;
      text.dispatchEvent(new Event('input', {bubbles:true}));
    }, name, firstBody);
    await page.waitForFunction(() => document.getElementById('cardSaveState').textContent.includes('待核对'));
    const created = await page.evaluate(title =>
      JSON.parse(Android.listCards()).find(card => card.name === title), name);
    assert.ok(created?.id);

    await page.evaluate(() => localStorage.setItem('fixture.cardWriteScope', 'b'.repeat(64)));
    await page.reload({waitUntil:'load'});
    await page.waitForSelector(retry, {visible:true});
    await page.click(retry);
    await page.waitForFunction(() => document.getElementById('cardSaveState').textContent.includes('个人库已变化'));
    assert.deepEqual(await page.evaluate(() => JSON.parse(Android.listCards())), []);

    await page.evaluate(() => localStorage.removeItem('fixture.cardWriteScope'));
    await page.reload({waitUntil:'load'});
    await page.waitForSelector(retry, {visible:true});
    await page.evaluate(() => {
      const submit = window.Android.submitCardWrite;
      window.Android.submitCardWrite = request => {
        sessionStorage.setItem('fixture.replayedWrite', request);
        return submit(request);
      };
    });
    await page.click(retry);
    const saved = () => page.waitForFunction(() =>
      document.getElementById('cardSaveState').textContent === '已自动保存');
    await saved();
    const recovered = await page.evaluate((title, id) => ({
      rows:JSON.parse(Android.listCards()).filter(card => card.name === title),
      snapshot:JSON.parse(Android.cardEditorSnapshot(id)),
      first:sessionStorage.getItem('fixture.firstWrite'),
      replay:sessionStorage.getItem('fixture.replayedWrite'),
    }), name, created.id);
    assert.deepEqual(recovered.rows.map(card => card.id), [created.id]);
    assert.equal(recovered.snapshot.content, firstBody);
    assert.ok(recovered.first);
    assert.equal(recovered.replay, recovered.first);

    await page.evaluate(body => {
      const text = document.getElementById('cardText');
      text.value = body;
      text.dispatchEvent(new Event('input', {bubbles:true}));
    }, secondBody);
    await saved();
    await page.reload({waitUntil:'load'});
    assert.equal(await page.evaluate(id =>
      JSON.parse(Android.cardEditorSnapshot(id)).content, created.id), secondBody);
    assert.deepEqual(page.previewErrors, []);
  } finally {
    await preview.close();
  }
});

test('preview public cards copy complete plain text while program cards reject editor writes without changing their bytes', async () => {
  const preview = await openPreview();
  const ordinaryId = '11111111-1111-4111-8111-111111111111';
  const programId = '程序生成视图';
  const ordinary = '<!doctype html><html><body><h2>公开标题</h2><p>第一段<br>第二行</p>' +
    '<table><thead><tr><th>名称</th><th>数量</th></tr></thead><tbody><tr><td>项目</td><td>2</td></tr></tbody></table>' +
    '<p hidden>不可见内容</p><script>不可复制脚本</script><p>末尾标记</p></body></html>';
  const program = '<!doctype html><html><body><h2>程序视图</h2><p>由程序写入<br>不得改写</p></body></html>';
  try {
    const page = await preview.newPage();
    await page.evaluateOnNewDocument(({settings, cards}) => {
      window.__cards = cards;
      window.__copyWrites = [];
      window.Android = {loadSettings:() => JSON.stringify(settings), loadHistory:() => '[]',
        copyText:text => window.__copyWrites.push(text)};
    }, {settings:previewSettings(), cards:{
      普通公开卡:{id:ordinaryId, purpose:'公开夹具', text:ordinary},
      [programId]:{purpose:'程序夹具', text:program, locked:true},
    }});
    await page.evaluateOnNewDocument(installPreviewCardWrites);
    await page.goto(preview.origin + '/?capture=1', {waitUntil:'load'});
    await page.evaluate(async id => {
      document.getElementById('tabCards').click();
      const cards = await import('/js/features/cards/cards.js');
      cards.openLinkedCard(id);
    }, ordinaryId);
    await page.waitForFunction(() => document.querySelector('#cardBody iframe')?.contentDocument?.querySelector('h2')?.firstChild?.textContent === '公开标题');
    const ordinaryObserved = await page.evaluate(async id => {
      const cards = await import('/js/features/cards/cards.js');
      await cards.copyCard();
      cards.editCard();
      return {read:Android.readCard(id), snapshot:JSON.parse(Android.cardEditorSnapshot(id)),
        copies:window.__copyWrites.slice(), editorVisible:!document.getElementById('cardEditor').classList.contains('hidden')};
    }, ordinaryId);
    assert.equal(ordinaryObserved.read, ordinary);
    assert.equal(ordinaryObserved.snapshot.content, ordinary);
    assert.equal(ordinaryObserved.editorVisible, true);
    assert.deepEqual(ordinaryObserved.copies, ['公开标题第一段\n第二行\n名称\t数量\n项目\t2\n末尾标记']);

    await page.evaluate(async id => (await import('/js/features/cards/cards.js')).openLinkedCard(id), programId);
    await page.waitForFunction(() => document.querySelector('#cardBody iframe')?.contentDocument?.querySelector('h2')?.firstChild?.textContent === '程序视图');
    const locked = await page.evaluate(async ({ordinaryId, programId}) => {
      const cards = await import('/js/features/cards/cards.js');
      await cards.copyCard();
      cards.editCard();
      const scope = Android.cardWriteScope();
      const submit = request => JSON.parse(Android.submitCardWrite(JSON.stringify({operationId:crypto.randomUUID(), scope, ...request})));
      const revision = 'f'.repeat(64);
      const denied = [
        submit({action:'save', cardId:programId, revision, content:'不得保存'}),
        submit({action:'delete', cardId:programId, revision}),
        submit({action:'move', cardId:programId, revision, path:'移动后的程序卡'}),
        submit({action:'create', path:programId, content:'不得覆盖', rejectExistingPath:true}),
        submit({action:'create', path:'  ' + programId + '  ', content:'不得用空白绕过保留名'}),
        submit({action:'create', path:'/task-ledger', content:'不得覆盖账本'}),
        submit({action:'save', cardId:ordinaryId, revision, path:programId, content:'不得借改名覆盖'}),
        submit({action:'move', cardId:ordinaryId, revision, path:programId}),
      ];
      const stored = JSON.parse(localStorage.getItem('fixture.cardLibrary:' + scope));
      return {row:JSON.parse(Android.listCards()).find(row => row.id === programId),
        snapshot:Android.cardEditorSnapshot(programId), read:Android.readCard(programId), ordinary:Android.readCard(ordinaryId),
        copies:window.__copyWrites.slice(), denied, trash:JSON.parse(Android.listTrashedCards()),
        persistedPrograms:Object.values(stored.cards).filter(card => card.locked === true),
        editorHidden:document.getElementById('cardEditor').classList.contains('hidden'),
        deleteHidden:document.getElementById('cardDelete').classList.contains('hidden'), moveHidden:document.getElementById('cardMove').hidden};
    }, {ordinaryId, programId});
    assert.equal(locked.row.locked, true);
    assert.equal(JSON.parse(locked.snapshot).content, program);
    assert.equal(locked.editorHidden, true);
    assert.equal(locked.deleteHidden, true);
    assert.equal(locked.moveHidden, true);
    assert.equal(locked.read, program);
    assert.equal(locked.ordinary, ordinary);
    assert.deepEqual(locked.copies, [ordinaryObserved.copies[0], '程序视图由程序写入\n不得改写']);
    assert.deepEqual(locked.denied.map(receipt => receipt.status),
      ['not_found', 'not_found', 'not_found', 'invalid', 'invalid', 'invalid', 'invalid', 'invalid']);
    assert.deepEqual(locked.trash, []);
    assert.deepEqual(locked.persistedPrograms, []);

    const copyProtocol = await page.evaluate(id => {
      const source = '<h2>粗筛</h2><p>用倒排索引做粗筛</p><h2>待验证</h2><p>对比 HNSW 的召回</p>';
      const request = {card:id, kind:'whole', source};
      const copy = value => JSON.parse(Android.publicCardCopy(JSON.stringify(value)));
      return {whole:copy(request), oldFragment:copy({...request, fragment:'粗筛'}),
        unboundBlock:copy({...request, kind:'block'}),
        privateMarkup:copy({...request, source:'<html><body>PUBLIC<card-private>PRIVATE</card-private></body></html>'})};
    }, ordinaryId);
    assert.deepEqual(copyProtocol.whole, {text:'粗筛用倒排索引做粗筛待验证对比 HNSW 的召回'});
    for (const rejected of [copyProtocol.oldFragment, copyProtocol.unboundBlock, copyProtocol.privateMarkup]) {
      assert.equal(typeof rejected.error, 'string');
      assert.equal(Object.hasOwn(rejected, 'text'), false);
    }
    await page.reload({waitUntil:'load'});
    const reloaded = await page.evaluate(({ordinaryId, programId}) => ({
      ordinary:Android.readCard(ordinaryId), program:Android.readCard(programId),
      locked:JSON.parse(Android.listCards()).find(card => card.id === programId).locked,
      editor:Android.cardEditorSnapshot(programId),
    }), {ordinaryId, programId});
    assert.equal(reloaded.ordinary, ordinary);
    assert.equal(reloaded.program, program);
    assert.equal(reloaded.locked, true);
    assert.equal(JSON.parse(reloaded.editor).content, program);
    assert.equal(JSON.parse(reloaded.editor).path, programId);
    assert.deepEqual(page.previewErrors, []);
  } finally { await preview.close(); }
});

test('an old local draft and a queued write request open after upgrading the page format', async () => {
  const preview = await openPreview();
  const initial = '<!doctype html><html><body><p>原文</p></body></html>';
  const oldDraft = '<!doctype html><html><body><p>上次留下的草稿</p></body></html>';
  const queued = '<!doctype html><html><body><p>排队等待确认的正文</p></body></html>';
  const seed = async page => {
    await page.evaluateOnNewDocument(({settings, initial, oldDraft, queued}) => {
      window.__cards = {
        '旧草稿卡': {id: 'legacy-draft-id', purpose: '', text: initial},
        '旧排队卡': {id: 'legacy-write-id', purpose: '', text: initial},
      };
      window.Android = {loadSettings: () => JSON.stringify(settings), loadHistory: () => '[]'};
      if (location.protocol.startsWith('http')) {
        localStorage.setItem('reduction.card.draft.id:legacy-draft-id', JSON.stringify({
          original: {text: initial, path: '旧草稿卡'}, name: '旧草稿卡', text: oldDraft,
        }));
        localStorage.setItem('reduction.card.write:reduction.card.draft.id:legacy-write-id', JSON.stringify({
          action: 'save', cardId: 'legacy-write-id', revision: '0'.repeat(63) + '1',
          scope: 'a'.repeat(64), operationId: crypto.randomUUID(), content: queued,
        }));
      }
    }, {settings: previewSettings(), initial, oldDraft, queued});
    await page.evaluateOnNewDocument(installPreviewCardWrites);
    await page.goto(preview.origin + '/?capture=1', {waitUntil: 'load'});
    await page.waitForSelector('#splash', {hidden: true, timeout: 15000});
  };
  try {
    const draftPage = await preview.newPage();
    await seed(draftPage);
    await draftPage.evaluate(async () => {
      const cards = await import('/js/features/cards/cards.js');
      cards.openDocument({kind: 'card', name: 'legacy-draft-id'});
      cards.editCard();
    });
    await draftPage.waitForFunction(() => !document.getElementById('cardEditor').classList.contains('hidden'));
    const draftState = await draftPage.evaluate(() => ({
      text: document.getElementById('cardText').value,
      status: document.getElementById('cardSaveState').textContent,
      stored: JSON.parse(localStorage.getItem('reduction.card.draft.id:legacy-draft-id') || 'null'),
      library: window.__cards['旧草稿卡'].text,
    }));
    assert.equal(draftState.text, oldDraft);
    assert.equal(draftState.status, '已恢复本机草稿');
    assert.equal(draftState.stored?.text, oldDraft);
    assert.equal(draftState.library, initial);
    await draftPage.evaluate(() => new Promise(resolve => setTimeout(resolve, 850)));
    assert.equal(await draftPage.evaluate(() => window.__cards['旧草稿卡'].text), initial,
      'opening an old draft must not save by itself');
    assert.deepEqual(draftPage.previewErrors, []);
    await draftPage.close();

    const queuePage = await preview.newPage();
    await seed(queuePage);
    await queuePage.evaluate(async () => {
      const cards = await import('/js/features/cards/cards.js');
      cards.openDocument({kind: 'card', name: 'legacy-write-id'});
      cards.editCard();
    });
    await queuePage.waitForSelector('#cardSaveState button', {visible: true});
    const pendingState = await queuePage.evaluate(() => ({
      text: document.getElementById('cardText').value,
      status: document.getElementById('cardSaveState').textContent,
      button: document.querySelector('#cardSaveState button')?.textContent,
      request: localStorage.getItem('reduction.card.write:reduction.card.draft.id:legacy-write-id'),
    }));
    assert.equal(pendingState.text, queued);
    assert.match(pendingState.status, /保存结果待核对/);
    assert.equal(pendingState.button, '重试');
    assert.ok(pendingState.request);
    await queuePage.click('#cardSaveState button');
    await queuePage.waitForFunction(() => document.getElementById('cardSaveState').textContent === '已自动保存');
    assert.equal(await queuePage.evaluate(() => window.__cards['旧排队卡'].text), queued);
    assert.deepEqual(queuePage.previewErrors, []);
    await queuePage.close();
  } finally {
    await preview.close();
  }
});
