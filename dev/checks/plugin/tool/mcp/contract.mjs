import assert from 'node:assert/strict';
import {spawnSync} from 'node:child_process';
import {copyFileSync, mkdirSync, symlinkSync, mkdtempSync, rmSync, writeFileSync} from 'node:fs';
import {tmpdir} from 'node:os';
import {dirname, join} from 'node:path';
import {fileURLToPath} from 'node:url';
import {readDocumentedMachine} from '../../../support/model/documented-machine.mjs';

import {mediaReply} from '../../../../../plugin/tool/mcp/media.mjs';

const png='iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII=';
const requests=[];
const imageList=['http://sns-webpic-qc.xhscdn.com/1','https://127.0.0.1/private',
  'https://sns-webpic-qc.xhscdn.com.invalid/3','https://sns-webpic-qc.xhscdn.com/4',
  'https://sns-webpic-qc.xhscdn.com/5'].map(urlDefault=>({urlDefault}));
const parts=[{type:'text',text:JSON.stringify({data:{note:{imageList}}})}];
async function reply(content,first) {
  const wire=await mediaReply('xhs','get_feed_detail',content,'fixture',first,async (url,options)=>{
    assert.equal(options.redirect,'error');
    requests.push(url.href);
    if(url.pathname==='/4') throw Error('offline');
    return new Response(Buffer.from(png,'base64'));
  });
  assert.ok(wire.startsWith('RD_MEDIA_V1\n'));
  return JSON.parse(wire.split('\n')[1]);
}
const first=await reply(parts,1);
assert.equal(first.images.length,1);
assert.equal(first.images[0].base64,png);
assert.match(first.text,/picture_start=5/);
assert.deepEqual(requests,['https://sns-webpic-qc.xhscdn.com/1','https://sns-webpic-qc.xhscdn.com/4']);
assert.equal((await reply(parts,5)).images[0].name,'配图 5');
assert.equal((await reply([{type:'image',data:png}],1)).images.length,1);
assert.equal((await reply([{type:'image',data:'aHRtbA=='}],1)).images.length,0);
const root = new URL('../../../../../', import.meta.url);
const {machine} = await readDocumentedMachine(new URL('docs/plugin/tool/mcp.md', root), {
  section:'一次查询', labels:{
    M01:'已启用且服务列出该工具', M02:'收到工具结果', M03:'未启用或超出清单',
    M04:'无法发现工具', M05:'调用失败'
  }
});
const dir = mkdtempSync(join(tmpdir(), 'reduction-mcp-'));
const source = fileURLToPath(new URL('plugin/tool/mcp/mcp.mjs', root));
const cli = join(dir,'mcp.mjs');
function run(server, name, input, expected, output='') {
  const result = spawnSync(process.execPath, [cli, server, name,'-'], {
    input:JSON.stringify(input), encoding:'utf8', timeout:35000, env:{...process.env,LOCALAPPDATA:dir},
  });
  assert.ifError(result.error);
  assert.equal(result.status, output ? 0 : 1, result.stderr);
  assert.equal(result.stdout.trim(), output);
  const events = result.stderr.trim().split(/\s+/);
  assert.deepEqual(events, expected);
  return events.map(event => ({event,state:({M01:'Ready',M02:'Done',M03:'Denied',M04:'Failed',M05:'Failed'})[event]}));
}
try {
  copyFileSync(source,cli);
  const modules = join(dir,'node_modules','@modelcontextprotocol');
  mkdirSync(modules,{recursive:true});
  for (const pkg of ['sdk','server-everything'])
    symlinkSync(join(dirname(source),'node_modules','@modelcontextprotocol',pkg),join(modules,pkg),'junction');
  const provider = join(dir,'node_modules','@softeria');
  symlinkSync(join(dirname(source),'node_modules','@softeria'),provider,'junction');
  copyFileSync(new URL('plugin/standard/ui/resources/plugins/tool-catalog.json',root),join(dir,'tool-catalog.json'));
  mkdirSync(join(dir,'Reduction-beta'));
  writeFileSync(join(dir,'Reduction-beta','installation.json'),JSON.stringify({ConfigDir:dir}));
  const toggle = demo => writeFileSync(join(dir,'tool-plugins.json'),
    JSON.stringify(demo ? ['mcp-outlook'] : ['mcp-outlook','mcp-demo']));
  toggle(false);
  const list = spawnSync(process.execPath,[cli,'outlook'],{
    encoding:'utf8',timeout:35000,
    env:{...process.env,HOME:dir,USERPROFILE:dir,APPDATA:dir,LOCALAPPDATA:dir}
  });
  assert.equal(list.status,0,list.stderr);
  const methods = JSON.parse(list.stdout);
  assert.deepEqual(methods.map(t=>t.name).sort(),['get-mail-message','list-mail-messages']);
  assert.ok(methods.find(t=>t.name==='list-mail-messages').inputSchema.properties.select);
  const traces = [run('demo','echo',{},['M03'])];
  toggle(true);
  traces.push(run('demo','echo',{message:'你好 MCP'},['M01','M02'],'Echo: 你好 MCP'),
    run('demo','echo',{message:42},['M01','M05']),
    run('demo','get-sum',{},['M03']),
    run('../demo','echo',{},['M03']),
    run('outlook','send-mail',{},['M03']));
  toggle(false);
  traces.push(run('demo','echo',{},['M03']));
  // Broken installation in a disposable copy, never touch a user's HTTP services.
  rmSync(join(modules,'server-everything'),{recursive:true,force:true});
  toggle(true);
  traces.push(run('demo','echo',{},['M04']));
  machine.verifyCoverage(traces);
  assert.throws(()=>machine.verifyTrace([{event:'M03',state:'Done'}]), /M03/);
  console.log('M01–M05 passed');
} finally {
  rmSync(dir,{recursive:true,force:true});
}
