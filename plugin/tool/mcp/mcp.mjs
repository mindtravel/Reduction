import {existsSync, readFileSync} from 'node:fs';
import {join} from 'node:path';
import {Client} from '@modelcontextprotocol/sdk/client/index.js';
import {spawn} from 'node:child_process';
import {randomBytes,randomInt,createHash} from 'node:crypto';
import {setTimeout as pause} from 'node:timers/promises';
import {Worker} from 'node:worker_threads';
import {StdioServerTransport} from '@modelcontextprotocol/sdk/server/stdio.js';
import {getDefaultEnvironment} from '@modelcontextprotocol/sdk/client/stdio.js';
import {StreamableHTTPClientTransport} from '@modelcontextprotocol/sdk/client/streamableHttp.js';

const home = import.meta.dirname;
// Windows restricted tokens cannot create Node's named child-process pipes.
// The SDK's stream codec is bidirectional. Give it the worker's reversed streams.
function local(pkg, argv=[]) {
  return () => {
    const worker = new Worker(join(import.meta.dirname,'node_modules',pkg,'dist','index.js'), {
      argv, stdin:true, stdout:true, stderr:true, env:getDefaultEnvironment(), execArgv:[]
    });
    worker.stderr.resume();
    const transport = new StdioServerTransport(worker.stdout,worker.stdin);
    worker.once('error',()=>{}); // exit also fires on startup errors
    worker.once('exit',()=>transport.close());
    return {transport, dispose:()=>worker.terminate()};
  };
}
const http = (port,headers) => ({transport:new StreamableHTTPClientTransport(
  new URL('http://127.0.0.1:' + port + '/mcp'), {
    requestInit:{redirect:'error',headers}, fetch:(url,init)=>fetch(url,{...init,redirect:'error',
      signal:AbortSignal.any([AbortSignal.timeout(20000), ...(init.signal ? [init.signal] : [])])})
  }
)});
const read = path => JSON.parse(readFileSync(path,'utf8').replace(/^\uFEFF/,''));
const catalog = read(join(home,'tool-catalog.json')).filter(plugin=>plugin.mcp);
const servers = Object.fromEntries(catalog.map(plugin=>[
  plugin.id.slice(4),{plugin,tools:Object.values(plugin.mcp).map(item=>item.method)}
]));
const open = {
  demo:local('@modelcontextprotocol/server-everything'),
  outlook:local('@softeria/ms-365-mcp-server',['--read-only','--enabled-tools','^('+servers.outlook.tools.join('|')+')$']),
  async xhs() {
    // Each call owns its loopback service. No persistent listener or token on disk.
    const cwd = join(home,'xhs');
    const binary = join(cwd,'xiaohongshu-mcp-windows-amd64.exe');
    if (createHash('sha256').update(readFileSync(binary)).digest('hex') !==
        'b687e45f5368c419b8657f93e3247bbec49cd6b11a71c6629b128365f53e54b2') throw Error();
    const port = randomInt(49152,65536);
    const token = randomBytes(32).toString('hex');
    const child = spawn(binary,['-port','127.0.0.1:'+port],{
      cwd,stdio:'ignore',windowsHide:true,env:{...getDefaultEnvironment(),AUTH_TOKEN:token}
    });
    const closed = new Promise(resolve=>child.once('close',resolve));
    child.on('error',()=>{});
    const dispose = async()=>{ child.kill(); await closed; };
    try {
      for (let attempt=0; attempt<60 && child.exitCode===null; attempt++) {
        await pause(100);
        const ready = await fetch('http://127.0.0.1:'+port+'/',{
          redirect:'error',signal:AbortSignal.timeout(500)
        }).catch(()=>null);
        if (ready && child.exitCode===null) {
          await ready.body?.cancel();
          return {...http(port,{Authorization:'Bearer '+token}),dispose};
        }
      }
      throw Error();
    } catch (error) { await dispose(); throw error; }
  },
  rss:()=>http(3333)
};
// A manual invocation observes the desktop's existing plugin preferences too.
function enabled(id) {
  try {
    const {ConfigDir} = read(join(process.env.LOCALAPPDATA,'Reduction-beta','installation.json'));
    const path = join(ConfigDir,'tool-plugins.json');
    const overrides = existsSync(path) ? read(path) : [];
    const {plugin} = servers[id];
    return Array.isArray(overrides) && overrides.includes(plugin.id) === !!plugin.optIn;
  } catch { return false; }
}
const [id, name, ...args] = process.argv.slice(2);
const emit = code => console.error(code);
async function query() {
  if (!id) {
    for (const [key, server] of Object.entries(servers))
      console.log(key, enabled(key) ? 'on' : 'off', server.tools.join(' '));
    return;
  }
  if (!Object.hasOwn(servers,id) || !enabled(id) || (name && !servers[id].tools.includes(name))) {
    emit('M03');
    process.exitCode = 1;
    return;
  }
  const client = new Client({name:'reduction',version:'1.0.0'});
  let session;
  const options = {timeout:15000, signal:AbortSignal.timeout(30000)};
  let failure = 'M04';
  try {
    process.chdir(import.meta.dirname);
    session = await open[id]();
    await client.connect(session.transport,options);
    const available = [];
    let cursor;
    do {
      const page = await client.listTools({cursor},options);
      available.push(...page.tools.filter(t=>servers[id].tools.includes(t.name)));
      cursor = page.nextCursor;
    } while (cursor && !options.signal.aborted);
    if (!available.some(tool=>!name || tool.name===name) || !enabled(id)) throw Error();
    emit('M01');
    failure = 'M05';
    if (!name) {
      console.log(JSON.stringify(available.map(({name,inputSchema})=>({name,inputSchema}))));
    } else {
      const input = args[0] === '-' ? await process.stdin.toArray().then(parts=>Buffer.concat(parts).toString()) : args.join(' ');
      const result = await client.callTool({name,arguments:JSON.parse(input || '{}')},undefined,options);
      const text = result.content?.filter(item=>item.type==='text').map(item=>item.text).join('\n');
      if (result.isError || !text || !enabled(id)) throw Error();
      console.log(text.slice(0,32000) + (text.length>32000 ? '\n[内容已截断]' : ''));
    }
    emit('M02');
  } catch {
    emit(failure);
    process.exitCode = 1;
  } finally {
    if (session?.transport.sessionId) await session.transport.terminateSession().catch(()=>{});
    await client.close().catch(()=>{});
    await session?.dispose?.();
  }
}
await query();
