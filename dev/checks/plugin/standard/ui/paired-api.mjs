import {modelResolutionCases, installModelResolutionFixture} from '../settings/model-resolution-fixture.mjs';
import assert from 'node:assert/strict';
import http from 'node:http';
import { dirname, extname, resolve, sep } from 'node:path';
import { fileURLToPath } from 'node:url';
import puppeteer from 'puppeteer-core';
import { readAsset } from '../../../support/browser/read-asset.mjs';
import { previewSettings } from '../../../support/browser/settings-fixture.mjs';

const root = resolve(dirname(fileURLToPath(import.meta.url)), '../../../../../build/generated/webAssets');
const types = {'.js':'text/javascript','.css':'text/css','.html':'text/html','.json':'application/json'};
const server = http.createServer((req,res) => {
  const name = new URL(req.url,'http://localhost').pathname;
  const file = resolve(root,'.' + (name === '/' ? '/index.html' : name));
  if (!file.startsWith(root + sep)) return res.writeHead(403).end();
  readAsset(root,file,(error,data) => error ? res.writeHead(404).end() :
    res.writeHead(200,{'Content-Type':types[extname(file)] || 'application/octet-stream'}).end(data));
});
await new Promise(resolve => server.listen(0,'127.0.0.1',resolve));
let browser;
try {
  browser = await puppeteer.launch({executablePath:process.env.CHROME_PATH || '/usr/bin/google-chrome',
    headless:true,args:['--no-sandbox','--disable-dev-shm-usage']});
  const page = await browser.newPage();
  const errors = [];
  page.on('pageerror',error => errors.push(error.message));
  await page.setViewport({width:412,height:915,isMobile:true});
  const settings = previewSettings({autoSpeak:false});
  const pairedFacts = {roles:{}};
  for (const role of ['assistant','orchestrator']) {
    const model = role + '-fixture';
    const draft = settings.roleModels[role];
    draft.plugin = 'deepseek';
    draft.deepseek = {baseUrl:'',key:'',model};
    pairedFacts.roles[role] = {profile:'deepseek',model};
  }
  await page.evaluateOnNewDocument(cfg => {
    window.probes = 0;
    window.sent = [];
    window.Android = {
      loadAppearance:() => '{"language":{"value":"zh"}}',
      loadSettings:() => { window.probes++; return JSON.stringify(cfg); },
      installedModelProviders:() => { window.probes++; return '[]'; },
      loadHistory:() => '[]', listCards:() => '[]', requestMicPermission:() => { setTimeout(() => window.Native.onMicPermission(true),0); }, voiceState:() => '{"state":"IDLE"}',
      pcState:() => 'connected', updateState:() => 'idle', updateVersion:() => '',
      submitText:text => { window.sent.push(text); return true; },
      getAppInfo:() => JSON.stringify({version:'fixture',android:'15',sdk:35,device:'fixture',model:'fixture',
        voice:'stella',hasKey:false,pcHost:'fixture',pcPort:22,pcUser:'fixture',cacheMb:0})
    };
  },settings);
  await page.evaluateOnNewDocument(installModelResolutionFixture, modelResolutionCases, pairedFacts);
  await page.goto('http://127.0.0.1:' + server.address().port,{waitUntil:'networkidle0'});
  await page.waitForSelector('#splash',{hidden:true});
  assert.equal(await page.$eval('#settingsSheet',el => el.classList.contains('hidden')),true);
  assert.doesNotMatch(await page.$eval('#composerHint',el => el.textContent),/配置.*模型/);
  await page.evaluate(() => {
    document.getElementById('micBtn').dispatchEvent(new PointerEvent('pointerdown',{bubbles:true}));
    window.dispatchEvent(new PointerEvent('pointerup',{bubbles:true}));
  });
  await page.waitForSelector('#textInput',{visible:true});
  const beforeTyping = await page.evaluate(() => window.probes);
  await page.type('#textInput','ordinary phone question');
  assert.equal(await page.evaluate(() => window.probes),beforeTyping);
  assert.equal(await page.$eval('#sendBtn',el => el.disabled),false);
  await page.click('#sendBtn');
  assert.deepEqual(await page.evaluate(() => window.sent),['ordinary phone question']);
  await page.click('#settingsBtn');
  await page.waitForSelector('#settingsSheet',{visible:true});
  for (const role of ['assistant','orchestrator']) {
    const status = await page.$eval('[data-model-role="'+role+'"] .plugin-status',el => el.textContent);
    assert.equal(status,role + '-fixture · 配对电脑');
  }
  assert.doesNotMatch(await page.$eval('[data-model-role="worker"] .plugin-status',el => el.textContent),/配对电脑/);
  assert.deepEqual(errors,[]);
  console.log('PASS Android Web sends a normal message, keeps settings closed on launch, shows paired assistant and orchestrator, and performs zero model probes while typing');
} finally {
  if (browser) await browser.close();
  await new Promise(resolve => server.close(resolve));
}
