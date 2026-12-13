import { execFileSync } from 'node:child_process';
import { mkdtempSync, readFileSync, rmSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { fileURLToPath } from 'node:url';

const cwd = fileURLToPath(new URL('.', import.meta.url));
const output = mkdtempSync(join(tmpdir(), 'reduction-activity-'));
try {
  execFileSync(process.execPath, ['node_modules/typescript/bin/tsc', '-p', '.', '--outDir', output], { cwd, stdio: 'inherit' });
  execFileSync(process.execPath, ['node_modules/typescript/bin/tsc', '--strict', '--noEmit', '--target', 'ES2020', '../../checks/plugin/standard/tasks/activity/activity-contract.type-test.ts'], { cwd, stdio: 'inherit' });
  execFileSync(process.execPath, ['node_modules/typescript/bin/tsc', '--strict', '--target', 'ES2020', '--module', 'ES2020',
    '--newLine', 'lf', '--outDir', output, '../../../plugin/standard/ui/contracts/host-payload.ts', '../../../plugin/standard/ui/contracts/native-events.ts',
    '../../../plugin/standard/ui/contracts/bridge-contract.ts'], { cwd, stdio: 'inherit' });
  execFileSync(process.execPath, ['node_modules/typescript/bin/tsc', '--strict', '--noEmit', '--target', 'ES2020',
    '../../checks/plugin/standard/ui/contracts/bridge.type-test.ts'], { cwd, stdio: 'inherit' });
  const bridge = new URL('../../../plugin/standard/ui/resources/js/core/bridge-contract.js', import.meta.url);
  if (!readFileSync(join(output, 'bridge-contract.js')).equals(readFileSync(bridge))) throw new Error('Bridge contract is out of date');
  if (!process.env.REDUCTION_WEB_ASSETS) throw new Error('Set REDUCTION_WEB_ASSETS to the generated web assets directory');
  execFileSync(process.execPath, ['../../checks/plugin/standard/ui/contracts/check-bridge.mjs', process.env.REDUCTION_WEB_ASSETS], { cwd, stdio: 'inherit' });
  const nativeEvents = new URL('../../../plugin/standard/ui/resources/js/core/native-events.js', import.meta.url);
  if (!readFileSync(join(output, 'native-events.js')).equals(readFileSync(nativeEvents))) throw new Error('Native event contract is out of date');
  const hostPayload = new URL('../../../plugin/standard/ui/resources/js/core/host-payload.js', import.meta.url);
  if (!readFileSync(join(output, 'host-payload.js')).equals(readFileSync(hostPayload))) throw new Error('Host payload contract is out of date');
  const shipped = new URL('../../../plugin/standard/tasks/ui/activity/activity-entries.js', import.meta.url);
  if (!readFileSync(join(output, 'activity-entries.js')).equals(readFileSync(shipped))) {
    throw new Error('Task view asset differs from TypeScript output. Run npm run build in dev/build/activity-view.');
  }
  // Node 22.14 requires an explicit flag to execute the source TypeScript fixture.
  const sourceFlags = !process.features.typescript && process.allowedNodeEnvironmentFlags.has('--experimental-strip-types')
    ? ['--experimental-strip-types'] : [];
  execFileSync(process.execPath, [...sourceFlags, '--test', '../../checks/plugin/standard/tasks/activity/activity-entries.test.mjs',
    '../../checks/plugin/standard/ui/contracts/host-payload.test.mjs', '../../checks/plugin/standard/ui/contracts/bridge.test.mjs',
    '../../checks/dev/build/skin-catalog.test.mjs', '../../checks/plugin/standard/ui/appearance-cache.test.mjs', '../../checks/dev/build/document-catalog.test.mjs',
    '../../checks/support/desktop/settings-fixture.test.cjs', '../../checks/platform/windows/desktop-capture.test.mjs', '../../checks/plugin/standard/ui/capture-attachments.test.mjs', '../../checks/platform/windows/gaze-package.test.mjs',
    '../../checks/plugin/standard/cards/card-write-retry.test.mjs', '../../checks/plugin/standard/ui/composer-diagnostics.test.mjs',
    '../../checks/plugin/standard/ui/chat-attachments.test.mjs',
    '../../checks/platform/windows/desktop-audio-observation.test.mjs', '../../checks/platform/windows/desktop-chat-stream.test.mjs',
    '../../checks/plugin/standard/ui/chat-stream-recovery.test.mjs'], { cwd, stdio: 'inherit' });
} finally {
  rmSync(output, { recursive: true, force: true });
}
