import {accessSync, constants, existsSync, readFileSync, statSync, unlinkSync} from 'node:fs';
import {dirname, isAbsolute, join} from 'node:path';
import {spawn} from 'node:child_process';
import {createInterface} from 'node:readline';
import {Client} from '@modelcontextprotocol/sdk/client/index.js';
import {Worker} from 'node:worker_threads';
import {StdioServerTransport} from '@modelcontextprotocol/sdk/server/stdio.js';
import {getDefaultEnvironment, StdioClientTransport} from '@modelcontextprotocol/sdk/client/stdio.js';
import {StreamableHTTPClientTransport} from '@modelcontextprotocol/sdk/client/streamableHttp.js';
import {contentPictures} from './media.mjs';
import {programs} from './program.mjs';
const adapters = new Map();
async function adapter(name) {
  if (!adapters.has(name)) adapters.set(name, (await import('./adapters/' + name + '.mjs')).default);
  return adapters.get(name);
}
function environment(server, launch) {
  const values = {};
  for (const [name, source] of Object.entries(launch?.environment || {})) values[name] = source.startsWith('account.') ? server.account.files[source.slice(8)] : source;
  return {...getDefaultEnvironment(), ...values};
}
/** The one place that starts a service process, waits for readiness and maps exit codes. */
function runService({file, args = [], cwd, env = {}, wait = 'close', timeout = 10000}) {
  const child = spawn(file, args, {cwd, windowsHide: true, stdio: ['ignore', 'pipe', 'pipe'], env: {...getDefaultEnvironment(), ...env}});
  let output = '', failure, settled = false;
  const collect = chunk => { if (output.length < 65536) output += chunk; };
  child.stdout.on('data', collect); child.stderr.on('data', collect);
  const closed = new Promise(resolve => {
    const done = code => { if (!settled) { settled = true; resolve({code: failure ? -1 : code, output, error: failure}); } };
    child.once('error', error => { failure = error; done(-1); });
    child.once('close', done);
  });
  const ready = wait === 'output' ? new Promise((resolve, reject) => {
    const finish = error => { clearTimeout(timer); child.stdout.off('data', ok); child.stderr.off('data', ok);
      child.off('error', fail); child.off('exit', exit); error ? reject(error) : resolve(); };
    const ok = () => finish(), fail = error => finish(error), exit = code => finish(Error('service exited ' + code));
    const timer = setTimeout(() => finish(Error('startup timeout')), timeout);
    child.stdout.on('data', ok); child.stderr.on('data', ok); child.once('error', fail); child.once('exit', exit);
  }) : closed.then(result => result.error ? Promise.reject(result.error) : result);
  const dispose = async () => { if (child.exitCode === null) { try { child.kill(); } catch {} } await closed; };
  return {ready, closed, dispose, output: () => output};
}
function exitState(code, table = {0: 'completed'}) { return table[code] ?? table['*'] ?? 'cancelled'; }
function workerTransport(home, launch) {
  const worker = new Worker(join(home, 'node_modules', launch.module, launch.entry || 'dist/index.js'), {
    argv: launch.arguments || [], stdin: true, stdout: true, stderr: true, env: {...getDefaultEnvironment(), ...launch.environment}, execArgv: [] });
  worker.stderr.resume(); const transport = new StdioServerTransport(worker.stdout, worker.stdin);
  worker.once('error', () => {}); worker.once('exit', () => transport.close());
  return {transport, dispose: () => worker.terminate()};
}
class MissingKey extends Error {}
class NotInstalled extends Error {}

