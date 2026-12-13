import assert from 'node:assert/strict';
import {execFileSync} from 'node:child_process';
import {mkdtemp, readFile, rm} from 'node:fs/promises';
import {tmpdir} from 'node:os';
import {dirname, join} from 'node:path';
import {fileURLToPath} from 'node:url';
import {readDocumentedMachine} from '../../support/model/documented-machine.mjs';

const document = new URL('../../../../docs/plugin/harness/windows-workspace-sandbox.md', import.meta.url);
const {machine} = await readDocumentedMachine(document, {
  section: '工单草稿目录',
  labels: {
    WD01: '登记独立草稿', WD02: '父目录未获授权', WD03: '写自己的草稿',
    WD04: '拒绝写相邻工单', WD05: '撤销父目录',
  },
});
async function testInstalledBeta() {
  assert.equal(process.platform, 'win32', 'Run the installed Beta contract from Windows');
  const home = join(process.env.LOCALAPPDATA, 'Reduction-beta');
  const config = JSON.parse((await readFile(join(home, 'installation.json'), 'utf8')).replace(/^\uFEFF/, ''));
  const bundle = dirname(config.Library);
  assert.equal(dirname(bundle).toLowerCase(), join(home, 'bundles').toLowerCase());
  const scratch = await mkdtemp(join(tmpdir(), 'reduction-sandbox-'));
  try {
    const trace = join(scratch, 'draft.json');
    console.log('Testing Windows sandbox', bundle);
    execFileSync(join(bundle, 'card-runtime', 'python', 'python.exe'), [
      '-I', '-B', fileURLToPath(new URL('native-workspace-command.py', import.meta.url)),
      '--shell', join(bundle, 'shell'), '--trace', trace, '-v',
    ], {stdio: 'inherit', windowsHide: true});
    return JSON.parse(await readFile(trace, 'utf8'));
  } finally {
    await rm(scratch, {recursive: true, force: true});
  }
}

const traces = process.argv[2] === '--installed-beta'
  ? await testInstalledBeta()
  : JSON.parse(await readFile(process.argv[2], 'utf8'));
machine.verifyCoverage(traces);
assert.throws(() => machine.verifyCoverage(traces.slice(1)), /\[WD02\]/);
console.log('PASS Windows ticket drafts WD01–WD05');
