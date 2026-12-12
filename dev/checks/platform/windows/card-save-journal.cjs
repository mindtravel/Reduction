const assert = require('node:assert/strict');
const path = require('node:path');
const {execFileSync} = require('node:child_process');
const {createHash, randomUUID} = require('node:crypto');

// Exercise the public bridge twice in one session, including responses that mean a write was declined.
module.exports = async function verifyCardSaveJournal(host, reopen) {
  const session = await host.call('personalLogCurrent', []);
  const identity = await (await fetch(host.base + '/runtime-identity.json')).json();
  const library = process.env.REDUCTION_TEST_LIBRARY || path.resolve(__dirname, '../../../../platform/windows/build/install/reduction/lib');
  const jar = path.join(library, 'desktop.jar');
  const readEntry = name => process.platform === 'win32'
    ? execFileSync('tar.exe', ['-xOf', jar, name])
    : execFileSync('unzip', ['-p', jar, name]);
  const sourceVersion = readEntry('reduction-source-version.txt').toString('utf8').trim();
  assert.equal(createHash('sha256').update(readEntry('reduction-source-manifest.txt')).digest('hex'), sourceVersion);
  if (identity.sourceVersion) assert.equal(identity.sourceVersion, sourceVersion);
  assert.match(sourceVersion, /^[a-f0-9]{64}$/);
  const title = 'fixture-private-card-name', purpose = 'fixture-private-purpose', body = 'fixture-private-body';
  const rows = () => host.call('personalLog', [session]).then(value => JSON.parse(value).entries
    .filter(row => row.name === 'app.submitCardWrite'));
  const scope = await host.call('cardWriteScope', []);
  const send = fields => host.call('submitCardWrite', [JSON.stringify({scope, operationId:randomUUID(), ...fields})]).then(JSON.parse);
  // A stale frontend must not bypass revision, scope and receipt checks through an old endpoint.
  for (const method of ['saveCard','saveCardMedia','autosaveCard','deleteCard','moveCardAtRevision','trashCardAtRevision','restoreCardFromTrash']) {
    const retired = await fetch(host.base + '/bridge/' + method, {
      method:'POST', headers:{'Content-Type':'application/json','X-Reduction':'1'}, body:'[]',
    });
    assert.equal(retired.status,404,method);
    assert.deepEqual(await retired.json(),{error:'unknown_method'},method);
  }
  const before = (await rows()).length;
  const created = await send({action:'create', path:title, purpose, content:body});
  assert.equal(created.status, 'created');
  const {cardId, revision} = created;
  assert.equal((await send({action:'not-an-action'})).status,'invalid');
  assert.equal((await send({action:'save', cardId, revision, content:'fixture-fresh'})).status,'saved');
  assert.equal((await send({action:'save', cardId, revision, content:body})).status,'version_conflict');
  assert.equal((await send({action:'create', path:title+'-other', purpose:'x'.repeat(121), content:body})).status,'limit');
  const failed = await fetch(host.base + '/bridge/submitCardWrite', {
    method:'POST', headers:{'Content-Type':'application/json','X-Reduction':'1'}, body:'[]'
  });
  assert.equal(failed.status, 500);
  assert.deepEqual(await failed.json(), {error:'execution_failed'});

  const observed = (await rows()).slice(before);
  const expected = ['created','rejected','saved','conflict','limit','error'];
  const fields = [...new Set(observed.flatMap(Object.keys))].sort();
  console.log(JSON.stringify({
    sourceVersion, calls:expected.length, rows:observed.length, fields,
    parameterPresent:observed.some(row => [title,purpose,body,cardId,'fixture-fresh'].some(value => JSON.stringify(row).includes(value))),
    operationIds:new Set(observed.map(row => row.operationId).filter(Boolean)).size
  }));
  assert.equal(observed.length, 2 * expected.length);
  const ids = new Set();
  for (const [index, result] of expected.entries()) {
    const [start, finish] = observed.slice(index * 2, index * 2 + 2);
    const name = 'app.submitCardWrite';
    assert.match(start.operationId, /^[0-9a-f-]{36}$/);
    assert(!ids.has(start.operationId));
    ids.add(start.operationId);
    for (const row of [start,finish]) {
      assert.equal(row.type,'action');assert.equal(row.name,name);assert.equal(row.session,session);
      assert.equal(row.operationId,start.operationId);assert.equal(row.sourceVersion,sourceVersion);
      assert.equal(row.detail,'');
    }
    assert.equal(start.phase,'started');
    assert.equal(start.result,undefined);
    assert.equal(finish.phase,'finished');
    assert.equal(finish.result,result);
    assert(finish.at >= start.at);
    assert.deepEqual(Object.keys(start).sort(), ['at','detail','name','operationId','phase','session','sourceVersion','type'].sort());
    assert.deepEqual(Object.keys(finish).sort(), [...Object.keys(start),'result'].sort());
  }
  await host.close();
  host = await reopen();
  assert.deepEqual((await rows()).slice(before), observed);
  console.log('PASS card saves preserve their public results and private-data-free operation pairs across restart');
  await verifyWriteReplay(host, reopen);
};

