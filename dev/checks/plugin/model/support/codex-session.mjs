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
    CP12: '下一条用户消息只发送新增输入并完成回答',
    CP13: '历史被改写或进程已退出',
    CP14: '重建进程和线程并重灌历史',
    CP15: '重建时取消或检查不通过',
    CP08: '角色结束、切换模型、切库、撤权、登出或应用退出',
    CP09: '取消、断线或登录失效',
    CP10: '确认进程退出',
    CP11: '无法确认退出',
  }});
console.log(machine.verifyCoverage(JSON.parse(await readFile(process.argv[2], 'utf8'))));
const benchmark = JSON.parse(await readFile(process.argv[3], 'utf8')).persistent;
if (benchmark.processStarts !== 1) throw new Error(`expected one process, got ${benchmark.processStarts}`);
if (benchmark.threads !== 1) throw new Error(`expected one thread, got ${benchmark.threads}`);
if (benchmark.messages < 5) throw new Error(`expected at least five user messages, got ${benchmark.messages}`);
if (benchmark.turnStarts !== benchmark.messages) throw new Error(`expected one Codex turn per user message, got ${benchmark.turnStarts}`);
if (benchmark.maxToolCallsPerTurn < 2) throw new Error(`expected two tool calls per message turn, got ${benchmark.maxToolCallsPerTurn}`);
if (benchmark.toolCalls < 10) throw new Error(`expected ten tool calls, got ${benchmark.toolCalls}`);
if (benchmark.injectItems > 1) throw new Error(`expected at most one history injection, got ${benchmark.injectItems}`);
if (benchmark.messageBytesMax - benchmark.messageBytesMin > 32)
  throw new Error(`new message bytes grew with history: ${benchmark.messageBytesMin}..${benchmark.messageBytesMax}`);
console.log('Codex persistent session benchmark verified');
