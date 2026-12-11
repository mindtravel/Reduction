import assert from 'node:assert/strict';
import test from 'node:test';
import {existsSync} from 'node:fs';
import {readFile} from 'node:fs/promises';
import path from 'node:path';
import {spawnSync} from 'node:child_process';
import {fileURLToPath} from 'node:url';
import {readDocumentedMachine} from '../../support/model/documented-machine.mjs';

const repository = fileURLToPath(new URL('../../../../', import.meta.url));
const labels = {
  UT01: '安装阶段放入文件，最后换清单',
  UT02: '手机经配对连接读到更大的版本号',
  UT03: '手机已是这一版，不下载',
  UT04: '经配对连接下载并续传',
  UT05: '电脑连不上，保留已下载部分',
  UT06: '摘要不符，丢弃并保持当前版本',
  UT07: '交给更新状态机 U06 或 U09',
};
const evidenceDirectory = process.env.REDUCTION_UPDATE_EVIDENCE_DIR ||
  path.join(repository, 'app/desktop-host/build/reports/update-routes');

async function receipt(name, producer) {
  const file = path.join(evidenceDirectory, name);
  assert(existsSync(file), `${name} is missing; run the desktop-host tests before the state suite`);
  const report = JSON.parse(await readFile(file, 'utf8'));
  assert.equal(report.schema, 1, name + ' schema');
  assert.equal(report.producer, producer, name + ' producer');
  return report;
}

function ensureInstallReceipt() {
  if (existsSync(path.join(evidenceDirectory, 'install.json'))) return;
  const python = process.env.PYTHON || 'python3';
  const result = spawnSync(python, ['-m', 'unittest',
    'test_update_placement.UpdatePlacementTest.test_ut01_files_arrive_before_the_manifest_switch'],
  {cwd: path.join(repository, 'dev/release'), encoding: 'utf8',
   env: {...process.env, PYTHONPATH: repository}});
  assert.equal(result.status, 0, result.stderr || result.stdout);
}

test('desktop placement and routing follow the documented paired-computer edges', async () => {
  ensureInstallReceipt();
  const install = await receipt('install.json', 'test_update_placement');
  const routes = await receipt('routes.json', 'DesktopUpdateRoutesTest');
  const ut01 = install.cases.find(row => row.id === 'UT01');
  assert(ut01, 'UT01 evidence is missing');
  assert.equal(ut01.filesPlacedBeforeManifest, true);
  assert.equal(ut01.oldManifestOnFailure, true);
  assert.equal(ut01.versionsRetained, 2);

  const documented = await readDocumentedMachine(
    new URL('../../../../docs/platform/android/update.md', import.meta.url),
    {section: '电脑更新状态机（UT01–UT07）', labels});

  const traces = [];
  for (const row of routes.cases) {
    const trace = [{event: 'UT01', state: 'Offered'}, ...row.trace];
    documented.machine.verifyTrace(trace);
    traces.push(trace);
  }
  const byId = new Map(routes.cases.map(row => [row.id, row]));
  assert.equal(byId.get('UT03').fileRequests, 0, 'UT03: a current phone asks for no file');
  assert.equal(byId.get('UT04').digestMatches, true, 'UT04: resumed bytes rebuild the manifest digest');
  assert.equal(byId.get('UT06').digestMatches, false, 'UT06: changed bytes no longer match the manifest');
  assert.equal(byId.get('UT06').installCalls, 0, 'UT06: a digest mismatch never installs');

  const covered = new Set(traces.flatMap(trace => trace.map(step => step.event)));
  const reachable = documented.machine.coverage().witnesses.map(edge => edge.id);
  assert.deepEqual(reachable.filter(id => !covered.has(id)).sort(), ['UT05', 'UT07'],
    'the phone-side offline and hand-off edges belong to the Android update task');

  const wrong = structuredClone(traces.find(trace => trace.some(step => step.event === 'UT06')));
  wrong.find(step => step.event === 'UT06').state = 'Known';
  assert.throws(() => documented.machine.verifyTrace(wrong), /UT06/);
  assert.throws(() => documented.machine.verifyCoverage(
    traces.filter(trace => !trace.some(step => step.event === 'UT04'))), /UT04/);
});
