const assert=require('node:assert/strict');
const fs=require('node:fs/promises'),path=require('node:path'),os=require('node:os');
const puppeteer=require('puppeteer-core');
const {open}=require('../../support/desktop/isolated-host.cjs');
const [variant,evidence]=process.argv.slice(2);
async function main(){
 const profile=await fs.mkdtemp(path.join(os.tmpdir(),'saved-api-ui-'));
 let host,browser;
 const poison='https://not-selected.invalid/api';
 const env={...process.env, HOME:profile,USERPROFILE:profile,CODEX_HOME:path.join(profile,'.codex'),
  REDUCTION_DOT_RESPONSES_URL:poison,EMAIL_API_URL:poison,EMAIL_API_TOKEN:'poison-email',
  WECHAT_WEBHOOK_URL:poison,WECHAT_WEBHOOK_TOKEN:'poison-webhook',ZHIHU_FEED_URL:poison,ZHIHU_COOKIE:'poison-cookie'};
 const start=()=>open(profile,undefined,env);
 try{
  host=await start();browser=await puppeteer.launch({executablePath:process.env.REDUCTION_TEST_BROWSER,headless:true,pipe:true});
  const page=await browser.newPage();
  async function settings(){await page.goto(host.base);await page.waitForSelector('#splash',{hidden:true});await page.click('#settingsBtn');await page.$eval('#advancedSettings',x=>x.open=true);}
  async function select(id){const s='[data-integration-api="'+id+'"]';await page.$eval(s,x=>x.open=true);await page.waitForSelector(s+' input');return s;}
  async function fill(selector,value){await page.$eval(selector,(x,v)=>{x.value=v;x.dispatchEvent(new Event('input',{bubbles:true}));},value);}
  async function save(s){await page.$eval(s+' button[data-draft]',x=>x.click());await page.waitForFunction(s=>document.querySelector(s).dataset.localApiState==='ready',{},s);}
  await settings();const dot='[data-local-api="dot"]';
  await page.$eval(dot,x=>x.open=true);await page.waitForFunction(s=>!document.querySelector(s+' [name=endpoint]').disabled,{},dot);
  assert.equal(await page.$eval(dot+' [name=endpoint]',e=>e.value),'http://127.0.0.1:8788/v1/responses');
  const selected='http://127.0.0.1:19214/v1/responses';
  await fill(dot+' [name=endpoint]',selected);await page.$eval(dot+' .settings-actions button',b=>b.click());
  await page.waitForFunction(s=>document.querySelector(s+' [role=status]').textContent==='连接配置已保存',{},dot);
  const groups={email:['EMAIL_API_URL','EMAIL_API_TOKEN'],zhihu:['ZHIHU_FEED_URL','ZHIHU_COOKIE'],wechat:['WECHAT_WEBHOOK_URL','WECHAT_WEBHOOK_TOKEN']};
  for(const [id,[address,secret]] of Object.entries(groups)){
   const s=await select(id),read=()=>host.post('/chief/integration-api-settings',{id,action:'read'});
   const before=await read();
   for(const f of before.fields){assert(!f.configured && !String(f.value||'').includes('not-selected'));}
   await fill(s+' [name='+address+']','https://fixture.invalid/'+id);
   assert.equal(await page.$eval(s+' [name='+secret+']',x=>x.type),'password');
   await fill(s+' [name='+secret+']','synthetic-'+id+'-secret');
   await save(s);
   const stored=await read();assert(stored.fields.find(f=>f.key===secret).configured);assert(!JSON.stringify(stored).includes('synthetic-'+id+'-secret'));
   await assert.rejects(host.post('/chief/integration-api-settings',{id,action:'save',revision:stored.revision,changes:{[address]:'https://different.invalid/'+id}}));
   assert.deepEqual(await read(),stored);
  }
  await host.close();host=await start();await settings();
  const reopened=await host.post('/chief/local-api-settings',{action:'read',id:'dot'});
  assert.equal(reopened.endpoint,selected);
  for(const [id,[address,secret]] of Object.entries(groups)){
   const s=await select(id);assert.equal(await page.$eval(s+' [name='+secret+']',x=>x.value),'');
   const read=()=>host.post('/chief/integration-api-settings',{id,action:'read'});
   const before=await read();
   assert(before.fields.find(f=>f.key===secret).configured);
   const cleared=await host.post('/chief/integration-api-settings',{id,action:'save',revision:before.revision,changes:{[address]:'',[secret]:''}});
   assert(cleared.fields.every(f=>!f.configured && !f.value));
  }
  await fs.writeFile(evidence,JSON.stringify({status:'passed',variant,dotPersisted:true,ignoredConflictingEnvironment:true,
   maskedSavedFields:Object.keys(groups),addressChangesGuarded:true,reopenedAndCleared:true},null,2));
 }finally{await browser?.close();await host?.close();await fs.rm(profile,{recursive:true,force:true,maxRetries:4});}
}
main().catch(e=>{console.error(e.name+': '+e.message);process.exitCode=1;});
