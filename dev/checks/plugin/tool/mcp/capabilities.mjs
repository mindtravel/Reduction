import assert from 'node:assert/strict';
import {readFile} from 'node:fs/promises';
import {readDocumentedMachine} from '../../../support/model/documented-machine.mjs';

const root = new URL('../../../../../', import.meta.url);
const document = new URL('docs/plugin/tool/mcp.md', root);
const confirm = await readDocumentedMachine(document, {
  section: '工具副作用与确认',
  labels: {
    C01: '声明为只读直接执行',
    C02: '只读结果返回',
    C03: '会修改或没有声明',
    C04: '用户同意且工具、目标、授权未变',
    C05: '修改结果返回',
    C06: '用户拒绝',
    C07: '过期或工具、目标、授权变化'
  }
});
const connect = await readDocumentedMachine(document, {
  section: '任务期间的连接',
  labels: {
    L01: '任务首次调用服务，启动连接进程',
    L02: '同一任务再次调用复用连接',
    L03: '任务结束或取消，进程树退出',
    L04: '撤权或密钥变化，进程树退出',
    L05: '无进展超时，收回并核实退出'
  }
});
const receipt = await readDocumentedMachine(document, {
  section: '回执丢失后的处理',
  labels: {
    R01: '持久回执仍在',
    R02: '直接恢复原结果',
    R03: '建立调用后未见持久回执',
    R04: '声明幂等，重发同一调用',
    R05: '重试返回结果',
    R06: '声明不幂等，不重发并给出读回提示',
    R07: '按读回状态继续'
  }
});
const schema = await readDocumentedMachine(document, {
  section: '工具参数说明',
  labels: {
    S01: '服务返回的 inputSchema 原样给模型',
    S02: '布尔、数字、数组、对象和枚举原样传给服务',
    S03: '缺少必填项、类型或枚举不符，不调用服务',
    S04: '服务返回结果',
    S05: '服务调用失败'
  }
});
const consent = await readDocumentedMachine(document, {
  section: '按任务记住同意过的对象',
  labels: {
    G01: '任务开始，没有同意过的范围',
    G02: '已同意同一范围，直接执行',
    G03: '首次调用或换了范围，等待同意',
    G04: '不可逆调用，每次都问',
    G05: '用户同意当前范围并记住',
    G06: '用户拒绝、超时或已失效',
    G07: '用户每次单独同意并执行',
    G08: '用户拒绝或超时',
    G09: '同范围会修改调用完成',
    G10: '已选不用问我，换范围也直接执行',
    G11: '任务结束或取消，清掉同意'
  }
});
const commit = await readDocumentedMachine(document, {
  section: '可能提交的工具',
  labels: {
    T01: '声明不提交，按会修改处理',
    T02: '声明会提交，按不可逆每次确认',
    T03: '缺少提交声明或不是布尔值，不调用服务',
    T04: '同意后执行并去掉提交声明',
    T05: '用户同意具体内容后执行',
    T06: '用户拒绝、超时或已失效'
  }
});
const cleanup = await readDocumentedMachine(document, {
  section: '叫停后的收尾工具',
  labels: {
    E01: '用户叫停任务',
    E02: '按清单调用声明的收尾工具',
    E03: '清单没有声明收尾工具',
    E04: '收尾后连接进程树退出并有回执',
    E05: '连接进程树退出并有回执'
  }
});
const confirmation = await readDocumentedMachine(document, {
  section: '确认项进入待答列表',
  labels: {
    CF01: '需要确认，确认框和待答列表同时出现这一项',
    CF02: '确认框、待答列表或手机第一个同意',
    CF03: '确认框、待答列表或手机第一个拒绝',
    CF04: '任务取消或结束、确认超时，待答项自动撤回',
    CF05: '其他入口随后回答，显示已处理且结果不变',
    CF06: '其他入口随后回答，显示已处理且拒绝结果不变',
    CF07: '其他入口随后回答，显示已处理且不执行'
  }
});
const desktop = await readFile(new URL(
  'app/desktop-host/build/test-results/test/TEST-com.mindtravel.reduction.app.desktophost.host.DesktopMcpTest.xml', root), 'utf8');
