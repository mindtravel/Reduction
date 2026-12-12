const { postCards } = require('../../support/card-write-fixture.cjs');
const assert = require('node:assert/strict');
const {chromium} = require('playwright');

function measureTable(field) {
  const doc = field.ownerDocument;
  const [table, authored, wide] = doc.querySelectorAll('table');
  const cells = [...table.tBodies[0].rows[0].cells];
  const widths = cells.map(cell => cell.getBoundingClientRect().width);
  const tops = cells.map(cell => {
    const range = doc.createRange();
    range.selectNodeContents(doc.createTreeWalker(cell, NodeFilter.SHOW_TEXT).nextNode());
    return range.getClientRects()[0].top;
  });
  const custom = authored.tBodies[0].rows[0].cells;
  let viewport = wide.parentElement;
  while (viewport !== doc.body && (viewport.scrollWidth <= viewport.clientWidth ||
    !['auto','scroll'].includes(doc.defaultView.getComputedStyle(viewport).overflowX))) viewport = viewport.parentElement;
  if (viewport !== doc.body) viewport.scrollLeft = viewport.scrollWidth;
  const lastColumnRight = wide.rows[1].lastElementChild.getBoundingClientRect().right;
  if (viewport !== doc.body) viewport.scrollLeft = 0;
  return {
    widths, tops, font:parseFloat(doc.defaultView.getComputedStyle(cells[0]).fontSize),
    pageWidth:doc.scrollingElement.clientWidth, contentWidth:doc.scrollingElement.scrollWidth, lastColumnRight,
    firstColumnShare:custom[0].getBoundingClientRect().width / authored.getBoundingClientRect().width,
    merged:authored.tHead.rows[0].cells[0].colSpan
  };
}

