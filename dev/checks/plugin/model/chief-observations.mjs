import assert from 'node:assert/strict';
import {createHash} from 'node:crypto';

const expected = {
  'default-thinking-query-pages':[true,4,0,2,1,0],
  'unbounded-query-pages':[true,32,0,30,1,0],
  'enabled-thinking-query-pages':[true,4,0,2,1,0],
  'disabled-thinking-query-pages':[true,4,0,2,1,0],
  'missing-call-corrected':[true,4,1,2,0,0],
  'missing-call-rejected':[false,2,1,0,0,0],
  'unknown-call-rejected':[false,1,0,0,0,0],
  'duplicate-call-rejected':[false,1,0,0,0,0],
  'invalid-json-rejected':[false,1,0,0,0,0],
  'truncated-call-rejected':[false,1,0,0,0,0],
  'business-form-corrected':[true,4,1,2,0,1],
  'correction-budget-across-pages':[false,5,1,2,1,2],
  'mixed-query-read-submission':[true,4,0,2,1,0],
  'dot-query-pages':[true,4,0,2,1,0],
  'dot-business-corrected':[true,5,1,2,1,1],
  'dot-invalid-schema-corrected':[true,5,1,2,1,0],
};
const step=(event,state)=>({event,state});
const hash=text=>createHash('sha256').update(text).digest('hex');
const check=(machine,edge,action)=>{
  try {return action();} catch(cause) {throw new Error(machine.location(edge)+' — '+cause.message,{cause});}
};

// Flatten both wire dialects and the observed public ModelInput without losing call IDs.
function publicMessages(messages) {
  const result=[];
  for(const row of messages) {
    if(row.role==='tool') {
      assert.equal(typeof row.content,'string');
      result.push({type:'function_call_output',call_id:row.tool_call_id,output:row.content});
    } else {
      if(row.content!==undefined&&row.content!==null&&row.content!=='') {
        assert.equal(typeof row.content,'string');
        result.push({type:'message',role:row.role,content:row.content});
      }
      for(const call of row.tool_calls??[]) result.push({type:'function_call',call_id:call.id,
        name:call.function.name,arguments:call.function.arguments});
    }
  }
  return result;
}
function wireMessages(row,body) {
  if(row.provider==='deepseek') return publicMessages(body.messages);
  return body.input.map(item=>{
    if(Object.hasOwn(item,'role')) {
      assert.equal(item.type,'message','Responses role item omitted type:message');
      assert(Array.isArray(item.content));
      assert(item.content.every(part=>['input_text','output_text'].includes(part.type)));
      return {type:'message',role:item.role,content:item.content.map(part=>part.text).join('')};
    }
    if(item.type==='function_call') return {type:item.type,call_id:item.call_id,name:item.name,arguments:item.arguments};
    assert.equal(item.type,'function_call_output','Unexpected Responses input item');
    return {type:item.type,call_id:item.call_id,output:item.output};
  });
}
function response(row,event) {
  const packets=event.response.split(/\r?\n/).filter(line=>line.startsWith('data:')).map(line=>line.slice(5).trim());
  const values=packets.filter(value=>value!=='[DONE]').map(value=>JSON.parse(value));
  if(row.provider==='gpt-dot') {
    const terminal=values.findLast(value=>value.type==='response.completed');
    assert(terminal,'Missing Responses terminal packet');
    assert.equal(terminal.response.metadata.dots_tool_lease,event.body.metadata.dots_tool_lease);
    return {complete:true,reasoning:'',calls:terminal.response.output.filter(item=>item.type==='function_call')
      .map(item=>({requestIndex:event.requestIndex,id:item.call_id,name:item.name,arguments:item.arguments}))};
  }
  const calls=new Map();let reasoning='',finish;
  for(const value of values) for(const choice of value.choices??[]) {
    if(choice.finish_reason) finish=choice.finish_reason;
    reasoning+=choice.delta?.reasoning_content??'';
    for(const part of choice.delta?.tool_calls??[]) {
      const call=calls.get(part.index)??{requestIndex:event.requestIndex,id:'',name:'',arguments:''};
      if(part.id) call.id=part.id;
      call.name+=part.function?.name??'';
      call.arguments+=part.function?.arguments??'';
      calls.set(part.index,call);
    }
  }
  return {complete:packets.includes('[DONE]')&&['stop','tool_calls'].includes(finish),
    reasoning,calls:[...calls.entries()].sort((a,b)=>a[0]-b[0]).map(([,call])=>call)};
}
function receipts(messages) {
  const rows=messages.filter(item=>item.type==='function_call_output');
  assert.equal(new Set(rows.map(item=>item.call_id)).size,rows.length,'Duplicate receipt ID');
  return new Map(rows.map(item=>[item.call_id,item.output]));
}
function calls(messages) {
  const rows=messages.filter(item=>item.type==='function_call');
  assert.equal(new Set(rows.map(item=>item.call_id)).size,rows.length,'Duplicate historical call ID');
  return new Map(rows.map(item=>[item.call_id,{id:item.call_id,name:item.name,arguments:item.arguments}]));
}
function plainCall(call) {return {id:call.id,name:call.name,arguments:call.arguments};}

