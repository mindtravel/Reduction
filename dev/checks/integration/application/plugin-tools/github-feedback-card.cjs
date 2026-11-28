const { postCards } = require('../../../support/card-write-fixture.cjs');
// Optional live acceptance: personal workspace, public GitHub and loopback model only.
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const {createHash} = require('node:crypto');
const {DatabaseSync} = require('node:sqlite');

module.exports = function feedbackCard() {
  const title = 'Reduction/开源社区建设';
  const repo = 'mindtravel/Reduction';
  const requestText = '请刷新 mindtravel/Reduction 的公开 Issue 和 PR 清单。';
  const readText = '请打开刚交付的 GitHub 反馈卡。';
  const linkText = '查看已核对的 GitHub 反馈';
  const hash = s => createHash('sha256').update(s).digest('hex');
  let id, ticket, prior, turn = 0, sent = 0;
  const results = [];

  function model(body, call) {
    const tools = new Set((body.tools || []).map(t => t.function.name));
    const user = body.messages.findLastIndex(m => m.role === 'user');
    const text = body.messages[user]?.content;
    const outputs = body.messages.slice(user + 1).filter(m => m.role === 'tool');
    if (tools.has('submit_plan')) return call('plan','submit_plan',{nodes:[{
      title:'刷新公开反馈卡',task:'同步已授权的本地反馈卡',deps:[],deliverables:[{kind:'card',subject:title}]
    }]});
    if (tools.has('submit_report')) return call('report','submit_report',{summary:'反馈清单已交付。',report:'已保存可打开的反馈卡。'});
    if (tools.has('card')) {
      assert(tools.has('github_repository'));
      if (!outputs.length) return call('refresh','card',{card:turn===1 ? title : id,deliverable:'item-1',do:{githubActivity:repo}});
      assert.equal(outputs.length,1,outputs.at(-1)?.content);
      const receipt=JSON.parse(outputs[0].content);
      assert.equal(receipt.id,id,outputs[0].content);
      assert(Number.isInteger(receipt.count) && receipt.count>=0);
      results.push(receipt);
      return {content:'已刷新反馈清单。'};
    }
    if (tools.has('send_request')) {
      if (text === requestText && !outputs.length && sent < turn) {
        sent=turn;
        return call('delegate','send_request',{chief:prior ? 'links/'+prior+'//0' : 'links',message:requestText});
      }
      if (text === readText && !outputs.length) return call('read','read_result',{reply_ref:'links/'+ticket+'//0'});
      if (text === readText && outputs.length) {
        const projection=JSON.parse(outputs.at(-1).content);
        assert.deepEqual(projection.cards,['#card='+id]);
        return {content:'['+linkText+']('+projection.cards[0]+')'};
      }
      return {content:'已收到工作区回执。'};
    }
    if (!tools.size && body.model==='fixture-assistant' && String(text).includes('"Chief回复"'))
      return {content:'个人工作区已交付反馈卡。'};
    throw Error('Unknown feedback fixture model phase '+JSON.stringify({model:body.model,tools:[...tools],user:String(text).slice(0,260)}));
  }

  async function verify({base,post,wait,start,stop,temp}) {
    const dir=process.env.REDUCTION_GITHUB_FEEDBACK_EVIDENCE;
    const expectedFile=process.env.REDUCTION_GITHUB_EXPECTED_ROWS;
    if(dir) fs.mkdirSync(dir,{recursive:true});
    const before='<!doctype html><html><body><h1>开源社区建设</h1><p>手写备注：保留已有判断。</p></body></html>';
    const purpose='synthetic personal-card fixture';
    assert(await postCards(post).put(title, purpose, before));
    id=JSON.parse((await post('/bridge/listCards',[])).result).find(row=>row.name===title).id;
    const db=new DatabaseSync(path.join(temp,'data','workspace-chiefs','tickets.sqlite3'),{readOnly:true});
    let browser, source;
    const runs=[];
    try {
      for(turn=1;turn<=2;turn++) {
        const previous=prior;
        assert((await post('/bridge/submitText',[requestText])).result);
        ticket=await wait(()=>{
          const rows=db.prepare("SELECT id,body FROM ticket WHERE project='links' AND json_extract(body,'$.goal')=? ORDER BY updated DESC").all(requestText);
          return rows.find(r=>previous ? JSON.parse(r.body).parentTicket===previous : !JSON.parse(r.body).parentTicket)?.id;
        },'dispatching the user request');
        await wait(async()=>{
          const detail=await post('/chief/detail',{project:'links',id:ticket});
          if(detail.status==='paused'||detail.status==='failed')throw Error('Feedback ticket '+detail.status+': '+(detail.error||detail.summary||detail.phase));
          return detail.status==='done';
        },'refreshing through the scoped workspace');
        const delivery=(await post('/chief/receipt',{project:'links',id:ticket})).cardDeliveries;
        assert.equal(delivery.length,1);
        const card=delivery[0];
        assert.equal(card.href,'#card='+id);assert.equal(card.title,title);
        source=(await post('/bridge/readCard',[id])).result;assert.equal(hash(source),card.sha256);
        assert(source.includes('<p>手写备注：保留已有判断。</p>'));
        const calls=db.prepare("SELECT name,status,receipts FROM workspace_call WHERE ticket=? AND name='card' ORDER BY started").all(ticket);
        assert(calls.length===1 && calls[0].status==='ok');
        const receipts=JSON.parse(calls[0].receipts);
        const origins=receipts.filter(r=>r.kind==='source');
        assert(origins.some(r=>r.ref.includes('/issues?')) && origins.some(r=>r.ref.includes('/pulls?')));
        runs.push({ticket,cardId:id,sha256:card.sha256,count:results.at(-1).count,sourceReceipts:origins});
        if(turn===1) {
          const later=source.replace('</body>','<p>手写尾注：复核后补记。</p></body>');
          const card = await postCards(post).snapshot(id);
          assert.equal(card.content, source);
          assert.equal((await postCards(post).submit({action:'save', cardId:id, revision:card.revision, purpose, content:later}, card.scope)).status, 'saved');
        } else {
          assert(source.includes('<p>手写尾注：复核后补记。</p>'));
          assert.equal(source.split('<!-- reduction-github:begin -->').length,2);
        }
        prior=ticket;
      }
      assert.equal(JSON.parse((await post('/bridge/listCards',[])).result).filter(c=>c.name===title).length,1);
      assert((await post('/bridge/submitText',[readText])).result);
      await wait(async()=>JSON.parse((await post('/bridge/loadHistory',[])).result).find(m=>m.role==='assistant'&&m.content.includes(linkText)),'receiving the clickable result');
      await stop();await start();
      let chromium;try{({chromium}=require('playwright'))}catch{({chromium}=require('playwright-core'))}
      browser=await chromium.launch({executablePath:process.env.REDUCTION_TEST_BROWSER,headless:true});
      const page=await browser.newPage({viewport:{width:1180,height:1300}});
      await page.goto(base);await page.locator('#splash').waitFor({state:'hidden'});
      await page.locator('.msg-row.assistant .bubble a').filter({hasText:linkText}).last().click();
      await page.waitForFunction(key=>localStorage.getItem('reduction.openCard')===key,id);
      const body=page.frameLocator('iframe.card-html-frame:visible').first().locator('body');
      await body.getByText('手写尾注：复核后补记。',{exact:true}).waitFor();
      assert(await body.getByText('手写备注：保留已有判断。',{exact:true}).isVisible());
      const rows=await body.locator('table tbody tr').evaluateAll(items=>items.map(row=>{
        const cells=[...row.cells];const link=cells[3].querySelector('a');
        return {kind:cells[0].innerText.trim(),number:Number(cells[1].innerText.trim().replace(/^#/,'')),author:cells[2].innerText.trim(),
          title:link.textContent.trim(),url:link.getAttribute('href'),status:cells[4].innerText.trim()};
      }));
      assert.equal(rows.length,results.at(-1).count);assert.equal(new Set(rows.map(r=>r.number)).size,rows.length);
      for(const row of rows)assert.equal(row.url,'https://github.com/'+repo+'/'+(row.kind==='Issue'?'issues':'pull')+'/'+row.number);
      if(expectedFile){
        const expected=JSON.parse(fs.readFileSync(expectedFile,'utf8')).rows;
        const status={open:'开放',closed:'已关闭',merged:'已合并',draft:'草稿'};
        assert.equal(rows.length,expected.length);
        for(const e of expected){
          const r=rows.find(r=>r.number===e.number);assert(r);
          assert.deepEqual(r,{kind:e.kind==='issue'?'Issue':'PR',number:e.number,author:e.author,title:e.title,url:e.url,status:status[e.displayStatus]});
        }
      }
      if(dir){
        fs.writeFileSync(path.join(dir,'community-feedback.html'),source);
        const links=body.locator('tbody tr a');
        if(rows.length) await links.first().scrollIntoViewIfNeeded();
        await page.screenshot({path:path.join(dir,'feedback-card.png')});
        for(let i=0;i<rows.length;i++){
          await links.nth(i).scrollIntoViewIfNeeded();
          assert(await links.nth(i).evaluate(a=>{
            const r=a.getBoundingClientRect();
            return r.width>0 && r.height>0 && r.top<innerHeight && r.bottom>0;
          }));
        }
        await page.screenshot({path:path.join(dir,'feedback-card-last.png')});
        const file=path.join(dir,'feedback-card.png');
        fs.writeFileSync(path.join(dir,'browser-proof.json'),JSON.stringify({
          syntheticLibrary:true,repo,cardId:id,href:'#card='+id,htmlSha256:hash(source),screenshotSha256:hash(fs.readFileSync(file)),
          browser:browser.version(),verifiedAfterRestart:true,manualNotes:2,runs,rows
        },null,2)+'\n');
      }
      console.log('PASS live GitHub -> registered Staff -> local card -> chat link -> browser: '+rows.length+' rows, same ID across two requests and restart, both notes retained');
    }finally{db.close();if(browser)await browser.close()}
  }
  return {title,model,verify};
};

