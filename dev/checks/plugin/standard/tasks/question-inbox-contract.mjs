import assert from 'node:assert/strict';
import fs from 'node:fs/promises';
import os from 'node:os';
import path from 'node:path';
import {createHash} from 'node:crypto';
import {openPreview,previewTaskActivity} from '../../../support/browser/browser-fixture.mjs';
import {previewSettings} from '../../../support/browser/settings-fixture.mjs';
import {readDocumentedMachine} from '../../../support/model/documented-machine.mjs';
import {collectWebAssets} from '../../../../build/assemble-web-assets.mjs';
import {installQuestionHost,questionSamples,questionKey} from './question-inbox-fixture.mjs';

const labels={
  QI01:'显式打开待答面板',QI02:'收起面板保留草稿',QI03:'切题或刷新保留选中与草稿',
  QI04:'显式提交当前答复',QI05:'收到成功回执后收起',QI06:'提交失败保留输入',
  QI07:'插入稳定卡片引用',QI08:'请求归档并等待确认',QI09:'后台轮询只更新数量',
  QI10:'题目变更或消失保留未确认草稿'
};
const destination=process.argv[2];
assert(process.argv.length<=3,'Usage: node question-inbox-contract.mjs [evidence-directory]');
const output=destination?path.resolve(destination):await fs.mkdtemp(path.join(os.tmpdir(),'reduction-question-inbox-'));
await fs.mkdir(output,{recursive:true});
const report={schema:1,status:'running',negativeControl:null,negativeControls:[],scenarios:[],layouts:[],traces:[],coverage:[],assets:{}};
const popup='#userQuestionPopover',trigger='#userQuestionButton',input=popup+' textarea',select=popup+' .question-select';
let preview,page,diagram,scene,trace,operation;
const frame=()=>page.evaluate(()=>new Promise(resolve=>requestAnimationFrame(()=>requestAnimationFrame(resolve))));
const text=()=>page.$eval(input,el=>el.value);
const stored=()=>page.evaluate(()=>JSON.parse(localStorage.getItem('reduction.questionDrafts.v1')||'[]'));
const answers=()=>page.evaluate(()=>structuredClone(window.questionFixture.answers));
const count=()=>page.$eval(trigger+' .question-count',el=>Number(el.textContent.replace(/[^0-9]/g,'')));
const selected=()=>page.$eval(select,el=>el.value);
async function setText(value,position) {
  await page.$eval(input,(el,{value,position})=>{
    el.value=value;if(position!==undefined)el.setSelectionRange(position,position);
    el.dispatchEvent(new Event('input',{bubbles:true}));
  },{value,position});
}
async function button(label,root=popup) {
  const handle=await page.evaluateHandle(({root,label})=>[...document.querySelectorAll(root+' button')].find(el=>
    el.getClientRects().length && el.textContent.trim()===label),{root,label});
  const element=handle.asElement();assert(element,'Missing visible button '+label+' at '+operation);
  await element.click();await handle.dispose();
}
async function send() {
  const handle=await page.evaluateHandle(root=>[...document.querySelectorAll(root+' .question-actions button')].find(el=>
    /^(回复主管|回复助手|发送回答|发送)$/.test(el.textContent.trim())),popup);
  const element=handle.asElement();assert(element,'Missing primary answer action');
  await element.click();await handle.dispose();
}
async function unique() {
  const result=await page.evaluate(()=>{
    const popup=document.getElementById('userQuestionPopover');
    return {triggers:document.querySelectorAll('#userQuestionButton.user-question-trigger').length,
      popovers:document.querySelectorAll('#userQuestionPopover.question-popover').length,
      forms:document.querySelectorAll('.user-question').length,modal:popup?.matches(':modal'),
      ariaModal:popup?.getAttribute('aria-modal'),legacy:document.querySelectorAll('.task-inbox,.user-question-notice,dialog.question-inbox').length};
  });
  assert.equal(result.triggers,1);assert.equal(result.popovers,1);assert(result.forms<=1);
  assert.equal(result.modal,false);assert.notEqual(result.ariaModal,'true');assert.equal(result.legacy,0);
}
async function state() {
  return page.evaluate(()=>{
    const popup=document.getElementById('userQuestionPopover');
    if(!popup.open)return 'closed';
    return window.questionFixture.pendingAnswers.length?'sending':'open';
  });
}
async function waitState(want) {
  await page.waitForFunction(want=>{
    const popup=document.getElementById('userQuestionPopover');
    return popup && (want==='closed'?!popup.open:popup.open &&
      (want==='sending'?window.questionFixture.pendingAnswers.length>0:window.questionFixture.pendingAnswers.length===0));
  },{},want);
  await frame();
}
async function edge(id,action) {
  operation=diagram.location(id)+' '+labels[id]+' · '+scene.id;
  await action();await unique();
  const observed=await state();trace.push({event:id,state:observed});diagram.machine.verifyTrace(trace);
  scene.steps.push({event:id,state:observed,answers:(await answers()).length,count:await count()});
}
async function open() {await page.click(trigger);await waitState('open');}
async function close(method='button') {
  if(method==='escape')await page.keyboard.press('Escape');
  else if(method==='outside')await page.click('#tabStream');
  else await page.click(popup+' .question-close');
  await waitState('closed');
}
async function pick(q) {await page.select(select,questionKey(q));await frame();assert.equal(await selected(),questionKey(q));}
async function poll(update) {
  const before=await page.evaluate(()=>window.questionFixture.reads.length);
  if(update)await page.evaluate(update);
  await page.evaluate(()=>window.questionFixture.poll());
  await page.waitForFunction(before=>window.questionFixture.reads.length>before,{},before);
  await frame();
}
async function setup(id,{desktop=false,width=390,height=844,skin='handwritten_letter',questions=questionSamples()}={}) {
  if(page)await finishScene();
  page=await preview.newPage();page.setDefaultTimeout(12000);
  await page.setViewport({width,height,isMobile:!desktop,hasTouch:!desktop,deviceScaleFactor:1});
  await page.emulateMediaFeatures([{name:'prefers-reduced-motion',value:'reduce'}]);
  await page.evaluateOnNewDocument(installQuestionHost,{settings:previewSettings({autoSpeak:false,wakeWordEnabled:false}),questions,desktop,skin,activity:previewTaskActivity()});
  await page.goto(preview.origin+'/?capture=1',{waitUntil:'networkidle0'});
  if(desktop) {
    // The Windows HTTP resource handler adds this production stylesheet to the assembled page on the desktop host.
    const css=await fs.readFile(new URL('../../../../../app/desktop-host/resources/desktop.css',import.meta.url));
    await page.addStyleTag({content:css.toString('utf8')});
    report.assets['desktop.css']=createHash('sha256').update(css).digest('hex');
  }
  await page.waitForSelector('#splash',{hidden:true});await page.waitForSelector(trigger);
  await page.waitForFunction(()=>window.questionFixture.reads.length>0);
  await frame();
  scene={id,desktop,width,height,skin,steps:[]};report.scenarios.push(scene);
  trace=[];report.traces.push(trace);operation=id;
  await unique();assert.equal(await state(),'closed');assert.equal(await count(),questions.filter(q=>!q.answered).length);
  assert.equal(await page.$eval(trigger,el=>el.getAttribute('aria-controls')),'userQuestionPopover');
  assert.equal(await page.$eval(trigger,el=>el.getAttribute('aria-expanded')),'false');
}
async function finishScene() {
  scene.host=await page.evaluate(()=>({answers:window.questionFixture.answers,receipts:window.questionFixture.receipts,
    reads:window.questionFixture.reads.length,cardReads:window.questionFixture.cardReads,unexpected:window.questionFixture.unexpected}));
  assert.deepEqual(scene.host.cardReads,[]);assert.deepEqual(scene.host.unexpected,[]);
  assert.deepEqual(page.previewErrors,[]);await page.browserContext().close();page=null;
}
async function settle(reply,error=null) {
  await page.evaluate(({reply,error})=>window.questionFixture.answer(reply,error),{reply,error});await frame();
}
async function assertBound(q,note,decision) {
  const latest=(await answers()).at(-1);
  assert.deepEqual(latest,{project:q.project,order:q.order,version:q.version,questionText:q.text,
    displayedDecision:q.decision,decision,note});
}
async function navigation(desktop) {
  const [a,b]=questionSamples();
  await setup((desktop?'desktop':'phone')+'-navigation',{desktop});
  await page.click('#tabStream');const focus=await page.evaluate(()=>document.activeElement.id);
  await edge('QI09',async()=>{
    await poll(()=>window.questionFixture.questions.push({project:'gamma',order:'extra',version:'extra',kind:'input',text:'后台新增合成问题？'}));
    assert.equal(await count(),4);assert.equal(await state(),'closed');assert.equal(await page.evaluate(()=>document.activeElement.id),focus);
  });
  await edge('QI01',open);
  assert.equal(await page.$eval(trigger,el=>el.getAttribute('aria-expanded')),'true');
  assert(await page.$eval(popup,el=>el.contains(document.activeElement)));
  await setText('甲题草稿');
  await edge('QI03',async()=>{await pick(b);await setText('乙题独立草稿');await pick(a);assert.equal(await text(),'甲题草稿');});
  await edge('QI07',async()=>{
    await setText('前文\n后文',3);
    await button('引用卡片');
    await page.waitForSelector('dialog.card-folder-menu[open]');
    await button('合成资料 ›','dialog.card-folder-menu[open]');
    await button('参考[甲]','dialog.card-folder-menu[open]');
    const draft=await text();assert(draft.startsWith('前文\n'));assert(draft.endsWith('后文'));
    assert(draft.includes('](#card=00000000-0000-4000-8000-000000000071)'));assert(draft.includes('参考\\[甲\\]'));
    assert.equal(await state(),'open');
    scene.cardDraft=draft;
    await page.evaluate(()=>{window.questionFixture.cards[0].name='合成资料/已经改名';});
    await poll();assert.equal(await text(),draft);
    await setText('限'.repeat(2000));await button('引用卡片');
    await button('合成资料 ›','dialog.card-folder-menu[open]');await button('已经改名','dialog.card-folder-menu[open]');
    assert.equal(await text(),'限'.repeat(2000));assert.match(await page.$eval(popup+' .question-status',el=>el.textContent),/2000/);
    await setText(draft);
  });
  await edge('QI03',async()=>{
    await poll(()=>{const q=window.questionFixture.questions[0];q.title='UNFILTERED_TITLE';q.context='UNFILTERED_CONTEXT';q.event='合成原件已经回读';});
    assert.equal(await selected(),questionKey(a));assert.equal(await text(),scene.cardDraft);
    const body=await page.$eval(popup,el=>el.textContent);assert(!body.includes('UNFILTERED_'));assert(body.includes('合成原件已经回读'));
    assert.equal(await page.$eval(popup+' .question-context',el=>el.open),false);
    await page.click(popup+' .question-context summary');
    assert((await page.$eval(popup+' .question-context',el=>el.textContent)).includes(a.sourceText));
  });
  for(const method of ['button','escape','outside']){
    await edge('QI02',()=>close(method));
    assert.equal(await count(),4);assert.equal((await answers()).length,0);
    assert.equal(await page.evaluate(()=>document.activeElement.id),method==='outside'?'tabStream':'userQuestionButton');
    await edge('QI01',open);assert.equal(await text(),scene.cardDraft);
  }
  await edge('QI03',async()=>{await pick(b);assert.equal(await text(),'乙题独立草稿');await pick(a);assert.equal(await text(),scene.cardDraft);});
  await edge('QI03',async()=>{
    await pick(b);await poll(()=>window.questionFixture.questions.shift());
    assert.equal(await selected(),questionKey(b));assert.equal(await text(),'乙题独立草稿');
  });
  await edge('QI02',()=>close());
}
async function submissions(desktop) {
  const [a,b]=questionSamples();
  await setup((desktop?'desktop':'phone')+'-receipts',{desktop});
  await edge('QI01',open);
  await send();await frame();assert.equal((await answers()).length,0);
  await edge('QI03',async()=>{await pick(b);await setText('不要清除此题草稿');await pick(a);await setText('用户明确提交的合成答复');});
  for(const failure of ['network','empty','undefined']) {
    const before=(await answers()).length;
    await edge('QI04',async()=>{
      await send();await waitState('sending');await assertBound(a,'用户明确提交的合成答复','input');
      assert.equal(await count(),3);assert((await stored()).some(([,value])=>value==='用户明确提交的合成答复'));
      assert.equal(await page.$eval(select,el=>el.disabled),true);
      await page.keyboard.press('Escape');await page.click(trigger);await page.click('#tabStream');
      await page.$eval(popup+' .question-close',el=>el.click());
      await page.$$eval(popup+' .question-actions button',buttons=>buttons.forEach(el=>el.click()));
      assert.equal((await answers()).length,before+1);assert.equal(await selected(),questionKey(a));assert.equal(await state(),'sending');
    });
    await edge('QI06',async()=>{
      await settle(failure==='empty'?{}:undefined,failure==='network'?'合成网络失败，请显式重试':null);
      await waitState('open');assert.equal(await text(),'用户明确提交的合成答复');
      assert.equal(await count(),3);assert((await page.$eval(popup+' .question-status',el=>el.textContent)).length>0);
      assert.equal((await answers()).length,before+1);
    });
  }
  await edge('QI04',async()=>{await send();await waitState('sending');});
  await edge('QI05',async()=>{await settle({ok:true});await waitState('closed');await page.waitForFunction(()=>document.querySelector('#userQuestionButton .question-count').textContent.includes('2'));});
  assert(!(await stored()).some(([,value])=>value==='用户明确提交的合成答复'));
  assert((await stored()).some(([,value])=>value==='不要清除此题草稿'));
  await edge('QI09',async()=>{await poll();assert.equal(await state(),'closed');});
  await edge('QI01',open);await edge('QI03',async()=>{await pick(b);assert.equal(await text(),'不要清除此题草稿');});
  await edge('QI02',()=>close());
}
async function reviewsAndArchive(desktop) {
  const [a,,review]=questionSamples(),unavailable={...review,order:'unavailable',version:'unavailable',reviewAvailable:false};
  await setup((desktop?'desktop':'phone')+'-review-archive',{desktop,questions:[a,review,unavailable]});
  await edge('QI01',open);await edge('QI03',()=>pick(unavailable));
  const acceptance=await page.$$eval(popup+' button',nodes=>nodes.filter(n=>n.textContent.trim()==='符合要求').map(n=>n.disabled));
  assert(acceptance.every(Boolean));await button('需要修改');await frame();assert.equal((await answers()).length,0);
  await setText('请修正合成证据');
  await edge('QI04',async()=>{await button('需要修改');await waitState('sending');await assertBound(unavailable,'请修正合成证据','returned');});
  await edge('QI05',async()=>{await settle({ok:true});await waitState('closed');});
  await edge('QI01',open);await edge('QI03',()=>pick(review));assert.equal(await text(),'');
  await edge('QI04',async()=>{await button('符合要求');await waitState('sending');await assertBound(review,'','accepted');});
  await edge('QI05',async()=>{await settle({ok:true});await waitState('closed');});
  await edge('QI01',open);await setText('归档前仍保留草稿');
  await page.click(popup+' .question-more summary');
  await edge('QI08',async()=>{
    const before=(await answers()).length;await button('无需再问');
    assert.equal((await answers()).length,before);assert.equal(await text(),'归档前仍保留草稿');
    assert((await page.$eval(popup,el=>el.textContent)).includes(a.text));
    await button('取消');assert.equal((await answers()).length,before);
    await button('无需再问');assert.equal((await answers()).length,before);
  });
  await page.evaluate(()=>{window.questionFixture.holdNextRead=true;window.questionFixture.poll();});
  await page.waitForFunction(()=>window.questionFixture.pendingReads.length===1);
  await edge('QI04',async()=>{await button('确认无需再问');await waitState('sending');await assertBound(a,'','archive');assert.equal(await count(),1);});
  await edge('QI05',async()=>{await settle({ok:true});await page.evaluate(()=>window.questionFixture.releaseRead());await waitState('closed');});
  await page.waitForFunction(()=>Number(document.querySelector('#userQuestionButton .question-count').textContent)===0);
  assert.equal(await count(),0);assert(!(await stored()).some(([,value])=>value==='归档前仍保留草稿'));
}
async function changedQuestion(desktop) {
  const [a,b]=questionSamples();
  await setup((desktop?'desktop':'phone')+'-version-changes',{desktop,questions:[a,b]});
  await edge('QI01',open);await setText('旧版本草稿不可转交给新题');
  await edge('QI10',async()=>{
    await poll(()=>{window.questionFixture.questions[0]={...window.questionFixture.questions[0],version:'replacement',text:'新版本问题？',decision:'新版本问题？'};});
    assert.equal(await text(),'旧版本草稿不可转交给新题');
    assert((await page.$eval(popup,el=>el.textContent)).includes(a.text));
    assert.match(await page.$eval(popup+' .question-status',el=>el.textContent),/更新|变化|处理|失效/);
    await send();assert.equal((await answers()).length,0);
    assert((await stored()).some(([id,value])=>id.includes(a.version)&&value==='旧版本草稿不可转交给新题'));
  });
  await edge('QI02',()=>close());await edge('QI01',open);
  await edge('QI03',async()=>{await pick({...a,version:'replacement'});assert.equal(await text(),'');await pick(b);await setText('消失题目的草稿');});
  await edge('QI10',async()=>{
    await poll(()=>{window.questionFixture.questions=[];});
    assert.equal(await text(),'消失题目的草稿');assert.equal(await state(),'open');assert.equal(await count(),0);
    await send();assert.equal((await answers()).length,0);
  });
  await edge('QI02',()=>close());assert((await stored()).some(([,value])=>value==='消失题目的草稿'));
}
async function taskEntries(desktop) {
  const [first,second]=questionSamples();
  const a={...first,viewKind:'order'},b={...second,project:first.project,version:first.version,viewKind:'chief'};
  await setup((desktop?'desktop':'phone')+'-task-entries',{desktop,questions:[a,b]});
  if(desktop){
    // Desktop opens a folder's tasks from the card directory's folder row, not a 任务 tab.
    await page.click('#tabCards');
    await page.waitForSelector('#cardList .card-folder[data-folder="alpha"] .directory-manage');
    await page.click('#cardList .card-folder[data-folder="alpha"] .directory-manage');
  }else{
    await page.click('#openTasks');await page.waitForSelector('#runRows [data-workspace="alpha"]');
    await page.click('#runRows [data-workspace="alpha"]');
  }
  await page.waitForSelector('#runRows [data-task-kind="order"]');
  await page.click('#runRows [data-task-kind="order"]');await page.waitForSelector('#runRows .question-entry');
  await edge('QI01',async()=>{await page.click('#runRows .question-entry');await waitState('open');assert.equal(await selected(),questionKey(a));});
  assert((await page.$eval(popup+' .question-source',el=>el.textContent)).includes('alpha'));
  await setText('同版本但不同工单的甲草稿');await edge('QI02',()=>close());
  await button('alpha','#runRows .chief-crumbs');await page.waitForSelector('#runRows [data-task-kind="chief"]');
  await page.click('#runRows [data-task-kind="chief"]');await page.waitForSelector('#runRows .question-entry');
  await edge('QI01',async()=>{await page.click('#runRows .question-entry');await waitState('open');assert.equal(await selected(),questionKey(b));assert.equal(await text(),'');});
  await setText('只提交乙工单');
  await edge('QI03',async()=>{await pick(a);assert.equal(await text(),'同版本但不同工单的甲草稿');await pick(b);assert.equal(await text(),'只提交乙工单');});
  await edge('QI04',async()=>{await send();await waitState('sending');await assertBound(b,'只提交乙工单','input');});
  await edge('QI05',async()=>{await settle({ok:true});await waitState('closed');});
  assert.equal(await count(),1);assert((await stored()).some(([,value])=>value==='同版本但不同工单的甲草稿'));
}
async function sameIdentityChanges(desktop) {
  const [original]=questionSamples(),updated={...original,text:'同一身份的新问题？',decision:'请按更新后的决定确认'};
  await setup((desktop?'desktop':'phone')+'-same-identity-change',{desktop,questions:[original]});
  await edge('QI01',open);await setText('保留并重新确认的旧稿');
  await edge('QI10',async()=>{
    await poll(()=>{Object.assign(window.questionFixture.questions[0],{text:'同一身份的新问题？',decision:'请按更新后的决定确认'});});
    assert.equal(await selected(),'');assert.equal(await text(),'保留并重新确认的旧稿');
    assert.equal(await page.$eval(select,el=>el.checkVisibility()),true);
    assert((await page.$eval(popup,el=>el.textContent)).includes(original.decision));
    await send();assert.equal((await answers()).length,0);
  });
  await edge('QI03',async()=>{
    await pick(updated);assert.equal(await text(),'保留并重新确认的旧稿');
    assert((await page.$eval(popup+' .question-description',el=>el.textContent)).includes(updated.decision));
    assert.equal((await answers()).length,0);
  });
  await edge('QI04',async()=>{await send();await waitState('sending');await assertBound(updated,'保留并重新确认的旧稿','input');});
  await edge('QI05',async()=>{await settle({ok:true});await waitState('closed');});
  assert.equal(await count(),0);
}
async function layout({desktop,width,skin}) {
  const questions=questionSamples();questions[0].text=questions[0].decision='请确认合成资料中的这一项边界。'.repeat(12);
  await setup('layout-'+width+'-'+skin,{desktop,width,height:desktop?900:844,skin,questions});
  scene.headerControls=await page.evaluate(desktop=>{
    // Desktop has no top-level 任务 tab; the question trigger is its own top-bar control.
    const ids=['tabStream','tabCards',...(!desktop?['openTasks']:[]),'settingsBtn','userQuestionButton',...(!desktop?['pcPill','updatePill']:[])];
    return ids.map(id=>{const el=document.getElementById(id),r=el.getBoundingClientRect(),hit=document.elementFromPoint(r.x+r.width/2,r.y+r.height/2);
      return {id,visible:el.checkVisibility(),x:r.x,right:r.right,y:r.y,bottom:r.bottom,reachable:hit===el||el.contains(hit)};});
  },desktop);
  for(const control of scene.headerControls){assert(control.visible&&control.reachable,control.id+' header control not reachable');assert(control.x>=0&&control.right<=width+1,control.id+' header control overflow');}
  scene.closedScreenshot=scene.id+'-closed.png';await page.screenshot({path:path.join(output,scene.closedScreenshot)});
  await edge('QI01',open);await setText('有待确认的合成草稿。'.repeat(25));await frame();
  async function inspect(keyboard) {
    const metrics=await page.evaluate(({desktop,keyboard})=>{
      const box=el=>{const r=el.getBoundingClientRect();return {x:r.x,y:r.y,width:r.width,height:r.height,right:r.right,bottom:r.bottom};};
      const popup=document.getElementById('userQuestionPopover'),trigger=document.getElementById('userQuestionButton');
      return {desktop,keyboard,viewport:{width:innerWidth,height:innerHeight,visualHeight:visualViewport?.height},
        scrollWidth:document.documentElement.scrollWidth,popup:box(popup),trigger:box(trigger),
        skin:document.documentElement.dataset.skin,taskTab:document.getElementById('openTasks')?.checkVisibility(),
        pc:document.getElementById('pcPill')?.checkVisibility(),update:document.getElementById('updatePill')?.checkVisibility()};
    },{desktop,keyboard});
    assert(metrics.scrollWidth<=metrics.viewport.width+1,'Page horizontally overflowed');
    assert(metrics.popup.x>=3&&metrics.popup.right<=metrics.viewport.width-3,'Popover escaped horizontal viewport');
    assert(metrics.popup.y>=0&&metrics.popup.bottom<=metrics.viewport.height+1,'Popover escaped visible viewport');
    assert.equal(metrics.skin,skin);assert.equal(Boolean(metrics.taskTab),!desktop);
    if(!desktop){assert(metrics.trigger.width>=44&&metrics.trigger.height>=44);assert.equal(metrics.pc,true);assert.equal(metrics.update,true);}
    else assert(metrics.trigger.height<=40);
    metrics.controls=[];
    const controls=await page.$$(popup+' textarea,'+popup+' .question-select,'+popup+' .question-close,'+popup+' .question-actions button,'+popup+' .question-actions summary');
    for(const control of controls) {
      if(!await control.evaluate(el=>el.checkVisibility()&&!el.disabled))continue;
      await control.evaluate(el=>el.scrollIntoView({block:'nearest'}));await frame();
      const observed=await control.evaluate(el=>{
        const r=el.getBoundingClientRect(),hit=document.elementFromPoint(r.x+r.width/2,r.y+r.height/2);
        const body=document.querySelector('.question-popover-body'),b=body.getBoundingClientRect();
        return {control:el.tagName+'.'+el.className,text:el.textContent.trim().slice(0,40),x:r.x,y:r.y,width:r.width,height:r.height,
          hit:hit?.tagName+'.'+hit?.className,scrollTop:body.scrollTop,
          visible:r.y>=0&&r.bottom<=innerHeight+1&&(!body.contains(el)||(r.y>=b.y-1&&r.bottom<=b.bottom+1)),
          reachable:r.width>0&&r.height>0&&(hit===el||el.contains(hit))};
      });
      metrics.controls.push(observed);assert(observed.reachable&&observed.visible,'Question control is not reachable: '+JSON.stringify(observed));
    }
    const filename=scene.id+(keyboard?'-keyboard':'')+'.png';await page.screenshot({path:path.join(output,filename)});
    report.layouts.push({...metrics,screenshot:filename});
  }
  await inspect(false);
  if(!desktop){await page.setViewport({width,height:430,isMobile:true,hasTouch:true,deviceScaleFactor:1});await page.focus(input);await frame();await inspect(true);}
  await edge('QI02',()=>close());
}

