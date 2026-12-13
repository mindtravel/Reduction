import {importSource} from '../../../support/browser/source-modules.mjs';
import assert from 'node:assert/strict';
const { DEFAULT_SETTINGS } = await importSource('js/core/settings-defaults.js');
import { openPreview } from '../../../support/browser/browser-fixture.mjs';

const preview = await openPreview();
const username = 'fixture@example.invalid';
async function open(desktop, accountAvailable = true, scannerAvailable = true) {
  const page = await preview.newPage();
  await page.setViewport({width:desktop ? 1000 : 390,height:810,isMobile:!desktop,hasTouch:!desktop});
  await page.evaluateOnNewDocument(({desktop,accountAvailable,scannerAvailable,settings,username}) => {
    const fixture = window.accountFixture = {calls:[], tasks:[], approved:false, selected:false, deny:true,
      pcConnect:0, invites:0, computerReady:false, connection:'checking', library:'synced', workspaceChanges:0,
      receiptReads:0, receipt:{state:'checking',transport:'ssh',sshConnected:true,generation:1,
        checkedAt:null,validForMs:0,message:''}};
    window.addEventListener('reduction-phone-workspace-access-changed',()=>fixture.workspaceChanges++);
    fixture.report = (connection,library,receipt = fixture.receipt) => {
      fixture.connection = connection;
      fixture.library = library;
      fixture.receipt = receipt;
      window.Native.onPcLibraryState();
      window.Native.onPcConnection(connection);
    };
    const workStates = ['待执行','执行中','受阻','待返工','待验收'];
    const emptyActivity = JSON.stringify({total:0, kinds:[], workflows:[], runs:[], backlog:{
      counts:Object.fromEntries([...workStates,'已验收','已取消'].map(name=>[name,0])),
      open:Object.fromEntries(workStates.map(name=>[name,[]])), attempts:0, unclassifiedLegacyParents:[]
    }});
    let status = 'signed-out';
    const account = action => {
      fixture.calls.push(action);
      if (action === 'computer') return {ready:fixture.computerReady};
      if (action === 'start') { status = 'pending'; fixture.approved = false; }
      if (action === 'poll' && fixture.approved) status = 'signed-in';
      if (action === 'logout' || action === 'cancel') status = 'signed-out';
      if (action === 'logout' && fixture.selected) fixture.report('account-disconnected','waiting',{
        state:'disconnected',transport:'account',sshConnected:false,generation:3,
        checkedAt:null,validForMs:0,message:''
      });
      return {status:action==='status' && fixture.statusOverride ? fixture.statusOverride : status,
        username:status==='signed-in'?username:'',message:'',canLogout:status==='signed-in',
        computerSelected:fixture.selected,pollAfterMs:500};
    };
    window.Android = {
      loadSettings:()=>JSON.stringify(settings),loadHistory:()=> '[]',listCards:()=> '[]',
      agentActivity:()=>emptyActivity,
      voiceState:()=> '{"state":"IDLE"}',pcState:()=>fixture.connection,pcLibraryState:()=>fixture.library,
      pcConnected:()=>fixture.receipt?.state==='connected' && fixture.receipt.validForMs>0,
      pcConnectionStatus:()=>{fixture.receiptReads++;return JSON.stringify(fixture.receipt);},
      hasMicPermission:()=>false,requestMicPermission:()=>{},pcConnect:()=>{fixture.pcConnect++;},
      taskRead(id, operation, raw) {
        fixture.tasks.push({operation,value:JSON.parse(raw)});
        const error = operation === 'join-account-library' && fixture.deny;
        if (operation === 'join-account-library' && !error) {
          fixture.selected=true;
          fixture.report('account-connected','syncing',{
            state:'checking',transport:'account',sshConnected:false,generation:2,
            checkedAt:null,validForMs:0,message:''
          });
        }
        setTimeout(()=>window.Native.onTaskRead(id, JSON.stringify(error ?
          {error:'该账户没有这台电脑的同步权限'} : {value:true})),0);
      }
    };
    if (desktop) {
      const observer = new MutationObserver(() => {
        if (!document.documentElement) return;
        document.documentElement.classList.add('desktop-client');
        observer.disconnect();
      });
      observer.observe(document,{childList:true});
      const fetchOriginal=window.fetch;
      window.fetch=(url,opts)=> {
        if (url==='/chief/questions'||url==='/chief/directory') return Promise.resolve(new Response('[]',{status:200}));
        if (url==='/chief/topics') return Promise.resolve(new Response('{"fixture":"Fixture"}',{status:200}));
        if (url==='/chief/voice-service-settings') return Promise.resolve(new Response(JSON.stringify({ok:true,revision:1,service:'separate',doubaoCredentialSet:false,doubaoVoice:''}),{status:200}));
        if (url==='/task-harness') return Promise.resolve(new Response('{}',{status:200}));
        if(url!=='/account-client') return fetchOriginal(url,opts);
        if(opts.method!=='POST'||opts.credentials!=='omit'||opts.headers['X-Reduction']!=='1') throw Error('Account request boundary');
        if (!accountAvailable) {
          fixture.calls.push('not-supported');
          return Promise.resolve(new Response('{}',{status:404}));
        }
        return Promise.resolve(new Response(JSON.stringify(account(JSON.parse(opts.body).action)),{status:200}));
      };
      document.addEventListener('click', event => {
        if (event.target.id !== 'desktopPhoneAssistant') return;
        fixture.invites++;
        event.stopImmediatePropagation();
      },true);
    } else {
      if (scannerAvailable) {
        window.ReductionPairScanner = {
          postMessage(id) {
            fixture.scanRequest = id;
            if (fixture.scanFails) throw Error('Camera unavailable');
          }
        };
        fixture.scanReply = (result, code, id = fixture.scanRequest) => {
          window.ReductionPairScanner.onmessage({data:JSON.stringify({id, result, code})});
        };
      }
      window.ReductionAccountNative = {
        postMessage(raw) {
          const {id,action}=JSON.parse(raw);
          setTimeout(()=>this.onmessage({data:JSON.stringify({id,account:account(action)})}),0);
        }
      };
    }
  },{desktop,accountAvailable,scannerAvailable,settings:DEFAULT_SETTINGS,username});
  await page.goto(preview.origin+'/?capture=1',{waitUntil:'load'});
  assert.deepEqual(await page.evaluate(()=>window.accountFixture.calls),[]);
  assert.equal(await page.$eval('#settingsSheet', el=>el.classList.contains('hidden')),true);
  return page;
}

