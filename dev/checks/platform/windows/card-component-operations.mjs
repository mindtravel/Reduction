import assert from 'node:assert/strict';
import {readFile,writeFile} from 'node:fs/promises';
import path from 'node:path';
import {readDocumentedMachine} from '../../support/model/documented-machine.mjs';
assert.equal(process.argv[2],'--trace');
const report=JSON.parse(await readFile(process.argv[3],'utf8'));
assert.equal(report.schema,1); assert.equal(report.contract,'card-component-operations');
function observedTrace({records}) { return records.map(({event,state,evidence})=>{
  assert(evidence && typeof evidence.storedBody==='string' && Array.isArray(evidence.attachments));
  if(event==='CO09'){
    const details=evidence.details;
    assert.equal(details?.modelValidated,true,'Heading must pass the actual model argument validator');
    const styles=details.declaration.function.parameters.properties.do.properties.style.enum;
    assert(['h1','h2','h3'].every(style=>styles.includes(style)),'Registered declaration must expose heading levels');
    if(details.requestedStyle==='p'){
      assert.match(evidence.storedBody,/<p>## Literal Markdown marker<\/p>/);
      assert.doesNotMatch(evidence.storedBody,/<h[123](?:\s|>)/);
    }else{
      assert(['h1','h2','h3'].includes(details.requestedStyle));
      assert.match(evidence.storedBody,new RegExp('<'+details.requestedStyle+'>Title '+details.requestedStyle+'</'+details.requestedStyle+'>'));
    }
  }
  if(event==='CO10'){
    assert.equal(evidence.details?.modelValidated,true);
    assert.equal(evidence.details.sourceReadbackMatched,true);
    assert.equal(evidence.details.commentPrecedenceMatched,true);
    assert.match(evidence.storedBody,/<blockquote cite="https:\/\/example\.org\/report">/);
    assert.match(evidence.storedBody,/<p>Exact quotation &lt; original<\/p>/);
    assert.match(evidence.storedBody,/data-card-comment/);
    assert.match(evidence.storedBody,/Annotation remains a comment/);
  }
  if(event==='CO11'){
    assert.equal(evidence.status,'FAILED');
    assert.equal(evidence.details?.modelValidated,true);
    assert.equal(evidence.storedBody,evidence.details.beforeBody,'Rejected restyling must preserve the original source');
    assert.match(evidence.storedBody,/<p>Keep paragraph<\/p>/);
    assert.doesNotMatch(evidence.storedBody,/<h[123](?:\s|>)/);
  }
  return {event,state};
}); }
const traces=report.scenarios.map(observedTrace);
const {machine}=await readDocumentedMachine(new URL('../../../../plugin/standard/cards/format/component-operations.md',import.meta.url),{
  section:'组件提交状态',labels:{
    CO01:'正式工具保存隐私包裹',CO02:'正式工具保存单层解除',CO03:'合法嵌套媒体组已保存',
    CO04:'权限拒绝且卡库未变',CO05:'过期引用拒绝且卡库未变',CO06:'非本卡媒体拒绝且卡库未变',
    CO07:'单行私密备注修改保留边界',CO08:'裸图片定位与移动保留原件',
    CO09:'声明标题样式并保存标题',CO10:'带出处的引用保存',CO11:'文字替换中的样式被拒绝',
  }
});
const coverage=machine.verifyCoverage(traces);
assert.throws(()=>machine.verifyCoverage(traces.filter(trace=>!trace.some(row=>row.event==='CO06'))),/CO06/);
assert.throws(()=>machine.verifyTrace([{event:'CO04',state:'Saved'}]),/CO04/);
assert.throws(()=>machine.verifyCoverage(traces.filter(trace=>!trace.some(row=>row.event==='CO11'))),/CO11/);
const wrongHeading=structuredClone(report.scenarios.find(row=>row.id==='registered-heading-h2'));
wrongHeading.records[0].evidence.storedBody=wrongHeading.records[0].evidence.storedBody.replaceAll('h2>','p>');
assert.throws(()=>observedTrace(wrongHeading));
const undeclaredHeading=structuredClone(report.scenarios.find(row=>row.id==='registered-heading-h2'));
delete undeclaredHeading.records[0].evidence.details.declaration.function.parameters.properties.do.properties.style;
assert.throws(()=>observedTrace(undeclaredHeading));
const table=await readDocumentedMachine(new URL('../../../../plugin/standard/cards/format/component-operations.md',import.meta.url),{
  section:'表格组件协议',labels:{CT01:'精确单格提交',CT02:'原子批量提交',CT03:'冲突保留原文',CT04:'核对提交回执'}
});
const matrix=report.tableCases.filter(row=>row.id==='directory-address-matrix');
assert.equal(matrix.length,1,'Missing or duplicated 24-operation table workload');
const timings=matrix[0].readAndWriteMs;
assert(Array.isArray(timings) && timings.length===24 && timings.every(n=>Number.isFinite(n)&&n>0),'Missing read-and-write latency samples');
const sortedTimings=[...timings].sort((a,b)=>a-b);
const tableP95Ms=sortedTimings[Math.ceil(timings.length*.95)-1];
const tableP95LimitMs=250;
await writeFile(path.join(path.dirname(process.argv[3]),'table-performance.json'),JSON.stringify({
  schema:1,workload:'directory-read-and-cell-replace',samples:timings,unit:'ms',
  p95Ms:tableP95Ms,limitMs:tableP95LimitMs,writes:matrix[0].writes,wrongCells:matrix[0].wrongCells,
  passed:tableP95Ms<=tableP95LimitMs && matrix[0].wrongCells===0
},null,2)+'\n');
console.log(`CARD table (24 registered directory reads + edits): p95 ${tableP95Ms.toFixed(1)} ms, limit ${tableP95LimitMs} ms`);
assert(tableP95Ms<=tableP95LimitMs,'CARD table-edit p95 exceeds its budget');
const tableTraces=report.tableCases.map(row=>{
  const state={CT01:'Saved',CT02:'Saved',CT03:'Rejected',CT04:'Checked'}[row.event];
  if(row.id==='directory-address-matrix') {
    assert.equal(row.writes,24);assert.equal(row.wrongCells,0);
  } else if(row.event==='CT01') {
    assert.equal(row.readback,' 王 & <李> '); assert(row.sameRef && row.firstTableUnchanged); assert(row.schemaRejections>=6);
  } else if(row.event==='CT02') {
    assert.deepEqual(row.receipt.cells.map(cell=>cell.text),[row.first,row.second]);assert.equal(row.receipt.status,'saved');
  } else if(row.event==='CT03') {
    assert.equal(row.unchanged,true);assert.equal(row.code,row.id.includes('/')?'table_structure_unsupported':row.id);
  } else {
    assert.equal(row.confirmed.status,'confirmed');assert.equal(row.replacement.status,'no_receipt');assert(!row.replacement.receipt);
  }
  return [{event:row.event,state}];
});
for(const shape of ['rowspan','colspan','nested']) for(const action of (shape==='nested'?['table.cell.replace','table.cells.replace','legacy-row']:['legacy-row'])) {
  assert(report.tableCases.some(row=>row.id===shape+'/'+action && row.event==='CT03' && row.code==='table_structure_unsupported'));
}
console.log(JSON.stringify({contract:report.contract,scenarios:traces.length,coverage,tableCases:tableTraces.length,
  tableCoverage:table.machine.verifyCoverage(tableTraces)}));
