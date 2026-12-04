import test from 'node:test';
import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import {attachmentId, attachmentIdPattern, resourceHosts} from '../../../../../../build/generated/webAssets/plugins/card/resource-address.js';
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

test('generated resource identity keeps one attachment pattern and host list', () => {
  const identity = JSON.parse(readFileSync(new URL('../../resources/com/mindtravel/reduction/plugin/standard/cards/format/card-resource-identity.json', import.meta.url)));
  const properties = Object.fromEntries(readFileSync(new URL('../../../../../../runtime/api/resources/network/loopback-hosts.properties', import.meta.url), 'utf8')
    .split(/\r?\n/).map(line => line.trim()).filter(line => line && !line.startsWith('#'))
    .map(line => [line.slice(0, line.indexOf('=')).trim(), line.slice(line.indexOf('=') + 1).trim()]));
  assert.equal(attachmentIdPattern, identity.attachmentId);
  assert.deepEqual([...resourceHosts], [properties.name, properties.ipv4, '[' + properties.ipv6 + ']', ...identity.hosts]);
});