export function verifyChiefObservations(data,{model,session}) {
  assert.equal(data.schema,2);assert.equal(data.status,'passed');
  assert.deepEqual(data.scenarios.map(row=>row.name).sort(),Object.keys(expected).sort());
  const models=[],sessions=[];
  for(const row of data.scenarios) {
    const [accepted,requestCount,correctionCount,tools,materialLoads,businessRejects]=expected[row.name];
    const dot=row.name.startsWith('dot-'),schema=row.name==='dot-invalid-schema-corrected';
    const outcome=accepted?'MA13':'MA08';
    check(model,outcome,()=>{
      assert.equal(row.status,'passed');assert.equal(row.accepted,accepted);
      assert.equal(row.requestCount,requestCount);assert.equal(row.wire.length,requestCount);
      assert.equal(row.corrections,correctionCount);assert.equal(row.toolsDispatched,tools);
      assert.equal(row.successfulReads,tools);assert.equal(row.materialLoads,materialLoads);
      assert.equal(row.businessRejections.length,businessRejects);assert.equal(row.storeUnchanged,true);
      assert.equal(row.provider,dot?'gpt-dot':'deepseek');
      if(accepted) assert.equal(row.acceptedPlan.nodes[0].task,row.cardMarker+' '+row.materialTail);
      else assert(!row.acceptedPlan);
    });
    check(session,'MS07',()=>{assert.equal(row.sessionsOpened,1);assert.equal(row.sessionsClosed,1);});
    check(model,'MA01',()=>{
      assert.equal(row.driverRequests.length,requestCount,'Inference bypassed the common driver');
      assert.equal(new Set(row.driverRequests.map(item=>item.requestId)).size,requestCount);
      row.driverRequests.forEach((item,index)=>{
        assert.equal(item.requestIndex,index+1);assert.equal(item.round,index+1,'Page restarted the common driver');
        assert.equal(item.attempt,1);assert.equal(item.requirement,'REQUIRED');assert(item.requestId);
      });
    });
    const timelineModels=row.timeline.filter(event=>event.kind==='model');
    const releases=row.timeline.filter(event=>event.kind==='release');
    check(model,'MA03',()=>{
      row.timeline.forEach((event,index)=>{
        assert.equal(event.seq,index+1);assert.equal(event.status,200);
        assert.equal(event.path,dot?'/responses':'/chat/completions');
        assert(['model','release'].includes(event.kind));
      });
      assert.deepEqual(timelineModels.map(event=>event.body),row.wire);
      assert.deepEqual(releases.map(event=>event.body),row.cleanupWire);
      assert.deepEqual(timelineModels.map(event=>event.requestIndex),Array.from({length:requestCount},(_,i)=>i+1));
    });
    const parsed=check(model,'MA05',()=>{
      const values=timelineModels.map(event=>response(row,event));
      assert.deepEqual(values.flatMap(item=>item.calls),row.emittedCalls,'Reported calls differ from actual response bytes');
      return values;
    });
    const inputs=[],resultMaps=[],known=new Map(),reasoning=new Map();
    row.wire.forEach((body,index)=>{
      const strategy=dot||row.thinking==='disabled'?'MA03':'MA04';
      check(model,strategy,()=>{
        assert.equal(body.stream,true);
        assert.equal(body.model,dot?'fixture-responses':'deepseek-flash');
        assert.equal(body.tool_choice,dot||row.thinking==='disabled'?'required':'auto');
        if(!dot) {
          if(row.thinking==='default') assert(!Object.hasOwn(body,'thinking'));
          else assert.equal(body.thinking.type,row.thinking);
        }
        // This check precedes public projection, so an omitted Responses discriminator cannot hide in normalization.
        if(dot) for(const item of body.input.filter(item=>Object.hasOwn(item,'role'))) assert.equal(item.type,'message');
      });
      const messages=check(model,'MA11',()=>{
        const values=wireMessages(row,body);
        assert.deepEqual(values,publicMessages(row.driverRequests[index].messages),'Wire differs from observed ModelInput');
        const wireTools=body.tools.map(tool=>dot?tool.name:tool.function.name).sort();
        assert.deepEqual(wireTools,row.driverRequests[index].tools.map(tool=>tool.function.name).sort());
        if(index) assert.deepEqual(values.slice(0,inputs[index-1].length),inputs[index-1],'History was rebuilt or dropped');
        return values;
      });
      inputs.push(messages);
      if(schema) check(session,'MS05',()=>assert(!messages.some(item=>item.call_id==='bad-schema'),
        'Rejected schema candidate was replayed or given a fabricated result'));
      const returned=check(model,'MA11',()=>{
        const callMap=calls(messages),resultMap=receipts(messages);
        assert.deepEqual([...resultMap.keys()].sort(),[...callMap.keys()].sort(),'Calls and receipts are not paired');
        for(const [id,call] of callMap) assert.deepEqual(call,known.get(id),'Historical call identity is not provider-issued');
        if(index && !(schema&&index===1)) for(const call of parsed[index-1].calls) {
          assert.deepEqual(callMap.get(call.id),plainCall(call),'Previous pending call disappeared');
          assert(resultMap.has(call.id),'A user message cannot replace a pending tool receipt');
        }
        if(!dot) for(const message of body.messages.filter(item=>item.role==='assistant')) {
          for(const call of message.tool_calls??[]) {
            if(row.thinking==='disabled') assert(!Object.hasOwn(message,'reasoning_content'));
            else assert.equal(message.reasoning_content,reasoning.get(call.id),'Prior call lost its actual reasoning');
          }
        }
        return resultMap;
      });
      resultMaps.push(returned);
      for(const call of parsed[index].calls) {known.set(call.id,plainCall(call));reasoning.set(call.id,parsed[index].reasoning);}
    });
    check(model,'MA09',()=>assert.equal(parsed.at(-1).complete,row.name!=='truncated-call-rejected'));
    const correctionEvents=row.driverEvents.filter(event=>event.event==='correction');
    check(model,'MA08',()=>{
      assert.equal(correctionEvents.length,correctionCount);
      for(const event of correctionEvents) {assert.equal(event.data.used,1);assert.equal(event.data.limit,1);}
      assert(row.driverEvents.every(event=>Number.isInteger(event.requestIndex)&&event.requestIndex>=1&&event.requestIndex<=requestCount));
    });
    const finished=row.driverEvents.filter(event=>event.event==='finished_tool');
    check(model,'MA11',()=>{
      assert.equal(row.queryDeclarationsRetained,true);
      for(const request of row.driverRequests) {
        const names=new Set(request.tools.map(tool=>tool.function.name));
        assert(names.has("search_cards") && names.has("read_card"),"query declarations disappeared without Chief decision");
      }
      for(const event of finished) {
        const call=parsed[event.requestIndex-1].calls.find(call=>call.id===event.data.callId);
        assert(call);assert.equal(call.name,event.data.name);
        const later=resultMaps[event.requestIndex];
        if(later) assert.equal(later.get(call.id),event.data.result,'Wire receipt differs from actual host tool result');
      }
      assert.equal(finished.filter(event=>['search_cards','read_card'].includes(event.data.name)).length,tools);
      if(tools) {
        const read=JSON.parse(resultMaps.at(-1).get('read'));
        assert.equal(read.status,'found');assert.equal(read.text,'<p>'+row.cardMarker+'</p>');
        assert.equal(read.sha256,hash(read.text));
        assert.equal(JSON.parse(resultMaps.at(-1).get('lookup')).total,1);
        assert(row.driverRequests.at(-1).tools.some(tool=>tool.function.name==='search_cards'));
        assert(row.driverRequests.at(-1).tools.some(tool=>tool.function.name==='read_card'));
        assert(row.driverRequests.at(-1).tools.some(tool=>tool.function.name==='submit_plan'),'Chief cannot submit after receiving actual query receipts');
      }
      if(row.name==='unbounded-query-pages') {
        assert(tools>24 && row.accepted,'Long query sequence did not reach its explicit terminal submission');
        const queries=finished.filter(event=>['search_cards','read_card'].includes(event.data.name));
        assert.equal(new Set(queries.map(event=>event.data.callId)).size,30);
        for(let index=1;index<=28;index++) {
          const receipt=JSON.parse(resultMaps.at(-1).get('continued-query-'+index));
          assert.equal(receipt.total,1);
        }
      }
      if(materialLoads) {
        const page=JSON.parse(resultMaps.at(-1).get('page'));
        assert.equal(page.status,'ok');assert.equal(page.page.ref,'file/0');
        assert(page.page.text.includes(row.materialTail));assert.equal(hash(page.page.text),row.materialSha256);
        assert.equal(parsed.flatMap(item=>item.calls).filter(call=>call.id==='page'&&call.name==='read_material').length,1);
        assert.equal(finished.filter(event=>event.data.callId==='page').length,1);
      }
      for(const rejection of row.businessRejections) {
        assert.equal(rejection.message,row.rejectionMarker);
        const call=parsed[rejection.requestIndex-1].calls.find(call=>call.name==='submit_plan');
        assert(call&&JSON.parse(call.arguments).nodes[0].task.startsWith('REJECT:'));
        const result=finished.find(event=>event.requestIndex===rejection.requestIndex&&event.data.callId===call.id);
        assert(result,'Business rejection did not produce a real host result');
        const receipt=JSON.parse(result.data.result);
        assert.equal(receipt.status,'error');assert(receipt.message.includes(row.rejectionMarker));
        assert(result.data.correction.includes(row.rejectionMarker));
        if(rejection.requestIndex<requestCount) assert.equal(resultMaps[rejection.requestIndex].get(call.id),result.data.result);
      }
      if(row.name==='mixed-query-read-submission') for(const id of ['deferred-page','deferred-plan']) {
        const receipt=JSON.parse(resultMaps[1].get(id));
        assert.equal(receipt.status,'deferred');
        assert(!Object.hasOwn(receipt,'page')&&!Object.hasOwn(receipt,'nodes'));
        const event=finished.find(event=>event.data.callId===id);
        assert.equal(event.requestIndex,1);assert(!event.data.completion&&!event.data.correction);
      }
    });
    check(model,outcome,()=>{
      const completed=row.driverEvents.filter(event=>event.event==='completed');
      assert.equal(completed.length,accepted?1:0);
      if(accepted) assert.deepEqual(JSON.parse(completed[0].data.text),row.acceptedPlan);
      else assert(row.driverEvents.some(event=>event.event==='failed')||row.name==='truncated-call-rejected');
      if(row.name==='correction-budget-across-pages') {
        assert.deepEqual(row.businessRejections.map(item=>item.requestIndex),[3,5]);
        assert.deepEqual(correctionEvents.map(item=>item.requestIndex),[3]);
        assert.equal(parsed[3].calls[0].id,'page');assert.equal(parsed[4].calls[0].id,'rejected-plan-2');
      }
    });
    check(session,schema?'MS05':'MS07',()=>{
      if(!dot) {assert.deepEqual(row.cleanupWire,[]);return;}
      let active=null,pending=[];const acquired=[],released=[];
      for(const event of row.timeline) {
        if(event.kind==='release') {
          const id=event.body.dots_release_tool_lease;
          assert.equal(id,active);assert(pending.length>0,'Release has no real pending RPC');
          assert(!released.includes(id),'Lease released twice');released.push(id);active=null;pending=[];
        } else {
          const id=event.body.metadata.dots_tool_lease;assert.equal(typeof id,'string');assert(id.length>0);
          if(active===null) {assert(!released.includes(id),'Retired lease reused');active=id;acquired.push(id);}
          else assert.equal(id,active,'New lease opened before old lease release');
          for(const call of pending) assert(resultMaps[event.requestIndex-1].has(call.id),'Remote pending RPC lacks matching output');
          pending=parsed[event.requestIndex-1].calls;
        }
      }
      assert.equal(active,null);assert.deepEqual(released,acquired);
      assert.equal(acquired.length,schema?2:1);
      if(schema) {
        assert.equal(parsed[0].calls[0].id,'bad-schema');
        assert.equal(typeof JSON.parse(parsed[0].calls[0].arguments).offset,'string');
        assert.equal(row.timeline[1].kind,'release');assert.equal(row.timeline[2].kind,'model');
        assert.notEqual(acquired[0],acquired[1]);
        assert(!finished.some(event=>event.data.callId==='bad-schema'),'Invalid candidate reached a host tool');
      }
    });
    const actualTrace=[step('MA01','Ready')];
    row.wire.forEach((body,index)=>{
      actualTrace.push(step(body.tool_choice==='required'?'MA03':'MA04','Awaiting'));
      if(correctionEvents.some(event=>event.requestIndex===index+1)) actualTrace.push(step('MA06','Correction'),step('MA07','Ready'));
      else if(index===requestCount-1&&!accepted) {
        if(row.name==='truncated-call-rejected') actualTrace.push(step('MA09','Rejected'));
        else actualTrace.push(step('MA06','Correction'),step('MA08','Rejected'));
      } else actualTrace.push(step('MA05','Tools'),step(index===requestCount-1?'MA13':'MA11',index===requestCount-1?'Accepted':'Ready'));
    });
    assert.deepEqual(row.modelTrace,actualTrace);
    model.machine.verifyTrace(row.modelTrace);session.machine.verifyTrace(row.sessionTrace);
    check(session,'MS04',()=>assert.equal(row.sessionTrace.filter(item=>item.event==='MS04').length,requestCount-1));
    models.push(row.modelTrace);sessions.push(row.sessionTrace);
  }
  return {models,sessions};
}

