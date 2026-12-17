import {repositoryRoot} from '../support/repository.cjs';
import assert from 'node:assert/strict';
import {spawn} from 'node:child_process';
import fs from 'node:fs/promises';
import os from 'node:os';
import path from 'node:path';
import {finished} from 'node:stream/promises';
import {fileURLToPath} from 'node:url';

const repo = repositoryRoot(import.meta.url);
const args = process.argv.slice(2);
let quick = false, output, list = false, manifestPath;
while (args.length) {
  const arg = args.shift();
  if (arg === '--quick') quick = true;
  else if (arg === '--list') list = true;
  else if (arg === '--manifest' && args.length && !args[0].startsWith('--')) manifestPath = path.resolve(args.shift());
  else if (arg === '--output' && args.length && !args[0].startsWith('--')) output = path.resolve(args.shift());
  else throw new Error('Usage: node ui-pipeline.mjs [--quick] [--list] [--manifest <file>] [--output <empty-directory>]');
}
const stages = JSON.parse(await fs.readFile(manifestPath || fileURLToPath(new URL('./ui-stages.json', import.meta.url)), 'utf8'));
const quickStages = stages.versions[String(stages.current)];
if (!Array.isArray(quickStages)) throw new Error('Quick UI stage list has no current version');
if (list) {
  for (const id of quickStages) console.log(id);
  process.exit(0);
}
if (output) {
  await fs.mkdir(output, {recursive:true});
  if ((await fs.readdir(output)).length) throw new Error('Choose an empty evidence directory: ' + output);
} else {
  output = await fs.mkdtemp(path.join(os.tmpdir(), 'reduction-ui-'));
}
const report = {
  schema:stages.current, mode:quick ? 'quick' : 'full', status:'running', startedAt:new Date().toISOString(),
  platform:process.platform, node:process.version, stages:[]
};
const reportPath = path.join(output, 'report.json');
await fs.writeFile(reportPath, JSON.stringify(report, null, 2), {flag:'wx'});
console.log('UI evidence: ' + output);

async function saveReport() {
  await fs.writeFile(reportPath + '.tmp', JSON.stringify(report, null, 2) + '\n');
  await fs.rename(reportPath + '.tmp', reportPath);
}

function run(executable, argv, env, log) {
  return new Promise((resolve, reject) => {
    const child = spawn(executable, argv, {cwd:repo, env, windowsHide:true, stdio:['ignore','pipe','pipe']});
    child.stdout.on('data', chunk => { log.write(chunk); process.stdout.write(chunk); });
    child.stderr.on('data', chunk => { log.write(chunk); process.stderr.write(chunk); });
    child.once('error', reject);
    child.once('close', (code, signal) => {
      if (code === 0) resolve();
      else reject(new Error(path.basename(executable) + ' exited with ' + (signal || code)));
    });
  });
}

const runNode = (argv, log, env = process.env) => run(process.execPath, argv, env, log);
async function stage(id, check) {
  const dir = path.join(output, id);
  await fs.mkdir(dir);
  const evidence = path.join(dir, 'evidence');
  await fs.mkdir(evidence);
  const record = {id, status:'running', log:id + '/run.log'};
  report.stages.push(record);
  await saveReport();
  const logFile = await fs.open(path.join(dir, 'run.log'), 'wx');
  const log = logFile.createWriteStream();
  const start = Date.now();
  console.log('\n[' + id + ']');
  try {
    await check(evidence, log);
    record.status = 'passed';
  } catch (error) {
    record.status = 'failed';
    record.error = error.message;
    log.write('\n' + error.message + '\n');
  } finally {
    log.end();
    await finished(log);
    record.durationMs = Date.now() - start;
    if (await fs.stat(path.join(evidence, 'report.json')).catch(() => null)) record.evidence = id + '/evidence/report.json';
    await saveReport();
  }
}

