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
      pcConnect:0, invites:0, computerReady:false, connection:'connected', library:'synced', workspaceChanges:0};
    window.addEventListener('reduction-phone-workspace-access-changed',()=>fixture.workspaceChanges++);
    fixture.report = (connection,library) => {
      fixture.connection = connection;
      fixture.library = library;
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
      if (action === 'logout' && fixture.selected) fixture.report('account-disconnected','waiting');
      return {status:action==='status' && fixture.statusOverride ? fixture.statusOverride : status,
        username:status==='signed-in'?username:'',message:'',canLogout:status==='signed-in',
        computerSelected:fixture.selected,pollAfterMs:500};
    };
    window.Android = {
      loadSettings:()=>JSON.stringify(settings),loadHistory:()=> '[]',listCards:()=> '[]',
      agentActivity:()=>emptyActivity,
      voiceState:()=> '{"state":"IDLE"}',pcState:()=>fixture.connection,pcLibraryState:()=>fixture.library,
      pcConnected:()=>['connected','account-connected'].includes(fixture.connection),
      hasMicPermission:()=>false,requestMicPermission:()=>{},pcConnect:()=>{fixture.pcConnect++;},
      taskRead(id, operation, raw) {
        fixture.tasks.push({operation,value:JSON.parse(raw)});
        const error = operation === 'join-account-library' && fixture.deny;
        if (operation === 'join-account-library' && !error) {
          fixture.selected=true;
          fixture.report('account-connected','syncing');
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
  assert.equal(await phone.$eval('#libraryInvitationCode', el=>el.value),code);
  assert.equal(await phone.$eval('#pcConnectionSettings', el=>el.open),false);
  assert.deepEqual(await phone.evaluate(()=>window.accountFixture.tasks.filter(t=>t.operation.startsWith('join-'))),
    [{operation:'join-account-library',value:{code}}]);
  assert.equal(await phone.evaluate(()=>window.accountFixture.pcConnect),0);
  await phone.evaluate(()=>{window.accountFixture.deny=false;});
  await phone.click('#joinDesktopLibrary');
  await phone.waitForFunction(()=>document.getElementById('libraryInvitationCode').value==='');
  const changes = await phone.evaluate(()=>window.accountFixture.workspaceChanges);
  await phone.evaluate(()=>window.accountFixture.report('account-connected','synced'));
  assert.equal(await phone.$eval('#pcStatus',el=>el.textContent),'已通过账户连接电脑');
  assert.equal(await phone.$eval('#pcLibraryStatus',el=>el.textContent),'个人库已同步');
  await phone.click('#closePc');
  const callsBeforeReopen = await phone.evaluate(()=>window.accountFixture.calls.length);
  await phone.click('#pcBtn');
  await phone.waitForFunction(count=>window.accountFixture.calls.length > count,{},callsBeforeReopen);
  assert.equal(await phone.evaluate(()=>window.accountFixture.pcConnect),0);
  assert.equal(await phone.$eval('#pcLibraryStatus',el=>el.textContent),'个人库已同步');
  await phone.evaluate(()=>{
    window.accountFixture.report('account-retry','retry');
    window.Native.onPcConnection('connected');
  });
  assert.equal(await phone.$eval('#pcStatus',el=>el.textContent),'账户连接暂未完成，应用会重试。');
  assert.equal(await phone.$eval('#pcLibraryStatus',el=>el.textContent),'个人库同步暂未完成，应用会重试。');
  await phone.evaluate(()=>window.accountFixture.report('account-connected','synced'));
  assert.equal(await phone.evaluate(()=>window.accountFixture.workspaceChanges),changes);
  await phone.click('#closePc');
  await phone.click('#settingsBtn');
  await phone.waitForSelector('#accountSignOut:not([hidden])',{visible:true});
  await phone.click('#accountSignOut');
  await phone.waitForSelector('#accountSignIn:not([hidden])',{visible:true});
  assert.equal(await phone.$eval('#accountUsername',el=>el.textContent),'');
  assert.equal(await phone.evaluate(()=>window.accountFixture.workspaceChanges),changes+1);
  await phone.click('#closeSettings');
  await phone.click('#pcBtn');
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
