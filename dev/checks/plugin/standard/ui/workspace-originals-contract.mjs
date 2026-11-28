import assert from 'node:assert/strict';
import {createHash} from 'node:crypto';
import {openPreview} from '../../../support/browser/browser-fixture.mjs';

const preview = await openPreview();
try {
  const page = await preview.newPage();
  page.setDefaultTimeout(7000);
  const input = Buffer.from('实验室原始凭证。');
  const output = Buffer.from([0x50, 0x4b, 3, 4, 0, 255]);
  const ticket = '06b2c7bd-1548-4994-9430-b0ac62141f00';
  const fixture = [input, output].map((bytes, i) => ({
    id:'original-' + i, name:i ? '明细.xlsx' : '报销/依据.txt', kind:i ? 'output' : 'input',
    size:bytes.length, sha256:createHash('sha256').update(bytes).digest('hex'), data:bytes.toString('base64')
  }));
  const shell = (await (await fetch(preview.origin)).text()).replace(/<script\b[^>]*>[\s\S]*?<\/script>/gi, '');
  await page.goto(preview.origin + '/workspace-chief.js');
  await page.setContent(shell, {waitUntil:'domcontentloaded'});
  await page.evaluate(async ({origin, fixture, ticket}) => {
    document.documentElement.classList.add('desktop-client');
    document.getElementById('splash')?.remove();
    const originalFetch = window.fetch.bind(window);
    window.requests = [];
    window.corrupt = false;
    window.fetch = async (url, options) => {
      const action = String(url).split('/chief/')[1];
      if (!action) return originalFetch(url, options);
      const args = JSON.parse(options.body);
      window.requests.push({action,args});
      const workspace = {id:'lab',bound:true,scope:'s',total:1,counts:{},orders:1};
      const detail = {id:ticket,project:'lab',goal:'整理票据',sources:[],status:'done',
        originals:fixture.map(({data,...item}) => item),cardDeliveries:[{title:'报销进度',href:'#card=lab-card'}]};
      let response;
      switch (action) {
        case 'directory': response = [workspace]; break;
        case 'topics': response = {}; break;
        case 'questions': response = []; break;
        case 'tasks': response = {items:[],total:0,offset:0,topicCounts:{}}; break;
        case 'task-original-options':
          if (args.offset && args.ref !== 'workspace/source/version/root-v1') throw Error('目录翻页需要当前版本');
          response = args.ref === 'workspace/source/path/报销' ? {path:'报销',ref:'workspace/source/version/lab-v1/报销',
            items:[{name:'依据.txt',ref:'报销/依据.txt',directory:false}]} :
            {path:'',ref:'workspace/source/version/root-v1',...(args.offset ? {items:[{name:'其他',ref:'workspace/source/path/其他',directory:true}]} :
              {items:[{name:'报销',ref:'workspace/source/path/报销',directory:true}],nextOffset:1})};
          break;
        case 'task-submit':
          if (window.requests.filter(row => row.action === action).length === 1) {
            return Response.json({error:'连接中断，请重试'}, {status:409});
          }
          response = {id:ticket}; break;
        case 'detail': response = detail; break;
        case 'task-original': {
          const item = fixture.find(x => x.id === args.id);
          const raw = atob(item.data);
          const end = Math.min(raw.length, args.offset + 4);
          const part = raw.slice(args.offset, end);
          response = {base64:btoa(window.corrupt ? 'X'.repeat(part.length) : part),
            size:item.size,sha256:item.sha256,nextOffset:end === raw.length ? undefined : end};
          break;
        }
        default: throw Error('Unexpected workspace action '+action);
      }
      return Response.json(response);
    };
    const click = HTMLAnchorElement.prototype.click;
    HTMLAnchorElement.prototype.click = function () {
      if (!this.download) return click.call(this);
      const filename = this.download;
      this.href && originalFetch(this.href).then(reply => reply.arrayBuffer()).then(bytes => {
        window.savedFile = {filename,bytes:Array.from(new Uint8Array(bytes))};
      });
    };
    await import(origin + '/workspace-chief.js');
    document.dispatchEvent(new Event('DOMContentLoaded'));
    window.dispatchEvent(new Event('open-staff-directory'));
  }, {origin:preview.origin,fixture,ticket});
  async function clickText(selector, label) {
    await page.waitForFunction((selector, label) =>
      [...document.querySelectorAll(selector)].some(item => item.textContent.trim() === label), {}, selector, label);
    await page.evaluate((selector, label) =>
      [...document.querySelectorAll(selector)].find(item => item.textContent.trim() === label).click(), selector, label);
  }
  await page.waitForSelector('[data-workspace="lab"]');
  await page.$eval('[data-workspace="lab"]', button => button.click());
  await clickText('#runRows button','用原件发起任务');
  await page.$$eval('.chief-original-dialog textarea', ([goal, files]) => {
    goal.value = '整理票据';
    files.value = '../外部资料';
  });
  await clickText('.chief-original-dialog button','交给工作区');
  await page.waitForFunction(() => document.querySelector('.chief-original-dialog [role=alert]').textContent.includes('相对文件路径'));
  assert.equal(await page.evaluate(() => window.requests.some(row => row.action === 'task-submit')), false);
  await page.$$eval('.chief-original-dialog textarea', ([,files]) => { files.value = ''; });
  await clickText('.chief-file-picker button','下一页');
  await page.waitForSelector('.chief-original-folder[title="打开文件夹 其他"]');
  await clickText('.chief-file-picker button','上一页');
  await clickText('.chief-file-picker button','报销');
  await page.waitForSelector('.chief-file-options input[type=checkbox]');
  await page.$eval('.chief-file-options input[type=checkbox]', e => e.click());
  await clickText('.chief-file-picker button','上一级');
  await page.waitForFunction(() => document.querySelector('.chief-file-picker summary').textContent === '已选 1 份');
  await clickText('.chief-original-dialog button','交给工作区');
  await page.waitForFunction(() => document.querySelector('.chief-original-dialog [role=alert]').textContent.includes('连接中断'));
  await clickText('.chief-original-dialog button','交给工作区');
  await page.waitForSelector('.chief-original-list[aria-label="任务收到的原件"]');
  const submissions = await page.evaluate(() => window.requests.filter(row => row.action === 'task-submit').map(row => row.args));
  assert.equal(submissions.length, 2);
  assert.deepEqual(submissions[0], submissions[1]);
  assert.deepEqual(submissions[0].files, ['报销/依据.txt']);
  assert.equal(submissions[0].project, 'lab');
  assert.equal(await page.$eval('a[href="#card=lab-card"]', a => a.textContent), '报销进度');
  const originalLink = await page.$eval('[aria-label="任务收到的原件"] li>a', a => a.hash);
  await page.evaluate(hash => { location.hash = hash; }, originalLink);
  await page.waitForSelector('.chief-original-preview pre');
  assert.equal(await page.$eval('.chief-original-preview pre', e => e.textContent), input.toString());
  await clickText('.chief-original-preview button','关闭');
  await page.addScriptTag({url:preview.origin+'/vendor/purify.min.js'});
  await page.evaluate(async ({hash,origin}) => {
    const source = document.createElement('a');
    source.href = hash;
    source.textContent = '查看依据原件';
    const {state} = await import(origin+'/js/core/state.js');
    const cards = await import(origin+'/js/features/cards/cards.js');
    state.cards = [{id:'lab-card',name:'报销进度'}];
    window.Android = {readCard:()=>'<!doctype html><html><body><p>'+source.outerHTML+'</p></body></html>'};
    if (!cards.openDocument({kind:'card',name:'lab-card'})) throw Error('没有打开测试卡片');
  }, {hash:originalLink,origin:preview.origin});
  const frame = await (await page.waitForSelector('#cardBody iframe.card-html-frame')).contentFrame();
  const cardLink = await frame.waitForSelector('a[href^="#task-original="]');
  await cardLink.click();
  await page.waitForSelector('.chief-original-preview pre');
  assert.equal(await page.$eval('.chief-original-preview pre', e => e.textContent), input.toString());
  await clickText('.chief-original-preview button','关闭');
  await clickText('[aria-label="交付的原件"] button','下载原件');
  await page.waitForFunction(() => Boolean(window.savedFile));
  assert.deepEqual(await page.evaluate(() => window.savedFile), {filename:'明细.xlsx',bytes:Array.from(output)});
  const reads = await page.evaluate(() => window.requests.filter(row => row.action === 'task-original').map(row => row.args));
  assert(reads.every(row => row.ticket === ticket && row.project === 'lab' && row.sha256));
  assert(reads.some(row => row.offset === 4));
  await page.evaluate(() => { window.corrupt = true; window.savedFile = null; });
  await clickText('[aria-label="交付的原件"] button','下载原件');
  await page.waitForFunction(() => document.querySelector('[aria-label="交付的原件"] [role=alert]').textContent.includes('版本不同'));
  assert.equal(await page.evaluate(() => window.savedFile), null);
  const readsBefore = await page.evaluate(() => window.requests.filter(row => row.action === 'task-original').length);
  await page.evaluate(hash => { location.hash = hash.replace(/sha256=[a-f0-9]+/,'sha256='+'0'.repeat(64)); }, originalLink);
  await page.waitForFunction(() => document.querySelector('.chief-notice').textContent.includes('没有可查看的对应版本'));
  assert.equal(await page.evaluate(() => window.requests.filter(row => row.action === 'task-original').length), readsBefore);
  console.log('PASS workspace UI selects a nested Chinese filename, pages directories, retries one request, opens version-bound links, previews and downloads verified bytes, and rejects wrong or corrupted versions');
} finally {
  await preview.close();
}
