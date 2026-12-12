import assert from 'node:assert/strict';
import {readFile} from 'node:fs/promises';
import test from 'node:test';
import {defineMachine} from '../../../../../../dev/checks/support/model/model.mjs';

const fixture = process.env.CARD_LIFECYCLE_TRACES ??
  new URL('../../build/card-suite/export-lifecycle-observed.json', import.meta.url);

const lifecycle = defineMachine({
  initial: 'idle',
  states: ['idle', 'author', 'authorized', 'restricted', 'snapshot', 'encoded', 'stale', 'checked', 'denied', 'failed', 'published'],
  terminal: ['published'],
  transitions: [
    {from:'idle', event:'readAuthor', to:'author'},
    {from:'author', event:'authorize', to:'authorized', guard:ctx => !ctx.private},
    {from:'author', event:'authorize', to:'restricted', guard:ctx => ctx.private},
    {from:'restricted', event:'finish', to:'failed'},
    {from:'authorized', event:'snapshot', to:'snapshot'},
    {from:'snapshot', event:'encode', to:'encoded'},
    {from:'snapshot', event:'finish', to:'failed'},
    ...['editDraft', 'saveBody', 'addOriginal', 'makePrivate', 'revoke', 'changeProjection']
      .map(event => ({from:'encoded', event, to:'stale'})),
    {from:'encoded', event:'checkCommit', to:'checked'},
    {from:'stale', event:'checkCommit', to:'denied'},
    {from:'checked', event:'finish', to:'published'},
    {from:'stale', event:'finish', to:'failed'},
    {from:'denied', event:'finish', to:'failed'},
    {from:'failed', event:'authorize', to:'authorized', guard:ctx => !ctx.private},
  ]
});

const capture = ['authorize', 'snapshot', 'encode'];
const success = [...capture, 'checkCommit', 'finish'];
const cases = {
  public: {events:success},
  'draft-and-retry': {events:[...capture, 'editDraft', 'finish', ...success], error:/卡片或附件已变化/},
  'saved-body-edited': {events:[...capture, 'saveBody', 'finish'], error:/卡片或附件已变化/},
  'original-added': {events:[...capture, 'addOriginal', 'finish'], error:/卡片或附件已变化/},
  'card-made-private': {events:[...capture, 'makePrivate', 'finish'], error:/只能查看作者画面/},
  'permission-revoked': {events:[...capture, 'revoke', 'checkCommit', 'finish'], error:/工作区没有.*权限/},
  'projection-changed': {events:[...capture, 'changeProjection', 'finish'], error:/当前隐私规则禁止公开导出/},
  'encoder-failed': {events:['authorize', 'snapshot', 'finish'], error:/附件缺失或校验失败/},
  'private-author': {events:['authorize', 'finish'], private:true, error:/只能查看作者画面/},
};

function publicBody(body) {
  assert.match(body, /(?:first|second) edition/);
  assert.doesNotMatch(body, /author-only|card-private/);
  assert.doesNotMatch(body, /data:image\/png;base64/);
  assert.match(body, /Public derived excerpt/);
}

function publicArchive(archive) {
  publicBody(archive.body);
  assert.deepEqual(archive.attachments, {'public.txt':'visible bytes'});
  assert.deepEqual(archive.manifest.map(ref => ref.name), ['public.txt']);
  const [ref] = archive.manifest;
  assert.match(ref.id, /^[0-9a-f]{32}$/);
  assert.ok(archive.body.includes('media:' + ref.id));
  assert.deepEqual(archive.entries.toSorted(), ['card.pdf', 'attachments/' + ref.id + '/public.txt', 'manifest.json'].sort());
  assert.ok(!archive.entries.includes('card.html'), 'ZIP must not contain the CARD source');
  assert.match(Buffer.from(archive.pdf, 'base64').subarray(0, 5).toString(), /^%PDF-/);
}

// Map evidence read from the host to model states. The fixture records files, permissions and results.
function observe(row, spec) {
  if (row.event !== 'finish') assert.equal(row.deliveryFiles, 0, 'file appeared before the commit');
  switch (row.event) {
    case 'readAuthor':
      assert.match(row.body, /<card-private>author-only note<\/card-private>/);
      assert.match(row.body, /data:image\/png;base64/);
      assert.deepEqual(row.attachments.toSorted(), ['author-only-copy.md', 'author-only.md', 'public.txt']);
      return 'author';
    case 'authorize':
      return row.allowed ? 'authorized' : 'restricted';
    case 'snapshot':
      publicBody(row.body);
      return 'snapshot';
    case 'encode':
      publicArchive(row.archive);
      return 'encoded';
    case 'editDraft':
      assert.equal(row.changed, true);
      return 'stale';
    case 'saveBody':
      assert.match(row.savedBody, /revised body/);
      return 'stale';
    case 'addOriginal':
      assert.deepEqual(row.attachments.toSorted(), ['added.txt', 'author-only-copy.md', 'author-only.md', 'public.txt']);
      return 'stale';
    case 'makePrivate':
      assert.equal(row.shareable, false);
      return 'stale';
    case 'revoke':
      assert.equal(row.allowed, false);
      return 'stale';
    case 'changeProjection':
      assert.equal(row.allowsAuthorBody, false);
      return 'stale';
    case 'checkCommit':
      return row.allowed ? 'checked' : 'denied';
    case 'finish':
      assert.equal(row.stagingDirs, 0, 'host left an incomplete export behind');
      assert.equal(row.deliveryFiles, row.published.length);
      if (row.error) {
        assert.ok(spec.error, row.error);
        assert.match(row.error, spec.error);
        assert.equal(row.deliveryFiles, 0);
        assert.equal(row.returnedPublishedFile, false);
        return 'failed';
      }
      assert.equal(row.deliveryFiles, 1);
      assert.equal(row.returnedPublishedFile, true);
      publicArchive(row.published[0]);
      return 'published';
    default:
      assert.fail('Unexpected CARD observation ' + row.event);
  }
}

test('the public ZIP export follows the lifecycle through snapshot changes, failures and retry', async t => {
  const {schema, scenarios} = JSON.parse(await readFile(fixture, 'utf8'));
  assert.equal(schema, 1);
  assert.deepEqual(scenarios.map(s => s.name).sort(), Object.keys(cases).sort());
  const traces = new Map([[false, []], [true, []]]);
  for (const {name, events} of scenarios) {
    await t.test(name, () => {
      const spec = cases[name];
      assert.deepEqual(events.map(step => step.event), ['readAuthor', ...spec.events]);
      const records = events.map(row => ({event:row.event, state:observe(row, spec)}));
      lifecycle.verifyTrace(records, {private:!!spec.private});
      traces.get(!!spec.private).push(records);
      const encoded = events.filter(r => r.event === 'encode').map(r => r.archive);
      const snapshots = events.filter(r => r.event === 'snapshot').map(r => r.body);
      encoded.forEach((archive, index) => assert.equal(archive.body, snapshots[index]));
      const published = events.at(-1).published;
      if (published.length) assert.deepEqual(published[0], encoded.at(-1), 'published ZIP differs from checked ZIP');
      if (name === 'draft-and-retry') {
        assert.match(encoded[0].body, /first edition/);
        assert.match(published[0].body, /second edition/);
        assert.notEqual(encoded[0].pdf, published[0].pdf);
      }
    });
  }
  for (const [privateCard, records] of traces) lifecycle.verifyCoverage(records, {private:privateCard});
});
