import {existsSync, readFileSync, unlinkSync} from 'node:fs';
import {join} from 'node:path';
import {Client} from '@modelcontextprotocol/sdk/client/index.js';
import {spawn} from 'node:child_process';
import {createServer} from 'node:net';
import {randomBytes,createHash} from 'node:crypto';
import {setTimeout as pause} from 'node:timers/promises';
import {Worker} from 'node:worker_threads';
import {StdioServerTransport} from '@modelcontextprotocol/sdk/server/stdio.js';
import {getDefaultEnvironment} from '@modelcontextprotocol/sdk/client/stdio.js';
import {StreamableHTTPClientTransport} from '@modelcontextprotocol/sdk/client/streamableHttp.js';

const home = import.meta.dirname;
const accounts = join(process.env.USERPROFILE || process.env.HOME,'.reduction-mcp-accounts');
const cookies = join(accounts,'xhs','cookies.json');
const mailEnv = {
  MS365_MCP_TOKEN_CACHE_PATH:join(accounts,'outlook','cache.json'),
  MS365_MCP_SELECTED_ACCOUNT_PATH:join(accounts,'outlook','account.json')
};
// Windows restricted tokens cannot create Node's named child-process pipes.
// The SDK's stream codec is bidirectional. Give it the worker's reversed streams.
function local(pkg, argv=[],env={}) {
  return () => {
    const worker = new Worker(join(import.meta.dirname,'node_modules',pkg,'dist','index.js'), {
      argv, stdin:true, stdout:true, stderr:true, env:{...getDefaultEnvironment(),...env}, execArgv:[]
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
const mailArgs = ['--read-only','--enabled-tools','^('+servers.outlook.tools.join('|')+')$'];
const open = {
  demo:local('@modelcontextprotocol/server-everything'),
  outlook:local('@softeria/ms-365-mcp-server',mailArgs,mailEnv),
  async xhs() {
    // Each call owns its loopback service. No persistent listener or token on disk.
    const cwd = join(home,'xhs');
    const binary = join(cwd,'xiaohongshu-mcp-windows-amd64.exe');
    if (createHash('sha256').update(readFileSync(binary)).digest('hex') !==
        'b687e45f5368c419b8657f93e3247bbec49cd6b11a71c6629b128365f53e54b2') throw Error();
    const listener = createServer();
    await new Promise((resolve,reject)=>listener.once('error',reject).listen(0,'127.0.0.1',resolve));
    const {port} = listener.address();
    await new Promise(resolve=>listener.close(resolve));
    const token = randomBytes(32).toString('hex');
    const child = spawn(binary,['-port','127.0.0.1:'+port],{
      cwd,stdio:'ignore',windowsHide:true,env:{...getDefaultEnvironment(),AUTH_TOKEN:token,COOKIES_PATH:cookies}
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
          const headers={Authorization:'Bearer '+token};
          const status=async()=>{
            const res=await fetch('http://127.0.0.1:'+port+'/api/v1/login/status',
              {headers,redirect:'error',signal:AbortSignal.timeout(25000)});
            if(!res.ok) return 'offline';
            const {data,success}=await res.json();
            if(!success || typeof data?.is_logged_in!=='boolean') return 'offline';
            return data.is_logged_in?'ready':'required';
          };
          return {...http(port,headers),status,dispose};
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
// Only return coarse evidence. Login pages, token caches and provider output stay local.
async function account(id,action) {
  if (!['check','login','logout'].includes(action)) return 'failed';
  if (readFileSync(join(accounts,'probe'),'ascii').trim()!=='account-isolation') return 'offline';
  if (id==='xhs') {
    if(action==='logout') {
      if(existsSync(cookies)) unlinkSync(cookies);
      return 'required';
    }
    if(action==='check') {
      if(!existsSync(cookies)) return 'required';
      const session=await open.xhs();
      try {return await session.status();} finally {await session.dispose();}
    }
    const cwd=join(accounts,'xhs');
    const binary=join(home,'xhs','xiaohongshu-login-windows-amd64.exe');
    if(createHash('sha256').update(readFileSync(binary)).digest('hex')!==
        'd1038eca3624c9b308dc65eb25ccba5c047d7346613a54c52463e61dcd4f13a1') return 'failed';
    const child=spawn(binary,[],{cwd,stdio:'ignore',windowsHide:true,
      env:{...getDefaultEnvironment(),COOKIES_PATH:cookies}});
    return await new Promise(resolve=>{
      child.once('error',()=>resolve('failed'));
      child.once('close',code=>resolve(code===0?'completed':code===2?'failed':'cancelled'));
    });
  }
  if(id==='outlook') {
    if(action==='check'&&!existsSync(mailEnv.MS365_MCP_TOKEN_CACHE_PATH)) return 'required';
    const flags=action==='login'?['--login','--auth-browser']:action==='check'?['--verify-login']:['--logout'];
    const child=spawn(process.execPath,[join(home,'node_modules/@softeria/ms-365-mcp-server/dist/index.js'),...mailArgs,...flags],
      {cwd:join(accounts,'outlook'),windowsHide:true,stdio:['ignore','pipe','ignore'],env:{...getDefaultEnvironment(),...mailEnv}});
    let output='';
    child.stdout.on('data',chunk=>{ if(output.length<65536) output+=chunk; });
    const code=await new Promise((resolve,reject)=>{child.once('error',reject);child.once('close',resolve);});
    if(code!==0) return action==='login'?'cancelled':'offline';
    if(action!=='check') return action==='login'?'completed':'required';
    const status=JSON.parse(output);
    return status.success?'ready':/no token|interaction_required|invalid_grant|not logged/i.test(status.message)?'required':'offline';
  }
  return 'failed';
}

const [id, name, ...args] = process.argv.slice(2);
const emit = code => console.error(code);
async function query() {
  if (!id) {
    for (const [key, server] of Object.entries(servers))
      console.log(key, enabled(key) ? 'on' : 'off', server.tools.join(' '));
    return;
  }
  if (name?.startsWith('@') && ['xhs','outlook'].includes(id)) {
    if(name!=='@logout'&&!enabled(id)) return console.log('disabled');
    return console.log(await account(id,name.slice(1)).catch(()=>'offline'));
  }
  if (!Object.hasOwn(servers,id) || !enabled(id) || (name && !(name==='@check' && id==='rss') && !servers[id].tools.includes(name))) {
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
    if (!available.some(tool=>!name || name==='@check' || tool.name===name) || !enabled(id)) throw Error();
    emit('M01');
    failure = 'M05';
    if (name==='@check' && id==='rss') {
      console.log('ready');
    } else if (!name) {
      console.log(JSON.stringify(available.map(({name,inputSchema})=>({name,inputSchema}))));
    } else {
      const input = args[0] === '-' ? await process.stdin.toArray().then(parts=>Buffer.concat(parts).toString()) : args.join(' ');
      const params=JSON.parse(input || '{}');
      const first=id==='xhs' && name==='get_feed_detail' ? params.picture_start ?? 1 : 1;
      if (id==='xhs' && name==='get_feed_detail') delete params.picture_start;
      const result = await client.callTool({name,arguments:params},undefined,options);
      const text = result.content?.filter(item=>item.type==='text').map(item=>item.text).join('\n');
      const media = process.env.REDUCTION_TOOL_MEDIA==='1';
      if (result.isError || (!text && !(media && result.content?.some(item=>item.type==='image'))) || !enabled(id)) {
        if (result.isError && /未登录|请先登录|登录过期|interaction_required|invalid_grant|not logged in/i.test(text||'')) failure='AUTH_REQUIRED';
        throw Error();
      }
      const body=text.slice(0,32000) + (text.length>32000 ? '\n[内容已截断]' : '');
      if (!media) console.log(body);
      else {
        const {mediaReply}=await import('./media.mjs');
        const reply=await mediaReply(id,name,result.content,body,first);
        if (!enabled(id)) throw Error();
        console.log(reply);
      }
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