async function verifyWriteReplay(host, reopen) {
  const scope = await host.call('cardWriteScope', []);
  assert.match(scope, /^[a-f0-9]{64}$/);
  const request = fields => ({scope, operationId: randomUUID(), ...fields});
  const send = input => host.call('submitCardWrite', [JSON.stringify(input)]).then(JSON.parse);
  const snapshot = id => host.call('cardEditorSnapshot', [id]).then(JSON.parse);
  const sameTitle = '耐久重试测试卡';
  const create = request({action: 'create', path: sameTitle, content: '第一次提交'});
  const receipt = await send(create);
  assert.equal(receipt.status, 'created');
  await host.close();
  host = await reopen();
  assert.deepEqual(await send(create), receipt);
  const cards = () => host.call('listCards', []).then(JSON.parse);
  assert.deepEqual((await cards()).filter(card => card.name === sameTitle).map(card => card.id), [receipt.cardId]);
  assert.equal((await send({...create, content: '不属于原操作'})).status, 'operation_conflict');
  const other = await send(request({action: 'create', path: sameTitle, content: '用户另建的同名卡'}));
  assert.notEqual(other.cardId, receipt.cardId);
  assert.equal((await cards()).filter(card => card.name === sameTitle).length, 2);

  const base = await snapshot(receipt.cardId);
  const move = request({action: 'move', cardId: base.cardId, revision: base.revision, path: '归档/已移动'});
  const moved = await send(move);
  assert.equal(moved.status, 'moved');
  assert.deepEqual(await send(move), moved);
  const stale = request({action: 'save', cardId: base.cardId, revision: base.revision, path: '旧窗口的目录', content: '不能自动覆盖'});
  assert.equal((await send(stale)).status, 'version_conflict');
  assert.equal((await snapshot(base.cardId)).path, move.path);
  assert.equal((await snapshot(base.cardId)).content, base.content);

  const blocked = request({action: 'move', cardId: base.cardId, revision: moved.revision, path: sameTitle});
  assert.equal((await send(blocked)).status, 'path_conflict');
  const partial = request({action: 'save', cardId: base.cardId, revision: moved.revision, path: sameTitle, content: '只保存正文'});
  const saved = await send(partial);
  assert.equal(saved.status, 'saved-move-rejected');
  const deleteCard = request({action: 'delete', cardId: other.cardId, revision: other.revision});
  const deleted = await send(deleteCard);
  assert.equal(deleted.status, 'deleted');
  assert.deepEqual(await send(deleteCard), deleted);
  assert.equal((await send(blocked)).status, 'path_conflict');
  assert.deepEqual(await send(partial), saved);
  assert.equal((await snapshot(base.cardId)).path, move.path);
  assert.match((await snapshot(base.cardId)).content, /只保存正文/);
  const restore = request({action: 'restore', trashId: deleted.trashId, path: '恢复/测试'});
  const restored = await send(restore);
  assert.equal(restored.status, 'restored');
  assert.equal(restored.cardId, other.cardId);
  assert.deepEqual(await send(restore), restored);
  assert.deepEqual(await send(deleteCard), deleted);
  assert.equal((await snapshot(other.cardId)).path, restore.path);
  assert.equal((await send({...create, scope: '0'.repeat(64)})).status, 'scope_changed');
  console.log('PASS write replay across restart, scope check, stale editor and persisted move/delete/restore outcomes');
}
