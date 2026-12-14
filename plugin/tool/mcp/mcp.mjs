import {readFileSync} from 'node:fs';
import {join} from 'node:path';
import {Client} from '@modelcontextprotocol/sdk/client/index.js';
import {Worker} from 'node:worker_threads';
import {StdioServerTransport} from '@modelcontextprotocol/sdk/server/stdio.js';
import {getDefaultEnvironment} from '@modelcontextprotocol/sdk/client/stdio.js';
import {StreamableHTTPClientTransport} from '@modelcontextprotocol/sdk/client/streamableHttp.js';
import {contentPictures} from './media.mjs';

const adapters = new Map();
async function adapter(name) {
  if (!adapters.has(name)) adapters.set(name, (await import('./adapters/' + name + '.mjs')).default);
  return adapters.get(name);
}

// Windows restricted tokens cannot create Node's named child-process pipes.
// The SDK's stream codec is bidirectional. Give it the worker's reversed streams.
function workerTransport(home, launch) {
  const environment = {...getDefaultEnvironment()};
  for (const [name, source] of Object.entries(launch.environment || {})) environment[name] = source;
  const worker = new Worker(join(home, 'node_modules', launch.module, launch.entry || 'dist/index.js'), {
    argv: launch.arguments || [], stdin: true, stdout: true, stderr: true,
    env: environment, execArgv: []
  });
  worker.stderr.resume();
  const transport = new StdioServerTransport(worker.stdout, worker.stdin);
  worker.once('error', () => {});
  worker.once('exit', () => transport.close());
  return {transport, dispose: () => worker.terminate()};
}

class MissingKey extends Error {}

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

async function openSession(server, context) {
  const key = resolveKey(server);
  const scoped = {...context, key};
  if (server.adapter) {
    const selected = await adapter(server.adapter);
    if (selected.open) return selected.open({server, declaration: server, context: scoped});
  }
  const launch = server.launch;
  if (!launch) throw Error('missing launch');
  if (launch.type === 'worker') {
    if (key && !key.environment) throw Error('worker key must be an environment variable');
    const environment = {};
    for (const [name, source] of Object.entries(launch.environment || {})) {
      environment[name] = source.startsWith('account.') ? server.account.files[source.slice(8)] : source;
    }
    if (key?.environment) environment[key.environment.name] = key.environment.value;
    return workerTransport(context.home, {...launch, environment});
  }
  if (launch.type === 'http') {
    if (key && !key.header) throw Error('http key must be a request header');
    return httpTransport(launch.url, key ? {[key.header.name]: key.header.value} : {});
  }
  throw Error('unknown launch');
}

async function connect(server, context) {
  const client = new Client({name: 'reduction', version: '1.0.0'});
  let session;
  const options = {timeout: 15000, signal: AbortSignal.timeout(30000)};
  try {
    session = await openSession(server, context);
    await client.connect(session.transport, options);
    const available = [];
    let cursor;
    do {
      const page = await client.listTools({cursor}, options);
      available.push(...page.tools.filter(tool => server.methods.includes(tool.name)));
      cursor = page.nextCursor;
    } while (cursor && !options.signal.aborted);
    return {client, session, available, options};
  } catch (error) {
    if (session?.transport?.sessionId) await session.transport.terminateSession().catch(() => {});
    await client.close().catch(() => {});
    await session?.dispose?.();
    throw error;
  }
}

async function close(session) {
  if (session?.session?.transport?.sessionId) await session.session.transport.terminateSession().catch(() => {});
  await session?.client?.close().catch(() => {});
  await session?.session?.dispose?.();
}

function reply(value, code = 0) {
  process.stdout.write(JSON.stringify(value) + '\n');
  process.exitCode = code;
}

