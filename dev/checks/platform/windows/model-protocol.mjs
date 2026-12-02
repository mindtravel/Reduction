import {repositoryRoot} from '../../support/repository.cjs';
// Run against a built desktop distribution with JAVA_HOME and optionally REDUCTION_TEST_LIBRARY.
import assert from 'node:assert/strict';
import { spawn } from 'node:child_process';
import { once } from 'node:events';
import fs from 'node:fs/promises';
import http from 'node:http';
import net from 'node:net';
import os from 'node:os';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { setTimeout as delay } from 'node:timers/promises';

const repo = repositoryRoot(import.meta.url);
const profile = await fs.mkdtemp(path.join(os.tmpdir(), 'reduction-harness-v1-'));
const library = process.env.REDUCTION_TEST_LIBRARY || path.join(repo, 'platform/windows/build/install/reduction/lib');
const java = process.env.REDUCTION_TEST_JAVA || (process.env.JAVA_HOME ?
  path.join(process.env.JAVA_HOME, 'bin', process.platform === 'win32' ? 'java.exe' : 'java') : 'java');
const schema = {
  type: 'object', additionalProperties: false, properties: { entries: { type: 'array', minItems: 1,
    items: { anyOf: [{ type: 'string', pattern: '^文' }, { type: 'object', required: ['fraction'],
      properties: { fraction: {type: ['number','null'], minimum: 0.125} }, additionalProperties: false }] } } },
  required: ['entries'], 'x-plugin-meta': { revision: 3, labels: ['资料', 'original'] }
};
const name = 'lookup_external_fixture';
const fn = { name, description: '查找临时资料', strict: true, parameters: schema };
const nested = { type: 'function', function: fn };
const flat = { type: 'function', ...fn };
const args = JSON.stringify({ entries: ['文献', { fraction: 0.375 }] });
const observed = [];
const mock = http.createServer(async (req, res) => {
  try {
    const chunks = [];
    for await (const chunk of req) chunks.push(chunk);
    const packet = JSON.parse(Buffer.concat(chunks).toString('utf8'));
    const route = req.url.split('/')[1];
    assert(['deepseek','dsh'].includes(route));
    assert.equal(req.url, '/' + route + '/v1/chat/completions');
    assert.equal(req.headers.authorization, 'Bearer fixture-' + route);
    observed.push({ route, packet });
    const badCall = packet.messages.at(-1)?.content === 'undeclared action';
    const second = packet.messages.some(message => message.role === 'tool');
    res.writeHead(200, {'Content-Type': 'text/event-stream'});
    const send = (delta, finish_reason=null) => res.write('data: '+JSON.stringify({choices:[{index:0,delta,finish_reason}]})+'\n\n');
    if (badCall || !second) {
      send({reasoning_content:'synthetic-'+route+'-'});
      send({reasoning_content:'continuation'});
      const id = 'call-'+route;
      const stop = Math.floor(args.length / 2);
      send({tool_calls:[{index:0,id,type:'function',function:{name:badCall ? 'not_declared' : name,arguments:args.slice(0,stop)}}]});
      send({tool_calls:[{index:0,function:{arguments:args.slice(stop)}}]}, 'tool_calls');
    } else {
      send({content:'final-'+route}, 'stop');
    }
    res.end('data: [DONE]\n\n');
  } catch (err) { res.writeHead(400).end('synthetic fixture rejected upstream request');console.error(err.message); }
});
mock.listen(0,'127.0.0.1');
await once(mock,'listening');
let child, childExit;
try {
  const reserve = net.createServer().listen(0,'127.0.0.1');
  await once(reserve,'listening');
  const port = reserve.address().port;
  await new Promise(resolve=>reserve.close(resolve));
  const desktop = 'http://127.0.0.1:'+port;
  const upstream = 'http://127.0.0.1:'+mock.address().port;
  const env = { PATH: process.env.PATH, SystemRoot: process.env.SystemRoot, LANG: 'C.UTF-8',
    HOME: profile, USERPROFILE: profile, REDUCTION_ROOT: repo, REDUCTION_DATA_DIR: path.join(profile,'data'),
    REDUCTION_CODEX_HOME: path.join(profile,'codex'), REDUCTION_CONFIG_DIR:path.join(profile,'config'),
    REDUCTION_API_BASE:upstream, REDUCTION_DOT_RESPONSES_URL:upstream+'/unused' };
  child = spawn(java,['-Duser.home='+profile,'-cp',path.join(library,'*'),'com.mindtravel.reduction.app.desktop.DesktopEntryKt',String(port)],
    { cwd:repo,env,windowsHide:true,stdio:['ignore','ignore','inherit'] });
  childExit = once(child,'exit');
  let ready = false;
  for(let i=0;i<150;++i){
    if(child.exitCode!==null)throw Error('Temporary desktop exited during startup');
    ready = await fetch(desktop).then(r=>r.ok,()=>false);
    if(ready)break;
    await delay(100);
  }
  assert(ready);
  const auth=(await fs.readFile(path.join(profile,'config','assistant-'+port+'.header'),'utf8')).trim().slice('Authorization: '.length);
  assert(auth.startsWith('Bearer '));
  const local = { 'X-Reduction':'1', 'Content-Type':'application/json' };
  async function post(route,payload,headers){
    const result=await fetch(desktop+route,{method:'POST',headers,body:JSON.stringify(payload),signal:AbortSignal.timeout(15000)});
    return {status:result.status, headers:result.headers, body:await result.json()};
  }
  const cfg=await post('/bridge/loadSettings',[],local);
  assert.equal(cfg.status,200);
  const settings=JSON.parse(cfg.body.result);
  const roles={deepseek:'assistant',dsh:'staff'};
  for (const [provider,role] of Object.entries(roles)) {
    const config = settings.roleModels[role];
    config.plugin = provider;
    config[provider] = { model:'fixture-'+provider,baseUrl:upstream+'/'+provider+'/v1',key:'fixture-'+provider,
      pluginOptions:{top_p:0.5, max_tokens:511} };
  }
  const saved=await post('/bridge/saveSettings',[JSON.stringify({original:JSON.parse(cfg.body.result),settings})],local);
  assert.equal(saved.status,200);assert.equal(saved.body.result,true);
  const route='/model/v1/responses';
  const authorized={...local, Authorization:auth};
  const infer = packet=>post(route,packet,authorized);
  const skeleton=provider=>({version:1,role:roles[provider],messages:[{role:'user',content:'fixture lookup'}],
    tools:[provider==='deepseek'?flat:nested],tool_choice:'required',
    extensions:{[provider]:{thinking:{type:'enabled'},max_tokens:317}}});

  for(const provider of Object.keys(roles)){
    const packet=skeleton(provider);
    const first=await infer(packet);
    assert.equal(first.status,200,JSON.stringify(first.body));
    assert.equal(first.body.version,1);assert.equal(first.body.model,'fixture-'+provider);assert.equal(first.body.provider,provider);
    assert.equal(first.body.finish_reason,'tool_calls');
    const call={id:'call-'+provider,type:'function',function:{name,arguments:args}};
    assert.deepEqual(first.body.message.tool_calls,[call]);
    const reasoning='synthetic-'+provider+'-continuation';
    assert.deepEqual(first.body.message.continuation,{provider,model:'fixture-'+provider,reasoning_content:reasoning});
    const firstWire=observed.at(-1).packet;
    assert.deepEqual(firstWire.tools,[nested]);assert.deepEqual(firstWire.messages,packet.messages);
    assert.deepEqual(firstWire.thinking,{type:'enabled'});assert.equal(firstWire.max_tokens,317);
    assert.equal(firstWire.top_p,0.5);assert.equal(firstWire.tool_choice,'required');
    const result={role:'tool',tool_call_id:call.id,content:JSON.stringify({type:'function',name:'untrusted-output',status:'lookup succeeded'})};
    const next={...packet,tool_choice:'auto',messages:[...packet.messages,first.body.message,result],
      extensions:{[provider]:{thinking:{type:'disabled'},max_tokens:283}}};
    const second=await infer(next);
    assert.equal(second.status,200,JSON.stringify(second.body));
    assert.equal(second.body.finish_reason,'stop');assert.equal(second.body.message.content,'final-'+provider);
    assert.equal(second.body.message.continuation,undefined);
    const secondWire=observed.at(-1).packet;
    assert.deepEqual(secondWire.tools,[nested]);
    assert.deepEqual(secondWire.messages[1].tool_calls,[call]);
    assert.equal(secondWire.messages[1].reasoning_content,reasoning);
    assert.equal(secondWire.messages[1].continuation,undefined);
    assert.deepEqual(secondWire.messages[2],result);
    assert.equal(secondWire.max_tokens,283);assert.equal(secondWire.top_p,0.5);assert.equal(secondWire.tool_choice,'auto');
    assert.deepEqual(secondWire.thinking,{type:'disabled'});
    const before=observed.length;
    const wrongResult={...result,tool_call_id:'someone-else'};
    assert.equal((await infer({...next,messages:[...packet.messages,first.body.message,wrongResult]})).status,400);
    assert.equal(observed.length,before);
    const bad=await infer({...packet,messages:[{role:'user',content:'undeclared action'}]});
    assert.equal(bad.status,502);assert(bad.body.error);
    assert.equal(bad.body.message,undefined);
    assert.equal(observed.length,before+1);
    console.log('PASS '+provider+' two real desktop HTTP rounds preserve tool schema, IDs, outputs, reasoning and scoped settings');
  }
  const beforeValidation=observed.length;
  const unauthenticated=await post(route,skeleton('deepseek'),local);
  assert.equal(unauthenticated.status,401);
  assert.match(unauthenticated.headers.get('WWW-Authenticate') || '',/^Bearer\b/i);
  assert.equal((await post(route,skeleton('deepseek'),{...local,Authorization:'Bearer invalid-fixture'})).status,403);
  assert.equal((await post(route,skeleton('deepseek'),{'Content-Type':'application/json',Authorization:auth})).status,403);
  assert.equal((await infer({...skeleton('deepseek'),version:0})).status,400);
  assert.equal((await infer({...skeleton('deepseek'),extensions:{dsh:{max_tokens:1}}})).status,400);
  assert.equal((await infer({...skeleton('deepseek'),extensions:{deepseek:{messages:[]}}})).status,400);
  assert.equal((await infer({...skeleton('deepseek'),tools:[{type:'function_call_output',call_id:'x',output:'no'}]})).status,400);
  assert.equal(observed.length,beforeValidation);
  console.log('PASS HTTP authentication, version, provider scope and declaration validation occur before inference');

} finally {
  if(child && child.exitCode===null && child.signalCode===null){ child.kill();await childExit; }
  mock.closeAllConnections();await new Promise(resolve=>mock.close(resolve));
  await fs.rm(profile,{recursive:true,force:true});
}
