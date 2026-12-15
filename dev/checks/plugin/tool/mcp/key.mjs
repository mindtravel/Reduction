import assert from 'node:assert/strict';
import {spawn, spawnSync} from 'node:child_process';
import {createServer} from 'node:http';
import {cpSync, existsSync, mkdirSync, mkdtempSync, readFileSync, realpathSync, rmSync, symlinkSync, writeFileSync} from 'node:fs';
import {once} from 'node:events';
import {tmpdir} from 'node:os';
import {dirname, join} from 'node:path';
import {fileURLToPath} from 'node:url';
import {readDocumentedMachine} from '../../../support/model/documented-machine.mjs';

const root = new URL('../../../../../', import.meta.url);
const {machine: keyMachine} = await readDocumentedMachine(new URL('docs/plugin/tool/mcp.md', root), {
  section: '服务密钥', labels: {
    K01: '服务不需要密钥', K02: '服务需要密钥且尚未填写',
    K03: '在设置页保存密钥', K04: '在设置页删除密钥'
  }
});
const {machine: authMachine} = await readDocumentedMachine(new URL('docs/plugin/tool/mcp-auth.md', root), {
  section: '服务密钥状态机', labels: {
    AK01: '密钥文件缺失或为空', AK02: '按声明附加请求头或进程环境变量',
    AK03: '服务接受密钥并返回结果', AK04: '服务拒绝密钥或调用失败'
  }
});

const report = readFileSync(new URL(
  'app/desktop-host/build/test-results/test/TEST-com.mindtravel.reduction.app.desktophost.host.DesktopMcpTest.xml', root), 'utf8');
assert.match(report, /failures="0"/);
const keyTraces = ['A', 'B'].map(name => {
  const match = new RegExp('KEY_TRACE_' + name + ' ([A-Za-z0-9= ]+)').exec(report);
  assert(match, 'Missing key trace ' + name);
  return match[1].trim().split(' ').map(pair => {
    const [event, state] = pair.split('=');
    return {event, state};
  });
});
keyMachine.verifyCoverage(keyTraces);
assert.throws(() => keyMachine.verifyTrace([{event: 'K03', state: 'Required'}]), /K03/);

