import assert from 'node:assert/strict';
import { DEFAULT_SETTINGS } from '../../../../../build/generated/webAssets/js/core/settings-defaults.js';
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
  await phone.click('#pcBtn');
  await phone.waitForSelector('#libraryInvitationCode',{visible:true});
  const code='ab'.repeat(16);
  const typed='1234';
  const scan='#scanDesktopPairingCode';
  await phone.type('#libraryInvitationCode',typed);
  await phone.click(scan);
  await phone.evaluate(()=>window.accountFixture.scanReply('cancelled'));
  assert.equal(await phone.$eval('#libraryInvitationCode', el=>el.value),typed);
  await phone.click(scan);
  await phone.evaluate(()=>window.accountFixture.scanReply('ok','https://example.invalid'));
  assert.equal(await phone.$eval('#libraryInvitationCode', el=>el.value),typed);
  assert.match(await phone.$eval('#joinDesktopStatus', el=>el.textContent),/不是有效的电脑连接码/);
  await phone.evaluate(()=>{window.accountFixture.scanFails=true;});
  await phone.click(scan);
  assert.equal(await phone.$eval('#libraryInvitationCode', el=>el.value),typed);
  assert.match(await phone.$eval('#joinDesktopStatus', el=>el.textContent),/手动输入/);
  await phone.evaluate(()=>{window.accountFixture.scanFails=false;});
  await phone.click(scan);
  await phone.evaluate(value=>window.accountFixture.scanReply('ok',value,'stale-request'),code);
  assert.equal(await phone.$eval('#libraryInvitationCode', el=>el.value),typed);
  await phone.evaluate(value=>window.accountFixture.scanReply('ok',value),code);
  await phone.waitForFunction(()=>document.getElementById('joinDesktopStatus').textContent.includes('没有这台电脑'));
  await assertConnection(phone,'denied account pairing does not verify the computer',{
    pill:'检查中',online:false,workspaceChanges:0
  });
  assert.equal(await phone.$eval('#libraryInvitationCode', el=>el.value),code);
  assert.equal(await phone.$eval('#pcConnectionSettings', el=>el.open),false);
  assert.deepEqual(await phone.evaluate(()=>window.accountFixture.tasks.filter(t=>t.operation.startsWith('join-'))),
    [{operation:'join-account-library',value:{code}}]);
  assert.equal(await phone.evaluate(()=>window.accountFixture.pcConnect),0);
  await phone.evaluate(()=>{window.accountFixture.deny=false;});
  await phone.click('#joinDesktopLibrary');
  await phone.waitForFunction(()=>document.getElementById('libraryInvitationCode').value==='');
  const joinedChanges = await phone.evaluate(()=>window.accountFixture.workspaceChanges);
  await phone.evaluate(()=>window.accountFixture.report('account-connected','synced'));
  await assertConnection(phone,'raw account connection and completed sync still await verification',{
    status:'账户连接 · 正在检查电脑服务…',pill:'检查中',online:false,
    library:'个人库已同步',workspaceChanges:joinedChanges
  });
  await phone.evaluate(()=>window.accountFixture.report('account-connected','synced',null));
  await assertConnection(phone,'missing account receipt cannot become ready',{
    status:'正在检查电脑服务…',pill:'检查中',online:false,workspaceChanges:joinedChanges
  });
  const accountReceipt = {state:'connected',transport:'account',sshConnected:false,generation:2,
    checkedAt:Date.now(),validForMs:15000,message:''};
  await phone.evaluate(receipt=>window.accountFixture.report('account-connected','synced',receipt),accountReceipt);
  const verified = await assertVerifiedAccount(phone,'current verified account receipt enables the computer',accountReceipt);
  assert.equal(verified.workspaceChanges,joinedChanges+1);
  await phone.evaluate(()=>window.Native.onPcConnection('disconnected'));
  const stillVerified = await assertVerifiedAccount(phone,'stale disconnect event cannot replace current receipt',accountReceipt);
  assert.equal(stillVerified.workspaceChanges,verified.workspaceChanges);
  await phone.click('#closePc');
  const callsBeforeReopen = await phone.evaluate(()=>window.accountFixture.calls.length);
  await phone.click('#pcBtn');
  await phone.waitForFunction(count=>window.accountFixture.calls.length > count,{},callsBeforeReopen);
  assert.equal(await phone.evaluate(()=>window.accountFixture.pcConnect),0);
  assert.equal(await phone.$eval('#pcLibraryStatus',el=>el.textContent),'个人库已同步');
  await phone.evaluate(receipt=>{
    window.accountFixture.report('account-connected','synced',{
      ...receipt,state:'authorization-required',checkedAt:null,validForMs:0
    });
    window.Native.onPcConnection('connected');
  },accountReceipt);
  const denied = await assertConnection(phone,'authorization rejection overrides raw connected and old event',{
    status:'账户连接 · 请在电脑授权这台手机',pill:'待授权',online:false,
    library:'个人库已同步',workspaceChanges:verified.workspaceChanges+1
  });
  await phone.evaluate(receipt=>{
    window.accountFixture.report('account-retry','retry',{
      ...receipt,state:'unavailable',checkedAt:null,validForMs:0
    });
    window.Native.onPcConnection('connected');
  },accountReceipt);
  const unavailable = await assertConnection(phone,'retrying account transport cannot revive failed verification',{
    status:'账户连接 · 电脑服务不可用',pill:'不可用',online:false,
    library:'个人库同步暂未完成，应用会重试。',workspaceChanges:denied.workspaceChanges+1
  });
  await phone.evaluate(()=>window.accountFixture.report('account-connected','synced'));
  await assertConnection(phone,'sync recovery alone cannot replace the failed receipt',{
    status:'账户连接 · 电脑服务不可用',pill:'不可用',online:false,
    library:'个人库已同步',workspaceChanges:unavailable.workspaceChanges
  });
  const recoveredReceipt = {...accountReceipt,checkedAt:Date.now()};
  await phone.evaluate(receipt=>window.accountFixture.report('account-connected','synced',receipt),recoveredReceipt);
  const recovered = await assertVerifiedAccount(phone,'new verified receipt restores account availability',recoveredReceipt);
  assert.equal(recovered.workspaceChanges,unavailable.workspaceChanges+1);
  await phone.evaluate(()=>{
    window.Native.onPcConnection('account-retry');
    window.Native.onPcConnection('disconnected');
    window.Native.onPcConnection('account-connected');
  });
  const stable = await assertVerifiedAccount(phone,'duplicate and stale account events preserve verified access',recoveredReceipt);
  assert.equal(stable.workspaceChanges,recovered.workspaceChanges);
  const changes = stable.workspaceChanges;
  await phone.click('#closePc');
  await phone.click('#settingsBtn');
  await phone.waitForSelector('#accountSignOut:not([hidden])',{visible:true});
  await phone.click('#accountSignOut');
  await phone.waitForSelector('#accountSignIn:not([hidden])',{visible:true});
  assert.equal(await phone.$eval('#accountUsername',el=>el.textContent),'');
  assert.equal(await phone.evaluate(()=>window.accountFixture.workspaceChanges),changes+1);
  await phone.click('#closeSettings');
  await phone.click('#pcBtn');
  await assertConnection(phone,'logout clears the verified account receipt',{
    status:'账户连接 · 电脑未连接',pill:'未连接',online:false,
    library:'等待电脑连接',workspaceChanges:changes+1
  });
  await phone.click(scan);
  await phone.evaluate(value=>window.accountFixture.scanReply('ok',value),code);
  await phone.waitForFunction(()=>document.getElementById('joinDesktopStatus').textContent.includes('请先登录'));
  assert.equal(await phone.$eval('#libraryInvitationCode', el=>el.value),code);
  assert.equal(await phone.evaluate(()=>window.accountFixture.tasks.filter(x=>x.operation.startsWith('join-')).length),2);
  assert.deepEqual(phone.previewErrors,[]);
  await phone.close();

  const ssh = await open(false,true,false);
  await ssh.evaluate(()=>{window.accountFixture.statusOverride='unavailable';});
  await ssh.click('#pcBtn');
  assert.equal(await ssh.$eval(scan, el=>el.hidden),true);
  await ssh.type('#libraryInvitationCode',code);
  await ssh.click('#joinDesktopLibrary');
  await ssh.waitForFunction(()=>document.getElementById('libraryInvitationCode').value==='');
  assert.deepEqual(await ssh.evaluate(()=>window.accountFixture.tasks.filter(t=>t.operation.startsWith('join-'))),
    [{operation:'join-library',value:{code}}]);
  await assertConnection(ssh,'SSH pairing remains distinct from verified computer service',{
    status:'SSH 会话已建立 · 正在检查电脑服务…',pill:'检查中',online:false
  });
  assert.deepEqual(ssh.previewErrors,[]);
  await ssh.close();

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
  console.log('PASS optional account UI, HTTPS pairing and status, stable task access, desktop invite eligibility and unsupported hosts');
} finally {
  await preview.close();
}
