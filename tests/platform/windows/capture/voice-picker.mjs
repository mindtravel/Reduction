import assert from 'node:assert/strict';
import {createRequire} from 'node:module';
const require = createRequire(new URL('../../../../dev/checks/package.json',import.meta.url));
const puppeteer = require('puppeteer-core');
const url = new URL(process.argv[2]);
assert.equal(url.hostname,'127.0.0.1');
const browser = await puppeteer.launch({headless:true,executablePath:process.env.CHROME_PATH,args:['--no-sandbox']});
try {
  const page = await browser.newPage();
  const calls = [];
  // Use the host's real catalog and owner leases. A synthetic session endpoint keeps this check offline.
  await page.setRequestInterception(true);
  page.on('request',request => {
    if (new URL(request.url()).pathname !== '/capture/v2/realtime/session') return request.continue();
    const body = JSON.parse(request.postData());
    assert(body.token && body.ownerId && body.epoch);
    calls.push(body.action);
    const denied = body.action === 'select' && !body.credential;
    if (body.credential) assert.equal(body.credential,'offline-test-token');
    return request.respond({status:denied ? 422 : 200,contentType:'application/json',
      body:JSON.stringify(denied ? {error:'RealtimeCredentialRequired'} : {ready:true})});
  });
  await page.goto(url.href);
  await page.waitForSelector('#voiceModelPicker:not([hidden])');
  const picker = '#voiceModelPicker';
  assert.deepEqual(await page.$$eval(picker+' option',nodes=>nodes.map(node=>node.textContent)),['普通语音','GPT Realtime']);
  for (const width of [390,1024]) {
    await page.setViewport({width,height:780});
    assert(await page.$eval(picker,node=>{
      const box=node.getBoundingClientRect();
      return box.width>0 && box.left>=0 && box.right<=window.innerWidth;
    }));
  }
  assert.equal(calls.length,0);
  await page.select(picker,'0');
  await page.waitForSelector('#voiceCredentialDialog[open]');
  assert.equal(await page.$eval('#voiceCredential',node=>node.type),'password');
  await page.type('#voiceCredential','offline-test-token');
  await page.click('#voiceCredentialDialog [value="connect"]');
  await page.waitForFunction(()=>document.documentElement.dataset.realtimeVoice === 'true');
  assert.equal(await page.$eval('#voiceCredential',node=>node.value),'');
  assert.deepEqual(calls.slice(0,3),['select','select','status']);
  await page.select(picker,'');
  await page.waitForFunction(()=>document.documentElement.dataset.realtimeVoice === 'false');
  console.log('PASS shipped Windows header, provider catalog, masked session credential, confirmation and classic selection');
} finally { await browser.close(); }