const nodeChecks = {
  'slide-editing': 'dev/checks/plugin/standard/ui/slide-editing.mjs',
  'slide-viewer': 'dev/checks/plugin/standard/ui/slide-viewer.mjs',
  'slide-card': 'dev/checks/plugin/standard/ui/slide-card.mjs',
  'arxiv-reading': 'dev/checks/plugin/standard/ui/arxiv-reading.mjs',
  'arxiv-reuse': 'dev/checks/plugin/standard/ui/arxiv-reuse.mjs',
  'task-progress': 'dev/checks/plugin/standard/ui/task-progress.mjs',
  'audio-status': 'dev/checks/plugin/standard/ui/audio-status.mjs',
  'plugin-catalog': 'dev/checks/plugin/standard/ui/plugin-catalog.mjs',
  'phone-refresh-performance': 'dev/checks/plugin/standard/ui/phone-refresh-performance.mjs',
  'summary-render-performance': 'dev/checks/plugin/standard/ui/summary-render-performance.mjs',
};

const contractScripts = {
  'themed-controls': '../plugin/standard/ui/control-contract.mjs',
  'dividers': '../plugin/standard/ui/divider-contract.mjs',
  'phone-connection': '../plugin/standard/ui/phone-connection-contract.mjs',
  'chat-composer': '../plugin/standard/ui/chat-composer-contract.mjs',
  'stream-incremental': '../plugin/standard/ui/stream-incremental-contract.mjs',
  'card-directory': '../plugin/standard/ui/card-directory-folding.mjs',
  'card-directory-workspaces': '../plugin/standard/ui/card-directory-workspaces.mjs',
  'waiting-questions': '../plugin/standard/ui/waiting-questions.mjs',
  'waiting-confirmation': '../plugin/standard/ui/waiting-confirmation.mjs',
  'mouse-card-context': '../plugin/standard/ui/mouse-card-context.mjs',
  'card-folder-delete': '../plugin/standard/ui/card-folder-delete.mjs',
  'shared-model-settings': '../plugin/standard/settings/shared-model-settings-ui.mjs',
  'voice-service-choice': '../plugin/standard/voice/voice-service-choice-ui.mjs',
  'mika-settings': './application/plugin-tools/mika-settings-contract.mjs',
  'design': '../plugin/standard/ui/design-regression.mjs',
  'accessibility': '../plugin/standard/ui/accessibility-contract.mjs',
  'computer-readiness': '../plugin/standard/ui/computer-readiness-contract.mjs',
  'card-pdf-reading': '../plugin/standard/ui/card-pdf-reading.mjs',
  'desktop-exit': '../plugin/standard/ui/desktop-exit-contract.mjs',
  'data-directory-settings': '../plugin/standard/ui/data-directory-settings-contract.mjs'
};

async function runContract(id, dir, log) {
  await runNode([fileURLToPath(new URL(contractScripts[id], import.meta.url)), dir], log);
  const result = JSON.parse(await fs.readFile(path.join(dir, 'report.json'), 'utf8'));
  if (id === 'chat-composer') {
    // Keep the established stage identity; every added contract must pass before
    // the existing release report consumer may accept this stage.
    result.additionalChecks = [];
    for (const [name, checker] of [
      ['send-immediate', 'chat-send-immediate.mjs'],
      ['resilience', 'chat-resilience-contract.mjs'],
      ['input-performance', 'chat-input-performance-contract.mjs'],
      ['realtime-partial', 'realtime-partial-ui.mjs'],
    ]) {
      // Wall-clock budgets do not belong in the quick release gate; the full UI
      // pipeline and the dedicated performance contracts still measure them.
      if (quick && name === 'input-performance') continue;
      const evidence = path.join(dir, name);
      await fs.mkdir(evidence, {recursive:true});
      const item = {id:name, status:'running', report:name + '/report.json'};
      result.additionalChecks.push(item);
      try {
        await runNode(['dev/checks/plugin/standard/ui/' + checker, evidence], log);
        const proof = JSON.parse(await fs.readFile(path.join(evidence, 'report.json'), 'utf8'));
        assert.equal(proof.status, 'passed');
        assert.equal(proof.negativeControl, null);
        assert(proof.scenarios.length > 0, 'Missing chat regression observations');
        item.status = 'passed';
      } catch (error) { item.status = 'failed'; item.error = error.message; }
    }
    if (result.additionalChecks.some(check => check.status !== 'passed')) result.status = 'failed';
    await fs.writeFile(path.join(dir, 'report.json'), JSON.stringify(result, null, 2) + '\n');
  }
  if (id === 'themed-controls') {
    for (const skin of ['handwritten_letter', 'white_minimal', 'black_minimal']) assert(result.skins.some(s => s.id === skin), skin);
  } else if (id === 'phone-connection') {
    assert(result.layouts.length >= 6 && result.behaviors.length >= 2, 'Missing phone layouts or behavior checks');
  } else {
    assert.equal(result.status, 'passed');
    assert.equal(result.negativeControl, null);
    assert(result.scenarios.length > 0, 'Missing browser scenarios');
  }
}

