import assert from 'node:assert/strict';
import {existsSync} from 'node:fs';
import {readFile} from 'node:fs/promises';
import path from 'node:path';
import test from 'node:test';
import {fileURLToPath} from 'node:url';
import {readDocumentedMachine} from '../../../support/model/documented-machine.mjs';

const repository = fileURLToPath(new URL('../../../../../', import.meta.url));
const evidence = process.env.REDUCTION_RELAY_EVIDENCE_DIR
  ? path.resolve(process.env.REDUCTION_RELAY_EVIDENCE_DIR, 'relay.json')
  : path.join(repository, 'data/build/reports/relay/relay.json');
const labels = {
  PR01: '电脑出码（5 分钟有效，一次性）',
  PR02: '手机扫码，双方存下长期密钥',
  PR03: '过期或被作废',
  PR04: '连接码错误',
  PR05: '经转接交换一个密封包',
  PR06: '重放或篡改的包被丢弃',
  PR07: '隔了很久再用，照常可用',
  PR08: '电脑移除这台手机',
  PR09: '被移除的手机再请求，转接拒绝',
  PR10: '重新出码',
};

test('desktop pairing edges follow the documented relay state machine', async () => {
  assert(existsSync(evidence),
    `${evidence} is missing; run :data:test (RelayProtocolTest) first`);
  const report = JSON.parse(await readFile(evidence, 'utf8'));
  assert.equal(report.schema, 1);
  assert.equal(report.producer, 'RelayProtocolTest');

  const documented = await readDocumentedMachine(
    new URL('../../../../../docs/data/sync/paired-relay.md', import.meta.url),
    {section: '配对与撤销', labels});

  for (const row of report.cases) {
    documented.machine.verifyTrace(row.trace);
  }
  const ids = new Set(report.cases.map(row => row.id));
  for (const edge of ['PR02', 'PR05', 'PR06', 'PR08', 'PR09']) {
    assert(ids.has(edge), `missing desktop-observable edge ${edge}`);
  }

  const wrong = structuredClone(report.cases.find(row => row.id === 'PR08').trace);
  wrong.at(-1).state = 'Paired';
  assert.throws(() => documented.machine.verifyTrace(wrong), /PR08/);
});
