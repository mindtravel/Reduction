const assert=require('node:assert/strict');
const http=require('node:http');
const fs=require('node:fs/promises');
const os=require('node:os');
const path=require('node:path');
const {once}=require('node:events');
const {randomUUID}=require('node:crypto');
const {open}=require('../../support/desktop/isolated-host.cjs');
const {saveLocalApi}=require('../../support/desktop/saved-api-fixture.cjs');
const [variant,receiptFile]=process.argv.slice(2);
assert(['services','legacy'].includes(variant) && receiptFile);
const delay=ms=>new Promise(r=>setTimeout(r,ms));
async function listen(handler){const s=http.createServer(handler);s.listen(0,'127.0.0.1');await once(s,'listening');return s;}
async function main(){
 const profile=await fs.mkdtemp(path.join(os.tmpdir(),'saved-api-'));
 const workspace=path.join(profile,'alpha');await fs.mkdir(workspace);
 let host,saved,poison,error,searchRequests=0,modelRequests=0,poisonRequests=0;
 let expectSearch=true,workerRounds=0,receivedResult=false;
 const sourceReceipt='ISOLATED_SEARCH_RECEIPT';
 const mikaLog=path.join(profile,'mika-args');
 const tokenFile=path.join(profile,'fixture-token');
 let mikaAccepted=false;const mikaObservations=[];
 try{
  const windows=process.platform==='win32';
  const cli=path.join(profile,windows?'mika.cmd':'mika');
  const fake=windows?'@echo off\r\nif defined REDUCTION_MIKA_URL exit /b 41\r\nif defined REDUCTION_MIKA_TOKEN_FILE exit /b 42\r\n>"%MIKA_TEST_DIR%\\mika-args" echo %*\r\necho {"status":"fixture_ok"}\r\n':
    '#!/bin/sh\n[ -z "$REDUCTION_MIKA_URL$REDUCTION_MIKA_TOKEN_FILE" ] || exit 41\nprintf "%s\\n" "$*" > "$MIKA_TEST_DIR/mika-args"\nprintf \'%s\\n\' \'{"status":"fixture_ok"}\'\n';
  await fs.writeFile(cli,fake,{mode:0o700});await fs.writeFile(tokenFile,'fixture-only');
  poison=await listen((_q,r)=>{poisonRequests++;r.writeHead(403).end('unselected fixture');});
  saved=await listen(async(q,r)=>{
   try{
    let body='';for await(const data of q)body+=data;
    const request=JSON.parse(body);
    if(q.url==='/search/v1/tools/search'){
     assert.equal(q.headers.authorization,'Bearer synthetic-search-only');assert.equal(request.query,'fixture lookup');
     searchRequests++;r.writeHead(200,{'content-type':'application/json'}).end(JSON.stringify({results:[{title:sourceReceipt,url:'https://example.invalid/result',summary:'local receipt'}]}));return;
    }
    assert.equal(q.url,'/v1/responses');
    if(request.dots_release_tool_lease){r.writeHead(200,{'Content-Type':'application/json'}).end('{}');return;}
    modelRequests++;
    const names=(request.tools||[]).map(t=>t.name);
    const tool=(name,args)=>({type:'function_call',name,arguments:JSON.stringify(args),call_id:randomUUID()});
    const say=text=>({type:'message',content:[{type:'output_text',text}]});
    let out;
    const isMika=JSON.stringify(request.input).includes('exercise saved Mika connection');
    if(isMika)mikaObservations.push({tools:names,output:(request.input||[]).filter(row=>row.type==='function_call_output').map(row=>String(row.output).slice(0,360))});
    if(names.includes('mika_phone_status') && isMika){
     if(JSON.stringify(request.input).includes('fixture_ok')){mikaAccepted=true;out=say('Local phone connection verified.');}
     else out=tool('mika_phone_status',{summary:'检查模拟手机连接'});
    }else if(names.includes('submit_plan'))out=tool('submit_plan',{nodes:[{title:'Local lookup',task:'Look up the synthetic record.',deps:[],deliverables:[{kind:'text',subject:'Lookup receipt'}]}]});
    else if(names.includes('submit_report'))out=tool('submit_report',{summary:'Local check complete.',report:'Local fixture finished.'});
    else if(names.includes('shell')||names.includes('read')){
     workerRounds++;assert.equal(names.includes('web_search'),expectSearch,'wrong independent search declaration');
     if(expectSearch && !JSON.stringify(request.input).includes(sourceReceipt))out=tool('web_search',{query:'fixture lookup'});
     else {if(expectSearch)receivedResult=true;out=say('Local fixture finished.');}
    } else out=say('Local check complete.');
    r.writeHead(200,{'content-type':'text/event-stream'}).end('data: '+JSON.stringify({type:'response.completed',response:{output:[out],metadata:request.metadata}})+'\n\n');
   }catch(e){error=e;r.writeHead(500).end('{}');}
  });
  const url='http://127.0.0.1:'+saved.address().port,wrong='http://127.0.0.1:'+poison.address().port;
  const env={...process.env,HOME:profile,USERPROFILE:profile,CODEX_HOME:path.join(profile,'.codex'),
   DEEPSEEK_API_KEY:'synthetic-model-decoy',REDUCTION_API_BASE:wrong,REDUCTION_ALPHAXIV_API_KEY:'synthetic-research-decoy',
   REDUCTION_DOT_RESPONSES_URL:wrong+'/obsolete',REDUCTION_MIKA_URL:wrong,REDUCTION_MIKA_TOKEN_FILE:path.join(profile,'poison-token'),REDUCTION_MIKA_CLI:cli,MIKA_TEST_DIR:profile,REDUCTION_OPENAI_REALTIME_KEY:'synthetic-realtime-decoy'};
  const start=()=>open(profile,undefined,env);
  host=await start();const post=(...a)=>host.post(...a);
  const research=body=>post('/chief/research-settings',body);
  assert.equal((await research({action:'status'})).source,'none');
  assert.equal((await research({action:'save',key:'synthetic-research-saved'})).source,'file');
  await saveLocalApi(post,'dot',url+'/v1/responses');
  const dot=await post('/chief/local-api-settings',{id:'dot',action:'read'});
  await assert.rejects(post('/chief/local-api-settings',{action:'save',id:'dot',revision:dot.revision-1,endpoint:wrong,credentialAction:'keep'}));
  const initial=JSON.parse(await host.call('loadSettings',[])),cfg=structuredClone(initial);
  cfg.apiKey='synthetic-voice-unrelated';cfg.autoSpeak=false;cfg.webSearchEnabled=true;
  cfg.agentDirectories=[{projectId:'alpha',path:workspace,writable:false}];
  for(const role of Object.values(cfg.roleModels))role.plugin='dot-astra';
  assert(JSON.parse(await host.call('saveSettings',[JSON.stringify({original:initial,settings:cfg})])).ok);
  const independent=async(action)=>{
   if(variant==='legacy'){
    const route='/chief/local-api-settings',cur=await post(route,{id:'search',action:'read'});
    const result=await post(route,{id:'search',action:'save',revision:cur.revision,endpoint:url+'/search',credentialAction:action,...(action==='replace'?{credential:'synthetic-search-only'}:{})});
    assert.equal(result.credentialSet,action==='replace');return;
   }
   const route='/chief/service-settings',cur=await post(route,{serviceId:'search',action:'read'});
   const saved=await post(route,{action:'save',serviceId:'search',provider:'deepseek',endpoint:url+'/search',contextId:cur.contextId,
    baseRevision:cur.service.revision,requestId:randomUUID(),credentialAction:action,...(action==='replace'?{credential:'synthetic-search-only'}:{})});
   assert(saved.ok);
   if(action==='replace'){const enabled=await post(route,{action:'setEnabled',serviceId:'search',contextId:cur.contextId,baseRevision:saved.service.revision,requestId:randomUUID(),enabled:true});assert(enabled.ok&&enabled.service.enabled);}
  };
  await independent('replace');
  await host.close();host=await start();
  assert.equal((await research({action:'status'})).source,'file');
  assert.equal((await research({action:'clear'})).source,'none');
  await post('/task-harness',{kind:'legacy'});
  async function execute(label){
   const result=await post('/assistant/submit',{project:'alpha',goal:label,request:randomUUID(),files:[]});
   const end=Date.now()+50000;let state;
   while(Date.now()<end){if(error)throw error;state=await post('/chief/detail',{project:'alpha',id:result.id});if(['done','failed','paused','cancelled'].includes(state.status))break;await delay(100);}
   assert.equal(state?.status,'done',state?.error||label);
  }
  await execute('Saved connection search fixture');assert(receivedResult&&searchRequests===1);
  await independent('clear');expectSearch=false;
  await execute('Cleared connection fixture');assert.equal(searchRequests,1);assert.equal(poisonRequests,0);
  assert(modelRequests>0&&workerRounds>=2);
  await saveLocalApi(post,'mika',url+'/mika',tokenFile);
  await post('/chief/tool-plugins',{id:'mika-phone',enabled:true});
  assert(await host.call('submitText',['exercise saved Mika connection']));
  const deadline=Date.now()+15000;
  while(!mikaAccepted&&Date.now()<deadline){if(error)throw error;await delay(100);}
  assert(mikaAccepted,'Mika invocation missing '+JSON.stringify(mikaObservations));
  const actualArgs=await fs.readFile(mikaLog,'utf8');
  assert(actualArgs.includes(url+'/mika') && actualArgs.includes(tokenFile) && !actualArgs.includes('poison-token'));
  assert(mikaAccepted,'Assistant did not consume the local CLI receipt');
  await fs.writeFile(receiptFile,JSON.stringify({status:'passed',variant,restarted:true,modelRequests,workerRounds,searchRequests,
   mikaSavedEndpointAndTokenFile:true,searchCredentialIsolated:true,clearedSearchUnavailable:true,savedAlphaXivEditableWithConflictingEnvironment:true,poisonRequests},null,2));
 } finally{await host?.close();saved?.closeAllConnections();poison?.closeAllConnections();if(saved)await new Promise(r=>saved.close(r));if(poison)await new Promise(r=>poison.close(r));await fs.rm(profile,{recursive:true,force:true,maxRetries:4});}
}
main().catch(e=>{console.error(e.name+': '+e.message);process.exitCode=1;});
