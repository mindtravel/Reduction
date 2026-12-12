import assert from 'node:assert/strict';
import {spawnSync} from 'node:child_process';
import fs from 'node:fs/promises';
import os from 'node:os';
import path from 'node:path';
import test from 'node:test';
import {fileURLToPath} from 'node:url';

// Infrastructure errors and unrelated assertions must never count as catching an injected defect.
const evidenceRoot = process.env.REDUCTION_UI_DETECTION_EVIDENCE || os.tmpdir();
await fs.mkdir(evidenceRoot, {recursive:true});
async function inject(script, fault) {
  const dir = await fs.mkdtemp(path.join(evidenceRoot, 'ui-' + fault.slice(2) + '-'));
  console.log('Detection evidence: ' + dir);
  const result = spawnSync(process.execPath, [fileURLToPath(new URL(script, import.meta.url)), dir, fault],
    {encoding:'utf8', windowsHide:true, timeout:150_000});
  assert.ifError(result.error);
  assert.equal(result.status, 1, result.stderr || result.stdout);
  const report = JSON.parse(await fs.readFile(path.join(dir, 'report.json'), 'utf8'));
  assert.equal(report.status, 'failed');
  assert.equal(report.negativeControl, fault);
  return {report, dir};
}

test('a rejected Mika toggle is detected at the enablement step', async () => {
  const {report, dir} = await inject('./application/plugin-tools/mika-settings-contract.mjs', '--reject-toggle');
  const current = report.scenarios.find(s => s.id === 'current');
  assert.match(report.error, /Host did not retain enablement/);
  assert.deepEqual(current.errors, []);
  assert.equal(current.steps.filter(step => step.status === 'failed').length, 1);
  assert.match(current.steps.find(step => step.status === 'failed').label, /^Enable Mika/);
  assert((await fs.stat(path.join(dir, 'current-failure.png'))).size > 0);
});

test('removing the send icon trips the pixel comparison in every reviewed layout', async () => {
  const {report, dir} = await inject('../plugin/standard/ui/design-regression.mjs', '--hide-send-icon');
  assert.deepEqual(report.scenarios.map(s => s.id).sort(),
    ['wide','narrow'].flatMap(view => ['handwritten_letter','white_minimal','black_minimal'].map(theme => view + '-' + theme)).sort());
  for (const scenario of report.scenarios) {
    assert.equal(scenario.failures.length, 1, scenario.id + ': ' + scenario.failures.join(', '));
    assert.match(scenario.failures[0], /^#sendBtn design changed:/);
    const send = scenario.images.find(img => img.control === '#sendBtn');
    assert(send.fraction > report.maxChangedFraction, scenario.id);
    assert((await fs.stat(path.join(dir, send.diff))).size > 0);
    assert.equal(scenario.images.find(img => img.control === '#settingsBtn').diff, undefined);
  }
});

test('an unnamed settings button triggers the accessible-name rule', async () => {
  const {report, dir} = await inject('../plugin/standard/ui/accessibility-contract.mjs', '--remove-settings-name');
  const chat = report.scenarios.find(s => s.id === 'chat');
  assert.deepEqual(chat.violations.map(rule => rule.id), ['button-name']);
  assert(chat.violations[0].nodes.some(node => node.target.includes('#settingsBtn')));
  assert.equal(report.scenarios.find(s => s.id === 'settings')?.status, 'passed');
  assert((await fs.stat(path.join(dir, 'chat-failure.png'))).size > 0);
});