async function query(request, config) {
  const server = config.servers?.[request.server];
  const events = [];
  if (!server || !request.method || !server.methods?.includes(request.method)) {
    return reply({ok: false, events: ['M03'], code: 'M03'}, 1);
  }
  let connected;
  let failure = 'M04';
  try {
    connected = await connect(server, {home: config.home, config});
    if (!connected.available.some(tool => tool.name === request.method)) throw Error('missing tool');
    events.push('M01');
    failure = 'M05';
    const modelArgs = {...(server.defaults?.[request.method] || {}), ...(request.arguments || {})};
    const args = {...modelArgs};
    for (const key of server.localArguments?.[request.method] || []) delete args[key];
    const result = await connected.client.callTool({name: request.method, arguments: args}, undefined, connected.options);
    const selected = server.adapter ? await adapter(server.adapter) : null;
    let output = {pictures: contentPictures(result.content), textSuffix: ''};
    if (selected?.result) {
      output = await selected.result({
        server, declaration: server, method: request.method, arguments: modelArgs,
        content: result.content || [], context: {home: config.home, config}
      });
    }
    let text = (result.content || []).filter(item => item.type === 'text').map(item => item.text).join('\n');
    const pictures = output.pictures || [];
    if (result.isError || (!text && pictures.length === 0)) throw Error('empty result');
    text = text.slice(0, 32000) + (text.length > 32000 ? '\n[内容已截断]' : '') + (output.textSuffix || '');
    events.push('M02');
    return reply({ok: true, events, text, pictures});
  } catch (error) {
    if (error instanceof MissingKey) return reply({ok: false, events: [...events, 'M06'], code: 'M06'}, 1);
    return reply({ok: false, events: [...events, failure], code: failure}, 1);
  } finally {
    await close(connected);
  }
}

async function list(request, config) {
  const server = config.servers?.[request.server];
  if (!server) return reply({ok: false, code: 'M03'}, 1);
  let connected;
  try {
    connected = await connect(server, {home: config.home, config});
    return reply({ok: true, tools: connected.available.map(({name, inputSchema}) => ({name, inputSchema}))});
  } catch (error) {
    return reply({ok: false, code: error instanceof MissingKey ? 'M06' : 'M04'}, 1);
  } finally {
    await close(connected);
  }
}

async function account(request, config) {
  const server = config.servers?.[request.server];
  if (!server?.account) return reply({ok: false, state: 'failed'}, 1);
  const operation = request.operation;
  if (!['check', 'login', 'logout'].includes(operation)) return reply({ok: false, state: 'failed'}, 1);
  const probe = config.probe;
  try {
    if (!probe || readFileSync(probe.path, 'ascii').trim() !== probe.value) return reply({ok: true, state: 'offline'}, 1);
  } catch {
    return reply({ok: true, state: 'offline'}, 1);
  }
  if (server.account.mode === 'connection') {
    if (operation !== 'check') return reply({ok: false, state: 'failed'}, 1);
    let connected;
    try {
      connected = await connect(server, {home: config.home, config});
      return reply({ok: true, state: 'ready'});
    } catch {
      return reply({ok: true, state: 'offline'}, 1);
    } finally {
      await close(connected);
    }
  }
  if (!server.adapter) return reply({ok: false, state: 'failed'}, 1);
  try {
    const selected = await adapter(server.adapter);
    if (!selected.account) return reply({ok: false, state: 'failed'}, 1);
    const state = await selected.account({server, declaration: server, operation, context: {home: config.home, config}});
    const known = ['ready', 'offline', 'required', 'completed', 'cancelled', 'failed', 'changed'];
    const value = known.includes(state) ? state : 'offline';
    return reply({ok: value !== 'offline' && value !== 'failed', state: value}, value === 'offline' || value === 'failed' ? 1 : 0);
  } catch {
    return reply({ok: true, state: 'offline'}, 1);
  }
}

async function main() {
  let document;
  try {
    const chunks = [];
    for await (const chunk of process.stdin) chunks.push(chunk);
    document = JSON.parse(Buffer.concat(chunks).toString('utf8'));
  } catch {
    return reply({ok: false, code: 'invalid_request'}, 1);
  }
  const config = document.config || {};
  const request = document.request || {};
  try {
    if (request.action === 'query') return await query(request, config);
    if (request.action === 'list') return await list(request, config);
    if (request.action === 'account') return await account(request, config);
    return reply({ok: false, code: 'invalid_request'}, 1);
  } catch {
    return reply({ok: false, code: request.action === 'query' ? 'M04' : 'invalid_request'}, 1);
  }
}

await main();