const runners = {
  preview: async (evidence, log) => {
    await runNode(['dev/checks/plugin/standard/ui/run.js'], log,
      {...process.env, REDUCTION_UI_EVIDENCE:evidence});
    await runNode(['dev/checks/plugin/standard/ui/card-first-click.mjs'], log);
    await runNode(['dev/checks/plugin/standard/ui/refactor-check.mjs'], log);
    await runNode(['dev/checks/plugin/standard/ui/harness-settings.mjs'], log);
  },
  'web-contracts': (_, log) => runNode(['--test', 'dev/checks/dev/build/skin-catalog.test.mjs',
    'dev/checks/plugin/standard/ui/appearance-cache.test.mjs', 'dev/checks/plugin/standard/ui/contracts/bridge.test.mjs',
    'dev/checks/plugin/standard/ui/contracts/host-payload.test.mjs', 'dev/checks/plugin/standard/settings/model-resolution-fixture.test.mjs', 'dev/checks/plugin/standard/ui/markdown-rendering.test.mjs',
    'dev/checks/plugin/standard/ui/startup-load.test.mjs',
    'dev/checks/plugin/standard/ui/pairing-qr-payload.test.mjs',
    'dev/checks/support/browser/card-write-fixture.test.mjs',
    'plugin/standard/cards/format/test/js/standalone-renderer.test.mjs',
    'plugin/standard/cards/format/test/js/card-format.test.mjs'], log),
  'card-render-performance': async (evidence, log) => {
    await runNode(['dev/checks/plugin/standard/ui/card-render-performance-contract.mjs', evidence], log);
    const result = JSON.parse(await fs.readFile(path.join(evidence, 'report.json'), 'utf8'));
    assert.equal(result.status, 'passed');
    assert.equal(result.scenarios.length, 4, 'Missing card redraw observations');
    const oneTruth = path.join(evidence, 'one-truth');
    await fs.mkdir(oneTruth, {recursive: true});
    await runNode(['dev/checks/plugin/standard/ui/card-one-truth.mjs', oneTruth], log);
    const truth = JSON.parse(await fs.readFile(path.join(oneTruth, 'report.json'), 'utf8'));
    assert.equal(truth.status, 'passed');
    assert.deepEqual(truth.edges, ['CS01', 'CS02', 'CS03', 'CS04', 'CS05', 'CS06', 'CS07', 'CS08', 'CS09', 'CS10',
      'CS11', 'CS12', 'CS13', 'CS14', 'CS15', 'CS16', 'CS17', 'CS18', 'CS19', 'CS20', 'CS21', 'CS22', 'CS23']);
    const typing = path.join(evidence, 'typing-autosave');
    await fs.mkdir(typing, {recursive: true});
    await runNode(['dev/checks/plugin/standard/ui/card-typing-autosave.mjs', typing], log);
    const typingReport = JSON.parse(await fs.readFile(path.join(typing, 'report.json'), 'utf8'));
    assert.equal(typingReport.status, 'passed');
    assert(typingReport.scenarios.length >= 6, 'Missing card typing evidence');
  },
  'card-block-merge': async (evidence, log) => {
    await runNode(['--test', 'dev/checks/plugin/standard/ui/card-block-merge.test.mjs'], log);
    const browser = path.join(evidence, 'browser');
    await fs.mkdir(browser, {recursive: true});
    await runNode(['dev/checks/plugin/standard/ui/card-block-merge.mjs', browser], log);
    const result = JSON.parse(await fs.readFile(path.join(browser, 'report.json'), 'utf8'));
    assert.equal(result.status, 'passed');
    assert(result.edges.includes('BM04'), 'Missing block merge edges');
    assert.equal(result.negativeControl.detected, true);
  },
  'optional-model-setup': (_, log) =>
    runNode(['dev/checks/plugin/standard/ui/optional-model-setup-contract.mjs'], log),
  'chat-diagnostics': async (evidence, log) => {
    await runNode(['dev/checks/plugin/standard/ui/chat-diagnostics-contract.mjs', evidence], log);
    const result = JSON.parse(await fs.readFile(path.join(evidence, 'chat-diagnostics.json'), 'utf8'));
    assert.equal(result.passed, true);
    assert(result.checks.length > 0, 'Missing chat diagnostics observations');
  },
  'pet-reply': async (evidence, log) => {
    await runNode(['dev/checks/platform/windows/pet-reply-theme.mjs', evidence], log);
    const proof = path.join(evidence, 'verification.json');
    const result = JSON.parse(await fs.readFile(proof, 'utf8'));
    assert.equal(result.status, 'passed');
    assert(result.skinCount > 0 && result.events.length > 0, 'Missing pet skin or rendering observations');
    await fs.copyFile(proof, path.join(evidence, 'report.json'));
  },
  'resize-panes-performance': async (evidence, log) => {
    await runNode(['dev/checks/plugin/standard/ui/resize-panes-performance.mjs', '--output', evidence], log);
    const result = JSON.parse(await fs.readFile(path.join(evidence, 'report.json'), 'utf8'));
    assert.equal(result.gateStatus, 'passed');
    assert.equal(result.cases.length, 3);
  }
};
for (const id of quickStages) {
  const runner = runners[id] || (contractScripts[id] && ((evidence, log) => runContract(id, evidence, log))) ||
    (nodeChecks[id] && ((_, log) => runNode([nodeChecks[id]], log)));
  if (!runner) throw new Error('No runner for quick UI stage: ' + id);
  await stage(id, runner);
}
if (!quick) await stage('host-journey', async (evidence, log) => {
  const library = path.resolve(process.env.REDUCTION_TEST_LIBRARY || path.join(repo, 'platform/windows/build/install/reduction/lib'));
  await runNode(['dev/checks/integration/frontend-journey.mjs'], log, {
    ...process.env, REDUCTION_TEST_LIBRARY:library, REDUCTION_UI_EVIDENCE:evidence
  });
  const python = process.env.REDUCTION_TEST_PYTHON || (process.platform === 'win32' ? 'python' : 'python3');
  await run(python, ['-B', 'dev/release/verify_frontend_report.py', '--require-chat', '--evidence', evidence,
    '--jar', path.join(library, 'desktop.jar')], process.env, log);
});
const failures = report.stages.filter(stage => stage.status === 'failed');
report.status = failures.length ? 'failed' : 'passed';
report.finishedAt = new Date().toISOString();
await saveReport();
const summary = [
  '## UI regression (' + report.mode + ')', '',
  '| Check | Result | Seconds |', '| --- | --- | ---: |',
  ...report.stages.map(row => '| ' + row.id + ' | ' + row.status + ' | ' + (row.durationMs / 1000).toFixed(1) + ' |'),
  '', 'The evidence artifact contains a log for each check and screenshots from the browser suites.', ''
].join('\n');
await fs.writeFile(path.join(output, 'summary.md'), summary);
console.log('\n' + (report.stages.length - failures.length) + '/' + report.stages.length +
  ' checks passed. ' + reportPath);
if (failures.length) {
  console.error('Failed: ' + failures.map(row => row.id + ' (' + row.log + ')').join(', '));
  process.exitCode = 1;
}
