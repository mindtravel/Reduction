import assert from 'node:assert/strict';
import {readFile} from 'node:fs/promises';
import {pathToFileURL} from 'node:url';
import {readDocumentedMachine} from '../../support/model/documented-machine.mjs';

const labels = {
  PUB01: '制品就位',
  PUB02: '上传中断',
  PUB03: '公网摘要通过',
  PUB04: '公网内容拒绝',
  PUB05: '原子切换',
  PUB06: '基线已变化',
  PUB07: '回读通过',
  PUB08: '回读中断',
  PUB09: '封存校验拒绝',
  PUB10: '入口未就绪',
};

export async function verifyPublicationReports(reports) {
  assert(Array.isArray(reports) && reports.length, 'Expected actual publication observations');
  const {machine} = await readDocumentedMachine(
    new URL('../../../../docs/dev/release-downloads.md', import.meta.url),
    {section: '发布状态机', labels});
  const traces = reports.map(report => {
    assert.equal(typeof report.scenario, 'string');
    assert(Array.isArray(report.records) && report.records.length);
    machine.verifyTrace(report.records);
    return report.records;
  });
  machine.verifyCoverage(traces);
  const {machine: deployment} = await readDocumentedMachine(
    new URL('../../../../docs/dev/release-downloads.md', import.meta.url),
    {section: '下载入口部署状态机', labels: {
      ROUTE01: '校验拟稿',
      ROUTE02: '回滚已确认',
      ROUTE03: '配置已生效',
      ROUTE04: '配置未变',
      ROUTE05: '摘要冲突拒绝',
    }});
  const deployments = reports.filter(report => report.deploymentRecords).map(report => report.deploymentRecords);
  deployment.verifyCoverage(deployments);
  const badReload = structuredClone(deployments[0]);
  badReload.find(row => row.event === 'ROUTE02').state = 'Active';
  assert.throws(() => deployment.verifyTrace(badReload), /ROUTE02/);
  const success = traces.find(trace => trace.some(row => row.event === 'PUB05'));
  assert(success, 'Missing successful CAS observation');
  const forged = structuredClone(success);
  forged.find(row => row.event === 'PUB05').state = 'Complete';
  assert.throws(() => machine.verifyTrace(forged), /PUB05/);
  const missingHash = success.filter(row => row.event !== 'PUB03');
  assert.throws(() => machine.verifyTrace(missingHash), /PUB05/);
  return {passed: true, scenarios: reports.length, edges: Object.keys(labels), deploymentEdges: 5};
}

if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) {
  assert.equal(process.argv.length, 3, 'Usage: node publication.mjs <observed.json>');
  console.log(JSON.stringify(await verifyPublicationReports(
    JSON.parse(await readFile(process.argv[2], 'utf8')))));
}
