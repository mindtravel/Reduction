import assert from 'node:assert/strict';
import {readFile,writeFile} from 'node:fs/promises';
import path from 'node:path';
import {readDocumentedMachine} from '../../support/model/documented-machine.mjs';
const [directory,output]=process.argv.slice(2);
assert(directory&&output,'Use <model cleanup observations> <output.json>');
const labels={MC01:'请求关闭',MC02:'释放失败',MC03:'再次释放失败',MC04:'重试获得释放回执',MC05:'重复关闭',MC06:'并发关闭等待',MC07:'首次释放成功'};
const {machine,location}=await readDocumentedMachine(new URL('../../../../docs/plugin/model/model-harness-boundary.md',import.meta.url),{section:'模型资源关闭',labels});
function validate(raw){
  let lease,previousReleases;
  const trace=raw.map(row=>{
    try{
      assert(Array.isArray(row.pending));assert(Array.isArray(row.releases));
      if(row.event==='MC01'){assert.equal(row.pending.length,1);lease=row.pending[0];assert.equal(row.releases.length,1)}
      assert.equal(typeof lease,'string');assert(lease.length);
      assert(row.releases.every(id=>id===lease),'Changed remote lease during cleanup');
      let state;
      switch(row.event){
        case 'MC01':case 'MC06':
          assert.equal(row.closeDone,false);assert.equal(row.closeFailed,false);assert.deepEqual(row.pending,[lease]);
          if(row.event==='MC06')assert.equal(row.secondDone,false);
          state='Closing';break;
        case 'MC02':case 'MC03':
          assert.deepEqual(row.pending,[lease]);assert.equal(row.releases.length,row.event==='MC02'?1:2);
          if(row.event==='MC02'){assert.equal(row.closeDone,true);assert.equal(row.closeFailed,true)}
          state='Failed';break;
        case 'MC04':case 'MC07':
          assert.deepEqual(row.pending,[]);assert.equal(row.releases.length,row.event==='MC04'?3:1);
          if(row.event==='MC07'){assert.equal(row.closeDone,true);assert.equal(row.closeFailed,false);assert.equal(row.secondDone,true)}
          state='Closed';break;
        case 'MC05':
          assert.deepEqual(row.pending,[]);assert.equal(row.releases.length,previousReleases);state='Closed';break;
        default:throw new Error('Unknown cleanup observation '+row.event);
      }
      previousReleases=row.releases.length;return {...row,state};
    }catch(cause){throw new Error(location(row.event)+' — '+cause.message,{cause})}
  });
  machine.verifyTrace(trace);return trace;
}
const observations=await Promise.all(['failure','concurrent'].map(async name=>JSON.parse(await readFile(path.join(directory,name+'.json'),'utf8')).trace));
const traces=observations.map(validate);machine.verifyCoverage(traces);
const early=structuredClone(observations[1]);early[1].secondDone=true;assert.throws(()=>validate(early),/MC06/);
const missing=structuredClone(observations[0]);delete missing[3].pending;assert.throws(()=>validate(missing),/MC04/);
const lost=structuredClone(observations[0]);lost[2].releases[1]='wrong-lease';assert.throws(()=>validate(lost),/MC03/);
assert.throws(()=>machine.verifyCoverage([traces[0]]),/MC06/);
await writeFile(output,JSON.stringify({passed:true,edges:Object.keys(labels),traces,earlyCloseRejected:true,missingReceiptRejected:true,changedLeaseRejected:true,missingEdgeRejected:true},null,2));
console.log('PASS MC01–MC07: actual HTTP lease state, repeated failure, concurrent close and counterexamples');
