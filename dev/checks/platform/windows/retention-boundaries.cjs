const { hostCards } = require('../../support/card-write-fixture.cjs');
const assert=require('node:assert/strict');
const fs=require('node:fs/promises');
const path=require('node:path');
const {createHash}=require('node:crypto');
const {DatabaseSync}=require('node:sqlite');
const {chromium}=require('playwright');

module.exports=async function verifyRetention(host,open,profile,outcomes){
  const data=path.join(profile,'data'),cache=path.join(data,'tts_cache');
  const sha=bytes=>createHash('sha256').update(bytes).digest('hex');
  const storedHash=file=>fs.readFile(file).then(sha,e=>{if(e.code==='ENOENT')return null;throw e;});
  const card='留存样本手写卡',cardText='<p>合成手写正文。</p>';
  const journalFile=path.join(data,'personal-log','journal.jsonl');
  const recording=path.join(data,'personal-log','audio','fixture-original','sample.wav');
  const review=path.join(data,'review-recordings','fixture-original.wav');
  const wav=Buffer.from('UklGRigAAABXQVZFZm10IBAAAAABAAEAQB8AAIA+AAACABAAZGF0YQQAAAAAAAEA','base64');
  for(const file of [recording,review]){await fs.mkdir(path.dirname(file),{recursive:true});await fs.writeFile(file,wav);}
  const audioRow={at:1234,session:'fixture-original',type:'audio',kind:'talk',
    file:'audio/fixture-original/sample.wav',bytes:wav.length,transcript:'synthetic independent recording'};
  const newer={at:Date.now()+86400000,session:'future-session',type:'message',role:'user',line:'future-line',text:'after cutoff'};
  const unknown=Buffer.concat([Buffer.from('{"type":"legacy-note","memo":"'),Buffer.from([0xff]),Buffer.from('"}\r\n')]);
  await fs.appendFile(journalFile,[audioRow,newer].map(row=>JSON.stringify(row)+'\n').join(''));
  await fs.appendFile(journalFile,unknown);
  assert(await hostCards(host).put(card, 'fixture', cardText));
  const browser=await chromium.launch({headless:true,executablePath:process.env.REDUCTION_TEST_BROWSER,
    args:['--disable-background-networking','--disable-sync','--no-first-run']});
  const page=await browser.newPage();
  await page.route(url=>url.origin!==new URL(host.base).origin,route=>route.abort());
  const history=async()=>JSON.parse(await host.call('loadHistory',[]));
  const journal=async()=>JSON.parse(await host.call('personalLog',['*'])).entries;
  async function settings(){
    await page.goto(host.base);await page.locator('#splash').waitFor({state:'hidden'});
    if(!await page.locator('#settingsSheet').isVisible())await page.locator('#settingsBtn').click();
    const target=page.locator('#clearAudioCache');
    const tab=await target.evaluate(el=>el.closest('[role="tabpanel"]')?.getAttribute('aria-labelledby'));
    if(tab)await page.locator('#'+tab).click();
    const details=page.locator('details').filter({has:target});
    for(const group of await details.all())if(!await group.evaluate(el=>el.open))await group.locator(':scope > summary').click();
    await target.waitFor();
  }
  async function reopen(){await host.close();host=await open();await settings();}
  async function confirmClear(){
    const button=page.locator('#clearHistory');
    await button.click();assert.equal(await button.innerText(),'再点一次确认清空');
    const response=page.waitForResponse(res=>res.url()===host.base+'/bridge/clearHistory');
    await button.click();return (await (await response).json()).result;
  }
  async function retainedIndependentData(){
    const rows=await journal();
    assert(rows.some(row=>row.type==='audio' && row.file===audioRow.file && row.session===audioRow.session));
    assert(rows.some(row=>row.line===newer.line && row.text===newer.text));
    assert((await fs.readFile(journalFile)).includes(unknown),'Unrecognised journal bytes changed');
    assert((await host.call('readCard',[card])).includes('合成手写正文。'));
    assert.equal(await storedHash(recording),sha(wav));assert.equal(await storedHash(review),sha(wav));
  }

  try{
    if(!outcomes){
      const pcm=path.join(cache,sha(Buffer.from('synthetic-voice\0synthetic words'))+'.pcm');
      const note=path.join(cache,'作者的说明.txt'),noteText='User-owned cache sharing note';
      await fs.mkdir(cache,{recursive:true});await fs.writeFile(pcm,Buffer.alloc(1024*1024,17));await fs.writeFile(note,noteText);
      const original=await storedHash(pcm);await settings();
      const clear=page.locator('#clearAudioCache'),toast=page.locator('#toast');
      assert.equal(await clear.innerText(),'清除音频缓存');
      const readOnly=process.platform!=='win32' && process.getuid()!==0;
      if(readOnly)await fs.chmod(cache,0o555);
      else {await fs.rename(cache,cache+'-held');await fs.writeFile(cache,'unavailable cache path');}
      let failed;
      try{await clear.click();failed=await toast.innerText();}
      finally{
        if(readOnly)await fs.chmod(cache,0o755);
        else {await fs.unlink(cache);await fs.rename(cache+'-held',cache);}
      }
      await reopen();const survived=await storedHash(pcm)===original;
      await clear.click();const success=await toast.innerText(),shownSize=await page.locator('#appInfo').innerText();
      await reopen();const removed=await storedHash(pcm)===null,retainedNote=await storedHash(note)===sha(noteText);
      await retainedIndependentData();
      console.log(JSON.stringify({failed,survived,success,shownSize,removed,retainedNote,retainedCard:true,retainedWavs:2}));
      assert.match(failed,/未能清除|未全部清除/);assert(survived);assert(removed);assert(retainedNote);
      assert.match(success,/已清理 1[.,]0 MB/);assert.match(shownSize,/0[.,]0 MB/);
      return;
    }

    const ids=new Set(outcomes.flatMap(o=>o.exchange.filter(r=>r.type==='message').map(r=>r.line)));
    const rowsIn=(rows,set)=>rows.filter(r=>r.type==='message' && set.has(r.line));
    const rawRows=async()=> (await fs.readFile(journalFile,'utf8')).trimEnd().split('\n').map(r=>JSON.parse(r));
    const before=rowsIn(await rawRows(),ids),visible=await history();
    assert(before.length>=4 && before.every(r=>typeof r.text==='string' && r.text.length>0 && visible.some(m=>m.id===r.line)));
    await settings();assert.equal(await confirmClear(),true);
    await reopen();const left=rowsIn(await rawRows(),ids);
    for(const {exchange} of outcomes)for(const row of exchange.filter(r=>r.type==='action'))
      assert((await journal()).some(saved=>JSON.stringify(saved)===JSON.stringify(row)));
    assert.deepEqual(await history(),[]);await retainedIndependentData();
    console.log(JSON.stringify({chatLinesBefore:before.length,journalCopiesBefore:before.length,
      chatLinesAfter:0,journalCopiesAfter:left.length,retainedExchanges:outcomes.length,retainedWavs:2,retainedCard:true}));
    assert.deepEqual(left,[]);

    const demo=visible.find(row=>row.id===outcomes[0].user.line);
    assert(await host.call('submitText',[demo.content]));
    await page.waitForFunction(()=>JSON.parse(window.Android.loadHistory()).some(r=>r.role==='assistant'));
    const retryIds=new Set((await history()).map(m=>m.id));
    const copies=rowsIn(await rawRows(),retryIds);assert.equal(copies.length,2);
    const db=new DatabaseSync(path.join(data,'personal.sqlite3'));
    const pending=()=>db.prepare("SELECT body FROM content_parts WHERE kind='device' AND id='history.pendingJournalClear'").get()?.body;
    try{
      db.exec("CREATE TRIGGER fail_history_delete BEFORE DELETE ON content_parts WHEN OLD.kind='message' BEGIN SELECT RAISE(ABORT,'fixture blocked history write'); END");
      try{assert.equal(await confirmClear(),false);}finally{db.exec('DROP TRIGGER fail_history_delete');}
      assert.equal((await history()).length,2);assert.equal(rowsIn(await rawRows(),retryIds).length,2);assert.equal(pending(),undefined);

      // Simulate an unreadable journal after the message transaction commits, then restore its original bytes.
      await fs.rename(journalFile,journalFile+'.held');await fs.mkdir(journalFile);
      try{assert.equal(await confirmClear(),false);assert(pending());}
      finally{await fs.rmdir(journalFile);await fs.rename(journalFile+'.held',journalFile);}
      assert.deepEqual(await history(),[]);assert.equal(rowsIn(await rawRows(),retryIds).length,2);
      const cutoff=Number(pending());assert(cutoff>0);
      await reopen();assert.deepEqual(rowsIn(await rawRows(),retryIds),[]);assert.equal(pending(),undefined);
      await reopen();
      const audits=(await journal()).filter(row=>row.type==='action' && row.name==='history.clear' && row.through===cutoff);
      assert.equal(audits.length,1);await retainedIndependentData();
      console.log(JSON.stringify({failedChatWriteKeptBothCopies:true,pendingJournalClearRecovered:true,
        sameCutoffAuditAfterTwoRestarts:audits.length,otherMaterialsRetained:true}));
    }finally{db.close();}
  }finally{await browser.close();}
};
