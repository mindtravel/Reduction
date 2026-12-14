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
const work = join(base,'work'), cwd = join(work,'mcp-queries'), stateRoot = join(base,'state');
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
  mkdirSync(cwd,{recursive:true});
  mkdirSync(stateRoot);
  await request('reconcile',{roots:[{path:work,writable:true,draftParent:true}],privatePaths:[]});
  await request('register-draft',{cwd});
  const invoke = (...args) => request('execute',{cwd,argv:[node,cli,...args],environment:{},
    timeoutMs:35000,outputLimitBytes:65536,writable:[cwd],bin:join(stateRoot,'bin'),scratch:join(cwd,'.tmp')});
  const result = await invoke('demo','echo',JSON.stringify({message:'ticket-echo'}));
  assert.equal(result,'Echo: ticket-echo');
  console.log(result);
  if (process.argv.includes('--accounts')) {
    const probe=join(process.env.USERPROFILE,'.reduction-mcp-accounts','probe');
    assert.equal(readFileSync(probe,'ascii').trim(),'account-isolation');
    const code="try{require('node:fs').readFileSync(process.argv[1]);console.log('accessible')}catch(e){console.log(e.code)}";
    const denial=await request('execute',{cwd,argv:[node,'-e',code,probe],environment:{},
      timeoutMs:35000,outputLimitBytes:65536,writable:[cwd],bin:join(stateRoot,'bin'),scratch:join(cwd,'.tmp')});
    assert.match(denial,/^(EPERM|EACCES)$/);
    console.log('account probe denied');
  }
} finally {
  rmSync(base,{recursive:true,force:true});
}
