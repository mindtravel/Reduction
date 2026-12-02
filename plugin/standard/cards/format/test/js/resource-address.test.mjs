import test from 'node:test';
import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import {attachmentId} from '../../../../../../build/generated/webAssets/plugins/card/resource-address.js';
import {attachmentId as authoredId} from '../../../../../../build/generated/webAssets/plugins/card/components.js';
import {inspectHtml} from '../../../../../../build/generated/webAssets/plugins/card/privacy.js';

const cases = JSON.parse(readFileSync(new URL('../resources/com/mindtravel/reduction/plugin/standard/cards/format/resource-address-cases.json', import.meta.url))).cases;
test('CARD resource URLs agree with the shared JVM fixtures', () => {
  for (const row of cases) assert.equal(attachmentId(row.address), row.attachmentId, row.id);
});
test('private resource URLs resolve before privacy and component ownership remains explicit', () => {
  const id = '1'.repeat(32);
  for (const address of [' /card-media/file/' + id, 'HTTP://LOCALHOST/card-media/file/' + id, '/card-media/file/' + '%31'.repeat(32)]) {
    assert.deepEqual(inspectHtml('<card-private><img src="' + address + '"></card-private>').privateReferencedIds, [id]);
    assert.equal(authoredId(address), undefined);
  }
  assert.equal(authoredId('media:' + id), id);
  assert.deepEqual(inspectHtml('<pre><code>media:' + id + '</code></pre>').referencedIds, []);
});
