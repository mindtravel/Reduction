const {saveSettings} = require('../../support/desktop/settings-fixture.cjs');
const submitReply = require('../../support/model/submit-reply-packet.cjs');
// Exercise isolated Chief/Staff/Assistant flows through a real desktop host and browser.
// All model replies are deterministic fixtures served on loopback.
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const os = require('node:os');
const http = require('node:http');
const {spawn} = require('node:child_process');
const {once} = require('node:events');
const {randomUUID, createHash} = require('node:crypto');

const repo = path.resolve(__dirname, '../../../..');
const hash = text => createHash('sha256').update(text).digest('hex');
const cards = [
  {title:'Link fixture/Index', marker:'SYNTHETIC-INDEX-03'},
  {title:'Link fixture/Detail A', marker:'SYNTHETIC-A-17'},
  {title:'Link fixture/Detail [B]', marker:'SYNTHETIC-B-29'}
];
const goal = 'Deliver the three fixture cards, one per named assignment.';
const question = 'Collect the three fixture deliveries.';
const promptReply = 'Three fixtures are ready.';
const pinnedQuestion = 'Read the pinned fixture report.';
const oldQuestion = 'Read the frozen version before publication.';
const delay = ms => new Promise(resolve => setTimeout(resolve, ms));

async function main() {
  const temp = fs.mkdtempSync(path.join(os.tmpdir(), 'reduction-delivery-links-'));
  const config = path.join(temp,'config'), data = path.join(temp,'data'), workspace = path.join(temp,'workspace');
  fs.mkdirSync(path.join(config,'workflow'),{recursive:true});
  fs.mkdirSync(workspace);
  const references=process.argv.includes('--read-references') ? require('./card-read-references.cjs')() : null;
  const feedback=process.argv.includes('--github-feedback') ? require('../../integration/application/plugin-tools/github-feedback-card.cjs')() : null;
  const grant=feedback ? {profile:'personal',card:['read','edit','deliver'],cardNames:[feedback.title],usePersonalCards:true}
    : references ? {profile:'personal',card:['read'],usePersonalCards:true} : {profile:'personal',card:['read','edit','deliver']};
  fs.writeFileSync(path.join(config,'workflow','workspaces.json'),JSON.stringify({links:grant}));
  const evidence = {fixture:'Synthetic three-card delivery links',cards:[],stages:[]};
  let desktop, browser, ticket, observed, providerFailure, lastStatus, firstRevision, finalRevision;
  const call = (id,name,args) => ({tool_calls:[{index:0,id,type:'function',function:{name,arguments:JSON.stringify(args)}}]});
  function model(body) {
    if (feedback) return feedback.model(body,call);
    if (references) return references.model(body);
    const available = new Set((body.tools || []).map(t=>t.function.name));
    const current=body.messages.findLastIndex(m=>m.role==='user');
    const outputs=body.messages.slice(current+1).filter(m=>m.role==='tool');
    if (available.has('read_result')) {
      const text=body.messages[current].content;
      assert([question,pinnedQuestion,oldQuestion].includes(text));
      const revision=text===pinnedQuestion?finalRevision:text===oldQuestion?firstRevision:'';
      if (!outputs.length) return call('read-ticket','read_result',{reply_ref:'links/'+ticket+'/'+revision+'/0'});
      const projection=JSON.parse(outputs[0].content);
      if (text===oldQuestion) {
        assert.deepEqual(projection.cards || [],[]);
        return submitReply.delta('delivery-history-' + randomUUID(), '这是发布前的历史报告。', 'Historical pre-publication report.');
      }
      assert.deepEqual([...new Set(projection.cards)].sort(),evidence.cards.map(c=>c.href).sort());
      if(text===pinnedQuestion) {
        evidence.pinnedReportTargets=projection.cards;
        return submitReply.delta('delivery-pinned-' + randomUUID(), '已核对固定报告。', 'Pinned fixture report checked.');
      }
      if (outputs.length===1) return call('repeat-receipt','read_result',{reply_ref:'links/'+ticket+'//0'});
      observed=JSON.parse(outputs.at(-1).content);
      assert.deepEqual(observed.cards,projection.cards);
      // The model preserves one target and intentionally omits the other two.
      return submitReply.delta('delivery-answer-' + randomUUID(), '三份样例已就绪。', promptReply+' [Index]('+evidence.cards[0].href+')');
    }
    if (available.has('submit_plan')) return call('plan','submit_plan',{nodes:cards.map((c,i)=>({
      title:'Fixture '+(i+1),task:'link-fixture-'+i,deps:[],deliverables:[{kind:'card',subject:c.title}]
    }))});
    if (available.has('submit_report')) return call('report','submit_report',{summary:'Three synthetic cards delivered.',report:'Completed the declared fixture assignments.'});
    if (available.has('card')) {
      const input=JSON.parse(body.messages.find(m=>m.role==='user').content);
      const index = Number(input.assignment.replace('link-fixture-',''));
      const card=cards[index];
      assert(card);
      if (!outputs.length) return call('create-'+index,'card',{card:card.title,deliverable:'item-1',do:{create:'<html><body><p>'+card.marker+'</p></body></html>'}});
      assert.equal(JSON.parse(outputs[0].content).status,'created');
      return {content:'Created synthetic card '+index};
    }
    throw Error('Unexpected fixture model stage');
  }
  const api = http.createServer(async(req,res)=>{
    try {
      const parts=[]; for await(const piece of req) parts.push(piece);
      const delta=model(JSON.parse(Buffer.concat(parts).toString('utf8')));
      res.writeHead(200,{'Content-Type':'text/event-stream'}).end('data: '+JSON.stringify({choices:[{
        index:0,delta,finish_reason:delta.tool_calls?'tool_calls':'stop'
      }]})+'\n\ndata: [DONE]\n\n');
    } catch(error) { providerFailure=error; res.writeHead(400).end('{}'); }
  });
  async function wait(check, label) {
    for (let i=0;i<240;i++) {
      if (providerFailure) throw providerFailure;
      if (desktop && desktop.exitCode!==null) throw Error('Isolated desktop exited '+desktop.exitCode);
      const value=await check(); if(value)return value;
      await delay(150);
    }
    throw Error('Timed out '+label+'; last stage '+(lastStatus||'startup'));
  }
  try {
    api.listen(0,'127.0.0.1'); await once(api,'listening');
    const reserve=http.createServer();reserve.listen(0,'127.0.0.1');await once(reserve,'listening');
    const port=reserve.address().port;await new Promise(r=>reserve.close(r));
    const base='http://127.0.0.1:'+port;
    const library=process.env.REDUCTION_TEST_LIBRARY || path.join(repo,'platform/windows/build/install/reduction/lib');
    const java=process.env.REDUCTION_TEST_JAVA || 'java';
    const cp=[process.env.REDUCTION_TEST_CLASSES,path.join(library,'*')].filter(Boolean).join(path.delimiter);
    const cleanEnv=Object.fromEntries(Object.entries(process.env).filter(([k])=>!k.startsWith('REDUCTION_')&&k!=='DEEPSEEK_API_KEY'));
    const startDesktop=()=>spawn(java,['-Duser.home='+path.join(temp,'home'),'-cp',cp,'com.mindtravel.reduction.app.desktophost.DesktopEntryKt',String(port)],{
      cwd:repo,windowsHide:true,stdio:'ignore',env:{...cleanEnv,REDUCTION_ROOT:repo,REDUCTION_CONFIG_DIR:config,REDUCTION_DATA_DIR:data,REDUCTION_TOOLS_DIR:path.join(temp,'tools')}
    });
    async function start() {
      desktop=startDesktop();
      await wait(async()=>{try{return(await fetch(base+'/personal/health',{headers:{'X-Reduction':'1'}})).ok}catch{return false}},'starting desktop');
    }
    async function stop() {
      if(desktop && desktop.exitCode===null && desktop.signalCode===null) {
        const exit=once(desktop,'exit');desktop.kill();await exit;
      }
    }
    await start();
    async function post(route,body) {
      const headers={'X-Reduction':'1','Content-Type':'application/json'};
      if(route.startsWith('/assistant/'))headers.Authorization=fs.readFileSync(path.join(config,'assistant-'+port+'.header'),'utf8').trim().slice('Authorization: '.length);
      const response=await fetch(base+route,{method:'POST',headers,body:JSON.stringify(body),redirect:'error'});
      const result=await response.json();
      assert.equal(response.status,200,JSON.stringify(result));
      return result;
    }
    const settings=JSON.parse((await post('/bridge/loadSettings',[])).result);
    settings.opencodeEnabled=true; settings.autoSpeak=false;
    if (feedback) settings.webSearchEnabled=true;
    settings.agentDirectories=[{path:workspace,projectId:'links',writable:false}];
    for(const [name,role] of Object.entries(settings.roleModels)){
      role.plugin='deepseek'; role.deepseek={baseUrl:'http://127.0.0.1:'+api.address().port+'/v1',model:'fixture-'+name,key:'local-fixture'};
    }
    assert((await saveSettings(async (method,args)=>(await post('/bridge/'+method,args)).result, settings)));
    if (references) return await references.verify({base,post,wait,start,stop,evidence});
    if (feedback) return await feedback.verify({base,post,wait,start,stop,temp,evidence});
    ticket=(await post('/assistant/submit',{project:'links',request:randomUUID(),files:[],goal})).id;
    await wait(async()=>{
      const detail=await post('/chief/detail',{project:'links',id:ticket});
      lastStatus=detail.status+' '+detail.phase;
      if(detail.status==='paused')throw Error('Fixture unexpectedly paused: '+detail.error);
      return detail.status==='done';
    },'finishing delivery');
    const receipt=async()=>(await post('/chief/receipt',{project:'links',id:ticket})).cardDeliveries;
    const frozen=await receipt();assert.equal(frozen.length,3);
    const reportRevision=async()=>(await post('/assistant/report',{project:'links',ticket,reportPage:0})).revision;
    firstRevision=await reportRevision();
    for(const card of cards){
      const row=frozen.find(r=>r.title===card.title);assert(row&&!row.href&&row.packageRevision);
      const publish={project:'links',id:ticket,cardId:row.id,packageRevision:row.packageRevision};
      const {href}=await post('/chief/publish-card',publish);
      assert.equal((await post('/chief/publish-card',publish)).href,href);
      const id=decodeURIComponent(href.slice('#card='.length));
      assert.notEqual(row.id,id);assert.match(href,/^#card=.+/);
      const body=(await post('/bridge/readCard',[id])).result;
      assert(body.includes(card.marker));assert.equal(hash(body),row.sha256);
      evidence.cards.push({...card,deliveryId:row.id,personalId:id,sha256:row.sha256,packageRevision:row.packageRevision,href});
    }
    finalRevision=await reportRevision();
    assert.notEqual(finalRevision,firstRevision);
    evidence.ticket=ticket; evidence.prePublicationRevision=firstRevision; evidence.publishedRevision=finalRevision;
    const published=await receipt();
    assert.equal(new Set(published.map(r=>r.href)).size,3);
    for (const c of evidence.cards) assert(published.some(r=>r.id===c.deliveryId&&r.href===c.href));
    evidence.stages.push('real receipts, distinct published IDs, frozen document hashes');
    assert((await post('/bridge/submitText',[question])).result);
    const message=await wait(async()=>JSON.parse((await post('/bridge/loadHistory',[])).result)
      .find(m=>m.role==='assistant'&&m.content.includes(promptReply)),'persisting assistant message');
    assert(observed);evidence.assistantToolTargets=observed.cards;evidence.message=message.content;
    for(const c of evidence.cards) assert.equal(message.content.split('('+c.href+')').length-1,1,
      'persisted message must contain exactly one link to '+c.title);
    evidence.stages.push('assistant read_result tool payload, persisted Markdown');
    for(const [user,token,expected] of [
      [pinnedQuestion,'Pinned fixture report checked.',3],
      [oldQuestion,'Historical pre-publication report.',0]
    ]) {
      assert((await post('/bridge/submitText',[user])).result);
      const item=await wait(async()=>JSON.parse((await post('/bridge/loadHistory',[])).result)
        .find(m=>m.role==='assistant'&&m.content.includes(token)),'pinned report');
      assert.equal((item.content.match(/\]\(#card=/g)||[]).length,expected);
    }
    evidence.stages.push('current pinned report retains 3 links; pre-publication revision acquires none');
    await stop();await start();
    const restored=JSON.parse((await post('/bridge/loadHistory',[])).result).find(m=>m.id===message.id);
    assert.equal(restored?.content,message.content);
    evidence.messageId=message.id;
    evidence.stages.push('same persisted message ID and Markdown after desktop restart');
    let chromium;try{({chromium}=require('playwright'))}catch{({chromium}=require('playwright-core'))}
    browser=await chromium.launch({executablePath:process.env.REDUCTION_TEST_BROWSER,headless:true});
    const page=await browser.newPage({viewport:{width:1180,height:850}});
    for(const c of evidence.cards){
      await page.goto(base);
      const messageBubble=page.locator('.msg-row.assistant .bubble').filter({hasText:promptReply});
      const anchors=messageBubble.locator('a[href^="#card="]');await anchors.first().waitFor();
      assert.deepEqual((await anchors.evaluateAll(v=>v.map(a=>a.getAttribute('href')))).sort(),
        evidence.cards.map(r=>r.href).sort());
      const link=messageBubble.locator('a[href="'+c.href+'"]');
      c.domHref=await link.getAttribute('href');await link.click();
      await page.waitForFunction(expected=>localStorage.getItem('reduction.openCard')===expected, c.personalId);
      const body=page.frameLocator('iframe.card-html-frame:visible').first().locator('body');
      await body.getByText(c.marker,{exact:true}).waitFor();
      const visible=await body.innerText();assert(cards.filter(other=>visible.includes(other.marker)).length===1);
      c.openedId=await page.evaluate(()=>localStorage.getItem('reduction.openCard'));
      c.renderedMarker=cards.find(other=>visible.includes(other.marker)).marker;
      console.log('PASS',c.title,'href='+c.href,'body='+c.marker);
    }
    evidence.stages.push('exact DOM href set per message, trusted click, open ID and unique rendered body');
    console.log('PASS three-card delivery, summary omission, published identity, and DOM links');
  } finally {
    if(browser)await browser.close();
    if(desktop&&desktop.exitCode===null&&desktop.signalCode===null){const exit=once(desktop,'exit');desktop.kill();await exit}
    api.closeAllConnections();await new Promise(r=>api.close(r));
    const dest=process.env.REDUCTION_LINK_EVIDENCE;
    if(dest)fs.writeFileSync(dest,JSON.stringify(evidence,null,2)+'\n');
    const scratch=fs.realpathSync(temp);
    assert.equal(path.dirname(scratch),fs.realpathSync(os.tmpdir()));
    assert(path.basename(scratch).startsWith('reduction-delivery-links-'));
    fs.rmSync(scratch,{recursive:true,force:true,maxRetries:5,retryDelay:150});
  }
}
main().catch(error=>{console.error(error);process.exitCode=1;});
