import assert from 'node:assert/strict';
import {readFile} from 'node:fs/promises';
import {join} from 'node:path';
import {repositoryRoot} from '../../../support/repository.cjs';
import {readDocumentedMachine} from '../../../support/model/documented-machine.mjs';

const root=repositoryRoot(import.meta.url);
const {machine,location}=await readDocumentedMachine(join(root,'docs/plugin/harness/local-agent-control.md'),{
  section:'本机命令行单次派工',labels:{
    LA01:'账号或目录不符',LA02:'收到监督进程编号',LA03:'正常退出并返回结果',LA04:'非零退出',
    LA05:'取消后确认退出',LA06:'未确认进程树退出',LA07:'运行时授权被撤销',LA08:'超时并确认退出',LA09:'启动即取消且无退出回执'
  }});
const evidence=JSON.parse(await readFile(join(root,'plugin/tool/workspace/build/local-agent.json'),'utf8'));
const traces=evidence.map(row=>{
  if(row.state==='REFUSED'){
    assert.equal(row.pid,0,location('LA01'));
    return [{event:'LA01',state:'Refused'}];
  }
  assert(row.pid>0,location('LA02'));
  assert.equal(row.alive,false);
  const [event,state]={
    REVIEW:['LA03','Review'],FAILED:['LA04','Failed'],STOPPED:['LA05','Stopped'],
    UNKNOWN:[row.immediate?'LA09':'LA06','Unknown'],REVOKED:['LA07','Failed'],TIMEOUT:['LA08','Failed']
  }[row.state];
  if(row.state==='REVIEW')assert.equal(row.exit,0,location(event));
  if(row.state==='FAILED')assert.notEqual(row.exit,0,location(event));
  return [{event:'LA02',state:'Running'},{event,state}];
});
// Each assistant finishes normally at least once; the run without a time limit adds a second one for CLAUDE.
assert.deepEqual([...new Set(evidence.filter(r=>r.state==='REVIEW').map(r=>r.agent))].sort(),['CLAUDE','CODEX','DSH']);
console.log(machine.verifyCoverage(traces));