function resolveKey(server) {
  const rule = server.key;
  if (!rule) return null;
  const header = typeof rule.header === 'string' ? rule.header.trim() : '';
  const environment = typeof rule.environment === 'string' ? rule.environment.trim() : '';
  if (Boolean(header) === Boolean(environment)) throw Error('invalid key declaration');
  const format = typeof rule.format === 'string' && rule.format.includes('{key}') ? rule.format : '';
  if (header && !format) throw Error('invalid key format');
  let value;
  try { value = readFileSync(rule.path, 'utf8').trim(); } catch { throw new MissingKey(); }
  if (!value) throw new MissingKey();
  if (header) return {header: {name: header, value: format.replaceAll('{key}', () => value)}};
  return {environment: {name: environment, value}};
}

function httpTransport(url, headers = {}) {
  return {
    transport: new StreamableHTTPClientTransport(new URL(url), {
      requestInit: {redirect: 'error', headers},
      fetch: (target, init) => fetch(target, {
        ...init, redirect: 'error',
        signal: AbortSignal.any([AbortSignal.timeout(20000), ...(init.signal ? [init.signal] : [])])
      })
    }),
    dispose: async () => {}
  };
}
function contextOf(config, server) { return {home: config.home, config, server, service: runService, exitState}; }
async function openSession(server, context) {
  const key = resolveKey(server);
  const scoped = {...contextOf(context.config, server), key};
  if (server.adapter) { const selected = await adapter(server.adapter);
    if (selected.open) return selected.open({server, declaration: server, context: scoped}); }
  const launch = server.launch;
  if (!launch) throw Error('missing launch');
  if (launch.type === 'worker') {
    if (key && !key.environment) throw Error('worker key must be an environment variable');
    const env = environment(server, launch);
    if (key?.environment) env[key.environment.name] = key.environment.value;
    return workerTransport(context.home, {...launch, environment: env});
  }
  if (launch.type === 'http') {
    if (key && !key.header) throw Error('http key must be a request header');
    return httpTransport(launch.url, key ? {[key.header.name]: key.header.value} : {});
  }
  if (launch.type === 'stdio') {
    if (key && !key.environment) throw Error('stdio key must be an environment variable');
    const executable = isAbsolute(launch.file || '') ? launch.file : join(context.home, launch.file || '');
    try { if (!statSync(executable).isFile()) throw Error(); accessSync(executable, constants.X_OK); }
    catch { throw new NotInstalled(); }
    const env = environment(server, launch);
    if (key?.environment) env[key.environment.name] = key.environment.value;
    // A service shipped as a script runs on the same Node that runs this file.
    const script = /\.(mjs|cjs|js)$/i.test(executable);
    const transport = new StdioClientTransport({command: script ? process.execPath : executable,
      args: [...(script ? [executable] : []), ...(launch.arguments || [])], cwd: context.home, env, stderr: 'pipe'});
    transport.stderr?.resume?.();
    return {transport, dispose: () => transport.close()};
  }
  throw Error('unknown launch');
}
async function connect(server, context) {
  const client = new Client({name: 'reduction', version: '1.0.0'}); let session;
  const options = {timeout: 15000, signal: AbortSignal.timeout(30000)};
  try {
    session = await openSession(server, context); await client.connect(session.transport, options);
    const available = []; let cursor;
    do { const page = await client.listTools({cursor}, options);
      available.push(...page.tools.filter(tool => server.methods.includes(tool.name))); cursor = page.nextCursor;
    } while (cursor && !options.signal.aborted);
    return {client, session, available};
  } catch (error) {
    if (session?.transport?.sessionId) await session.transport.terminateSession().catch(() => {});
    await client.close().catch(() => {}); await session?.dispose?.();
    throw server.launch?.type === 'stdio' ? new NotInstalled() : error;
  }
}
async function close(session) {
  if (session?.session?.transport?.sessionId) await session.session.transport.terminateSession().catch(() => {});
  await session?.client?.close().catch(() => {}); await session?.session?.dispose?.();
}
function reply(value, code = 0) { process.stdout.write(JSON.stringify(value) + '\n'); process.exitCode = code; }
async function connectionFor(serverId, server, config, cache) {
  const signature = JSON.stringify(server), existing = cache.get(serverId);
  if (existing && existing.signature === signature) return existing.connected;
  if (existing) await dropConnection(serverId, cache);
  const connected = await connect(server, {home: config.home, config});
  cache.set(serverId, {signature, connected});
  return connected;
}
async function dropConnection(serverId, cache) {
  const existing = cache.get(serverId);
  if (!existing) return;
  cache.delete(serverId);
  await close(existing.connected);
}
async function closeAll(cache) {
  for (const serverId of [...cache.keys()]) await dropConnection(serverId, cache).catch(() => {});
}
async function queryResult(request, config, cache) {
  const server = config.servers?.[request.server], events = [];
  if (!server || !request.method || !server.methods?.includes(request.method))
    return {code: 1, value: {ok: false, events: ['M03'], code: 'M03'}};
  let failure = 'M04';
  try {
    const connected = await connectionFor(request.server, server, config, cache);
    if (!connected.available.some(tool => tool.name === request.method)) {
      await dropConnection(request.server, cache);
      throw Error('missing tool');
    }
    events.push('M01'); failure = 'M05';
    const modelArgs = {...(server.defaults?.[request.method] || {}), ...(request.arguments || {})}, args = {...modelArgs};
    for (const key of server.localArguments?.[request.method] || []) delete args[key];
    const limit = (Number(server.timeouts?.[request.method]) || 60) * 1000;
    const result = await connected.client.callTool({name: request.method, arguments: args}, undefined,
      {timeout: limit, signal: AbortSignal.timeout(limit)});
    const selected = server.adapter ? await adapter(server.adapter) : null;
    let output = {pictures: contentPictures(result.content), textSuffix: ''};
    if (selected?.result) output = await selected.result({server, declaration: server, method: request.method, arguments: modelArgs, content: result.content || [], context: contextOf(config, server)});
    let text = (result.content || []).filter(item => item.type === 'text').map(item => item.text).join('\n');
    const pictures = output.pictures || [];
    if (server.includeStructured && result.structuredContent !== undefined) {
      const structured = JSON.stringify(result.structuredContent);
      if (structured && structured !== '{}' && structured !== 'null') text += (text ? '\n' : '') + structured;
    }
    // A tool that reports its own failure says why; the model needs that reason to choose its next step.
    if (result.isError) return {code: 1, value: {ok: false, events: [...events, 'M05'], code: 'M05', detail: text.slice(0, 2000)}};
    if (!text && pictures.length === 0) throw Error('empty result');
    text = text.slice(0, 32000) + (text.length > 32000 ? '\n[内容已截断]' : '') + (output.textSuffix || '');
    events.push('M02');
    return {code: 0, value: {ok: true, events, text, pictures}};
  } catch (error) {
    if (error instanceof MissingKey) return {code: 1, value: {ok: false, events: [...events, 'M06'], code: 'M06'}};
    if (error instanceof NotInstalled) return {code: 1, value: {ok: false, events: [...events, 'M07'], code: 'M07'}};
    const timedOut = error?.name === 'TimeoutError' || error?.name === 'AbortError' || /timed? ?out/i.test(String(error?.message || ''));
    return {code: 1, value: {ok: false, events: [...events, failure], code: failure, ...(failure === 'M05' && timedOut ? {detail: 'timeout'} : {})}};
  }
}
async function query(request, config) {
  const cache = new Map();
  try { const result = await queryResult(request, config, cache); return reply(result.value, result.code); }
  finally { await closeAll(cache); }
}
async function listResult(request, config, cache) {
  const server = config.servers?.[request.server];
  if (!server) return {code: 1, value: {ok: false, code: 'M03'}};
  try {
    const connected = await connectionFor(request.server, server, config, cache);
    return {code: 0, value: {ok: true, tools: connected.available.map(({name, inputSchema, annotations}) =>
      ({name, inputSchema, annotations: annotations || {}}))}};
  } catch (error) {
    if (error instanceof NotInstalled) return {code: 1, value: {ok: false, code: 'M07'}};
    return {code: 1, value: {ok: false, code: error instanceof MissingKey ? 'M06' : 'M04'}};
  }
}
async function list(request, config) {
  const cache = new Map();
  try { const result = await listResult(request, config, cache); return reply(result.value, result.code); }
  finally { await closeAll(cache); }
}
async function sessionMain() {
  const cache = new Map(), input = createInterface({input: process.stdin, crlfDelay: Infinity});
  let queue = Promise.resolve(), asked = 0;
  // A program asks the host for each tool it uses; the answers come back between the queued requests.
  const runner = programs(), waiting = new Map();
  input.on('line', line => {
    let early;
    try { early = JSON.parse(line); } catch { early = null; }
    if (early && early.answer !== undefined) { const resolve = waiting.get(early.answer); waiting.delete(early.answer); resolve?.(early); return; }
    queue = queue.then(async () => {
      let document = early;
      if (!document) { process.stdout.write(JSON.stringify({ok: false, code: 'invalid_request'}) + '\n'); return; }
      const request = document.request || {}, config = document.config || {}, id = document.id;
      const send = (value, code = 0) => process.stdout.write(JSON.stringify({...value, ...(id === undefined ? {} : {id})}) + '\n');
      try {
        if (request.action === 'query') { const result = await queryResult(request, config, cache); send(result.value, result.code); }
        else if (request.action === 'tools') { const result = await listResult(request, config, cache); send(result.value, result.code); }
        else if (request.action === 'program') {
          const call = (tool, given) => new Promise(resolve => {
            const need = ++asked; waiting.set(need, resolve);
            process.stdout.write(JSON.stringify({need, for: id, tool, arguments: given}) + '\n');
          });
          send({ok: true, ...(await runner.run(String(request.owner || ''), String(request.code || ''), call, {timeout: (Number(request.timeout) || 60) * 1000}))});
        }
        else if (request.action === 'forget') { runner.drop(String(request.owner || '')); send({ok: true}); }
        else if (request.action === 'close') {
          await closeAll(cache);
          await new Promise(resolve => process.stdout.write(JSON.stringify({id, ok: true}) + '\n', resolve));
          process.exit(0);
        } else send({ok: false, code: 'invalid_request'}, 1);
      } catch {
        send({ok: false, code: request.action === 'query' ? 'M04' : 'invalid_request'}, 1);
      }
    }).catch(() => {});
  });
  input.on('close', () => { queue.finally(async () => { await closeAll(cache); process.exit(process.exitCode || 0); }); });
}
function accountReport(state) {
  const identity = ({ready: 'ready', completed: 'ready', required: 'required', cancelled: 'cancelled', changed: 'changed'})[state] || 'unknown';
  const health = ({ready: 'ready', completed: 'ready', required: 'ready', offline: 'offline', failed: 'offline'})[state] || 'unknown';
  return {identity, health, state};
}
async function accountCommand(server, context, flags) {
  const launch = server.launch;
  if (launch?.type !== 'worker') throw Error('missing launch');
  const entry = join(context.home, 'node_modules', launch.module, launch.entry || 'dist/index.js');
  const result = await runService({file: process.execPath, args: [...(launch.arguments || []), ...flags],
    cwd: server.account.dir, env: environment(server, launch), wait: 'close'});
  if (result.error) throw result.error;
  return result;
}
async function checkAccount(server, context) {
  let connected;
  try {
    if (server.account.mode === 'connection') {
      connected = await connect(server, {home: context.home, config: context.config}); return 'ready';
    }
    if (server.adapter) {
      const selected = await adapter(server.adapter);
      if (selected.account) return await selected.account({server, operation: 'check', context: contextOf(context.config, server)});
    }
    if (server.account.commands?.check) {
      const result = await accountCommand(server, context, server.account.commands.check);
      if (result.code !== 0) return 'offline';
      try { const status = JSON.parse(result.output.trim());
        return status[server.account.checkField || 'success'] === true ? 'ready' : 'required'; } catch { return 'offline'; }
    }
    return 'failed';
  } catch { return 'offline'; } finally { await close(connected); }
}
async function loginAccount(server, context) {
  if (server.account.login?.asset) {
    const asset = server.assets?.[server.account.login.asset];
    if (!asset?.path) throw Error('missing asset');
    const env = {};
    for (const [name, source] of Object.entries(server.account.login.env || {}))
      env[name] = source.startsWith('account.') ? server.account.files[source.slice(8)] : source;
    const result = await runService({file: asset.path, args: server.account.login.arguments || [],
      cwd: dirname(asset.path), env, wait: 'close'});
    if (result.error) return 'failed';
    return exitState(result.code, server.account.login.exit || {0: 'completed'});
  }
  if (server.account.commands?.login) {
    const result = await accountCommand(server, context, server.account.commands.login);
    return exitState(result.code, server.account.loginExit || {0: 'completed', '*': 'cancelled'});
  }
  if (server.adapter) {
    const selected = await adapter(server.adapter);
    if (selected.account) return await selected.account({server, operation: 'login', context: contextOf(context.config, server)});
  }
  return 'failed';
}
async function logoutAccount(server, context) {
  if (server.account.logout?.remove) {
    const file = server.account.files?.[server.account.logout.remove];
    if (file && existsSync(file)) unlinkSync(file);
    return 'required';
  }
  if (server.account.commands?.logout) {
    const result = await accountCommand(server, context, server.account.commands.logout);
    return result.code === 0 ? 'required' : 'offline';
  }
  if (server.adapter) {
    const selected = await adapter(server.adapter);
    if (selected.account) return await selected.account({server, operation: 'logout', context: contextOf(context.config, server)});
  }
  return 'failed';
}
async function account(request, config) {
  const server = config.servers?.[request.server], operation = request.operation;
  if (!server?.account || !['check', 'login', 'logout'].includes(operation)) return reply({ok: false, ...accountReport('failed')}, 1);
  const probe = config.probe;
  try {
    if (!probe || readFileSync(probe.path, 'ascii').trim() !== probe.value) return reply({ok: true, ...accountReport('offline')}, 1);
  } catch { return reply({ok: true, ...accountReport('offline')}, 1); }
  const context = {home: config.home, config};
  let state, initial, loginStarted = false;
  try {
    if (operation === 'logout') state = await logoutAccount(server, context);
    else if (operation === 'login') {
      initial = await checkAccount(server, context);
      if (initial === 'ready' || initial !== 'required') state = initial;
      else { loginStarted = true; const logged = await loginAccount(server, context);
        state = logged === 'completed' ? await checkAccount(server, context) : logged; }
    } else state = await checkAccount(server, context);
  } catch { state = 'offline'; }
  const report = accountReport(state), failed = state === 'offline' || state === 'failed', payload = {ok: !failed, ...report};
  if (initial) { payload.initial = initial; payload.loginStarted = loginStarted; }
  return reply(payload, failed ? 1 : 0);
}
async function main() {
  if (process.argv.includes('--session')) return sessionMain();
  let document;
  try {
    const chunks = [];
    for await (const chunk of process.stdin) chunks.push(chunk);
    document = JSON.parse(Buffer.concat(chunks).toString('utf8'));
  } catch { return reply({ok: false, code: 'invalid_request'}, 1); }
  const config = document.config || {}, request = document.request || {};
  try {
    if (request.action === 'query') return await query(request, config);
    if (request.action === 'list') return await list(request, config);
    if (request.action === 'account') return await account(request, config);
    return reply({ok: false, code: 'invalid_request'}, 1);
  } catch { return reply({ok: false, code: request.action === 'query' ? 'M04' : 'invalid_request'}, 1); }
}
await main();
