import {importSource} from '../../../support/browser/source-modules.mjs';
import assert from 'node:assert/strict';
import { test, beforeEach } from 'node:test';
const { forgetCardWrite, pendingCardWrite, runCardWrite } = await importSource('js/features/cards/card-write.js');

const scope = '1'.repeat(64);
const create = {action:'create', path:'阅读笔记', content:'原来的正文'};
let stored;
let received;
let bridge;
let attempts;

beforeEach(() => {
  stored = new Map();
  received = [];
  attempts = 0;
  globalThis.document = {documentElement:{classList:{contains:()=>false}}};
  Object.defineProperty(globalThis, 'localStorage', {configurable:true, value:{
    getItem: key => stored.get(key) ?? null,
    setItem: (key, value) => stored.set(key, value),
    removeItem: key => stored.delete(key),
  }});
  bridge = {
    cardWriteScope: () => scope,
    submitCardWrite: raw => {
      assert(stored.size);
      received.push(JSON.parse(raw));
      if (attempts++ === 0) throw Error('reply lost');
      return JSON.stringify({status:'created', cardId:'original-card'});
    },
  };
  globalThis.window = {Android:bridge};
});

test('a lost reply freezes the first request until its receipt is applied', () => {
  const pending = runCardWrite('first-draft', create);
  assert.equal(pending.status,'pending');
  const later = {...create,content:'等待时新写的内容'};
  const result = runCardWrite('first-draft', later);
  assert.equal(result.cardId,'original-card');
  assert.deepEqual(received, [pending.request, pending.request]);
  assert.equal(result.request.content,create.content);
  assert.deepEqual(pendingCardWrite('first-draft'),pending.request);
  forgetCardWrite('first-draft', result.request);
  assert.equal(pendingCardWrite('first-draft'),null);
  assert.notEqual(runCardWrite('first-draft', later).request.operationId, pending.request.operationId);
});

test('the old request stays on the original scope after a library switch', () => {
  const pending = runCardWrite('first-draft', create);
  bridge.cardWriteScope = () => '2'.repeat(64);
  assert.equal(runCardWrite('first-draft', create).status,'scope_changed');
  assert.deepEqual(received,[pending.request]);
  assert.deepEqual(pendingCardWrite('first-draft'),pending.request);
});

test('a failed local write does not start a new operation', () => {
  localStorage.setItem = () => { throw Error('quota'); };
  assert.equal(runCardWrite('first-draft', create).status,'storage_error');
  assert.equal(received.length,0);
});
test('an unavailable write scope never submits through another entry', () => {
  delete bridge.cardWriteScope;
  assert.equal(runCardWrite('first-draft', create).status,'unavailable');
  assert.equal(pendingCardWrite('first-draft'),null);
  assert.equal(received.length,0);
  bridge.cardWriteScope = () => { throw Error('disconnected'); };
  assert.equal(runCardWrite('first-draft',create).status,'unavailable');
  assert.equal(pendingCardWrite('first-draft'),null);
});

test('an existing serialized request is replayed byte-for-byte after reopening the same library', () => {
  const request = {...create, scope, operationId:crypto.randomUUID()};
  const raw = JSON.stringify(request,null,2);
  stored.set('reduction.card.write:first-draft',raw);
  bridge.submitCardWrite = actual => {
    assert.equal(actual,raw);
    return JSON.stringify({status:'created', cardId:'original-card'});
  };
  const result = runCardWrite('first-draft', {...create, content:'later text'});
  assert.equal(result.status,'created');
  assert.deepEqual(result.request,request);
});