module.exports = async function verifyTableClick(host, post) {
  const name = '测试/表格点击位置';
  const original = '<html><body><p>一段外层文字</p><table><thead><tr><th>场次</th><th>任务</th><th>分析材料</th><th>出处</th></tr></thead>' +
    '<tbody><tr><td>春季场<br><a href="#card=a">资料目录</a><br>第二卷末尾<br>第一题至少 100 字<br>第二题 160—200 字</td>' +
    '<td>给杂志编辑写一封信，说明自己的看法并举例。</td><td>同一片苗圃由两组学生照料。' +
    '结合天气、土壤、灌溉和每周观察记录，比较两组采用的方案，解释差异并提出建议。'.repeat(4) +
    '</td><td><a href="#card=b">第51题</a></td></tr>' +
    '<tr><td>秋季场</td><td>补充材料</td><td>https://example.test/long-reference-without-breaks</td><td>52</td></tr></tbody></table>' +
    '<table><colgroup><col style="width:70%"><col width="20%"><col width="10%"></colgroup>' +
    '<thead><tr><th colspan="2">合并标题</th><th>数值</th></tr></thead>' +
    '<tbody><tr><td>甲</td><td>乙</td><td>42</td></tr></tbody></table>' +
    '<table><thead><tr>' + '<th>阶段观察记录</th>'.repeat(8) + '</tr></thead>' +
    '<tbody><tr>' + '<td>每周观察一次，连续记录十二周。</td>'.repeat(8) + '</tr></tbody></table>' +
    '<pre data-card-source="example.txt">只读源码</pre>' +
    '<table data-chart="bar"><tbody><tr><td>A</td><td>1</td></tr></tbody></table></body></html>';
  assert(await postCards(post).put(name, '', original));
  const browser = await chromium.launch({executablePath:process.env.REDUCTION_TEST_BROWSER,headless:true,args:['--disable-gpu']});
  try {
    for (const [width, cardsOnly] of [[1180,true],[1180,false],[390,false]]) {
      for (const selector of ['td','p']) {
        const page = await browser.newPage({viewport:{width,height:850}});
        try {
          if (!cardsOnly) await page.addInitScript(() => localStorage.setItem('reduction.desktopPanes','split'));
          await page.goto(host+'/?view=card&card='+encodeURIComponent(name));
          const owner=page.locator('iframe.card-html-frame:visible').first();
          const field=page.frameLocator('iframe.card-html-frame:visible').first().locator(selector+' [data-reduction-field]').first();
          await field.waitFor();
          const settings = page.locator('#closeSettings');
          if (await settings.isVisible()) await settings.click();
          await field.evaluate(el=>el.ownerDocument.fonts.ready.then(()=>true));
          if (selector === 'td') {
            const {widths, tops, font, pageWidth, contentWidth, lastColumnRight, firstColumnShare, merged} = await field.evaluate(measureTable);
            const [metadata, , prose, reference] = widths;
            assert(Math.max(...tops) - Math.min(...tops) <= 3, 'first lines must line up at '+width);
            assert(metadata >= Math.min(8 * font, widths.reduce((a,b)=>a+b) * .18), 'stacked metadata too narrow: '+widths);
            assert(prose > metadata && metadata > reference, 'prose, metadata and short links need different widths: '+widths);
            assert(contentWidth <= pageWidth + 1, 'table overflow escaped the reader at '+width);
            assert(lastColumnRight <= pageWidth + 1, 'last column must be reachable without scrolling the whole reader');
            assert.equal(merged,2);
            assert(Math.abs(firstColumnShare - .7) < .03, 'authored column width changed at '+width);
          }
          await field.scrollIntoViewIfNeeded();
          const box=await field.boundingBox(), view=await owner.boundingBox();
          const x=box.x+Math.min(8,box.width/2), y=box.y+Math.min(8,box.height/2);
          await page.mouse.move(x,y);
          await page.waitForTimeout(200); // finish the copy button's hover transition
          const clip={x:Math.ceil(view.x),y:Math.ceil(view.y),width:Math.floor(view.width-1),height:Math.floor(Math.min(view.height,850-view.y)-1)};
          const screenshot=()=>page.screenshot({clip,caret:'hide',animations:'disabled'});
          const geometry=()=>field.evaluate(el=>{
            const doc=el.ownerDocument, origin=doc.defaultView.frameElement.getBoundingClientRect();
            return [...doc.querySelectorAll('p,table,th,td')].map(node=>{
              const r=node.getBoundingClientRect();
              return [origin.x+r.x,origin.y+r.y,r.width,r.height];
            });
          });
          const positions=await geometry(), before=await screenshot();
          const painted = await page.evaluate(async png => {
            const image = await createImageBitmap(await (await fetch('data:image/png;base64,'+png)).blob());
            const canvas = new OffscreenCanvas(image.width,image.height);
            const ctx = canvas.getContext('2d');
            ctx.drawImage(image,0,0);
            const pixels=ctx.getImageData(0,0,image.width,image.height).data;
            return pixels.some((channel,i)=>i%4===0 && channel>100);
          },before.toString('base64'));
          assert(painted,'baseline must contain painted card text');
          await page.mouse.click(x,y);
          assert(await field.evaluate(el=>el.isContentEditable),'click should enter editing: '+selector+' at '+width);
          assert.deepEqual(await geometry(),positions,'text and table positions moved at width '+width);
          assert(before.equals(await screenshot()),'card pixels changed after clicking '+selector+' at width '+width);
          if (selector === 'td' && cardsOnly) {
            const results = await field.evaluate(el => {
              const doc = el.ownerDocument;
              const value = doc.querySelector('table[data-chart] tr td:last-child [data-reduction-field]');
              const labels = [];
              for (const text of ['7','无效']) {
                value.textContent = text;
                value.dispatchEvent(new InputEvent('input',{bubbles:true}));
                labels.push([...doc.querySelectorAll('.reduction-chart-output')].map(chart => chart.textContent));
              }
              return {labels, editableSource:!!doc.querySelector('pre[data-card-source] [data-reduction-field]')};
            });
            assert.deepEqual(results,{labels:[['A · 7'],[]],editableSource:false});
          }
        } finally { await page.close(); }
      }
    }
    console.log('PASS balanced table layout, reachable last column, authored spans and widths, and stable editing in full, split and phone layouts');
  } finally { await browser.close(); }
};
