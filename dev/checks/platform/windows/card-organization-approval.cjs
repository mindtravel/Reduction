const { postCards } = require('../../support/card-write-fixture.cjs');
const { openFolderTasks } = require('../../support/browser/folder-task-entry.cjs');
// Run with node dev/checks/platform/windows/workspace-dag.cjs --organizer-approval.
const assert = require('node:assert/strict');
const {createHash, randomUUID} = require('node:crypto');
const fs = require('node:fs');

module.exports = async function verifyApproval({host, post, wait, selectedCard, stop, start}) {
  const title = '隔离整理验证/原卡';
  const original = '<!doctype html><html><body><p>合成标题</p><p><a href="https://example.test/fixture">来源</a></p></body></html>';
  const read = async id => (await post('/bridge/readCard',[id])).result;
  const write = async (id, text) => assert(await postCards(post).put(id, '测试用途', text));
  const hash = value => createHash('sha256').update(value).digest('hex');
  await write(title, original);
  const id = await selectedCard(title);
  const request = {project:'beta', goal:'Organize fixture', files:[], skill:'organize_cards',
    materials:[{kind:'card', key:id}], request:randomUUID()};
  const locked = JSON.parse((await post('/bridge/listCards',[])).result).find(card => card.locked);
  assert(locked, 'Isolated host must supply a real program-owned locked card');
  const lockedOriginal = await read(locked.id);
  await post('/assistant/submit',{...request,request:randomUUID(),materials:[{kind:'card',key:locked.id}]},400);
  assert.equal(await read(locked.id), lockedOriginal);
  const job = await post('/assistant/submit',request);
  const target = {project:'beta', id:job.id};
  const detail = () => post('/chief/detail',target);
  const receipts = async () => (await post('/chief/receipt',target)).cardDeliveries || [];
  async function proposal() {
    await wait(async () => {
      const ticket = await detail();
      assert.notEqual(ticket.status, 'paused',ticket.phase);
      return ticket.status === 'done';
    });
    const ticket = await detail();
    assert.equal(ticket.proposals.length,1);
    const p = ticket.proposals[0];
    return {p, approve:{...target,card:p.card,batch:ticket.proposalBatch,revision:p.revision}};
  }
  const first = await proposal();
  assert.deepEqual(first.p.diff,[{block:0,before:'合成标题',beforeStyle:'p',after:'合成标题',afterStyle:'h2',reason:'章节标题'}]);
  assert.equal(await read(id),original);
  assert.deepEqual(await receipts(),[]);
  assert.equal(first.p.receipt,undefined);
  await post('/chief/approve-organization',{...first.approve,revision:'stale'},400);
  // The host must recheck the current owner of the card, even if its body and stable ID match.
  const protectedTitle = '提示词/隔离整理权限测试';
  assert.equal((await postCards(post).move(id, protectedTitle)).status, 'moved');
  await post('/chief/approve-organization',first.approve,400);
  assert.equal(await read(id),original);
  assert.equal((await postCards(post).move(id, title)).status, 'moved');
  const edited = original.replace('合成标题','作者刚改的标题');
  for (const reference of [title,id]) {
    assert((await post('/bridge/cardDraftSnapshot',[reference,original,edited])).result);
    await post('/chief/approve-organization',first.approve,400);
    assert.equal(await read(id),original);
    assert.deepEqual(await receipts(),[]);
    assert((await post('/bridge/cardDraftSnapshot',[reference,original,original])).result);
  }
  await write(id,edited);
  await post('/chief/approve-organization',first.approve,400);
  assert.equal(await read(id),edited);
  assert.deepEqual(await receipts(),[]);
  const revise = {...target,batch:first.approve.batch,request:randomUUID(),feedback:'保留新标题并调整层级'};
  await post('/chief/revise-organization',revise);
  await post('/chief/revise-organization',revise);
  const next = await proposal();
  assert.notEqual(next.approve.batch,first.approve.batch);
  await post('/chief/approve-organization',first.approve,400);
  const duplicate = await postCards(post).create(title, '', edited);
  assert.equal(duplicate.status, 'created');
  const otherId = duplicate.cardId;
  assert.notEqual(otherId,id);
  assert.equal((await post('/bridge/cardDraftSnapshot',[title,edited,'ambiguous draft'])).result,false);
  assert((await post('/bridge/cardDraftSnapshot',[otherId,edited,'second card draft'])).result);
  const after = edited.replace('<p>作者刚改的标题</p>','<h2>作者刚改的标题</h2>');
  let playwright;
  try { playwright = require('playwright'); } catch (error) {
    if (error.code !== 'MODULE_NOT_FOUND') throw error;
    playwright = require('playwright-core');
  }
  const browser = await playwright.chromium.launch({executablePath:process.env.REDUCTION_TEST_BROWSER,headless:true});
  let approvals = 0;
  try {
    const page = await browser.newPage({viewport:{width:1200,height:900}});
    page.on('request',r=>{if(new URL(r.url()).pathname==='/chief/approve-organization')approvals++;});
    await page.goto(host);
    await openFolderTasks(page,'beta');
    const tasks = page.locator('#runRows');
    await tasks.getByText(request.goal,{exact:true}).last().click();
    const review = tasks.getByRole('button',{name:'查看整理建议'});
    await review.click();
    const dialog = page.getByRole('dialog').filter({hasText:'卡片整理建议'});
    assert.equal(await dialog.locator('h4').innerText(),title);
    assert.equal(await dialog.locator('.chief-before').innerText(),'p · 作者刚改的标题');
    assert.equal(await dialog.locator('.chief-after').innerText(),'h2 · 作者刚改的标题');
    assert(await dialog.getByText('章节标题',{exact:true}).isVisible());
    await dialog.getByRole('button',{name:'关闭'}).click();
    await review.click();
    // Restore a saved local draft in a second real editor, as after a desktop restart.
    const editor = await browser.newPage();
    const recovered = edited.replace('作者刚改的标题','尚未保存的草稿');
    await editor.goto(host);
    await editor.evaluate(({id,title,edited,recovered})=>{
      localStorage.setItem('reduction.card.draft.id:'+id,JSON.stringify({original:{path:title,text:edited},name:title,text:recovered}));
      window.Native.onOpenCard(id);
    },{id,title,edited,recovered});
    await editor.frameLocator('#cardBody iframe').locator('p').first().click();
    await editor.waitForFunction(text=>document.getElementById('cardText').value===text,recovered);
    await post('/chief/approve-organization',next.approve,400);
    assert.equal(await read(id),edited);
    await editor.locator('#cardText').evaluate((field,text)=>{
      field.value=text;
      field.dispatchEvent(new Event('input',{bubbles:true}));
    },edited);
    await editor.waitForFunction(id=>!localStorage.getItem('reduction.card.draft.id:'+id),id);
    await editor.close();
    assert.equal(approvals,0);
    assert.equal(await read(id),edited);
    assert.deepEqual(await receipts(),[]);
    await dialog.getByRole('button',{name:'确认修改这张卡'}).click();
    await dialog.getByRole('button',{name:'已确认'}).waitFor();
    assert.equal(approvals,1);
    assert.equal(await read(id),after);
  } finally { await browser.close(); }
  const [receipt] = await receipts();
  assert.equal(receipt.id,id);
  assert.equal(receipt.href,'#card='+id);
  assert.equal(receipt.sha256,hash(after));
  assert.match(receipt.packageRevision,/^[a-f0-9]{64}$/);
  const reviewedAt = (await detail()).proposals[0].reviewedAt;
  assert(Number.isSafeInteger(reviewedAt));
  assert.equal((await post('/chief/approve-organization',next.approve)).receipt,'saved');
  assert.deepEqual(await receipts(),[receipt]);
  const later = after.replace('作者刚改的标题','确认后继续写');
  await write(id,later);
  await stop(); await start();
  assert.equal((await post('/chief/approve-organization',next.approve)).receipt,'saved');
  assert.equal(await read(id),later);
  assert.equal((await detail()).proposals[0].reviewedAt,reviewedAt);
  assert.deepEqual(await receipts(),[receipt]);
  assert.equal(await read(otherId),edited);
  const evidence = {verifiedAt:new Date().toISOString(),synthetic:true,cardId:id,originalSha256:hash(original),
    concurrentEditSha256:hash(edited),approvedSha256:hash(after),subsequentEditSha256:hash(later),
    initialBatch:first.approve.batch,approvedBatch:next.approve.batch,explicitBrowserApprovals:approvals,
    rejected:['program-owned card','wrong revision','newly protected prompt','unsaved draft by ID and title','reopened editor draft','ambiguous title','concurrent edit','superseded batch'],
    sameTitleOtherId:otherId,sameTitleOtherBodySha256:hash(await read(otherId)),
    originalUnchangedDuringReview:true,receiptCountAfterRestart:1,reviewedAt,receipt};
  if(process.env.REDUCTION_ORGANIZER_EVIDENCE)fs.writeFileSync(process.env.REDUCTION_ORGANIZER_EVIDENCE,JSON.stringify(evidence,null,2)+'\n');
  console.log('PASS Organizer preview, program and prompt protection, concurrent edit, explicit UI consent and one frozen receipt after retry/restart',JSON.stringify(evidence));
};