const sessions = await readFile(new URL(
  'dev/checks/integration/superagent-runtime/build/test-results/test/TEST-com.mindtravel.reduction.checks.superagentruntime.SuperAgentNativeSessionsTest.xml', root), 'utf8');
assert.match(desktop, /failures="0"/);
assert.match(sessions, /failures="0"/);
const all = desktop + '\n' + sessions;
const traces = name => [...all.matchAll(/MCP_CAP_TRACE (\w+) (\w+) ([A-Za-z0-9= ]+)/g)]
  .filter(match => match[1] === name)
  .map(match => match[3].trim().split(' ').map(pair => {
    const [event, state] = pair.split('=');
    return {event, state};
  }));
const confirmed = traces('confirm');
const connected = traces('connect');
const recovered = traces('receipt');
const schemas = [...all.matchAll(/MCP_SCHEMA_TRACE (\w+) ([A-Za-z0-9= ]+)/g)]
  .map(match => match[2].trim().split(' ').map(pair => {
    const [event, state] = pair.split('=');
    return {event, state};
  }));
const consents = [...all.matchAll(/MCP_CONSENT_TRACE (\w+) ([A-Za-z0-9= ]+)/g)]
  .map(match => match[2].trim().split(' ').map(pair => {
    const [event, state] = pair.split('=');
    return {event, state};
  }));
const commits = [...all.matchAll(/MCP_COMMIT_TRACE (\w+) ([A-Za-z0-9= ]+)/g)]
  .map(match => match[2].trim().split(' ').map(pair => {
    const [event, state] = pair.split('=');
    return {event, state};
  }));
const cleanups = [...all.matchAll(/MCP_CLEANUP_TRACE (\w+) ([A-Za-z0-9= ]+)/g)]
  .map(match => match[2].trim().split(' ').map(pair => {
    const [event, state] = pair.split('=');
    return {event, state};
  }));
const confirmations = [...all.matchAll(/MCP_CONFIRM_TRACE (\w+) ([A-Za-z0-9= ]+)/g)]
  .map(match => match[2].trim().split(' ').map(pair => {
    const [event, state] = pair.split('=');
    return {event, state};
  }));
assert.equal(confirmed.length, 5, 'expected confirm scenario traces');
assert.equal(connected.length, 4, 'expected connection scenario traces');
assert.equal(recovered.length, 3, 'expected receipt scenario traces');
assert.equal(schemas.length, 3, 'expected schema pass-through scenario traces');
assert.equal(consents.length, 5, 'expected consent scenario traces');
assert.equal(commits.length, 4, 'expected commit scenario traces');
assert.equal(cleanups.length, 2, 'expected cleanup scenario traces');
assert.equal(confirmations.length, 3, 'expected confirmation pending-list scenario traces');
confirm.machine.verifyCoverage(confirmed);
connect.machine.verifyCoverage(connected);
receipt.machine.verifyCoverage(recovered);
schema.machine.verifyCoverage(schemas);
consent.machine.verifyCoverage(consents);
commit.machine.verifyCoverage(commits);
cleanup.machine.verifyCoverage(cleanups);
confirmation.machine.verifyCoverage(confirmations);
assert.throws(() => confirm.machine.verifyTrace([{event: 'C03', state: 'Returned'}]), /C03/);
assert.throws(() => connect.machine.verifyTrace([{event: 'L01', state: 'Closed'}]), /L01/);
assert.throws(() => receipt.machine.verifyTrace([{event: 'R03', state: 'Confirmed'}]), /R03/);
assert.throws(() => schema.machine.verifyTrace([{event: 'S03', state: 'Called'}]), /S03/);
assert.throws(() => consent.machine.verifyTrace([{event: 'G03', state: 'Execute'}]), /G03/);
assert.throws(() => commit.machine.verifyTrace([{event: 'T03', state: 'Mutating'}]), /T03/);
assert.throws(() => cleanup.machine.verifyTrace([{event: 'E03', state: 'Wrapped'}]), /E03/);
assert.throws(() => confirmation.machine.verifyTrace([
  {event: 'CF01', state: 'Waiting'}, {event: 'CF02', state: 'Waiting'}
]), /CF02/);
console.log('MCP capability state machines verified');
