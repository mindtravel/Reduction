import {existsSync, readFileSync} from 'node:fs';
import {join} from 'node:path';
import {Client} from '@modelcontextprotocol/sdk/client/index.js';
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
const http = (port,headers) => () => ({transport:new StreamableHTTPClientTransport(
  new URL('http://127.0.0.1:' + port + '/mcp'), {
    requestInit:{redirect:'error',headers:headers?.()}, fetch:(url,init)=>fetch(url,{...init,redirect:'error',
      signal:AbortSignal.any([AbortSignal.timeout(20000), ...(init.signal ? [init.signal] : [])])})
  }
)});
const mail = ['list-mail-messages','get-mail-message'];
const servers = {
  demo:{open:local('@modelcontextprotocol/server-everything'), tools:['echo']},
  outlook:{open:local('@softeria/ms-365-mcp-server',['--read-only','--enabled-tools','^('+mail.join('|')+')$']), tools:mail},
  xhs:{open:http(18060,()=>({Authorization:'Bearer '+readFileSync(join(home,'xhs.on'),'utf8').trim()})), tools:['list_feeds','search_feeds','get_feed_detail']},
  rss:{open:http(3333), tools:['get_latest_rss','search_rss']}
};
const enabled = id => existsSync(join(home,id+'.on'));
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
    session = servers[id].open();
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
