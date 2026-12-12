const assert = require('node:assert/strict');
const {chromium} = require('playwright');

module.exports = async function verifyPaneDragging(host, cardName) {
  const browser = await chromium.launch({executablePath:process.env.REDUCTION_TEST_BROWSER, headless:true});
  try {
    const page = await browser.newPage({viewport:{width:1280,height:860}});
    await page.goto(host + '/?view=card&card=' + encodeURIComponent(cardName));
    const frame = page.frameLocator('iframe.card-html-frame:visible').first();
    await frame.locator('body').waitFor();
    const columns = page.getByRole('separator',{name:'调整对话和卡片宽度'});
    const rows = page.getByRole('separator',{name:'调整任务和卡片高度'});
    const width = () => page.locator('#streamPage').evaluate(el=>el.offsetWidth);
    const height = () => page.locator('#runProgress').evaluate(el=>el.offsetHeight);

    async function drag(zone, dx, dy) {
      const box = await zone.boundingBox();
      assert(box && box.width && box.height, 'boundary must be reachable');
      const x = box.x + box.width/2, y = box.y + box.height/2;
      const plain = await zone.evaluate(el => el.childElementCount === 0 &&
        (el.classList.contains('rows') ? ['::after'] : ['::before','::after'])
          .every(p => getComputedStyle(el,p).content === 'none') &&
        getComputedStyle(el).backgroundColor === 'rgba(0, 0, 0, 0)');
      assert(plain, 'divider must have no visible grip');
      await page.mouse.move(x,y);
      await page.mouse.down();
      await page.mouse.move(x+dx,y+dy,{steps:8});
      await page.mouse.up();
    }
    const beforeX = await width(), beforeY = await height();
    await drag(columns, -120, 0);
    const afterX = await width();
    assert(Math.abs(beforeX - afterX - 120) <= 3, 'column drag should move the split 120 pixels');
    await drag(rows, 0, 80);
    const afterY = await height();
    assert(Math.abs(afterY - beforeY - 80) <= 3, 'row drag should move the split 80 pixels');

    await page.reload();
    await frame.locator('body').waitFor();
    assert(Math.abs(await width()-afterX) <= 2);
    assert(Math.abs(await height()-afterY) <= 2);
    const visible = await page.locator('iframe.card-html-frame:visible').first().boundingBox();
    assert(visible);
    await page.mouse.move(visible.x + visible.width/2,visible.y + Math.min(60,visible.height/2));
    await page.mouse.wheel(0,240);
    await page.waitForFunction(() => document.querySelector('#cardPage iframe.card-html-frame')?.contentDocument?.scrollingElement?.scrollTop > 0, null, {timeout:4000,polling:60});
    await page.locator('#cardBackToDirectory').click();
    await page.locator('#cardsPage:visible').waitFor();
    const listY = await height();
    await drag(rows,0,-45);
    assert(Math.abs(listY-await height()-45)<=3,'row divider follows task panel into directory');
    console.log('PASS pane boundaries resize by pointer, restore both ratios and allow card scrolling');
  } finally {
    await browser.close();
  }
};
