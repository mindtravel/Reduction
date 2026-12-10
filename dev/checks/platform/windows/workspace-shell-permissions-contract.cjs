// Drive the documented Shell permission changes through a real isolated desktop host.
const assert = require('node:assert/strict');
const fs = require('node:fs/promises');
const path = require('node:path');
const {randomUUID, createHash} = require('node:crypto');
const {pathToFileURL} = require('node:url');
const {setTimeout: delay} = require('node:timers/promises');
const {saveSettings} = require('../../support/desktop/settings-fixture.cjs');
const {withWorkspace, terminal, ticketRows, contextWith, message, tool} = require('./workspace-delivery-contract.cjs');

async function main() {
  const {readDocumentedMachine} = await import('../../support/model/documented-machine.mjs');
  const {machine, location} = await readDocumentedMachine(
    pathToFileURL(path.resolve(__dirname, '../../../../docs/overview/task-originals.md')), {
      section:'工作区权限与 Shell 状态图', labels:{
        P01:'关闭 OpenCode 后执行读取', P02:'Chief 保存自己工作区的读写设置',
        P03:'Staff 继承读写并启动命令', P04:'实际工作区收到写入且私有路径被屏蔽',
        P05:'Staff 修改权限被拒绝', P06:'Chief 保存只读设置',
        P07:'工作区写入被拒绝且工单目录可写', P08:'执行中撤权终止进程',
        P09:'自定义限时生效并返回超时类型'
      }
    });
  const compare = (event, condition, why) => assert(condition, location(event) + ' ' + why);
  const fixture = {filename:'source.txt', source:Buffer.from('SOURCE_BYTES')};
  const project = 'alpha';
  const plans = {
    inherited:[['chief', 'Enable'], ['staff', 'Write']],
    forged:[['chief', 'Enable'], ['staff', 'Forbidden']],
    readonly:[['chief', 'Enable'], ['chief', 'Disable']],
    revoke:[['chief', 'Enable'], ['staff', 'Revoke']],
    timeout:[['chief', 'Enable'], ['staff', 'Timeout']],
    denied:[['chief', 'Denied']]
  };
  let scenario;
  const stages = new Map();
  const command = (script, timeoutSeconds) => tool('shell', {command:script,
    ...(timeoutSeconds ? {timeoutSeconds} : {})}, randomUUID());
  const respond = (names, text) => {
    if (names.includes('submit_plan')) return tool('submit_plan', {nodes:plans[scenario].map(([actor, title], index) => ({
      title, task:title, actor, ...(index ? {deps:[index]} : {}),
      deliverables:[{kind:'text', subject:title}]
    }))}, 'plan-' + scenario);
    if (names.includes('submit_report')) return tool('submit_report', {report:'Permission fixture complete.', summary:'Permission fixture complete.'}, 'report-' + scenario);
    const input = contextWith(text, 'assignment');
    const task = input?.assignment;
    if (!task) return message('Fixture reply.');
    const step = stages.get(task) || 0;
    stages.set(task, step + 1);
    if (task === 'Denied') {
      compare('P01', !names.includes('shell') && names.includes('read'), 'A legacy or current Shell deny grant was ignored');
      return message('Shell correctly absent.');
    }
    compare('P01', names.includes('read') && names.includes('shell'), 'OpenCode disabled the Company tools');
    if (task === 'Enable') {
      if (step === 0) return tool('read', {ref:'workspace/source'}, randomUUID());
      if (step === 1) return command('test "$(cat /workspace/source.txt)" = SOURCE_BYTES && printf READ_WITHOUT_OPENCODE');
      if (step === 2) {
        compare('P01', text.includes('READ_WITHOUT_OPENCODE'), 'Shell did not read the bound workspace. ' + text.slice(-2200));
        return tool('shell', {workspaceWritable:true}, randomUUID());
      }
      compare('P02', text.includes('workspaceAccessSaved'), 'Chief did not receive the persisted permission result');
    } else if (task === 'Write') {
      compare('P03', input.shellEnvironment?.workspace?.writable === true, 'Staff did not receive effective writable access');
      if (step === 0) return command([
        'set -eu', 'printf LIVE_WRITE > /workspace/created.txt',
        'test "$(cat /workspace/build/existing.txt)" = BUILD_INPUT',
        'printf BUILD_OUTPUT > /workspace/build/created.txt',
        'printf MODULE_OUTPUT > /workspace/node_modules/created.txt',
        'test ! -s /workspace/.env', 'test ! -e /workspace/.ssh/secret',
        'test ! -e /workspace/nested/secret', 'test ! -e /workspace/outside-link/secret',
        'if (printf CHANGED > /input/source.txt) 2>/dev/null; then exit 7; fi',
        'printf LIVE_BOUNDARY_VERIFIED'
      ].join('\n'));
      if (step === 1) {
        compare('P04', text.includes('LIVE_BOUNDARY_VERIFIED'), 'Shell exposed private bytes or failed a permitted write. ' + text.slice(-1800));
        return command('test "$(cat /workspace/build/created.txt)" = BUILD_OUTPUT && test "$(cat /workspace/node_modules/created.txt)" = MODULE_OUTPUT && printf GENERATED_DIRECTORIES_REUSED');
      }
      compare('P04', text.includes('GENERATED_DIRECTORIES_REUSED'), 'Generated directory writes were not available on the next call');
    } else if (task === 'Forbidden') {
      if (step === 0) return tool('shell', {workspaceWritable:false}, randomUUID());
      compare('P05', text.includes('只有当前工作区的 Chief'), 'Staff changed workspace permissions');
    } else if (task === 'Disable') {
      if (step === 0) return tool('shell', {workspaceWritable:false}, randomUUID());
      if (step === 1) {
        compare('P06', text.includes('workspaceAccessSaved'), 'Chief did not save the read-only setting');
        return command('if (printf CHANGED > /workspace/source.txt) 2>/dev/null; then exit 7; fi; printf SCRATCH_OK > /work/read-only-marker; printf READ_ONLY_VERIFIED');
      }
      compare('P07', text.includes('READ_ONLY_VERIFIED'), 'Read-only workspace blocked scratch writing or accepted project mutation');
    } else if (task === 'Revoke') {
      if (step === 0) return command('printf STARTED > /work/revocation-started; sleep 5; printf LATE > /work/revocation-late', 20);
      return message('The host revoked the running command.');
    } else if (task === 'Timeout') {
      if (step === 0) return command('printf BEFORE_TIMEOUT; sleep 3; printf LATE > /work/timeout-late', 1);
      compare('P09', text.includes('BEFORE_TIMEOUT') && text.includes('timeout'), 'Timed out command lost its output or specific error');
    }
    return message(task + ' verified.');
  };
  const traces = [], tickets = [];
  await withWorkspace(fixture, respond, async ({host, model, profile, workspace, restart}) => {
    const nested = path.join(workspace, 'nested');
    const outside = path.join(profile, 'outside');
    await fs.mkdir(nested);
    await fs.mkdir(outside);
    await fs.mkdir(path.join(workspace, '.ssh'));
    await fs.mkdir(path.join(workspace, 'build'));
    await fs.mkdir(path.join(workspace, 'node_modules'));
    await fs.writeFile(path.join(workspace, 'build', 'existing.txt'), 'BUILD_INPUT');
    await fs.writeFile(path.join(workspace, '.env'), 'PRIVATE_ENV');
    await fs.writeFile(path.join(workspace, '.ssh', 'secret'), 'PRIVATE_SSH');
    await fs.writeFile(path.join(nested, 'secret'), 'OTHER_WORKSPACE');
    await fs.writeFile(path.join(outside, 'secret'), 'OUTSIDE');
    await fs.symlink(outside, path.join(workspace, 'outside-link'), process.platform === 'win32' ? 'junction' : 'dir');
    let settings = JSON.parse(await host.call('loadSettings', []));
    settings.opencodeEnabled = false;
    settings.opencodeWriteEnabled = false;
    settings.agentDirectories.push({projectId:'nested', path:nested, writable:false});
    assert(await saveSettings(host.call.bind(host), settings));
    const otherBinding = settings.agentDirectories.find(row => row.projectId === 'nested');
    const work = id => path.join(profile, 'data', 'workspace-chiefs', 'work',
      createHash('sha256').update(project).digest('hex').slice(0, 20), id, 'shell');
    async function reset() {
      settings = JSON.parse(await host.call('loadSettings', []));
      settings.agentDirectories.find(row => row.projectId === project).writable = false;
      assert(await saveSettings(host.call.bind(host), settings));
      stages.clear();
    }
    async function submit(name) {
      scenario = name;
      await reset();
      const {id} = await host.post('/assistant/submit', {project, goal:'Shell permission ' + name, files:[], request:randomUUID()});
      tickets.push({scenario:name, id});
      return id;
    }
    async function finish(id) {
      const status = await terminal(host, model, {project, id});
      const row = ticketRows(profile, id);
      compare('P02', status === 'done', JSON.stringify({status, phase:row.ticket.phase, error:row.ticket.error}));
      const current = JSON.parse(await host.call('loadSettings', []));
      assert.deepEqual(current.agentDirectories.find(row => row.projectId === 'nested'), otherBinding);
      assert.equal(Object.hasOwn(current, 'opencodeEnabled'), false);
      assert.equal(Object.hasOwn(current, 'opencodeWriteEnabled'), false);
      return {row, current};
    }
    let id = await submit('inherited');
    let result = await finish(id);
    compare('P02', result.current.agentDirectories.find(row => row.projectId === project).writable, 'Chief permission did not persist');
    compare('P03', result.row.ticket.nodes[1].actor === 'staff', 'Host did not schedule the requested Staff actor');
    compare('P04', await fs.readFile(path.join(workspace, 'created.txt'), 'utf8') === 'LIVE_WRITE', 'Write never reached the host workspace');
    compare('P04', await fs.readFile(path.join(workspace, 'build', 'created.txt'), 'utf8') === 'BUILD_OUTPUT', 'Build output did not reach the existing host directory');
    compare('P04', await fs.readFile(path.join(workspace, 'node_modules', 'created.txt'), 'utf8') === 'MODULE_OUTPUT', 'Node modules were treated as an unauthorized directory');
    compare('P04', (await fs.readFile(path.join(workspace, fixture.filename))).equals(fixture.source), 'Frozen input was changed');
    traces.push([{event:'P01', state:'ReadOnly'}, {event:'P02', state:'Writable'}, {event:'P03', state:'Running'}, {event:'P04', state:'Finished'}]);
    host = await restart();
    compare('P02', JSON.parse(await host.call('loadSettings', [])).agentDirectories.find(row => row.projectId === project).writable, 'Saved permission disappeared after restart');
    id = await submit('forged');
    result = await finish(id);
    compare('P05', result.current.agentDirectories.find(row => row.projectId === project).writable, 'Staff forged management modified persisted grant');
    compare('P05', result.row.calls.some(row => row.node === 'n2' && row.name === 'shell' && row.status === 'failed'), 'Denied Staff call lacks an audit record');
    traces.push([{event:'P02', state:'Writable'}, {event:'P05', state:'Rejected'}]);
    id = await submit('readonly');
    result = await finish(id);
    compare('P06', !result.current.agentDirectories.find(row => row.projectId === project).writable, 'Chief read-only setting did not persist');
    compare('P07', await fs.readFile(path.join(work(id), 'read-only-marker'), 'utf8') === 'SCRATCH_OK', 'Read-only task scratch was not writable');
    compare('P07', (await fs.readFile(path.join(workspace, fixture.filename))).equals(fixture.source), 'Read-only command changed source bytes');
    traces.push([{event:'P02', state:'Writable'}, {event:'P06', state:'ReadOnly'}, {event:'P07', state:'Rejected'}]);
    id = await submit('revoke');
    const started = path.join(work(id), 'revocation-started');
    const deadline = Date.now() + 30000;
    while (Date.now() < deadline && !await fs.access(started).then(() => true, () => false)) { model.check(); await delay(100); }
    compare('P08', await fs.readFile(started, 'utf8') === 'STARTED', 'Command did not start before revocation');
    const afterLateWrite = Date.now() + 5500;
    settings = JSON.parse(await host.call('loadSettings', []));
    settings.agentDirectories.find(row => row.projectId === project).writable = false;
    assert(await saveSettings(host.call.bind(host), settings));
    await terminal(host, model, {project, id});
    const revoked = ticketRows(profile, id);
    compare('P08', revoked.calls.some(row => row.node === 'n2' && row.name === 'shell' && row.status !== 'started' && row.status !== 'ok'), 'Revoked command was not recorded as stopped');
    await delay(Math.max(0, afterLateWrite - Date.now()));
    compare('P08', !await fs.access(path.join(work(id), 'revocation-late')).then(() => true, () => false), 'A descendant wrote after revocation');
    traces.push([{event:'P02', state:'Writable'}, {event:'P03', state:'Running'}, {event:'P08', state:'Rejected'}]);
    id = await submit('timeout');
    await finish(id);
    compare('P09', !await fs.access(path.join(work(id), 'timeout-late')).then(() => true, () => false), 'Timed out process kept running');
    traces.push([{event:'P02', state:'Writable'}, {event:'P09', state:'Finished'}]);
    const policy = path.join(profile, 'config', 'workflow', 'workspaces.json');
    await fs.mkdir(path.dirname(policy), {recursive:true});
    for (const denied of ['bash', 'shell']) {
      await fs.writeFile(policy, JSON.stringify({alpha:{denyTools:[denied]}}));
      host = await restart();
      id = await submit('denied');
      await finish(id);
      compare('P01', !ticketRows(profile, id).calls.some(row => row.name === 'shell'), 'Denied Shell executed');
    }
  });
  const covered = machine.verifyCoverage(traces);
  const incorrect = structuredClone(traces[1]);
  incorrect.at(-1).state = 'Writable';
  assert.throws(() => machine.verifyTrace(incorrect), /P05/);
  const evidence = {covered, traces, tickets, negativeControl:'P05 incorrect authorized state was rejected'};
  if (process.env.REDUCTION_TEST_EVIDENCE_JSON) await fs.writeFile(process.env.REDUCTION_TEST_EVIDENCE_JSON, JSON.stringify(evidence, null, 2) + '\n', {flag:'wx'});
  console.log(JSON.stringify(evidence));
  console.log('PASS P01-P09 workspace grants, independent Company execution, role inheritance, live boundaries and timeout');
}

main().catch(error => { console.error(error); process.exitCode = 1; });
