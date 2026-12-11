import {repositoryRoot} from '../support/repository.cjs';
import {spawnSync} from 'node:child_process';
import {fileURLToPath} from 'node:url';

// Each suite drives its normal production entry point and reads its own documented machine.
const root = repositoryRoot(import.meta.url);
const suites = [
  ['对话输入框', ['dev/checks/plugin/standard/ui/chat-composer-contract.mjs']],
  ['Assistant 工具轮次', ['--test', 'dev/checks/integration/application/agent-contract-regression.test.mjs']],
  ['工单生命周期', ['dev/checks/platform/windows/workspace-dag.cjs', '--resume-queue-phase']],
  ['工单原件', ['dev/checks/platform/windows/workspace-delivery-contract.cjs', '--task-originals']],
];
const failed = [];
for (const [name, args] of suites) {
  console.log('\n' + name);
  const result = spawnSync(process.execPath, args, {cwd:root, stdio:'inherit', windowsHide:true});
  if (result.status !== 0) {
    failed.push(name);
    console.error(name, result.error?.message ?? result.signal ?? ('exit ' + result.status));
  }
}
if (failed.length) {
  console.error(failed.length + '/' + suites.length + ' 组文档状态机未通过：' + failed.join('、'));
  process.exitCode = 1;
} else {
  console.log('\n' + suites.length + ' 组文档状态机全部通过');
}
