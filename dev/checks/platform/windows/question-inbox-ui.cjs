const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const {chromium} = require('playwright');

async function main() {
  const assets = path.resolve(__dirname,'../../../../build/generated/webAssets');
  const browser = await chromium.launch({executablePath:process.env.REDUCTION_TEST_BROWSER,headless:true});
  try {
    for (const width of [390,1280]) {
      const page = await browser.newPage({viewport:{width,height:800}});
      await page.route('http://inbox.test/**', route => {
        const url = new URL(route.request().url());
        if (url.pathname === '/') return route.fulfill({contentType:'text/html',body:'<meta charset="utf-8"><main id="streamPage"></main><section id="runRows"></section><button id="tabStream">对话</button>'});
        const file = path.resolve(assets, '.' + decodeURIComponent(url.pathname));
        assert(file.startsWith(assets + path.sep) && path.extname(file) === '.js');
        return route.fulfill({contentType:'application/javascript',body:fs.readFileSync(file,'utf8')});
      });
      await page.goto('http://inbox.test/');
      await page.evaluate(async () => {
        const {userQuestions} = await import('/workspace-questions.js');
        window.items = ['样本甲？','样本乙？','样本丙？'].map((text,i)=>({text,project:'示例',order:'order-'+i,
          version:'v'+i,title:text,kind:'input',event:'已核对原件'+i,decision:text}));
        window.sent = [];
        window.inbox = userQuestions(async (action,data) => {
          if (action === 'questions') {
            const snapshot = structuredClone(window.items);
            if (window.hold) { window.hold=false;await new Promise(resolve=>window.releaseRead=resolve); }
            return snapshot;
          }
          window.sent.push(data);window.items = window.items.filter(q=>q.version!==data.version);
        },s=>s,()=>{});
      });
      const tab = page.locator('.task-inbox summary').first();
      await page.getByText('待你回答（3）',{exact:true}).waitFor();
      await tab.click();
      await page.getByRole('button',{name:'示例：已核对原件1。样本乙？'}).click();
      const dialog = page.locator('dialog[open]');
      await dialog.getByRole('textbox').fill('我的草稿');
      await page.evaluate(async () => {
        Object.assign(window.items[1],{title:'未筛选的旧标题',context:'未筛选的旧记录'});
        await window.inbox.refresh();
      });
      assert.equal(await dialog.getByText('查看上文').count(),0);
      await page.evaluate(async () => {
        window.items[1].sourceText='请核对附件的具体版本。';
        await window.inbox.refresh();
      });
      await dialog.getByText('查看上文').click();
      assert.equal(await dialog.locator('details p').allTextContents().then(rows=>rows.join('')),'请核对附件的具体版本。');
      assert.equal(await dialog.getByRole('textbox').inputValue(),'我的草稿');
      await page.evaluate(async () => { window.items[1].event='原件已回读';await window.inbox.refresh(); });
      assert.equal(await dialog.locator('.question-description').textContent(),'示例：原件已回读。样本乙？');
      assert.equal(await dialog.getByRole('textbox').inputValue(),'我的草稿');
      await page.evaluate(async () => { window.items.shift();await window.inbox.refresh(); });
      assert.equal(await dialog.locator('select').inputValue(),'v1');
      assert.equal(await dialog.getByRole('textbox').inputValue(),'我的草稿');
      await page.evaluate(() => { window.hold=true;window.inbox.refresh(); });
      await dialog.getByRole('button',{name:'无需再问'}).click();
      await page.waitForFunction(()=>window.sent.length===1);
      await page.evaluate(()=>window.releaseRead());
      await page.waitForFunction(()=>document.querySelector('.task-inbox summary').textContent==='待你回答（1）');
      assert.equal(await dialog.locator('select').inputValue(),'v2');
      assert.equal(await dialog.getByRole('textbox').inputValue(),'');
      const actions = await page.evaluate(()=>window.sent);
      assert.equal(actions[0].questionText,'样本乙？');
      assert.equal(actions[0].displayedDecision,'样本乙？');
      assert.equal(actions[0].decision,'archive');
      assert.equal(actions[0].note,'');
      assert.equal(await page.getByRole('button',{name:'示例：已核对原件1。样本乙？'}).count(),0);
      await page.evaluate(async () => { window.items=[];await window.inbox.refresh(); });
      await dialog.waitFor({state:'detached'});
      assert.equal(await page.locator('.user-question-notice').isVisible(),false);
      assert.equal(await tab.textContent(),'待你回答（0）');
      await page.close();
    }
    console.log('PASS phone and desktop inbox counts, drafts, open dialog refresh and concurrent archive');
  } finally { await browser.close(); }
}
main().catch(error=>{console.error(error);process.exitCode=1;});
