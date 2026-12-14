import assert from 'node:assert/strict';
import {readFile} from 'node:fs/promises';
import {fileURLToPath} from 'node:url';
import {readDocumentedMachine} from '../../support/model/documented-machine.mjs';

const receiptPath = process.argv[2] || fileURLToPath(new URL('../../../../platform/android/build/reports/paired-relay/testReleaseUnitTest/paired-relay.json', import.meta.url));
const documentUrl = new URL('../../../../docs/data/sync/paired-relay.md', import.meta.url);
const receipt = JSON.parse(await readFile(receiptPath, 'utf8'));
assert.equal(receipt.schema, 1);
assert.equal(receipt.producer, 'PairedRelayEndToEndTest');

const machines = {
  PR: await readDocumentedMachine(documentUrl, {
    section: '配对与撤销',
    labels: {
      PR01: '电脑出码（5 分钟有效，一次性）',
      PR02: '手机扫码，双方存下长期密钥',
      PR03: '过期或被作废',
      PR04: '连接码错误',
      PR05: '经转接交换一个密封包',
      PR06: '重放或篡改的包被丢弃',
      PR07: '隔了很久再用，照常可用',
      PR08: '电脑移除这台手机',
      PR09: '被移除的手机再请求，转接拒绝',
      PR10: '重新出码'
    }
  }),
  UR: await readDocumentedMachine(documentUrl, {
    section: '更新经转接',
    labels: {
      UR01: '手机取到清单并验签通过',
      UR02: '签名不对，丢弃',
      UR03: '分段取文件，可续传',
      UR04: '中断，保留已下载部分',
      UR05: '校验和与已签清单不符，丢弃',
      UR06: '交给更新状态机'
    }
  }),
  TN: await readDocumentedMachine(documentUrl, {
    section: '隧道保持与重连',
    labels: {
      TN01: '桌面启动并读取转接配置',
      TN02: '握手成功且桌面身份通过',
      TN03: '握手失败、被拒绝或超时',
      TN04: '连接断开或服务器重启',
      TN05: '到达退避时间',
      TN06: '用户退出桌面程序',
      TN07: '连接中用户退出桌面程序',
      TN08: '等待重连时用户退出桌面程序'
    }
  }),
  DT: await readDocumentedMachine(documentUrl, {
    section: '手机直连和转接切换',
    labels: {
      DT01: '配置了直连路由且 SSH 已核对并通过',
      DT02: '扫码只提供连接码或没有直连路由',
      DT03: '直连请求中断',
      DT04: '已持有配对密钥时转接接管同一个密封请求',
      DT05: '转接不可用或凭证被撤销',
      DT06: '直连恢复可用',
      DT08: '同一个密封请求经直连完成',
      DT09: '同一个密封请求经转接完成'
    }
  })
};

for (const [key, machine] of Object.entries(machines)) {
  const traceRows = receipt.machines?.[key];
  assert.ok(Array.isArray(traceRows) && traceRows.length > 0, 'missing traces for ' + key);
  const traces = traceRows.map(rows => {
    assert.ok(Array.isArray(rows) && rows.length > 0, 'empty trace in ' + key);
    return rows;
  });
  machine.machine.verifyCoverage(traces);
}
// Negative control: a wrong observed state must be rejected with the documented edge location.
const wrong = [{event: 'PR01', state: 'Paired'}];
assert.throws(() => machines.PR.machine.verifyTrace(wrong), /PR01/);
console.log('PASS paired relay PR01-PR10, UR01-UR06, TN01-TN08 and DT01-DT09 from the isolated fixture receipt');
