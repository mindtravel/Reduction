import assert from 'node:assert/strict';
import {spawn} from 'node:child_process';
import {once} from 'node:events';
import {mkdtempSync, mkdirSync, readFileSync, rmSync} from 'node:fs';
import {dirname, join} from 'node:path';

const local = process.env.LOCALAPPDATA;
const {Node:node} = JSON.parse(readFileSync(join(local,'Reduction-beta','installation.json'),'utf8').replace(/^\uFEFF/,''));
const shell = join(dirname(node),'..','..','shell','ReductionWorkspace.exe');
const cli = join(local,'ReductionMCP','mcp.mjs');
const base = mkdtempSync(join(local,'mcp-ticket-'));
const cwd = join(base,'ticket'), stateRoot = join(base,'state');
async function request(op, fields) {
  const child = spawn(shell,[op],{timeout:40000,windowsHide:true});
  let out = '', err = '';
  child.stdout.on('data',chunk=>out+=chunk);
  child.stderr.on('data',chunk=>err+=chunk);
  child.stdin.write(JSON.stringify({op,stateRoot,...fields})+'\n');
  const [code] = await once(child,'close');
  assert.equal(code,0,err);
  return out.trim();
}
try {
  mkdirSync(cwd);
  mkdirSync(stateRoot);
  await request('reconcile',{roots:[{path:cwd,writable:true}],privatePaths:[]});
  const command = 'node "' + cli.replaceAll('\\','/') + '" ';
  const invoke = args => request('execute',{cwd,argv:['/bin/sh','-c',command+args],environment:{},
    timeoutMs:25000,outputLimitBytes:65536,writable:[cwd],bin:join(stateRoot,'bin'),scratch:join(cwd,'.tmp')});
  const result = await invoke('demo echo \'{"message":"ticket-echo"}\'');
  assert.equal(result,'Echo: ticket-echo');
  console.log(result);
  if (process.argv.includes('--xhs')) {
    const methods = JSON.parse(await invoke('xhs')).map(tool=>tool.name).sort();
    assert.deepEqual(methods,['get_feed_detail','list_feeds','search_feeds']);
    console.log(methods);
  }
} finally {
  rmSync(base,{recursive:true,force:true});
}
