#!/usr/bin/env node
// The production desktop Codex adapter talks to this synthetic app-server over stdio.
import assert from 'node:assert/strict';
import {createInterface} from 'node:readline';
const arg=process.argv.find(value=>value.startsWith('model_providers.reduction_seed.base_url='));
const seed=new URL(arg.slice(arg.indexOf('=')+1)+'/responses');
const fixture=new URL(process.env.REDUCTION_ASTRA_FIXTURE_URL);
assert.equal(seed.hostname,'127.0.0.1');assert.equal(fixture.hostname,'127.0.0.1');
const write=message=>process.stdout.write(JSON.stringify(message)+'\n');
let model;
for await(const line of createInterface({input:process.stdin})){
  const {id,method,params}=JSON.parse(line);
  if(id==null)continue;
  let result={};
  try{
    switch(method){
      case 'initialize':case 'thread/delete':break;
      case 'thread/start':
        model=params.model;assert.equal(model,'gpt-6.2-astra');assert.equal(params.modelProvider,'reduction_seed');
        result={thread:{id:'fixture-source'}};break;
      case 'turn/start':{
        const response=await fetch(seed,{method:'POST',headers:{Authorization:'Bearer '+process.env.REDUCTION_SEED_CAPABILITY,'Content-Type':'application/json'},body:'{"input":[]}'});
        assert(response.ok);await response.text();
        result={turn:{id:'seed-turn'}};break;
      }
      case 'thread/fork':
        assert.equal(params.modelProvider,'openai');result={thread:{id:'fixture-fork'}};break;
      case 'thread/sample':{
        const body=JSON.parse(params.prompt.split('\n').at(-1));
        const reply=await fetch(fixture,{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({...body,model})});
        assert.equal(reply.status,200);result={text:await reply.text()};break;
      }
      default:throw Error('Unexpected app-server method '+method);
    }
    write({id,result});
    if(method==='turn/start')write({method:'turn/completed',params:{turn:result.turn}});
  }catch(error){write({id,error:{code:-32603,message:error.message}});}
}