try {
  diagram=await readDocumentedMachine(new URL('../../../../../docs/plugin/standard/tasks/question-inbox.md',import.meta.url),{section:'待答面板状态机',labels});
  preview=await openPreview();
  const production=await collectWebAssets();
  for(const name of ['index.html','workspace-questions.js','workspace-chief.js',...[...production.assets.keys()].filter(n=>n.includes('question')&&n.endsWith('.css'))]) {
    const response=await fetch(preview.origin+'/'+name);assert(response.ok,name);
    const bytes=Buffer.from(await response.arrayBuffer());assert.deepEqual(bytes,production.assets.get(name),'Stale assembled production asset: '+name);
    report.assets[name]=createHash('sha256').update(bytes).digest('hex');
  }
  for(const desktop of [false,true]){await navigation(desktop);await submissions(desktop);await reviewsAndArchive(desktop);await changedQuestion(desktop);await taskEntries(desktop);await sameIdentityChanges(desktop);}
  for(const width of [320,390,1440])for(const skin of ['handwritten_letter','black_minimal'])await layout({desktop:width===1440,width,skin});
  await finishScene();
  report.coverage=diagram.machine.verifyCoverage(report.traces).sort();
  const invalid=structuredClone(report.traces.find(t=>t.some(e=>e.event==='QI05')));
  invalid.find(e=>e.event==='QI05').state='open';
  assert.throws(()=>diagram.machine.verifyTrace(invalid),error=>error.message.includes('QI05'));
  report.negativeControls.push({kind:'wrong-success-state',edge:'QI05',rejected:true});
  report.status='passed';
} catch(error) {
  report.status='failed';report.operation=operation;report.error=error.stack;
  if(page&&!page.isClosed()){
    report.browserErrors=page.previewErrors;
    report.failureState=await page.evaluate(()=>({text:document.body.innerText,
      answers:window.questionFixture?.answers,unexpected:window.questionFixture?.unexpected})).catch(()=>null);
  }
  if(page&&!page.isClosed())await page.screenshot({path:path.join(output,'failure.png')}).catch(()=>{});
  process.exitCode=1;
} finally {
  await preview?.close();
  await fs.writeFile(path.join(output,'report.json'),JSON.stringify(report,null,2)+'\n');
}
console.log('Question inbox '+report.status+' — '+output);
if(report.error)console.error(report.error);