const sourceDir = fileURLToPath(new URL('plugin/tool/mcp', root));
const dir = mkdtempSync(join(tmpdir(), 'reduction-mcp-key-'));
const cli = join(dir, 'mcp.mjs');
let server;
try {
  cpSync(sourceDir, dir, {
    recursive: true,
    filter: source => !source.includes('node_modules') && !source.endsWith('package-lock.json')
  });
  const modules = join(dir, 'node_modules', '@modelcontextprotocol');
  mkdirSync(modules, {recursive: true});
  for (const pkg of ['sdk', 'server-everything']) {
    symlinkSync(join(sourceDir, 'node_modules', '@modelcontextprotocol', pkg), join(modules, pkg), 'junction');
  }
  const provider = join(dir, 'node_modules', '@softeria');
  symlinkSync(join(sourceDir, 'node_modules', '@softeria'), provider, 'junction');

  const fakeWorker = join(dir, 'node_modules', 'fake-keyed-worker', 'dist', 'index.js');
  mkdirSync(dirname(fakeWorker), {recursive: true});
  writeFileSync(join(dir, 'node_modules', 'fake-keyed-worker', 'package.json'),
    JSON.stringify({name: 'fake-keyed-worker', version: '1.0.0', type: 'module'}));
  writeFileSync(fakeWorker, `import {createInterface} from 'node:readline';
const key = process.env.FAKE_SERVICE_KEY || '';
const input = createInterface({input: process.stdin});
input.on('line', line => {
  let message;
  try { message = JSON.parse(line); } catch { return; }
  if (message.id === undefined) return;
  const reply = result => process.stdout.write(JSON.stringify({jsonrpc: '2.0', id: message.id, result}) + '\\n');
  if (message.method === 'initialize') return reply({
    protocolVersion: message.params?.protocolVersion || '2025-03-26',
    capabilities: {tools: {}}, serverInfo: {name: 'fake-keyed-worker', version: '1.0.0'}
  });
  if (message.method === 'tools/list') return reply({
    tools: [{name: 'check_env', description: 'fixture', inputSchema: {type: 'object', properties: {}}}]
  });
  if (message.method === 'tools/call') return reply(key === 'fixture-secret'
    ? {content: [{type: 'text', text: 'env-ok'}]}
    : {content: [{type: 'text', text: 'denied'}], isError: true});
});
`);

  const seen = [];
  server = createServer(async (request, response) => {
    if (request.method !== 'POST') { response.writeHead(405).end(); return; }
    let raw = '';
    for await (const part of request) raw += part;
    const message = JSON.parse(raw);
    const header = request.headers['x-fixture-key'];
    seen.push({method: message.method, header});
    if (Array.isArray(message)) {
      response.writeHead(400).end();
      return;
    }
    if (message.id === undefined) { response.writeHead(202).end(); return; }
    let result;
    if (message.method === 'initialize') {
      result = {protocolVersion: message.params?.protocolVersion || '2025-03-26',
        capabilities: {tools: {}}, serverInfo: {name: 'fake-keyed-http', version: '1.0.0'}};
    } else if (message.method === 'tools/list') {
      result = {tools: [{name: 'check_header', description: 'fixture', inputSchema: {type: 'object', properties: {}}}]};
    } else if (message.method === 'tools/call') {
      result = header === 'Token fixture-secret'
        ? {content: [{type: 'text', text: 'header-ok'}]}
        : {content: [{type: 'text', text: 'denied'}], isError: true};
    } else {
      response.writeHead(400).end();
      return;
    }
    response.writeHead(200, {'Content-Type': 'application/json'});
    response.end(JSON.stringify({jsonrpc: '2.0', id: message.id, result}));
  });
  server.listen(0, '127.0.0.1');
  await once(server, 'listening');
  const port = server.address().port;

  const probe = join(dir, 'accounts', 'probe');
  mkdirSync(dirname(probe), {recursive: true});
  writeFileSync(probe, 'account-isolation');
  const keyHttp = join(dir, 'accounts', 'keyed-http', 'key');
  const keyWorker = join(dir, 'accounts', 'keyed-worker', 'key');
  const catalog = JSON.parse(readFileSync(
    new URL('plugin/standard/ui/resources/plugins/tool-catalog.json', root), 'utf8'));
  const demo = catalog.find(item => item.id === 'mcp-demo');
  const demoServers = structuredClone(demo.mcpServer);
  demoServers.id = 'demo';
  const config = {home: dir, probe: {path: probe, value: 'account-isolation'}, servers: {
    demo: demoServers,
    'keyed-http': {id: 'keyed-http', methods: ['check_header'],
      launch: {type: 'http', url: `http://127.0.0.1:${port}/mcp`},
      key: {header: 'X-Fixture-Key', format: 'Token {key}', path: keyHttp}},
    'keyed-worker': {id: 'keyed-worker', methods: ['check_env'],
      launch: {type: 'worker', module: 'fake-keyed-worker', arguments: []},
      key: {environment: 'FAKE_SERVICE_KEY', path: keyWorker}}
  }};
  const workspace = join(dir, 'workspace');
  mkdirSync(workspace, {recursive: true});

  async function invoke(payload) {
    const child = spawn(process.execPath, [cli], {
      env: {...process.env, HOME: dir, USERPROFILE: dir, APPDATA: dir, LOCALAPPDATA: dir},
      stdio: ['pipe', 'pipe', 'pipe']
    });
    let output = '', error = '';
    const timer = setTimeout(() => child.kill('SIGKILL'), 35000);
    child.stdout.on('data', part => { output += part; });
    child.stderr.on('data', part => { error += part; });
    child.stdin.end(JSON.stringify(payload));
    const [code] = await once(child, 'close');
    clearTimeout(timer);
    return {status: code, output, error};
  }
  async function query(serverId, method, args = {}) {
    const result = await invoke({config, request: {action: 'query', server: serverId, method, arguments: args}});
    const lines = result.output.trim().split('\n');
    assert.equal(lines.length, 1, 'one JSON line on stdout: ' + result.output);
    return {status: result.status, reply: JSON.parse(lines[0]), raw: result.output, error: result.error};
  }
  function saveKey(path, value) {
    mkdirSync(dirname(path), {recursive: true});
    writeFileSync(path, value);
  }

  assert.equal((await query('demo', 'echo', {message: '你好 MCP'})).reply.text, 'Echo: 你好 MCP');

  const before = seen.length;
  const missing = await query('keyed-http', 'check_header');
  assert.deepEqual(missing.reply.events, ['M06']);
  assert.equal(missing.status, 1);
  assert.equal(seen.length, before, 'missing key must stop before any network request');
  const missingWorker = await query('keyed-worker', 'check_env');
  assert.deepEqual(missingWorker.reply.events, ['M06']);
  const authTraces = [[{event: 'AK01', state: 'Denied'}]];

  saveKey(keyHttp, 'fixture-secret');
  saveKey(keyWorker, 'fixture-secret');
  if (process.platform === 'linux' && existsSync('/usr/bin/bwrap')) {
    const repoNode = join(fileURLToPath(root), '.tools', 'node', 'node_modules', '.bin', 'node');
    const nodePath = existsSync(repoNode) ? repoNode : process.env.NODE && existsSync(process.env.NODE) ? process.env.NODE : process.execPath;
    const node = realpathSync(nodePath);
    const code = `process.stdout.write('ran\\n');try{require('node:fs').readFileSync(process.argv[1]);process.exitCode=1}` +
      `catch(e){process.exitCode=['ENOENT','EPERM','EACCES'].includes(e.code)?0:2}`;
    const system = ['/usr/', '/bin/', '/lib/', '/lib64/'];
    const nodeInSandbox = system.some(prefix => node.startsWith(prefix)) ? node : '/sandbox-node/node';
    const args = [
      '--ro-bind', '/usr', '/usr', '--ro-bind', '/lib', '/lib', '--ro-bind', '/lib64', '/lib64',
      '--ro-bind', '/bin', '/bin', '--dev', '/dev', '--proc', '/proc'
    ];
    if (nodeInSandbox !== node) args.push('--dir', '/sandbox-node', '--ro-bind', node, nodeInSandbox);
    args.push('--bind', workspace, '/workspace', '--chdir', '/workspace',
      '/usr/bin/env', nodeInSandbox, '-e', code, keyHttp);
    const sandboxed = spawnSync('/usr/bin/bwrap', args, {encoding: 'utf8'});
    assert.equal(sandboxed.error, undefined, 'sandboxed node did not start: ' + sandboxed.error);
    assert.equal(sandboxed.stdout, 'ran\n', 'sandboxed node did not run: ' + sandboxed.stdout + sandboxed.stderr);
    assert.equal(sandboxed.status, 0, sandboxed.status === 1
      ? 'task process could read key: ' + sandboxed.stdout + sandboxed.stderr
      : 'sandboxed task failed unexpectedly: ' + sandboxed.stdout + sandboxed.stderr);
  }

  const seenBeforeHttp = seen.length;
  const httpResult = await query('keyed-http', 'check_header');
  assert.equal(httpResult.status, 0, httpResult.raw + httpResult.error);
  assert.deepEqual(httpResult.reply.events, ['M01', 'M02']);
  assert.equal(httpResult.reply.text, 'header-ok');
  assert(!httpResult.raw.includes('fixture-secret'));
  const httpSeen = seen.slice(seenBeforeHttp);
  assert(httpSeen.length >= 2, 'expected initialize/list/call requests');
  assert(httpSeen.every(entry => entry.header === 'Token fixture-secret'));
  authTraces.push([{event: 'AK02', state: 'Attached'}, {event: 'AK03', state: 'Done'}]);

  const workerResult = await query('keyed-worker', 'check_env');
  assert.equal(workerResult.status, 0, workerResult.raw + workerResult.error);
  assert.deepEqual(workerResult.reply.events, ['M01', 'M02']);
  assert.equal(workerResult.reply.text, 'env-ok');
  assert(!workerResult.raw.includes('fixture-secret'));
  authTraces.push([{event: 'AK02', state: 'Attached'}, {event: 'AK03', state: 'Done'}]);

  saveKey(keyHttp, 'wrong-secret');
  const wrong = await query('keyed-http', 'check_header');
  assert.equal(wrong.status, 1);
  assert.deepEqual(wrong.reply.events, ['M01', 'M05']);
  assert(!wrong.raw.includes('fixture-secret') && !wrong.raw.includes('wrong-secret'));
  authTraces.push([{event: 'AK02', state: 'Attached'}, {event: 'AK04', state: 'Failed'}]);

  rmSync(keyHttp);
  const deleted = await query('keyed-http', 'check_header');
  assert.deepEqual(deleted.reply.events, ['M06']);
  authMachine.verifyCoverage(authTraces);
  assert.throws(() => authMachine.verifyTrace([{event: 'AK01', state: 'Done'}]), /AK01/);
  console.log('K01–K04 and AK01–AK04 verified');
} finally {
  if (server) {
    server.closeAllConnections?.();
    await new Promise(resolve => server.close(resolve));
  }
  rmSync(dir, {recursive: true, force: true});
}
