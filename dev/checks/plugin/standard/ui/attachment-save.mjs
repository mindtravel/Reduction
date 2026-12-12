import assert from 'node:assert/strict';
import {readDocumentedMachine} from '../../../support/model/documented-machine.mjs';

const specification = new URL('../../../../../docs/plugin/standard/chat/attachments.md',import.meta.url);
const originals = files => files.map(({name,mime,size,sha256})=>({name,mime,size,sha256}));

/** Observations come from composer state, real host receipts and downloaded original bytes. */
export async function verifyAttachmentSaveTraces(scenarios) {
  const diagram=await readDocumentedMachine(specification,{section:'保存状态',labels:{
    AF01:'宿主原子保存成功',AF02:'上传或保存失败，保留重试',AF03:'重开聊天或重复语音提交，原件身份与字节不变'
  }});
  const traces=scenarios.map(steps=>steps.map(step=>{
    const where=diagram.location(step.event);
    let state;
    if(step.event==='AF02') {
      assert.equal(step.accepted,false,where+' must observe an actual rejected host receipt');
      assert(step.before.selected.length>0,where+' requires selected originals');
      assert.deepEqual(step.after.selected,step.before.selected,where+' changed rejected originals');
      assert.deepEqual(step.after.messageIds,step.before.messageIds,where+' stored a rejected message');
      state='Selected';
    } else if(step.event==='AF01') {
      assert.equal(step.accepted,true,where+' must observe an actual accepted host receipt');
      assert(step.before.selected.length>0,where+' requires selected originals');
      assert.deepEqual(step.after.selected,[],where+' did not clear accepted attachments');
      assert.equal(typeof step.after.saved?.id,'string',where+' lacks a saved message identity');
      assert.deepEqual(originals(step.after.saved.originals),step.before.selected,where+' saved different original bytes');
      assert.equal(new Set(step.after.saved.originals.map(file=>file.id)).size,step.after.saved.originals.length,
        where+' conflated independent attachment identities');
      state='Saved';
    } else if(step.event==='AF03') {
      assert.equal(typeof step.before.saved?.id,'string',where+' lacks the original saved message');
      assert.deepEqual(step.after.saved,step.before.saved,where+' changed reopened identities or original bytes');
      state='Saved';
    } else assert.fail(where+' unknown attachment-save observation');
    return {event:step.event,state};
  }));
  return diagram.machine.verifyCoverage(traces).sort();
}