async function signIn(page) {
  await page.click('#settingsBtn');
  await page.waitForSelector('#accountSignIn:not([hidden])',{visible:true});
  await page.click('#accountSignIn');
  await page.waitForSelector('#accountCancel:not([hidden])',{visible:true});
  assert.equal(await page.$eval('#accountUsername',e=>e.textContent),'');
  await page.evaluate(()=>{window.accountFixture.approved=true;});
  await page.waitForFunction(name=>document.getElementById('accountUsername').textContent===name,{},username);
}

async function assertConnection(page, name, expected) {
  const observed = await page.evaluate(()=>({
    status:document.getElementById('pcStatus').textContent,
    pill:document.getElementById('pcPillText').textContent,
    online:document.getElementById('pcPill').classList.contains('online'),
    title:document.getElementById('pcPill').title,
    library:document.getElementById('pcLibraryStatus').textContent,
    workspaceChanges:window.accountFixture.workspaceChanges,
    receiptReads:window.accountFixture.receiptReads,
    pcConnect:window.accountFixture.pcConnect
  }));
  for (const [field,value] of Object.entries(expected)) assert.equal(observed[field],value,`${name}: ${field}`);
  assert.equal(observed.pcConnect,0,`${name}: status must not initiate a connection`);
  assert(observed.receiptReads>0,`${name}: native receipt was not read`);
  console.log('PASS '+name);
  return observed;
}

async function assertVerifiedAccount(page, name, receipt) {
  const time = await page.evaluate(checkedAt=>new Date(checkedAt).toLocaleTimeString(),receipt.checkedAt);
  return assertConnection(page,name,{
    status:'账户连接 · 电脑服务已验证 · '+time,pill:'已验证',online:true,
    title:'电脑服务最近验证于 '+time,library:'个人库已同步'
  });
}

try {
  const phone = await open(false);
  await signIn(phone);
  await phone.click('#closeSettings');
  await phone.click('#settingsBtn');
  await phone.waitForSelector('#accountSignOut:not([hidden])',{visible:true});
  assert.equal(await phone.$eval('#accountUsername',el=>el.textContent),username);
  await phone.click('#accountSignOut');
  await phone.waitForSelector('#accountSignIn:not([hidden])',{visible:true});
  assert.equal(await phone.$eval('#accountUsername',el=>el.textContent),'');
  assert.deepEqual(phone.previewErrors,[]);
  await phone.close();

  const desktop = await open(true);
  await signIn(desktop);
  await desktop.click('#accountComputerCodes');
  await desktop.waitForFunction(()=>document.getElementById('accountStatus').textContent.includes('暂无'));
  assert.equal(await desktop.evaluate(()=>window.accountFixture.invites),0);
  await desktop.evaluate(()=>{window.accountFixture.computerReady=true;});
  await desktop.click('#accountComputerCodes');
  await desktop.waitForFunction(()=>window.accountFixture.invites===1);
  assert.deepEqual(desktop.previewErrors,[]);
  await desktop.close();

  const unsupported = await open(true,false);
  await unsupported.click('#settingsBtn');
  await unsupported.waitForFunction(()=>window.accountFixture.calls.length===1);
  assert.equal(await unsupported.$eval('#accountSettings',el=>el.hidden),true);
  await unsupported.click('#closeSettings');
  await unsupported.click('#settingsBtn');
  assert.deepEqual(await unsupported.evaluate(()=>window.accountFixture.calls),['not-supported']);
  assert.deepEqual(unsupported.previewErrors,[]);
  await unsupported.close();
  console.log('PASS optional account UI, desktop invite eligibility and unsupported hosts');
} finally {
  await preview.close();
}
