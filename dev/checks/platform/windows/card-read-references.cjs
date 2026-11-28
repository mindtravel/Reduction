const { postCards } = require('../../support/card-write-fixture.cjs');
const assert = require('node:assert/strict');
const {randomUUID,createHash} = require('node:crypto');

module.exports = function referenceScenario() {
  const cards = ['甲','乙','丙','旁证','未读取'].map((suffix,i)=>({title:'隔离查询/'+suffix,marker:'SYNTHETIC-READ-'+i}));
  const wanted = cards.slice(0,3);
  const question = 'Summarize those three synthetic card references.';
  const answer = 'Three read-only results.';
  let ticket,report,observed;
  const tool = (id,name,args) => ({tool_calls:[{index:0,id,type:'function',function:{name,arguments:JSON.stringify(args)}}]});
  function model(body) {
    const names = new Set((body.tools || []).map(t=>t.function.name));
    const outputs = body.messages.slice(body.messages.findLastIndex(m=>m.role==='user')+1).filter(m=>m.role==='tool');
    if (names.has('read_result')) {
      if (!outputs.length) return tool('query','read_result',{reply_ref:'links/'+ticket+'/'+report+'/0'});
      observed=JSON.parse(outputs[0].content);
      if (outputs.length===1) return tool('ask-to-read','read_card',{card_ref:cards[2].href});
      assert(!outputs[1].content.includes(cards[2].marker));
      assert.match(outputs[1].content,/点名|指定/);
      return {content:answer+' [First]('+cards[0].href+') [unsupported label]('+cards[4].href+')'};
    }
    if (names.has('submit_plan')) return tool('plan','submit_plan',{nodes:[{title:'Find references',
      task:'Read fixture cards and summarize them',deps:[],deliverables:[{kind:'text',subject:'Three reference results'}]}]});
    if (names.has('submit_report')) return tool('report','submit_report',{summary:'Read-only research complete.',
      report:'Read-only results '+wanted.map(c=>'['+c.title+']('+c.href+')').join(' ')});
    if (names.has('card')) {
      const sequence = [0,1,2,3,0,1,2];
      if (outputs.length < sequence.length) return tool('read-'+outputs.length,'card',{card:cards[sequence[outputs.length]].id,do:{source:true}});
      for (const [i,output] of outputs.entries()) {
        const row = JSON.parse(output.content),card = cards[sequence[i]];
        assert.equal(row.id,card.id);assert.equal(row.href,card.href);assert(row.source.includes(card.marker));
      }
      // One real but unread ID, a code-only mention and a file path are hostile model text.
      return {content:wanted.map(c=>'['+c.title+']('+c.href+')').join(' ')+' [unread]('+cards[4].href+
        ') `[internal note]('+cards[3].href+')` [external](file:///synthetic/example)'};
    }
    throw Error('Unexpected model call in read-only fixture');
  }
  async function verify({base,post,wait,stop,start,evidence}) {
    evidence.fixture='Read-only card query with no publication';
    for(const c of cards){
      const body='<html><body><p>'+c.marker+'</p></body></html>';
      assert(await postCards(post).put(c.title, 'synthetic', body));
      const row=JSON.parse((await post('/bridge/listCards',[])).result).find(r=>r.name===c.title);
      c.id=row.id;c.href='#card='+row.id;
    }
    ticket=(await post('/assistant/submit',{project:'links',files:[],goal:'Find three fixture references.',request:randomUUID()})).id;
    const target={project:'links',id:ticket};
    const t=await wait(async()=>{
      const d=await post('/chief/detail',target);assert.notEqual(d.status,'paused',d.phase);return d.status==='done'&&d;
    },'finishing read-only query');
    const reads=t.toolCalls.filter(c=>c.tool==='card'&&c.status==='ok');
    assert.equal(reads.length,7);
    const raw=await post('/chief/receipt',target);
    assert.deepEqual(raw.cardDeliveries || [],[]);
    const pinned=await post('/assistant/report',{project:'links',ticket,reportPage:0});
    report=pinned.revision;
    for (const c of wanted) assert(pinned.markdown.includes(c.href));
    const expected=wanted.map(c=>c.href).sort();
    const projected=(pinned.cardReferences||[]).map(c=>c.href).sort();
    console.log('Read-only fixture: successful reads='+reads.length+' deliveries=0 frozen report links='+wanted.length+' verified references='+projected.length);
    assert.deepEqual(projected,expected,'Frozen report must distinguish confirmed source-card references from authored deliveries');
    assert.deepEqual((raw.cardReferences||[]).map(c=>c.href).sort(),expected);
    assert.equal(reads.flatMap(row=>row.receipts).filter(r=>r.kind==='card_reference').length,7);
    assert.equal(raw.deliveryProgress.fulfilled.filter(r=>r.kind==='card').length,0);
    evidence.stages.push('seven authorized reads; three cited and proved IDs; zero card deliveries');
    await post('/bridge/submitText',[question]);
    const message=await wait(async()=>JSON.parse((await post('/bridge/loadHistory',[])).result)
      .find(m=>m.role==='assistant'&&m.content.includes(answer)),'saving query reply');
    assert.deepEqual(observed.cardReferences.sort(),expected);
    assert.deepEqual(observed.cards||[],[]);
    assert(message.content.includes('unsupported label') && !message.content.includes(cards[4].href));
    await stop();await start();
    const restored=JSON.parse((await post('/bridge/loadHistory',[])).result).find(m=>m.id===message.id);
    assert.equal(restored.content,message.content);
    const messageHash=text=>createHash('sha256').update(text).digest('hex');
    const stored = m=>({id:m.id,sha256:messageHash(m.content),targets:expected.filter(href=>m.content.includes('('+href+')'))});
    evidence.beforeRestart=stored(message);
    evidence.afterRestart=stored(restored);
    assert.deepEqual(evidence.beforeRestart.targets,expected);
    assert.deepEqual(evidence.afterRestart,evidence.beforeRestart);
    evidence.stages.push('read_result projection; independent read_card denial; same persisted message ID, bytes and all targets after restart');
    let playwright;try{playwright=require('playwright')}catch{playwright=require('playwright-core')}
    const browser=await playwright.chromium.launch({executablePath:process.env.REDUCTION_TEST_BROWSER,headless:true});
    try{
      const page=await browser.newPage();
      for(const c of wanted){
        await page.goto(base);
        const anchors=page.locator('.msg-row.assistant .bubble').filter({hasText:answer}).locator('a[href^="#card="]');
        await anchors.first().waitFor();
        assert.deepEqual((await anchors.evaluateAll(items=>items.map(a=>a.getAttribute('href')))).sort(),expected);
        const anchor=page.locator('.msg-row.assistant .bubble').filter({hasText:answer}).locator('a[href="'+c.href+'"]');
        const domHref=await anchor.getAttribute('href');
        await anchor.click();
        await page.waitForFunction(id=>localStorage.getItem('reduction.openCard')===id,c.id);
        const marker=page.frameLocator('iframe.card-html-frame:visible').first().locator('body').getByText(c.marker,{exact:true});
        await marker.waitFor();
        const proof=pinned.cardReferences.find(row=>row.id===c.id);
        const body=(await post('/bridge/readCard',[c.id])).result;
        assert.equal(proof.sha256,createHash('sha256').update(body).digest('hex'));
        const openedId=await page.evaluate(()=>localStorage.getItem('reduction.openCard'));
        const openedMarker=await marker.innerText();
        assert.equal(openedId,c.id);
        assert.equal(openedMarker,c.marker);
        evidence.cards.push({id:c.id,href:c.href,domHref,sourceSha256:proof.sha256,openedId,openedMarker});
      }
    }finally{await browser.close();}
    evidence.stages.push('three actual DOM hrefs, opened card identities, source SHA-256 and visible synthetic body markers');
    Object.assign(evidence,{ticket,report,successfulReads:reads.length,deliveredCards:0,cardReferences:projected,domTargets:evidence.cards.map(c=>c.domHref),
      readCardWithoutUserGrant:'denied',persistedAfterRestart:true,
      messageId:message.id,messageSha256:createHash('sha256').update(message.content).digest('hex')});
    console.log('PASS read-only references, fabricated destination exclusion, persisted message and three DOM opens');
  }
  return {model,verify};
};
