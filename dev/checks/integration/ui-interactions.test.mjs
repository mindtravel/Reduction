// From the repository root: node --test dev/checks/integration/ui-interactions.test.mjs
import {execFile} from 'node:child_process';
import {test} from 'node:test';
import {fileURLToPath} from 'node:url';
import {promisify} from 'node:util';
import '../support/model/ui-contract-traces.test.mjs';
import '../platform/windows/gaze-result-contract.mjs';
import '../platform/windows/gaze-overlay-control.mjs';
import '../platform/windows/gaze-selection.mjs';
import '../platform/windows/desktop-capture.test.mjs';
import '../plugin/standard/ui/phone-invitation-reopen.mjs';

test('late host replies from a timed-out fullscreen session preserve the next test window', async () => {
  const check = fileURLToPath(new URL('../platform/windows/camera-debug.mjs', import.meta.url));
  await promisify(execFile)(process.execPath, [check, '--fullscreen-retry']);
});
