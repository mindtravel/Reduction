// Two real application turns, including a recoverable tool failure and durable result notification.
// The default run uses scripted responses. --real sends this isolated profile’s synthetic turns to DeepSeek.
const assert = require('node:assert/strict');
const fs = require('node:fs/promises');
const path = require('node:path');
const os = require('node:os');
const http = require('node:http');
const crypto = require('node:crypto');
const textDigest = text => crypto.createHash('sha256').update(text,'utf8').digest('hex');
const {once} = require('node:events');
const {Readable} = require('node:stream');
const {pipeline} = require('node:stream/promises');
const {createHash, randomUUID} = require('node:crypto');
const {DatabaseSync} = require('node:sqlite');
const {setTimeout: delay} = require('node:timers/promises');
const {open} = require('../../support/desktop/isolated-host.cjs');
const {saveSettings} = require('../../support/desktop/settings-fixture.cjs');
const submitReply = require('../../support/model/submit-reply-packet.cjs');

const repo = path.resolve(__dirname, '../../../..');
const sha = bytes => createHash('sha256').update(bytes).digest('hex');
const encode = value => new URLSearchParams({v:value}).toString().slice(2);
const targets = text => [...text.matchAll(/\]\((#[^\s)]+)\)/g)].map(match => match[1]);
const parse = text => JSON.parse(text.replace(/^\uFEFF/, ''));
const call = (name, args, id) => ({tool_calls:[{index:0,id,type:'function',function:{name,arguments:JSON.stringify(args)}}]});

async function diagnosticApi(host, profile, action, args = {}, authorized = true) {
  const headers = {'X-Reduction':'1','Content-Type':'application/json'};
  if (authorized) {
    const credential = await fs.readFile(path.join(profile,'config','assistant-'+new URL(host.base).port+'.header'),'utf8');
    headers.Authorization = credential.trim().slice('Authorization: '.length);
  }
  const response = await fetch(host.base+'/diagnostics/'+action,{method:'POST',headers,body:JSON.stringify(args)});
  const body = await response.json();
  return {status:response.status,body};
}

async function diagnosticBytes(host,profile,reference,authorized=true) {
  const headers={'X-Reduction':'1','Content-Type':'application/json'};
  if(authorized) {
    const credential=await fs.readFile(path.join(profile,'config','assistant-'+new URL(host.base).port+'.header'),'utf8');
    headers.Authorization=credential.trim().slice('Authorization: '.length);
  }
  const response=await fetch(host.base+'/diagnostics/evidence-bytes',{method:'POST',headers,body:JSON.stringify({ref:reference})});
  return {status:response.status,type:response.headers.get('content-type'),bytes:Buffer.from(await response.arrayBuffer())};
}

function readDatabase(profile, inspect) {
  const db = new DatabaseSync(path.join(profile,'data','workspace-chiefs','tickets.sqlite3'),{readOnly:true});
  try { db.exec('PRAGMA query_only=ON'); return inspect(db); } finally { db.close(); }
}

function notifications(profile) {
  return readDatabase(profile, db => db.prepare(`SELECT d.id,d.acknowledged,n.ticket,n.project,n.revision,n.card_links,
    s.origin_message_id,s.origin_at,s.source FROM chief_notification_delivery d
    JOIN chief_notification_subscription s ON s.id=d.subscription JOIN chief_notification n ON n.id=d.event
    WHERE n.kind='delivery' ORDER BY n.seq`).all());
}

function counts(profile) {
  return readDatabase(profile, db => ({tickets:db.prepare('SELECT id,status FROM ticket ORDER BY rowid').all(),
    writes:db.prepare("SELECT count(*) AS count FROM workspace_call WHERE name='card' AND reserved=1").get().count}));
}

function delivered(history, row, origin, cardId) {
  if (!row || row.acknowledged !== 1) return null;
  assert.equal(row.source,'desktop');
  assert.equal(row.origin_message_id,origin.id);
  assert.equal(row.origin_at,origin.at);
  const messageId = ['workspace-result-','chief-result-'].map(prefix=>prefix+row.id).find(id=>history.some(message=>message.id===id && message.role==='assistant'));
  if (!messageId) return null;
  const replies = history.filter(message => message.id === messageId);
  if (!replies.length) return null;
  assert.equal(replies.length,1,'Duplicate final notification');
  const reply = replies[0], links = targets(reply.content);
  const actualCard = '#card='+encodeURIComponent(cardId);
  assert(links.includes(actualCard),'Final reply does not link its persisted card');
  assert(JSON.parse(row.card_links).some(link=>link.href===actualCard),'Notification refers to another card');
  assert(links.includes('#chief-report='+encode(row.ticket)+'&project='+encode(row.project)+'&revision='+row.revision),'Wrong report revision');
  const originalIndex=history.findIndex(message=>message.id===origin.id),replyIndex=history.findIndex(message=>message.id===messageId);
  assert(replyIndex>originalIndex && !history.slice(originalIndex+1,replyIndex).some(message=>message.role==='user'),'Reply placed outside original request');
  return reply;
}

function diagnosticDirectory(profile) {
  return path.join(profile,'data','diagnostics');
}

async function filesBelow(directory) {
  const files=[];
  for(const entry of await fs.readdir(directory,{withFileTypes:true})) {
    const file=path.join(directory,entry.name);
    if(entry.isDirectory())files.push(...await filesBelow(file));
    else if(entry.isFile())files.push(file);
  }
  return files.sort();
}

async function snapshotOriginals(profile) {
  const directory=diagnosticDirectory(profile), result={};
  for(const file of await filesBelow(directory)) {
    const relative=path.relative(directory,file).split(path.sep).join('/');
    // Derived indexes, current health and recorder close markers may legitimately change.
    if(!/^(?:v2\/)?(?:traces|evidence|reports)\//.test(relative) && relative!=='manifest.json')continue;
    const bytes=await fs.readFile(file);
    result[relative]={bytes:bytes.length,sha256:sha(bytes)};
  }
  return result;
}

async function assertOriginalsUnchanged(profile, originals) {
  const directory=diagnosticDirectory(profile);
  for(const [relative,expected] of Object.entries(originals)) {
    const bytes=await fs.readFile(path.join(directory,...relative.split('/')));
    assert.equal(bytes.length,expected.bytes,'Original byte length changed: '+relative);
    assert.equal(sha(bytes),expected.sha256,'Original bytes changed: '+relative);
  }
}

async function readEvidence(directory, reference, visited = new Set()) {
  assert([1,2].includes(reference.schemaVersion),'Unknown evidence schema');
  assert.equal(reference.complete,true,'Incomplete evidence cannot pass');
  assert.match(reference.sha256,/^[a-f0-9]{64}$/);
  const generation=reference.schemaVersion===2?path.join(directory,'v2'):directory;
  let bytes;
  if(reference.kind==='text_capture') {
    assert(Array.isArray(reference.segments));
    bytes=Buffer.concat(await Promise.all(reference.segments.map(part=>readEvidence(directory,part,visited))));
  } else bytes=await fs.readFile(path.join(generation,'evidence',reference.sha256.slice(0,2),reference.sha256));
  assert.equal(bytes.length,reference.bytes,'Evidence size mismatch');
  assert.equal(sha(bytes),reference.sha256,'Evidence digest mismatch');
  visited.add(reference.schemaVersion+':'+reference.sha256);
  return bytes;
}

async function verifyReferences(directory,value,visited,depth=0) {
  assert(depth<=128,'Evidence nesting limit exceeded');
  if(!value||typeof value!=='object')return;
  if(typeof value.schemaVersion==='number'&&typeof value.sha256==='string'&&typeof value.complete==='boolean'&&value.bytes!==undefined) {
    const bytes=await readEvidence(directory,value,visited);
    if(value.mimeType==='application/json'&&value.kind!=='text_capture') {
      let decoded;
      try { decoded=JSON.parse(bytes.toString('utf8')); }
      catch { assert.notEqual(value.name,'event-data','Event JSON evidence must be valid JSON');return; }
      await verifyReferences(directory,decoded,visited,depth+1);
    }
    return;
  }
  for(const item of Object.values(value))await verifyReferences(directory,item,visited,depth+1);
}

async function loadTrace(profile,traceId) {
  assert.match(traceId,/^[A-Za-z0-9][A-Za-z0-9._-]{0,159}$/);
  const directory=diagnosticDirectory(profile),folder=path.join(directory,'v2','traces',traceId);
  const files=(await fs.readdir(folder,{withFileTypes:true})).filter(entry=>entry.isFile()&&entry.name.endsWith('.jsonl')).map(entry=>entry.name).sort();
  assert(files.length,'Missing explicit v2 trace segments');
  const events=[],visited=new Set(),segments=[],identities=new Set();
  for(const file of files) {
    const bytes=await fs.readFile(path.join(folder,file)),text=bytes.toString('utf8');
    assert(text.endsWith('\n'),'Partial event line in '+file);
    segments.push({file,bytes:bytes.length,sha256:sha(bytes)});
    const lines=text.slice(0,-1).split('\n');
    for(const line of lines) {
      assert(line.length,'Empty diagnostic event line');
      const row=JSON.parse(line);
      assert.equal(row.schemaVersion,2);assert.equal(row.contractVersion,2);assert.equal(row.traceId,traceId);
      assert.match(row.recordDigest,/^[a-f0-9]{64}$/,'Missing event envelope digest');
      assert.equal(row.segmentId,file.slice(0,-6));
      assert.equal(row.completeness,'complete','Trace has a recorded capture gap');
      assert.deepEqual(row.contractIssues,[],'Event violates the declared catalog: '+row.eventType);
      assert(!identities.has(row.eventId),'Duplicate stable event identity');identities.add(row.eventId);
      const payload=await readEvidence(directory,row.dataRef,visited),data=JSON.parse(payload.toString('utf8'));
      await verifyReferences(directory,data,visited);
      events.push({...row,data});
    }
  }
  return {events,evidenceCount:visited.size,segments,traceSha256:sha(JSON.stringify(segments))};
}

function reportSummary(report) {
  return {status:report.status,complete:report.complete,rulesVersion:report.rulesVersion,profile:report.profile,
    throughEventId:report.throughEventId,eventCount:report.eventCount,evidenceCount:report.evidenceCount,
    gaps:report.gaps,observedDiagnosticEdges:report.observedDiagnosticEdges};
}

async function persistedReport(host,profile,traceId) {
  const saved=await diagnosticApi(host,profile,'report',{traceId});
  assert.equal(saved.status,200,'Report persistence failed');
  assert.equal(saved.body.traceId,traceId);assert.match(saved.body.sha256,/^[a-f0-9]{64}$/);
  const file=path.join(diagnosticDirectory(profile),'v2','reports',traceId,saved.body.sha256+'.json');
  const bytes=await fs.readFile(file);
  assert.equal(bytes.length,saved.body.bytes);assert.equal(sha(bytes),saved.body.sha256);
  const report=parse(bytes.toString('utf8'));
  assert.equal(report.traceId,traceId);assert.equal(report.rulesVersion,2);
  return {report,reference:{...saved.body,file:path.relative(profile,file).split(path.sep).join('/')}};
}

async function completeTraceReport(host,profile,traceId,wait) {
  let latest,readFailure;
  try {
    return await wait(async()=>{
      const verified=await diagnosticApi(host,profile,'verify',{traceId});
      assert.equal(verified.status,200);
      latest=verified.body;
      if(!latest.complete)return null;
      assert.equal(latest.status,'complete');assert.deepEqual(latest.gaps,[]);
      const api=await diagnosticApi(host,profile,'trace',{traceId});
      assert.equal(api.status,200);assert.equal(api.body.schemaVersion,2);assert.equal(api.body.legacy,false);
      if(!api.body.storageComplete||api.body.issues.length)return null;
      let trace;
      try { trace=await loadTrace(profile,traceId);readFailure=undefined; }
      catch(error) { readFailure=error.message;return null; }
      if(JSON.stringify(api.body.events.map(row=>row.eventId))!==JSON.stringify(trace.events.map(row=>row.eventId)))return null;
      if(latest.eventCount!==trace.events.length||latest.throughEventId!==trace.events.at(-1).eventId)return null;
      const saved=await persistedReport(host,profile,traceId);
      if(!saved.report.complete||saved.report.throughEventId!==latest.throughEventId)return null;
      assert.equal(saved.report.eventCount,trace.events.length);
      assert.equal(saved.report.uiRendered,false,'Headless acceptance must not invent a page-render acknowledgement');
      assert(saved.report.checks.some(check=>check.stage==='ui'&&check.status==='not_applicable'));
      return {trace,...saved};
    },'complete v2 report for '+traceId,60_000);
  }catch(error){
    if(latest)await fs.writeFile(path.join(profile,'partial-report-'+traceId+'.json'),JSON.stringify(latest,null,2)+'\n');
    throw Error(error.message+'; latest gaps: '+JSON.stringify(latest?.gaps||[])+'; physical read: '+(readFailure||'no read error'),{cause:error});
  }
}

async function requireCleanRecorderClose(profile,traces) {
  const processes=new Set(traces.flatMap(trace=>trace.events.map(row=>row.processInstanceId)));
  for(const processId of processes) {
    const closed=parse(await fs.readFile(path.join(diagnosticDirectory(profile),'v2','recorders',processId+'.closed.json'),'utf8'));
    assert.equal(closed.processInstanceId,processId,'Normal shutdown was not confirmed by the recorder');
    assert(closed.closedAtUtc);
  }
}

async function negativeReportControls(profile,traceId,sourceTrace,env) {
  // All deliberate damage happens in this fresh sibling fixture. The successful source is never modified.
  const negativeProfile=profile+'-negative-'+randomUUID();
  await fs.cp(profile,negativeProfile,{recursive:true,errorOnExist:true,force:false});
  const exportDir=path.join(negativeProfile,'negative-controls');
  await fs.mkdir(exportDir);
  const acknowledgements=sourceTrace.events.filter(row=>row.eventType==='notification.acknowledged');
  assert(acknowledgements.length);
  const removeIds=new Set(acknowledgements.map(row=>row.eventId)),removed=[];
  for(const segment of sourceTrace.segments) {
    const file=path.join(diagnosticDirectory(negativeProfile),'v2','traces',traceId,segment.file);
    const lines=(await fs.readFile(file,'utf8')).match(/[^\n]*\n/g)||[];
    const kept=lines.filter(line=>{
      if(removeIds.has(JSON.parse(line).eventId)){removed.push(line);return false;}
      return true;
    });
    if(kept.length!==lines.length)await fs.writeFile(file,kept.join(''));
  }
  await fs.writeFile(path.join(exportDir,'removed-acknowledgements.jsonl'),removed.join(''));
  let negativeHost;
  try {
    const before=counts(negativeProfile);
    negativeHost=await open(negativeProfile,process.env.REDUCTION_TEST_LIBRARY,env);
    const missing=await diagnosticApi(negativeHost,negativeProfile,'verify',{traceId});
    assert.equal(missing.status,200);assert.equal(missing.body.complete,false);assert.equal(missing.body.status,'partial');
    assert(missing.body.gaps.some(gap=>gap.code==='missing_stage'&&gap.field==='delivery'),'Missing ACK was not identified as a delivery gap');
    const missingSaved=await persistedReport(negativeHost,negativeProfile,traceId);
    assert.equal(missingSaved.report.complete,false);
    const reference=sourceTrace.events.find(row=>row.eventType==='model.request').dataRef;
    const evidenceFile=path.join(diagnosticDirectory(negativeProfile),'v2','evidence',reference.sha256.slice(0,2),reference.sha256);
    const original=await fs.readFile(evidenceFile);
    await fs.writeFile(path.join(exportDir,'original-evidence-'+reference.sha256),original);
    await fs.appendFile(evidenceFile,Buffer.from('\nNEGATIVE_CONTROL_CORRUPTION\n'));
    const corrupted=await diagnosticApi(negativeHost,negativeProfile,'verify',{traceId});
    assert.equal(corrupted.status,200);assert.equal(corrupted.body.complete,false);
    assert(corrupted.body.gaps.some(gap=>['evidence_unavailable','evidence_unreadable'].includes(gap.code)&&/digest|size/i.test(gap.detail)),
      'Corrupted persisted bytes were not identified by the production verifier');
    const corruptSaved=await persistedReport(negativeHost,negativeProfile,traceId);
    assert.equal(corruptSaved.report.complete,false);
    assert.deepEqual(counts(negativeProfile),before,'Opening or verifying diagnostics must not replay a business operation');
    return {profile:negativeProfile,reports:[missingSaved.report,corruptSaved.report],
      references:[missingSaved.reference,corruptSaved.reference],
      controls:['production verifier rejects removed acknowledgement','production verifier rejects corrupted evidence bytes'],
      removedEventIds:[...removeIds],corruptedEvidence:reference.sha256};
  } finally { await negativeHost?.close(); }
}

function requireEvent(events,type) {
  const found=events.filter(event=>event.eventType===type);
  assert(found.length,'Missing '+type);
  return found;
}

function verifyConversationTrace(trace, original, expectedReply, options = {}) {
  const events=trace.events;
  const starts=requireEvent(events,'trace.started');
  assert.equal(starts.length,1,'Each originating action must declare its coverage once');
  assert.equal(starts[0].data.profile,'text_chat');
  assert.equal(starts[0].data.profileVersion,2);
  assert.equal(starts[0].data.conditions.uiSubscribed,false);
  assert.equal(starts[0].data.conditions.remoteExpected,false);
  assert(starts[0].businessRefs.conversationId,'Missing stable conversation identity');
  assert.equal(starts[0].businessRefs.originMessageId,original.id);
  const input=requireEvent(events,'conversation.input.persisted');
  assert(input.some(event=>event.data.contentDigest===textDigest(original.content)&&event.data.length===original.content.length&&!('text' in event.data)),'Input fact does not identify the saved user text by digest alone');
  requireEvent(events,'model.request'); requireEvent(events,'model.response'); requireEvent(events,'model.wire.request');
  assert(events.some(event=>['model.wire.response','model.wire.response_batch'].includes(event.eventType)),'Missing actual model response frames');
  requireEvent(events,'model.tool.dispatched'); requireEvent(events,'model.tool.result');
  requireEvent(events,'tool.requested'); requireEvent(events,'tool.returned');
  const replyType=options.notification?'conversation.delivery.persisted':'conversation.reply.persisted';
  const replies=requireEvent(events,replyType);
  assert(replies.some(event=>event.data.messageId===expectedReply.id&&event.data.displayedContentDigest===textDigest(expectedReply.content)&&event.data.length===expectedReply.content.length&&!('content' in event.data)),'Persisted reply differs from its diagnostic identity');
  if(options.notification) {
    requireEvent(events,'task.accepted'); requireEvent(events,'task.inputs'); requireEvent(events,'task.state.persisted');
    requireEvent(events,'notification.published');requireEvent(events,'notification.received');
    assert(requireEvent(events,'notification.acknowledged').some(event=>event.data.acknowledged===true),'Missing acknowledged notification');
    if(options.requireFailure!==false) {
      const failed=events.findIndex(event=>['tool.returned','tool.raw_result','model.tool.result'].includes(event.eventType)&&event.data.status==='FAILED'&&event.data.text);
      assert(failed>=0,'Recoverable tool failure did not retain its original text');
      assert(events.slice(failed+1).some(event=>['tool.returned','tool.raw_result','model.tool.result'].includes(event.eventType)&&event.data.status==='SUCCEEDED'),'No later successful tool result');
    }
    assert(events.some(event=>event.eventType==='tool.receipt.persisted'&&event.data.receipts?.some(receipt=>receipt.kind==='card')),'Missing saved card revision receipt');
  } else {
    assert(events.some(event=>event.eventType==='tool.requested'&&event.data.name==='read_card'),'Follow-up did not actually read the saved card');
    assert(events.some(event=>event.eventType==='model.tool.result'&&event.data.name==='read_card'&&event.data.text.includes(options.marker)),'Read result lost card marker');
  }
  return {events:events.length,modelRequests:events.filter(event=>event.eventType==='model.request').length,
    evidenceCount:trace.evidenceCount,traceSha256:trace.traceSha256,segments:trace.segments,
    conversationId:starts[0].businessRefs.conversationId};
}

async function liveDeepSeekCredential() {
  const authFile=process.env.REDUCTION_TEST_DEEPSEEK_AUTH_FILE;
  if(authFile?.trim()){
    assert(path.isAbsolute(authFile),'The OpenCode auth path must be absolute');
    try {
      const provider=JSON.parse(await fs.readFile(authFile,'utf8')).deepseek;
      if(provider?.type==='api' && typeof provider.key==='string' && provider.key.trim())return provider.key;
    }catch{/* A malformed credential file must not reach diagnostic output. */}
    throw Error('The explicitly supplied OpenCode auth file needs a readable deepseek entry with type=api and a nonempty key');
  }
  const key=process.env.DEEPSEEK_API_KEY;
  assert(key?.trim(),'DeepSeek live diagnostics requires REDUCTION_TEST_DEEPSEEK_AUTH_FILE or DEEPSEEK_API_KEY');
  return key;
}

async function main() {
  const real=process.argv.includes('--real');
  const liveKey = real ? await liveDeepSeekCredential() : null;
  const profile=process.env.REDUCTION_TEST_PROFILE ? path.resolve(process.env.REDUCTION_TEST_PROFILE) : await fs.mkdtemp(path.join(os.tmpdir(),'reduction-diagnostics-'));
  await fs.mkdir(profile,{recursive:true});
  assert.equal((await fs.readdir(profile)).length,0,'Diagnostic fixture requires a fresh empty profile');
  const token=randomUUID(),marker='DIAGNOSTIC-CARD-'+token,title='诊断验收-'+token;
  const secret='sk-diagnostic-fixture-'+token.replaceAll('-','');
  const first='请交给 personal 工作区新建卡片“'+title+'”，正文完整写入“'+marker+'”。'+
    (real?'请创建后实际回读核对。':'这是诊断回归：先用 card 工具读取这张尚未存在的卡，保存不存在的工具报错，然后继续创建并回读。该次只读失败是预期，不要停下或请求确认。')+
    '完成后返回卡片链接。只操作这张新测试卡，不联网，不读其它资料。';
  const second='请实际读取刚才创建的“'+title+'”，逐字回复卡片中的 DIAGNOSTIC-CARD 标记。请用 read_card 读回，不能只凭上一轮记忆回答，不修改卡片。';
  let host,server,serverFailure;
  const evidence={mode:real?'real-deepseek':'synthetic',profile,marker,title,startedAt:new Date().toISOString()};
  const library=path.resolve(process.env.REDUCTION_TEST_LIBRARY||path.join(repo,'platform/windows/build/install/reduction/lib'));
  const jars=(await fs.readdir(library)).filter(name=>name.endsWith('.jar')).sort();
  assert(jars.some(name=>/diagnostics[^/]*\.jar$/.test(name)),'The selected package does not contain the independent diagnostics component');
  evidence.runtime={library,jars:await Promise.all(jars.map(async name=>{
    const bytes=await fs.readFile(path.join(library,name));return {name,bytes:bytes.length,sha256:sha(bytes)};
  }))};
  const callsObserved=[];
  const wait=async(test,label,ms=real?20*60*1000:60_000)=>{
    const deadline=Date.now()+ms;while(Date.now()<deadline){if(serverFailure)throw serverFailure;const result=await test();if(result)return result;await delay(real?1000:100);}throw Error('Timeout: '+label);
  };
  function model(body) {
    const specs=(body.tools||[]).map(row=>row.function),names=new Set(specs.map(row=>row.name));
    const userIndex=body.messages.findLastIndex(row=>row.role==='user'),user=body.messages[userIndex]?.content||'';
    const outputs=body.messages.slice(userIndex+1).filter(row=>row.role==='tool');
    if(names.has('send_request')) {
      if(user===first) return call('send_request',{chief:'personal',message:first,brief:first},'dispatch');
      if(user===second) {
        if(!outputs.length)return call('read_card',{card_ref:title},'read-followup');
        assert(outputs.at(-1).content.includes(marker),'Actual follow-up read lost marker');
        return submitReply.delta('diagnostic-followup-' + randomUUID(), '已按要求补充。', marker);
      }
      assert.fail('Unexpected Assistant request');
    }
    if(!names.size)return{content:'诊断验收卡已完成，已保存并回读。'};
    const input=JSON.parse(user);
    assert.equal(input.goal,first);
    if(names.has('submit_plan'))return call('submit_plan',{nodes:[{title:'创建诊断测试卡',task:first,deps:[],deliverables:[{kind:'card',subject:title,action:'card.write'}]}]},'plan');
    if(names.has('submit_report'))return call('submit_report',{report:'测试卡创建和回读完成，标记为 '+marker,summary:'诊断验收卡已完成。'},'report');
    assert(names.has('card'));
    if(outputs.length===0)return call('card',{card:title,do:{source:true}},'missing-card');
    if(outputs.length===1){assert(outputs[0].content.length>0);return call('card',{card:title,deliverable:'item-1',do:{create:'<html><body><p>'+marker+'</p></body></html>'}},'create-card');}
    if(outputs.length===2)return call('card',{card:title,do:{source:true}},'verify-card');
    assert.equal(outputs.length,3);assert(outputs.at(-1).content.includes(marker));
    return{content:'已新建并回读核对 '+marker};
  }
  try {
    const workflow=path.join(profile,'config','workflow'),workspace=path.join(profile,'workspace');
    await fs.mkdir(workflow,{recursive:true});await fs.mkdir(workspace,{recursive:true});
    await fs.writeFile(path.join(workflow,'workspaces.json'),JSON.stringify({personal:{profile:'personal',card:['read','edit','deliver'],usePersonalCards:true}}));
    // The child receives a disposable local token. Only the official HTTPS request carries the release credential.
    server=http.createServer(async(req,res)=>{
      const cancelled=new AbortController();
      res.once('close',()=>{if(!res.writableFinished)cancelled.abort();});
      try {
        if(req.method!=='POST'||req.url!=='/v1/chat/completions'||req.headers.authorization!=='Bearer '+secret){
          res.writeHead(403).end();return;
        }
        const chunks=[];for await(const bytes of req)chunks.push(bytes);
        const body=JSON.parse(Buffer.concat(chunks).toString('utf8'));
        if(real){
          assert.equal(body.model,'deepseek-flash');
          const upstream=await fetch('https://api.deepseek.com/chat/completions',{
            method:'POST',headers:{'Content-Type':'application/json',Authorization:'Bearer '+liveKey},
            body:JSON.stringify(body),redirect:'error',signal:cancelled.signal
          });
          if(!upstream.ok){
            await upstream.body?.cancel();
            throw Error('DeepSeek returned HTTP '+upstream.status);
          }
          assert(upstream.body && upstream.headers.get('content-type')?.includes('text/event-stream'),'Expected a DeepSeek stream');
          res.writeHead(200,{'Content-Type':'text/event-stream'});
          await pipeline(Readable.fromWeb(upstream.body),res);
          callsObserved.push({provider:'deepseek',model:body.model,httpStatus:upstream.status});
        }else{
          callsObserved.push({model:body.model,tools:(body.tools||[]).map(row=>row.function.name)});
          const delta=model(body);
          res.writeHead(200,{'Content-Type':'text/event-stream'});
          res.end('data: '+JSON.stringify({choices:[{index:0,delta,finish_reason:delta.tool_calls?'tool_calls':'stop'}]})+'\\n\\ndata: [DONE]\\n\\n');
        }
      }catch(error){
        serverFailure=error;
        if(!res.headersSent)res.writeHead(502);
        res.end();
      }
    });
    server.listen(0,'127.0.0.1');await once(server,'listening');
    const env=Object.fromEntries(Object.entries(process.env).filter(([key])=>!key.startsWith('REDUCTION_')));
    env.REDUCTION_TOOLS_DIR=path.join(profile,'tools');
    host=await open(profile,process.env.REDUCTION_TEST_LIBRARY,env);
    const settings=JSON.parse(await host.call('loadSettings',[]));
    settings.opencodeEnabled=true;settings.opencodeWriteEnabled=false;settings.autoSpeak=false;settings.webSearchEnabled=false;
    settings.agentDirectories=[{projectId:'personal',path:workspace,access:'read'}];
    for(const [role,selection]of Object.entries(settings.roleModels)){
      selection.plugin='deepseek';
      selection[selection.plugin]={baseUrl:'http://127.0.0.1:'+server.address().port+'/v1',model:real?'deepseek-flash':'diagnostic-'+role,key:secret};
    }
    assert(await saveSettings(host.call.bind(host),settings));
    assert.equal((await diagnosticApi(host,profile,'status',{},false)).status,403,'Unauthenticated diagnostics must not be readable');
    assert(await host.call('submitText',[first]));
    const task=await wait(async()=>{const tasks=await host.post('/chief/list',{project:'personal'});assert(tasks.length<=1,'Duplicate diagnostic task');return tasks[0];},'initial task');
    console.log(JSON.stringify({stage:'task-started',profile,ticket:task.id,mode:evidence.mode}));
    await wait(async()=>{const detail=await host.post('/chief/detail',{project:'personal',id:task.id});if(['paused','failed','cancelled'].includes(detail.status))throw Error('Diagnostic task did not complete: '+detail.error);return detail.status==='done';},'card delivery');
    const cards=JSON.parse(await host.call('listCards',[])).filter(card=>card.name===title);
    assert.equal(cards.length,1,'Expected one test card');const card=cards[0];
    const cardBody=await host.call('readCard',[card.id]);assert(cardBody.includes(marker));
    const firstHistory=JSON.parse(await host.call('loadHistory',[]));
    const firstOrigin=firstHistory.find(row=>row.role==='user'&&row.content===first);assert(firstOrigin);
    const firstReply=await wait(async()=>{const history=JSON.parse(await host.call('loadHistory',[]));return delivered(history,notifications(profile).find(row=>row.ticket===task.id),firstOrigin,card.id);},'original conversation final notification',real?5*60*1000:60_000);
    console.log(JSON.stringify({stage:'notification-persisted',messageId:firstReply.id}));
    assert(await host.call('submitText',[second]));
    const followup=await wait(async()=>{const history=JSON.parse(await host.call('loadHistory',[]));const index=history.findIndex(row=>row.role==='user'&&row.content===second);if(index<0)return null;const reply=history.slice(index+1).find(row=>row.role==='assistant'&&!/^(?:chief|workspace)-result-/.test(row.id)&&row.content.includes(marker));return reply&&{origin:history[index],reply};},'follow-up read and answer');
    const firstChecked=await completeTraceReport(host,profile,firstOrigin.id,wait);
    const secondChecked=await completeTraceReport(host,profile,followup.origin.id,wait);
    const firstTrace=firstChecked.trace,secondTrace=secondChecked.trace;
    evidence.first=verifyConversationTrace(firstTrace,firstOrigin,firstReply,{notification:true,requireFailure:!real});
    evidence.observedFailures=firstTrace.events.filter(event=>['tool.returned','tool.raw_result','model.tool.result'].includes(event.eventType)&&event.data.status==='FAILED')
      .map(event=>({eventId:event.eventId,eventType:event.eventType,errorCode:event.data.errorCode,textBytes:Buffer.byteLength(event.data.text||'')}));
    evidence.second=verifyConversationTrace(secondTrace,followup.origin,followup.reply,{marker});
    assert.equal(evidence.first.conversationId,evidence.second.conversationId,'Two turns are not linked to the same persisted conversation');
    evidence.traceIds=[firstOrigin.id,followup.origin.id];evidence.card={id:card.id,sha256:sha(cardBody)};
    evidence.completeReports=[firstChecked.reference,secondChecked.reference];
    evidence.reportSummaries=[reportSummary(firstChecked.report),reportSummary(secondChecked.report)];
    const builds=[...new Set([...firstTrace.events,...secondTrace.events].map(row=>row.build))];
    assert.equal(builds.length,1,'A conversation unexpectedly spans different runtime builds');
    assert.match(builds[0],/^[a-f0-9]{64}$/,'The running package must identify its frozen source');
    evidence.runtime.build=builds[0];
    const status=await diagnosticApi(host,profile,'status');assert.equal(status.status,200);assert.equal(status.body.retention,'retain_all');assert.equal(status.body.automaticDeletion,false);assert.equal(status.body.complete,true,'Diagnostic storage reports incomplete data');
    const apiTrace=await diagnosticApi(host,profile,'trace',{traceId:firstOrigin.id});assert.equal(apiTrace.status,200);assert.equal(apiTrace.body.events.length,firstTrace.events.length);
    assert.equal(apiTrace.body.storageComplete,true);assert.deepEqual(apiTrace.body.issues,[]);
    const catalog=await diagnosticApi(host,profile,'catalog');assert.equal(catalog.status,200);assert.equal(catalog.body.version,2);
    assert(catalog.body.profiles.includes('text_chat'));
    const firstPayload=firstTrace.events[0].dataRef;const apiEvidence=await diagnosticApi(host,profile,'evidence',{ref:firstPayload});assert.equal(apiEvidence.status,200);assert.equal(sha(Buffer.from(apiEvidence.body.base64,'base64')),firstPayload.sha256);
    const streamedReference=[...firstTrace.events,...secondTrace.events].map(row=>row.dataRef).sort((a,b)=>b.bytes-a.bytes)[0];
    const rawEvidence=await diagnosticBytes(host,profile,streamedReference);
    assert.equal(rawEvidence.status,200);assert(rawEvidence.type.startsWith('application/octet-stream'));
    assert.equal(rawEvidence.bytes.length,streamedReference.bytes);assert.equal(sha(rawEvidence.bytes),streamedReference.sha256);
    assert.equal((await diagnosticBytes(host,profile,streamedReference,false)).status,403,'Unauthenticated binary evidence must be denied');
    evidence.binaryEvidence={bytes:streamedReference.bytes,sha256:streamedReference.sha256,unauthorizedStatus:403};
    const dropped={...firstTrace,events:firstTrace.events.filter(event=>event.eventType!=='notification.acknowledged')};
    assert.throws(()=>verifyConversationTrace(dropped,firstOrigin,firstReply,{notification:true,requireFailure:!real}),/notification.acknowledged/);
    const corrupted={...firstPayload,sha256:'0'.repeat(64)};
    await assert.rejects(()=>readEvidence(path.join(profile,'data','diagnostics'),corrupted));
    evidence.negativeControls=['trace assertions reject missing acknowledgement','evidence reader rejects modified digest'];
    for(const file of await filesBelow(diagnosticDirectory(profile)))assert(!(await fs.readFile(file)).includes(Buffer.from(secret)),'Fixture credential reached diagnostic disk');
    const beforeCounts=counts(profile);
    const beforeModelCalls=callsObserved.length;
    const originals=await snapshotOriginals(profile);
    await fs.writeFile(path.join(profile,'original-diagnostic-files.json'),JSON.stringify(originals,null,2)+'\n');
    await fs.writeFile(path.join(profile,'history-before-restart.json'),await host.call('loadHistory',[]));
    await host.close();host=undefined;
    await requireCleanRecorderClose(profile,[firstTrace,secondTrace]);
    await assertOriginalsUnchanged(profile,originals);
    host=await open(profile,process.env.REDUCTION_TEST_LIBRARY,env);
    const afterHistory=JSON.parse(await host.call('loadHistory',[]));
    assert.equal(afterHistory.filter(row=>row.id===firstReply.id).length,1);assert.equal(afterHistory.find(row=>row.id===firstReply.id).content,firstReply.content);
    assert.equal(afterHistory.find(row=>row.id===followup.reply.id).content,followup.reply.content);
    assert.equal(sha(await host.call('readCard',[card.id])),sha(cardBody));
    assert.deepEqual(counts(profile),beforeCounts,'Restart duplicated task or card write');
    if(!real)assert.equal(callsObserved.length,beforeModelCalls,'Restart or diagnostic queries unexpectedly invoked a model');
    assert.equal((await loadTrace(profile,firstOrigin.id)).traceSha256,firstTrace.traceSha256,'Restart changed first trace');
    assert.equal((await loadTrace(profile,followup.origin.id)).traceSha256,secondTrace.traceSha256,'Restart changed follow-up trace');
    await assertOriginalsUnchanged(profile,originals);
    const restartedFirst=await completeTraceReport(host,profile,firstOrigin.id,wait);
    const restartedSecond=await completeTraceReport(host,profile,followup.origin.id,wait);
    assert.equal(restartedFirst.report.throughEventId,firstChecked.report.throughEventId,'Normal restart appended unexplained events to the first conversation');
    assert.equal(restartedSecond.report.throughEventId,secondChecked.report.throughEventId,'Normal restart appended unexplained events to the follow-up');
    assert(![...restartedFirst.trace.events,...restartedSecond.trace.events].some(row=>row.eventType==='recovery.observed'),
      'Normal shutdown must not manufacture a crash recovery observation');
    evidence.restartReports=[restartedFirst.reference,restartedSecond.reference];
    await host.close();host=undefined;
    const beforeNegative=await snapshotOriginals(profile);
    const negative=await negativeReportControls(profile,firstOrigin.id,firstTrace,env);
    if(serverFailure)throw serverFailure;
    if(!real)assert.equal(callsObserved.length,beforeModelCalls,'Reading damaged diagnostics must not invoke a model');
    await assertOriginalsUnchanged(profile,beforeNegative);
    const {verifyDiagnosticReports}=await import('../../logging/diagnostics/diagnostics.mjs');
    const reports=[firstChecked.report,secondChecked.report,restartedFirst.report,restartedSecond.report,...negative.reports];
    const coverage=await verifyDiagnosticReports(reports);
    assert.deepEqual(coverage.observedEdges,['DL01','DL02','DL03','DL04','DL05','DL06']);
    await fs.writeFile(path.join(profile,'diagnostic-verification-reports.json'),JSON.stringify(reports,null,2)+'\n');
    evidence.observedDiagnosticEdges=coverage.observedEdges;
    evidence.stateMachine=coverage;
    evidence.negativeControls.push(...negative.controls);
    evidence.negativeProfile=negative.profile;
    evidence.negativeReports=negative.references;
    evidence.originalFilesVerified=Object.keys(beforeNegative).length;
    evidence.coverageLimit='Complete for the declared headless two-turn text profiles, including actual model/tool boundaries, business readback, publication, persisted notification and acknowledgement. DL03/DL04/DL06 are observed through production verification of deliberately damaged fresh copies. UI rendering, voice, device and remote-device coverage require their own declared profiles and acceptance.';
    evidence.restartVerified=true;evidence.notificationAcknowledged=true;evidence.retention=status.body.retention;
    evidence.modelCalls=callsObserved.length;
    if(real){assert(callsObserved.length>0);evidence.upstream=callsObserved;}
    evidence.completedAt=new Date().toISOString();evidence.passed=true;
    await fs.writeFile(path.join(profile,'history-after-restart.json'),JSON.stringify(afterHistory,null,2));
    await fs.writeFile(path.join(profile,'diagnostics-evidence.json'),JSON.stringify(evidence,null,2)+'\n');
    if(process.env.REDUCTION_TEST_EVIDENCE_JSON)await fs.writeFile(process.env.REDUCTION_TEST_EVIDENCE_JSON,JSON.stringify(evidence,null,2)+'\n');
    console.log(JSON.stringify(evidence,null,2));console.log('PASS v2 complete two-turn reports, all DL01-DL06 edges, tool recovery, durable notification and preserved restart evidence');
  }catch(error){await fs.writeFile(path.join(profile,'diagnostics-failure.json'),JSON.stringify({message:error.message,stack:error.stack,at:new Date().toISOString()},null,2));throw error;}
  finally{await host?.close();if(server){server.closeAllConnections();await new Promise(resolve=>server.close(resolve));}}
}

if(require.main===module)main().catch(error=>{console.error(error);process.exitCode=1;});
module.exports={readEvidence,loadTrace,verifyConversationTrace,snapshotOriginals,assertOriginalsUnchanged};
