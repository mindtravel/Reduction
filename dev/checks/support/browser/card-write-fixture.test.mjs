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
    assert.equal(locked.snapshot, '');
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
    assert.deepEqual(await page.evaluate(({ordinaryId, programId}) => ({
      ordinary:Android.readCard(ordinaryId), program:Android.readCard(programId),
      locked:JSON.parse(Android.listCards()).find(card => card.id === programId).locked,
      editor:Android.cardEditorSnapshot(programId),
    }), {ordinaryId, programId}), {ordinary, program, locked:true, editor:''});
    assert.deepEqual(page.previewErrors, []);
  } finally { await preview.close(); }
});
