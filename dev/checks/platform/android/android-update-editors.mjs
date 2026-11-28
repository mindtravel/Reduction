import assert from 'node:assert/strict';
import {mkdir, writeFile} from 'node:fs/promises';
import path from 'node:path';
import {openPreview} from '../../support/browser/browser-fixture.mjs';
import {previewSettings} from '../../support/browser/settings-fixture.mjs';

const evidence = process.argv[2];
assert(evidence, 'Usage: node android-update-editors.mjs <evidence directory>');
await mkdir(evidence,{recursive:true});
const report = {status:'running', checks:[]};
const preview = await openPreview();
try {
  const page = await preview.newPage();
  await page.evaluateOnNewDocument(settings => {
    window.updateFixture = {settings, saves:0};
    window.Android = {
      loadSettings:()=>JSON.stringify(window.updateFixture.settings),
      saveSettings:raw=>{window.updateFixture.saves++;window.updateFixture.settings=JSON.parse(raw).settings;return true;},
      listCards:()=> '[]', loadHistory:()=> '[]', hasMicPermission:()=>true,
      setWakeWordEnabled:()=>true, requestBluetoothPermission:()=>{},
    };
  },previewSettings({wakeWordEnabled:false}));
  await page.goto(preview.origin+'/?capture=1',{waitUntil:'load'});
  await page.waitForSelector('#splash',{hidden:true});
  await page.waitForFunction(()=>typeof window.prepareUpdateInstall==='function');
  assert.equal(await page.evaluate(()=>window.prepareUpdateInstall()),null);
  await page.click('#settingsBtn');
  assert.equal(await page.evaluate(()=>window.prepareUpdateInstall()),null);
  await page.$eval('#assistantName',field=>{field.value='未保存的助手名字';field.dispatchEvent(new Event('input',{bubbles:true}));});
  assert.match(await page.evaluate(()=>window.prepareUpdateInstall()),/设置.*未保存/);
  assert.equal(await page.evaluate(()=>window.updateFixture.saves),0);
  await page.click('#closeSettings');
  assert.match(await page.evaluate(()=>window.prepareUpdateInstall()),/设置.*未保存/);
  await page.click('#settingsBtn'); // Existing explicit reopen discards the unsaved form.
  assert.equal(await page.evaluate(()=>window.prepareUpdateInstall()),null);
  await page.$eval('#assistantName',field=>{field.value='主动保存的助手名字';field.dispatchEvent(new Event('input',{bubbles:true}));});
  await page.click('#saveSettings');
  assert.equal(await page.evaluate(()=>window.updateFixture.saves),1);
  assert.equal(await page.evaluate(()=>window.prepareUpdateInstall()),null);
  report.checks.push('unsaved settings block even after closing; only explicit save/reopen clears the block');

  await page.evaluate(async()=>{
    const {userQuestions}=await import('/workspace-questions.js');
    const {registerUpdateBlocker}=await import('/js/features/chat/update-install.js');
    const questions=[0,1].map(i=>({kind:'input',project:'fixture',order:'order-'+i,version:'v'+i,text:'question '+i}));
    window.answerFixture={sent:[],release:null,questions};
    const inbox=window.answerInbox=userQuestions(async(action,data)=>{
      if(action==='questions')return window.answerFixture.questions;
      window.answerFixture.sent.push(data);
      await new Promise(resolve=>window.answerFixture.release=resolve);
      window.answerFixture.questions=window.answerFixture.questions.filter(q=>q.version!==data.version);
    },text=>text,()=>{});
    registerUpdateBlocker(()=>inbox.prepareUpdateInstall());
    const mount=window.answerMount=document.createElement('div');document.body.append(mount);
    mount.append(inbox.form(questions[0]));
    const field=mount.querySelector('textarea');field.value='隐藏问题中的未发送草稿';field.dispatchEvent(new Event('input'));
  });
  assert.equal(await page.evaluate(()=>window.prepareUpdateInstall()),null);
  await page.evaluate(async()=>{
    window.answerFixture.questions=window.answerFixture.questions.slice(1);
    await window.answerInbox.refresh();
    window.answerMount.replaceChildren(window.answerInbox.form(window.answerFixture.questions[0]));
  });
  assert.equal(await page.evaluate(()=>window.answerMount.querySelector('textarea').value),'');
  assert.equal(await page.evaluate(()=>window.prepareUpdateInstall()),null);
  assert.equal(await page.evaluate(()=>JSON.parse(localStorage.getItem('reduction.questionDrafts.v1'))[0][1]),'隐藏问题中的未发送草稿');
  await page.evaluate(()=>{
    const field=window.answerMount.querySelector('textarea');field.value='发送中的另一条回答';field.dispatchEvent(new Event('input'));
    [...window.answerMount.querySelectorAll('button')].find(node=>node.textContent==='回复助手').click();
  });
  await page.waitForFunction(()=>typeof window.answerFixture.release==='function');
  assert.match(await page.evaluate(()=>window.prepareUpdateInstall()),/回答正在发送/);
  assert.equal(await page.evaluate(()=>window.answerFixture.sent.length),1);
  await page.evaluate(()=>window.answerFixture.release());
  await page.waitForFunction(()=>!JSON.parse(localStorage.getItem('reduction.questionDrafts.v1')).some(row=>row[0]==='v1'));
  assert.equal(await page.evaluate(()=>window.prepareUpdateInstall()),null);
  await page.reload({waitUntil:'load'});
  await page.waitForSelector('#splash',{hidden:true});
  const restored = await page.evaluate(async()=>{
    const {userQuestions}=await import('/workspace-questions.js');
    const inbox=userQuestions(async()=>[],text=>text,()=>{});
    const form=inbox.form({kind:'input',project:'fixture',order:'order-0',version:'v0',text:'question 0'});
    window.restoredInbox=inbox;
    return form.querySelector('textarea').value;
  });
  assert.equal(restored,'隐藏问题中的未发送草稿');
  assert.equal(await page.evaluate(()=>window.restoredInbox.prepareUpdateInstall()),null);
  await page.evaluate(()=>{
    window.originalSetItem=Storage.prototype.setItem;
    Storage.prototype.setItem=function(key,value){if(key==='reduction.questionDrafts.v1')throw new Error('fixture quota');return window.originalSetItem.call(this,key,value);};
  });
  assert.match(await page.evaluate(()=>window.restoredInbox.prepareUpdateInstall()),/无法保存/);
  await page.evaluate(()=>Storage.prototype.setItem=window.originalSetItem);
  assert.equal(await page.evaluate(()=>window.restoredInbox.prepareUpdateInstall()),null);
  report.checks.push('orphan answer draft survives a page reload and does not block installation after saving');
  report.checks.push('in-flight answers and failed draft storage block; accepted answers remove their saved draft');
  assert.deepEqual(page.previewErrors,[]);
  report.status='passed';
} catch(error) { report.status='failed';report.error=error.stack;throw error; }
finally { await preview.close();await writeFile(path.join(evidence,'ui-editors.json'),JSON.stringify(report,null,2)); }
console.log(JSON.stringify(report));