export function verifyChiefNegativeControls(data,verify,{model,session}) {
  const controls=[];
  const reject=(name,scenario,edit,machine,edge)=>{
    const changed=structuredClone(data),row=changed.scenarios.find(row=>row.name===scenario);
    edit(row);
    assert.throws(()=>verify(changed),error=>error.message.startsWith(machine.location(edge)),name);
    controls.push(name);
  };
  const changeReceipt=(row,index,id,change)=>{
    const request=row.wire[index],driver=row.driverRequests[index];
    const edit=items=>{
      const receipt=items.find(item=>item.role==='tool'&&item.tool_call_id===id||item.type==='function_call_output'&&item.call_id===id);
      assert(receipt);change(receipt,items);
    };
    edit(row.provider==='deepseek'?request.messages:request.input);edit(driver.messages);
    row.timeline.find(event=>event.kind==='model'&&event.requestIndex===index+1).body=structuredClone(request);
  };
  const setText=(item,text)=>{if(item.type==='function_call_output') item.output=text;else item.content=text;};
  reject('chief-false-acceptance','missing-call-rejected',row=>{row.accepted=true;},model,'MA08');
  reject('chief-duplicate-close','default-thinking-query-pages',row=>{row.sessionsClosed=2;},session,'MS07');
  reject('missing-common-driver-request','default-thinking-query-pages',row=>{row.driverRequests.pop();},model,'MA01');
  reject('missing-material-receipt','default-thinking-query-pages',row=>changeReceipt(row,3,'page',(item,items)=>items.splice(items.indexOf(item),1)),model,'MA11');
  reject('wrong-material-call-id','enabled-thinking-query-pages',row=>changeReceipt(row,3,'page',item=>{item.tool_call_id='wrong-page';}),model,'MA11');
  reject('material-tail-replaced','disabled-thinking-query-pages',row=>changeReceipt(row,3,'page',item=>{
    setText(item,(item.content??item.output).replace(row.materialTail,'NOT_THE_ACTUAL_TAIL'));
  }),model,'MA11');
  reject('provider-call-record-forged','default-thinking-query-pages',row=>{row.emittedCalls.find(call=>call.id==='page').id='fabricated-page';},model,'MA05');
  reject('material-call-reasoning-lost','enabled-thinking-query-pages',row=>{
    row.wire[3].messages.find(item=>item.tool_calls?.some(call=>call.id==='page')).reasoning_content='';
    row.timeline.find(event=>event.kind==='model'&&event.requestIndex===4).body=structuredClone(row.wire[3]);
  },model,'MA11');
  reject('missing-business-rejection-receipt','business-form-corrected',row=>changeReceipt(row,3,'rejected-plan-1',(item,items)=>items.splice(items.indexOf(item),1)),model,'MA11');
  reject('business-rejection-marker-replaced','business-form-corrected',row=>changeReceipt(row,3,'rejected-plan-1',item=>{
    setText(item,(item.content??item.output).replace(row.rejectionMarker,'GENERIC_UNOBSERVED_ERROR'));
  }),model,'MA11');
  reject('deferred-read-pretends-success','mixed-query-read-submission',row=>changeReceipt(row,1,'deferred-page',item=>{
    setText(item,JSON.stringify({status:'ok',page:{ref:'file/0',text:row.materialTail}}));
  }),model,'MA11');
  reject('deferred-plan-pretends-accepted','mixed-query-read-submission',row=>changeReceipt(row,1,'deferred-plan',item=>{
    setText(item,JSON.stringify({status:'accepted',nodes:row.acceptedPlan.nodes}));
  }),model,'MA11');
  reject('queries-withdrawn-after-twenty-four','unbounded-query-pages',row=>{
    const last=row.driverRequests.length-1;
    row.driverRequests[last].tools=row.driverRequests[last].tools.filter(tool=>!['search_cards','read_card'].includes(tool.function.name));
    row.wire[last].tools=row.wire[last].tools.filter(tool=>!['search_cards','read_card'].includes(tool.function.name));
    row.timeline.filter(event=>event.kind==='model').at(-1).body=structuredClone(row.wire[last]);
  },model,'MA11');
  reject('correction-budget-reset-after-page','correction-budget-across-pages',row=>{row.corrections=2;},model,'MA08');
  reject('sixth-inference-after-budget','correction-budget-across-pages',row=>{row.requestCount=6;},model,'MA08');
  reject('dot-message-type-omitted','dot-query-pages',row=>{
    delete row.wire[0].input.find(item=>item.role).type;
    row.timeline[0].body=structuredClone(row.wire[0]);
  },model,'MA03');
  reject('dot-pending-id-mismatch','dot-query-pages',row=>changeReceipt(row,3,'page',item=>{
    if(item.type==='function_call_output') item.call_id='orphan';else item.tool_call_id='orphan';
  }),model,'MA11');
  reject('dot-invalid-candidate-fake-receipt','dot-invalid-schema-corrected',row=>{
    const bad=row.emittedCalls.find(call=>call.id==='bad-schema'),index=1;
    row.wire[index].input.push({type:'function_call',call_id:bad.id,name:bad.name,arguments:bad.arguments},
      {type:'function_call_output',call_id:bad.id,output:'{"status":"error"}'});
    row.driverRequests[index].messages.push({role:'assistant',content:null,tool_calls:[{id:bad.id,type:'function',function:{name:bad.name,arguments:bad.arguments}}]},
      {role:'tool',tool_call_id:bad.id,content:'{"status":"error"}'});
    row.timeline.find(event=>event.kind==='model'&&event.requestIndex===2).body=structuredClone(row.wire[index]);
  },session,'MS05');
  reject('dot-new-lease-before-release','dot-invalid-schema-corrected',row=>{
    [row.timeline[1],row.timeline[2]]=[row.timeline[2],row.timeline[1]];
    row.timeline.forEach((event,index)=>event.seq=index+1);
  },session,'MS05');
  reject('dot-retired-lease-reused','dot-invalid-schema-corrected',row=>{
    const retired=row.wire[0].metadata.dots_tool_lease,next=row.wire[1].metadata.dots_tool_lease;
    for(const body of row.wire.slice(1)) body.metadata.dots_tool_lease=retired;
    row.cleanupWire[1].dots_release_tool_lease=retired;
    for(const event of row.timeline) {
      if(event.kind==='model'&&event.requestIndex>1) {
        event.body=structuredClone(row.wire[event.requestIndex-1]);
        event.response=event.response.replaceAll(next,retired);
      } else if(event.kind==='release'&&event.body.dots_release_tool_lease===next) event.body.dots_release_tool_lease=retired;
    }
  },session,'MS05');
  return controls;
}

