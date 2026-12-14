import assert from 'node:assert/strict';
import {readFile} from 'node:fs/promises';
import {join} from 'node:path';
import {repositoryRoot} from '../../../support/repository.cjs';
import {readDocumentedMachine} from '../../../support/model/documented-machine.mjs';

const root=repositoryRoot(import.meta.url);
const {machine,location}=await readDocumentedMachine(join(root,'docs/plugin/harness/local-agent-control.md'),{
  section:'从工单选择命令行助手',labels:{
    LT01:'没有匹配授权',LT02:'工单获得本机工具',LT03:'拒绝越界参数或撤权',
    LT04:'运行环境检查通过',LT05:'账号或环境检查未通过',LT06:'工具返回待验收结果',LT07:'工具没有交付'
  }});
const rows=JSON.parse(await readFile(join(root,'plugin/tool/workspace/build/local-agent-tool.json'),'utf8'));
const traces=rows.map(({listed,calls,review,checked,reason})=>{
  if(!listed){
    assert.equal(calls,0,location('LT01'));
    return [{event:'LT01',state:'Hidden'}];
  }
  const trace=[{event:'LT02',state:'Listed'}];
  if(!checked){
    assert(!review,location('LT05'));
    trace.push({event:reason==='account'?'LT05':'LT03',state:'Denied'});
  }else{
    assert(calls>0,location('LT04'));
    trace.push({event:'LT04',state:'Checked'},{event:review?'LT06':'LT07',state:review?'Review':'Failed'});
  }
  return trace;
});
console.log(machine.verifyCoverage(traces));
