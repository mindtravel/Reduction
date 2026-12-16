import assert from 'node:assert/strict';
import {spawn, spawnSync} from 'node:child_process';
import {once} from 'node:events';
import {chmodSync, cpSync, existsSync, mkdirSync, readFileSync, symlinkSync, mkdtempSync, rmSync, writeFileSync} from 'node:fs';
import {tmpdir} from 'node:os';
import {dirname, join} from 'node:path';
import {fileURLToPath, pathToFileURL} from 'node:url';
import {readDocumentedMachine} from '../../../support/model/documented-machine.mjs';

const root = new URL('../../../../../', import.meta.url);
const {machine} = await readDocumentedMachine(new URL('docs/plugin/tool/mcp.md', root), {
  section:'一次查询', labels:{
    M01:'已安装且服务列出该工具', M02:'收到工具结果', M03:'未安装或超出清单',
    M04:'无法发现工具', M05:'调用失败', M06:'服务需要密钥但未填写',
    M07:'本机程序不存在或起不来'
  }
});
const {machine: localProgram} = await readDocumentedMachine(new URL('docs/plugin/tool/mcp.md', root), {
  section:'本机程序作为 MCP 服务', labels:{
    P01:'清单声明的相对路径是可执行文件', P02:'任务首次调用并成功连接',
    P03:'程序缺失、不能执行或启动失败', P04:'同一任务再次调用复用连接',
    P05:'任务结束或取消，进程树退出'
  }
});
const {machine: structuredResult} = await readDocumentedMachine(new URL('docs/plugin/tool/mcp.md', root), {
  section:'结构化结果', labels:{F01:'未声明，只返回文字和图片', F02:'已声明且服务返回 structuredContent，附在文字后'}
});
const sourceDir = fileURLToPath(new URL('plugin/tool/mcp', root));
const dir = mkdtempSync(join(tmpdir(), 'reduction-mcp-'));
const cli = join(dir,'mcp.mjs');
try {
  cpSync(sourceDir, dir, {
    recursive:true,
    filter: source => !source.includes('node_modules') && !source.endsWith('package-lock.json')
  });
  const modules = join(dir,'node_modules','@modelcontextprotocol');
  mkdirSync(modules,{recursive:true});
  for (const pkg of ['sdk','server-everything'])
    symlinkSync(join(sourceDir,'node_modules','@modelcontextprotocol',pkg),join(modules,pkg),'junction');
  const provider = join(dir,'node_modules','@softeria');
  symlinkSync(join(sourceDir,'node_modules','@softeria'),provider,'junction');

  const probe = join(dir,'accounts','probe');
  mkdirSync(dirname(probe),{recursive:true});
  writeFileSync(probe,'account-isolation');
  const catalog = JSON.parse(await (await import('node:fs/promises')).readFile(
    new URL('plugin/standard/ui/resources/plugins/tool-catalog.json',root),'utf8'));
  const servers = {};
  for (const plugin of catalog.filter(item => item.mcpServer)) {
    const id = plugin.id.slice(4);
    const declaration = structuredClone(plugin.mcpServer);
    declaration.id = id;
    if (declaration.account) {
      declaration.account.dir = join(dir,'accounts',id);
      declaration.account.files = Object.fromEntries(Object.entries(declaration.account.files || {})
        .map(([key, name]) => [key, join(declaration.account.dir, name)]));
    }
    if (declaration.assets) {
      declaration.assets = Object.fromEntries(declaration.assets.map(asset =>
        [asset.name, {...asset, path:join(dir,asset.file)}]));
    }
    servers[id] = declaration;
  }
  servers.keyed = {id:'keyed', methods:['check'], launch:{type:'http', url:'http://127.0.0.1:9/mcp'},
    key:{header:'Authorization', format:'Bearer {key}', path:join(dir,'accounts','keyed','key')}};
  const localDir = join(dir,'local-tools'); mkdirSync(localDir,{recursive:true});
  const program = join(localDir,'fake-mcp.mjs');
  const programLog = join(localDir,'events.log');
  const programPid = join(localDir,'service.pid');
  const programChild = join(localDir,'child.pid');
  writeFileSync(program, `#!${process.execPath}
import {appendFileSync, writeFileSync} from 'node:fs';
import {spawn} from 'node:child_process';
import {createInterface} from 'node:readline';
const log = ${JSON.stringify(programLog)};
const child = spawn(process.execPath, ['-e', 'setInterval(()=>{},1000)'], {stdio:'ignore'});
writeFileSync(${JSON.stringify(programPid)}, String(process.pid));
writeFileSync(${JSON.stringify(programChild)}, String(child.pid));
appendFileSync(log, JSON.stringify({kind:'open', pid:process.pid, child:child.pid}) + '\\n');
const stop = () => { try { child.kill(); } catch {} };
process.once('SIGTERM', () => process.exit(0));
const input = createInterface({input:process.stdin});
const write = value => process.stdout.write(JSON.stringify(value) + '\\n');
input.on('line', line => {
  let message; try { message = JSON.parse(line); } catch { return; }
  if (message.id === undefined) return;
  const reply = result => write({jsonrpc:'2.0', id:message.id, result});
  if (message.method === 'initialize') return reply({protocolVersion:message.params?.protocolVersion || '2025-03-26', capabilities:{tools:{}}, serverInfo:{name:'fake-local', version:'1'}});
  if (message.method === 'tools/list') return reply({tools:[{name:'ping', description:'ping local program', inputSchema:{type:'object', properties:{message:{type:'string'}}, required:['message'], additionalProperties:false}}]});
  if (message.method === 'tools/call') {
    appendFileSync(log, JSON.stringify({kind:'call', name:message.params.name, arguments:message.params.arguments, pid:process.pid, child:child.pid}) + '\\n');
    return reply({content:[{type:'text', text:'pong:' + message.params.arguments.message}], structuredContent:{message:message.params.arguments.message, service_pid:process.pid}, isError:false});
  }
  write({jsonrpc:'2.0', id:message.id, error:{code:-32601, message:'unknown'}});
});
input.on('close', () => { stop(); setTimeout(() => process.exit(0), 10); });
process.on('exit', stop);
`, 'utf8');
  chmodSync(program, 0o755);
  servers.local = {id:'local', methods:['ping'], launch:{type:'stdio', file:'local-tools/fake-mcp.mjs', arguments:[]}};
  servers['local-struct'] = {id:'local-struct', methods:['ping'], includeStructured:true, launch:{type:'stdio', file:'local-tools/fake-mcp.mjs', arguments:[]}};
  servers['local-missing'] = {id:'local-missing', methods:['ping'], launch:{type:'stdio', file:'local-tools/missing.exe', arguments:[]}};
  const config = {home:dir, probe:{path:probe,value:'account-isolation'}, servers};

  const png='iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII=';
  const {gallery} = await import(pathToFileURL(join(dir,'adapters','xhs.mjs')).href);
  const requests=[];
  const imageList=['http://sns-webpic-qc.xhscdn.com/1','https://127.0.0.1/private',
    'https://sns-webpic-qc.xhscdn.com.invalid/3','https://sns-webpic-qc.xhscdn.com/4',
    'https://sns-webpic-qc.xhscdn.com/5'].map(urlDefault=>({urlDefault}));
  const parts=[{type:'text',text:JSON.stringify({data:{note:{imageList}}})}];
  async function reply(content,first) {
    return gallery({method:'get_feed_detail',arguments:{picture_start:first},content,
      request:async (url,options)=>{
        assert.equal(options.redirect,'error');
        requests.push(url.href);
        if(url.pathname==='/4') throw Error('offline');
        return new Response(Buffer.from(png,'base64'));
      }});
  }
  const first=await reply(parts,1);
  assert.equal(first.pictures.length,1);
  assert.equal(first.pictures[0].base64,png);
  assert.match(first.textSuffix,/picture_start=5/);
  assert.deepEqual(requests,['https://sns-webpic-qc.xhscdn.com/1','https://sns-webpic-qc.xhscdn.com/4']);
  assert.equal((await reply(parts,5)).pictures[0].name,'配图 5');
  assert.equal((await reply([{type:'image',data:png}],1)).pictures.length,1);
  assert.equal((await reply([{type:'image',data:'aHRtbA=='}],1)).pictures.length,0);

  function invoke(payload) {
    const result = spawnSync(process.execPath, [cli], {
      input:JSON.stringify(payload), encoding:'utf8', timeout:35000,
      env:{...process.env,HOME:dir,USERPROFILE:dir,APPDATA:dir,LOCALAPPDATA:dir}
    });
    assert.ifError(result.error);
    return result;
  }
  const list = invoke({config,request:{action:'list',server:'outlook'}});
  assert.equal(list.status,0,list.stdout+list.stderr);
  const listed = JSON.parse(list.stdout.trim());
  assert.deepEqual(listed.tools.map(t=>t.name).sort(),['get-mail-message','list-mail-messages']);
  assert.ok(listed.tools.find(t=>t.name==='list-mail-messages').inputSchema.properties.select);

  const states={M01:'Ready',M02:'Done',M03:'Denied',M04:'Failed',M05:'Failed',M06:'Denied',M07:'Missing'};
  function run(server, method, input, expected, output='') {
    const result = invoke({config,request:{action:'query',server,method,arguments:input}});
    const lines=result.stdout.trim().split('\n');
    assert.equal(lines.length,1,'one JSON line on stdout: '+result.stdout);
    const reply=JSON.parse(lines[0]);
    assert.deepEqual(reply.events,expected,result.stdout+result.stderr);
    assert.equal(result.status, expected.at(-1)==='M02'?0:1);
    if (output) assert.equal(reply.text,output);
    return reply.events.map(event=>({event,state:states[event]}));
  }
  const traces = [
    run('demo','echo',{message:'你好 MCP'},['M01','M02'],'Echo: 你好 MCP'),
    run('demo','echo',{message:42},['M01','M05']),
    run('demo','get-sum',{},['M03']),
    run('../demo','echo',{},['M03']),
    run('outlook','send-mail',{},['M03']),
    run('keyed','check',{},['M06']),
    run('local','ping',{message:'local'},['M01','M02'],'pong:local'),
    run('local-missing','ping',{message:'missing'},['M07'])
  ];
  const unstructured = invoke({config, request:{action:'query', server:'local', method:'ping', arguments:{message:'plain'}}});
  assert.equal(unstructured.status, 0);
  assert.equal(JSON.parse(unstructured.stdout.trim()).text, 'pong:plain');
  const structured = invoke({config, request:{action:'query', server:'local-struct', method:'ping', arguments:{message:'struct'}}});
  assert.equal(structured.status, 0);
  const structuredText = JSON.parse(structured.stdout.trim()).text;
  assert.ok(structuredText.startsWith('pong:struct\n{'));
  assert.deepEqual(JSON.parse(structuredText.slice(structuredText.indexOf('{'))).message, 'struct');
  structuredResult.verifyCoverage([
    [{event:'F01',state:'TextOnly'}],
    [{event:'F02',state:'Structured'}]
  ]);
  assert.throws(()=>structuredResult.verifyTrace([{event:'F02',state:'TextOnly'}]), /F02/);
  // Broken installation in a disposable copy, never touch a user's HTTP services.
  rmSync(join(modules,'server-everything'),{recursive:true,force:true});
  traces.push(run('demo','echo',{},['M04']));
  machine.verifyCoverage(traces);
  assert.throws(()=>machine.verifyTrace([{event:'M03',state:'Done'}]), /M03/);
  assert.throws(()=>machine.verifyTrace([{event:'M07',state:'Denied'}]), /M07/);

  const alive = pid => { try { process.kill(pid, 0); return true; } catch { return false; } };
  const waitGone = async pid => {
    const deadline = Date.now() + 3000;
    while (alive(pid) && Date.now() < deadline) await new Promise(resolve => setTimeout(resolve, 20));
    return !alive(pid);
  };
  const servicePid = Number(readFileSync(programPid, 'utf8'));
  const childPid = Number(readFileSync(programChild, 'utf8'));
  assert.equal(await waitGone(servicePid), true, 'local service exited after the one-shot query');
  assert.equal(await waitGone(childPid), true, 'local service child exited after the one-shot query');
  const localTraces = [[{event:'P01',state:'Ready'},{event:'P02',state:'Open'},{event:'P05',state:'Closed'}]];
  const callsAfterOneShot = readFileSync(programLog,'utf8').trim().split('\n').map(JSON.parse)
    .filter(event => event.kind === 'call' && event.arguments?.message === 'local');
  assert.equal(callsAfterOneShot.length, 1);

  rmSync(programPid); rmSync(programChild); rmSync(programLog);
  const session = spawn(process.execPath, [cli, '--session'], {
    env:{...process.env, HOME:dir, USERPROFILE:dir, APPDATA:dir, LOCALAPPDATA:dir},
    stdio:['pipe','pipe','pipe']
  });
  let sessionOut = '';
  session.stdout.on('data', part => sessionOut += part);
  const sessionReply = async (id, request) => {
    session.stdin.write(JSON.stringify({id, config, request}) + '\n');
    const deadline = Date.now() + 15000;
    while (Date.now() < deadline) {
      const lines = sessionOut.trim().split('\n').filter(Boolean);
      const found = lines.map(line => { try { return JSON.parse(line); } catch { return null; } }).find(row => row?.id === id);
      if (found) return found;
      await new Promise(resolve => setTimeout(resolve, 10));
    }
    throw Error('session did not answer request ' + id);
  };
  const sessionFirst = await sessionReply(1, {action:'query', server:'local', method:'ping', arguments:{message:'one'}});
  assert.equal(sessionFirst.ok, true);
  assert.equal(sessionFirst.text, 'pong:one');
  const sessionSecond = await sessionReply(2, {action:'query', server:'local', method:'ping', arguments:{message:'two'}});
  assert.equal(sessionSecond.ok, true);
  assert.equal(sessionSecond.text, 'pong:two');
  const opened = readFileSync(programLog,'utf8').trim().split('\n').map(JSON.parse);
  assert.equal(opened.filter(event => event.kind === 'open').length, 1, 'one local program process for both calls');
  const sessionPid = Number(readFileSync(programPid, 'utf8'));
  const sessionChild = Number(readFileSync(programChild, 'utf8'));
  assert.equal(await waitGone(sessionPid), false, 'service must not exit while the task session is open');
  session.stdin.write(JSON.stringify({id:3, config, request:{action:'close'}}) + '\n');
  const [code] = await once(session, 'close');
  assert.equal(code, 0);
  assert.equal(await waitGone(sessionPid), true, 'local service exited when the task closed');
  assert.equal(await waitGone(sessionChild), true, 'local service child exited when the task closed');
  localTraces.push([{event:'P01',state:'Ready'},{event:'P02',state:'Open'},{event:'P04',state:'Open'},{event:'P05',state:'Closed'}]);
  const missing = await invoke({config, request:{action:'query', server:'local-missing', method:'ping', arguments:{message:'x'}}});
  assert.equal(missing.status, 1);
  assert.deepEqual(JSON.parse(missing.stdout.trim()).events, ['M07']);
  rmSync(program);
  const gone = await invoke({config, request:{action:'query', server:'local', method:'ping', arguments:{message:'x'}}});
  assert.equal(gone.status, 1);
  assert.deepEqual(JSON.parse(gone.stdout.trim()).events, ['M07']);
  localTraces.push([{event:'P01',state:'Ready'},{event:'P03',state:'Missing'}]);
  localProgram.verifyCoverage(localTraces);
  assert.throws(()=>localProgram.verifyTrace([{event:'P03',state:'Ready'}]), /P03/);
  console.log('M01–M07 and P01–P05 passed');
} finally {
  rmSync(dir,{recursive:true,force:true});
}
