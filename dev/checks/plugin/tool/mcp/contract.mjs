import assert from 'node:assert/strict';
import {spawnSync} from 'node:child_process';
import {copyFileSync, mkdirSync, symlinkSync, mkdtempSync, rmSync, writeFileSync} from 'node:fs';
import {tmpdir} from 'node:os';
import {dirname, join} from 'node:path';
import {fileURLToPath} from 'node:url';
import {readDocumentedMachine} from '../../../support/model/documented-machine.mjs';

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
