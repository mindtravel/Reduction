import {readFile} from 'node:fs/promises';
import {readDocumentedMachine} from '../../../support/model/documented-machine.mjs';

const {machine} = await readDocumentedMachine(
  new URL('../../../../../docs/plugin/harness/codex-subscription.md', import.meta.url),
  {section: '常驻会话与工具', labels: {
    CP01: '启动进程并核对账号与配置',
    CP02: '建立常驻线程并写入已有上下文',
    CP03: '取消或检查不通过',
    CP05: '只发送新增输入并交还工具请求',
    CP06: '收到工具回执并继续同一回合',
    CP07: '模型完成最终回答',
    CP08: '角色结束或切换模型',
    CP09: '取消、断线或登录失效',
    CP10: '确认进程退出',
    CP11: '无法确认退出',
  }});
console.log(machine.verifyCoverage(JSON.parse(await readFile(process.argv[2], 'utf8'))));
const benchmark = JSON.parse(await readFile(process.argv[3], 'utf8')).persistent;
if (benchmark.processStarts !== 1) throw new Error(`expected one process, got ${benchmark.processStarts}`);
if (benchmark.threads !== 1) throw new Error(`expected one thread, got ${benchmark.threads}`);
if (benchmark.turnStarts !== 1) throw new Error(`expected one Codex turn, got ${benchmark.turnStarts}`);
if (benchmark.maxToolCallsPerTurn < 10) throw new Error(`expected multiple tool calls in one turn, got ${benchmark.maxToolCallsPerTurn}`);
if (benchmark.laterRoundBytesMax - benchmark.laterRoundBytesMin > 32)
  throw new Error(`later rounds grew with history: ${benchmark.laterRoundBytesMin}..${benchmark.laterRoundBytesMax}`);
if (Object.keys(benchmark.rounds).some(round => round !== '1' && benchmark.rounds[round].handshakeBytes !== 0))
  throw new Error('later rounds repeated handshake or account checks');
console.log('Codex persistent session benchmark verified');
