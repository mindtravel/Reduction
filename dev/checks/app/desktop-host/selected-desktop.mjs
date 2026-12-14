import assert from 'node:assert/strict';
import {readFile} from 'node:fs/promises';
import {execFileSync} from 'node:child_process';
import {readDocumentedMachine} from '../../support/model/documented-machine.mjs';

const {machine}=await readDocumentedMachine(new URL('../../../../docs/plugin/harness/desktop-session.md',import.meta.url),
  {section:'接续一次',labels:{DS01:'本人选中唯一会话',DS02:'缺少选择或身份不完整',DS03:'窗口或会话已变化',
    DS04:'有草稿或正在处理',DS05:'无法核对或不支持条件投递',DS06:'原会话返回本次接收凭据',
    DS07:'回执丢失或不匹配',DS08:'重复请求未投递'}});
const xml=await readFile(process.argv[2],'utf8');
assert.match(xml,/<testsuite name="com\.mindtravel\.reduction\.app\.desktophost\.host\.SelectedDesktopTest"/);
assert.doesNotMatch(xml,/<(?:failure|error|skipped)\b/);
const traces=[...xml.matchAll(/<testcase name="(DS\d+_\w+)"/g)].map(([,name])=>{
  const fields=name.split('_');
  const trace=[];
  while(fields.length)trace.push({event:fields.shift(),state:fields.shift()});
  return trace;
});
console.log(machine.verifyCoverage(traces));
if(process.argv[3]){
  for(const tool of ['get_window_state','type_text','press_key']){
    const schema=execFileSync(process.argv[3],['describe',tool],{encoding:'utf8',windowsHide:true,timeout:5000});
    const properties=schema.split('input_schema:')[1];
    assert(properties?.includes('"window_id"') && properties.includes('"pid"'),tool);
    console.log(tool, 'PID + window targeting present. No live UI action performed.');
  }
}
