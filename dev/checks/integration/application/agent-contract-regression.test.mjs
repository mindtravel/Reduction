import {repositoryRoot} from '../../support/repository.cjs';
import assert from 'node:assert/strict';
import { spawnSync } from 'node:child_process';
import { randomUUID } from 'node:crypto';
import { fileURLToPath } from 'node:url';
import { before, test } from 'node:test';

// Exercises the installed hosts' ledger, monitor, activity and journal entry points with temporary data.
// Assistant and Chief dispatch, delivery and recovery run through dev/checks/platform/windows/chief-dag.cjs.
const project = repositoryRoot(import.meta.url);
const pkg = 'com.mindtravel.reduction.feature.chat.model.tools';
const contracts = {
  'the Assistant card round follows the documented success and denial paths through the visible reply': [
    'com.mindtravel.reduction.feature.chat.ui.ConversationHistoryTest.namedCardBodyReachesOnlyTheNextAssistantRequestWithItsCallId',
  ],
  'the ledger preserves unresolved originals and delivery evidence under retention pressure': [
    'AcceptanceQueueTest.failedOriginalSurvivesHistoryPressure',
  ],
  'activity groups attempts and reads full reports only when requested': [
    'AgentActivityTest.taskPanelGroupsRetriesWithoutMergingIndependentTasksOfTheSameName',
    'AgentActivityTest.ledgerListsOldRunsAndReadsOnlyRequestedReceiptInFull',
  ],
  'the monitor records terminal receipts and attachments once': [
    'AgentRunMonitorTest.monitorsExistingRunAndPersistsOneTerminalDelivery',
  ],
  'execution event decoding and chat replay preserve evidence': [
    'AgentEventJournalTest.incompleteFrameIsDeferredAndUnnumberedOrInconsistentEventsAreRejected',
    'com.mindtravel.reduction.core.journal.TurnReplayTest.recordsDispatchedInputAndIndexesTaskWithoutCredentials',
  ],
};

const results = new Map();
let output = '';
before(() => {
  // Listen to this execution only. A cached XML report cannot satisfy the entry point.
  const marker = 'contract-' + randomUUID() + ' ';
  const script = [
    'set -e',
    '. dev/build/env.sh',
    'tmp=$(mktemp -d)',
    'hook="$tmp/observer.gradle"',
    'trap \'rm -f "$hook"; rmdir "$tmp"\' EXIT',
    'cat > "$hook" <<\'GROOVY\'',
    'gradle.projectsEvaluated {',
    "  def application = gradle.rootProject.findProject(':dev:checks:integration:application')",
    "  if (application != null) application.tasks.named('test').configure {",
    '    afterTest { descriptor, result ->',
    "      logger.quiet('" + marker + "' + groovy.json.JsonOutput.toJson([",
    '        name: descriptor.className + "." + descriptor.name,',
    '        status: result.resultType.name(),',
    '        detail: result.exceptions.collect { it.toString() }.join("\\n")',
    '      ]))',
    '    }',
    '  }',
    '}',
    'GROOVY',
    '"$GRADLE" --console=plain --init-script "$hook" :platform:windows:runLedgerStorageContract :dev:checks:integration:application:test --rerun "$@"',
    '',
  ].join('\n');
  const filters = Object.values(contracts).flat().flatMap(name => ['--tests', qualified(name)]);
  const windows = process.platform === 'win32';
  const args = windows ? ['--cd', project, '--exec', 'bash', '-s', '--'] : ['-s', '--'];
  const run = spawnSync(windows ? 'wsl.exe' : 'bash', [...args, ...filters], {
    cwd: project, input: script, encoding: 'utf8', windowsHide: true,
    timeout: 15 * 60 * 1000, maxBuffer: 8 * 1024 * 1024,
  });
  if (run.error) throw run.error;
  output = (run.stdout + '\n' + run.stderr).replaceAll('\0', '');
  for (const line of output.split(/\r?\n/)) {
    if (!line.startsWith(marker)) continue;
    const entry = JSON.parse(line.slice(marker.length));
    assert.ok(!results.has(entry.name), 'Duplicate JUnit result: ' + entry.name);
    results.set(entry.name, entry);
  }
  // If Gradle failed outside the selected tests, report the build error as well.
  if (run.status !== 0 && ![...results.values()].some(r => r.status === 'FAILURE')) {
    throw new Error('Gradle failed (' + (run.signal || run.status) + ')\n' + output.slice(-6000));
  }
});

function qualified(name) {
  return name.startsWith('com.') ? name : pkg + '.' + name;
}

for (const [contract, cases] of Object.entries(contracts)) {
  test(contract, t => {
    for (const name of cases) {
      const result = results.get(qualified(name));
      assert.ok(result, 'No fresh JUnit result for ' + name + '\n' + output.slice(-2000));
      assert.equal(result.status, 'SUCCESS', name + '\n' + result.detail);
      t.diagnostic(name + ' passed');
    }
  });
}
