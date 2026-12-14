import assert from 'node:assert/strict';
import {spawnSync} from 'node:child_process';
import {cpSync, mkdirSync, symlinkSync, mkdtempSync, rmSync, writeFileSync} from 'node:fs';
import {tmpdir} from 'node:os';
import {dirname, join} from 'node:path';
import {fileURLToPath, pathToFileURL} from 'node:url';
import {readDocumentedMachine} from '../../../support/model/documented-machine.mjs';

const root = new URL('../../../../../', import.meta.url);
const {machine} = await readDocumentedMachine(new URL('docs/plugin/tool/mcp.md', root), {
  section:'一次查询', labels:{
    M01:'已安装且服务列出该工具', M02:'收到工具结果', M03:'未安装或超出清单',
    M04:'无法发现工具', M05:'调用失败', M06:'服务需要密钥但未填写'
  }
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

  const states={M01:'Ready',M02:'Done',M03:'Denied',M04:'Failed',M05:'Failed',M06:'Denied'};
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
    run('keyed','check',{},['M06'])
  ];
  // Broken installation in a disposable copy, never touch a user's HTTP services.
  rmSync(join(modules,'server-everything'),{recursive:true,force:true});
  traces.push(run('demo','echo',{},['M04']));
  machine.verifyCoverage(traces);
  assert.throws(()=>machine.verifyTrace([{event:'M03',state:'Done'}]), /M03/);
  console.log('M01–M06 passed');
} finally {
  rmSync(dir,{recursive:true,force:true});
}
