const assert = require('node:assert/strict');
const path = require('node:path');
const fs = require('node:fs/promises');
const {createHash} = require('node:crypto');
const {DatabaseSync} = require('node:sqlite');
const {setTimeout: delay} = require('node:timers/promises');
const {withWorkspace, terminal, message, tool} = require('./workspace-delivery-contract.cjs');
const {saveSettings} = require('../../support/desktop/settings-fixture.cjs');
const puppeteer = require('../../node_modules/puppeteer-core');

async function main() {
  const {readDocumentedMachine} = await import('../../support/model/documented-machine.mjs');
  const {machine,location} = await readDocumentedMachine(path.resolve(__dirname,'../../../../docs/overview/task-result-delivery.md'),{
    section:'完整结果回到原对话', labels:{D01:'封存完整报告及产物版本',D02:'回传并保存固定版本链接',
      D03:'打开链接并读到末页',D04:'新报告产生后仍可读原修订',D05:'撤权或重绑后拒读',D06:'翻页期间撤权即停止'}
  });
  const fixture = {filename:'original.txt',source:Buffer.from('Original input for the full report contract.')};
  const goal = 'Return the complete inventory in this conversation.';
  const body = '# Inventory\n\n' + Array.from({length:420},(_,i)=>'- Original location number '+i+' in nested/archive.zip/file.txt').join('\n') + '\nREPORT_LAST_LOCATION';
  let pendingGoal = goal, reportCount = 0;
  const respond = (names) => {
    if (names.includes('send_request') && pendingGoal) {
      const request = pendingGoal; pendingGoal = null;
      return tool('send_request',{chief:'alpha',message:request,brief:request},'dispatch-'+reportCount);
    }
    if (names.includes('submit_plan')) return tool('submit_plan',{nodes:[{title:'Inventory',task:'Read original inventory',
      deliverables:[{kind:'text',subject:'Complete inventory'},
        {kind:'file',subject:fixture.filename,source:'workspace'}]}]},'plan-'+reportCount);
    if (names.includes('submit_report')) return tool('submit_report',{report:body+'\nRevision '+(++reportCount),summary:'Inventory complete.'},'report-'+reportCount);
    return message('Inventory complete.');
  };
  await withWorkspace(fixture,respond,async context => {
    let {host} = context;
    const {model,profile,restart,workspace} = context;
    const query = (sql,...args) => {
      const db = new DatabaseSync(path.join(profile,'data','workspace-chiefs','tickets.sqlite3'),{readOnly:true});
      try { return db.prepare(sql).all(...args); } finally { db.close(); }
    };
    async function waitFor(check) {
      const end = Date.now()+30000;
      do { model.check(); const result=await check(); if(result)return result; await delay(100); } while(Date.now()<end);
      throw Error('Full result observation timed out');
    }
    async function submit(text) {
      assert.equal(await host.call('submitText',[text]),true);
      const origin = await waitFor(async()=>JSON.parse(await host.call('loadHistory',[])).findLast(row=>row.role==='user' && row.content===text));
      const entry = await waitFor(()=>query('SELECT ticket FROM chief_notification_subscription WHERE origin_message_id=?',origin.id)[0]);
      assert.equal(await terminal(host,model,{project:'alpha',id:entry.ticket}),'done');
      return {origin:origin.id,ticket:entry.ticket};
    }
    const first = await submit(goal);
    const stored = query('SELECT revision,markdown FROM chief_report WHERE ticket=? ORDER BY seq DESC LIMIT 1',first.ticket)[0];
    assert.equal(createHash('sha256').update(stored.markdown).digest('hex'),stored.revision,location('D01'));
    assert(stored.markdown.includes('REPORT_LAST_LOCATION'),location('D01'));
    assert(stored.markdown.includes('#task-original='),location('D01'));
    const href = '#chief-report='+first.ticket+'&project=alpha&revision='+stored.revision;
    const trace = [{event:'D01',state:'Published'}];
    const delivered = await waitFor(async()=>JSON.parse(await host.call('loadHistory',[])).find(row=>row.role==='assistant' && row.content.includes(href)));
    assert((/^(?:chief|workspace)-result-/.test(delivered.id)),location('D02'));
    host = await restart();
    const history = JSON.parse(await host.call('loadHistory',[]));
    assert(history.findIndex(row=>row.id===delivered.id)>history.findIndex(row=>row.id===first.origin),location('D02'));
    assert(history.find(row=>row.id===delivered.id).content.includes(href),location('D02'));
    trace.push({event:'D02',state:'Linked'});
    const browser = await puppeteer.launch({executablePath:process.env.REDUCTION_TEST_BROWSER || process.env.CHROME_PATH ||
      (process.platform==='win32'?'C:/Program Files (x86)/Microsoft/Edge/Application/msedge.exe':'/usr/bin/google-chrome'),
      headless:true,args:['--no-sandbox','--disable-dev-shm-usage']});
    try {
      const page = await browser.newPage();
      const browserErrors = [];
      page.on('pageerror',error=>browserErrors.push(error.message));
      page.setDefaultTimeout(15000);
      await page.goto(host.base,{waitUntil:'domcontentloaded'});
      await page.waitForSelector('#splash',{hidden:true});
      async function clickReport() {
        await page.click('#tabStream');
        const links = await page.$$('a');
        for (const link of links) if(await link.evaluate((element,target)=>element.getAttribute('href')===target,href)) {
          await link.click(); return;
        }
        throw Error('Original conversation has no clickable full-report link');
      }
      await clickReport();
      try { await page.waitForSelector('.chief-report-dialog[data-complete="true"]'); }
      catch (error) {
        const view = await page.evaluate(()=>({hash:location.hash,dialog:document.querySelector('.chief-report-dialog')?.textContent,
          alerts:[...document.querySelectorAll('[role="alert"]')].map(element=>element.textContent)}));
        throw Error(location('D03')+' '+error.message+' '+JSON.stringify({browserErrors,view}));
      }
      assert((await page.$eval('.chief-report-content',element=>element.textContent)).includes('REPORT_LAST_LOCATION'),location('D03'));
      assert.equal(query('SELECT received FROM chief_report WHERE ticket=? AND revision=?',first.ticket,stored.revision)[0].received,0,location('D03'));
      trace.push({event:'D03',state:'Readable'});
      await fs.writeFile(path.join(workspace,fixture.filename),'Changed after the verified delivery.');
      await page.click('.chief-report-content a[href^="#task-original="]');
      await page.waitForSelector('.chief-original-preview pre');
      assert.equal(await page.$eval('.chief-original-preview pre',element=>element.textContent),fixture.source.toString('utf8'),location('D03'));
      await page.click('.chief-original-preview button');
      pendingGoal = goal+' Followup.';
      await submit(pendingGoal);
      const pinned = await host.post('/chief/report-page',{project:'alpha',ticket:first.ticket,revision:stored.revision,reportPage:0});
      assert.equal(pinned.revision,stored.revision,location('D04'));
      await clickReport();
      await page.waitForSelector('.chief-report-dialog[data-complete="true"]');
      assert((await page.$eval('.chief-report-content',element=>element.textContent)).includes('Revision 1'),location('D04'));
      trace.push({event:'D04',state:'Readable'});
      await page.click('.chief-report-dialog button');
      const settings = JSON.parse(await host.call('loadSettings',[]));
      const revoked = structuredClone(settings); revoked.agentDirectories=[];
      let revokeOnPage = true;
      await page.setRequestInterception(true);
      page.on('request',async request => {
        try {
          if(revokeOnPage && request.url().endsWith('/chief/report-page') && JSON.parse(request.postData()).reportPage===1) {
            revokeOnPage=false;
            assert(await saveSettings(host.call.bind(host),revoked));
          }
          await request.continue();
        } catch(error) { await request.abort().catch(()=>{}); throw error; }
      });
      await clickReport();
      await page.waitForSelector('.chief-report-dialog [role="alert"]');
      assert.equal(await page.$eval('.chief-report-content',element=>element.textContent),'',location('D06'));
      trace.push({event:'D06',state:'Denied'});
      await assert.rejects(host.post('/chief/report-page',{project:'alpha',ticket:first.ticket,revision:stored.revision,reportPage:0}),undefined,location('D05'));
      const denied = trace.slice(0,2).concat({event:'D05',state:'Denied'});
      assert.throws(()=>machine.verifyTrace(trace.map(step=>step.event==='D03'?{...step,state:'Linked'}:step)),/D03/);
      console.log(JSON.stringify({resultDelivery:machine.verifyCoverage([trace,denied]),traces:[trace,denied]}));
    } finally { await browser.close(); }
  });
}
main().catch(error=>{console.error(error);process.exitCode=1;});
