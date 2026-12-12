const { postCards } = require('../../support/card-write-fixture.cjs');
const assert = require('node:assert/strict');

// Exercise the shipped card picker, pointer capture, live panel bodies and layout restore.
module.exports = async function verifyDockWorkspace(host, post) {
  const {chromium} = require('playwright');
  const names = ['Dock draft fixture', 'Dock review fixture'];
  for (const name of names) {
    const body = '<h1>'+name+'</h1>'+Array.from({length:100},(_,n)=>'<p>Section '+n+'</p>').join('');
    assert(await postCards(post).put(name, 'fixture', '<!doctype html><html><body>'+body+'</body></html>'));
  }
  const browser = await chromium.launch({executablePath:process.env.REDUCTION_TEST_BROWSER,headless:true});
  try {
    const page = await browser.newPage({viewport:{width:1120,height:790}});
    await page.goto(host);
    async function openWorkspace() {
      await page.locator('#tabCards').click();
      await page.locator('#openCardWorkspace').click();
    }
    const hostView = page.locator('#dockHost');
    const tab = name => hostView.locator('.dock-tab').filter({hasText:name});
    const panel = name => hostView.getByRole('region',{name,exact:true});
    const layout = () => page.evaluate(()=>JSON.parse(localStorage.getItem('reduction.cardWorkspace.v1')));
    async function drag(source,area,fx,fy,finish=true) {
      const a=await source.boundingBox(), b=await area.boundingBox();
      assert(a && b);
      await page.mouse.move(a.x+a.width/2,a.y+a.height/2);
      await page.mouse.down();
      await page.mouse.move(b.x+b.width*fx,b.y+b.height*fy,{steps:12});
      if(finish)await page.mouse.up();
    }
    await openWorkspace();
    await page.locator('.card-folder-menu').getByRole('button',{name:names[0],exact:true}).click();
    await page.locator('#dockAdd').click();
    await page.locator('.card-folder-menu').getByRole('button',{name:names[1],exact:true}).click();
    assert.equal((await layout()).axis,'x');
    const scroll = (name,value) => panel(name).locator('iframe').evaluate((el,y)=>{
      const doc=el.contentDocument.scrollingElement;
      if(y!==null)doc.scrollTop=y;
      return doc.scrollTop;
    },value);
    await page.waitForFunction(() => {
      const frames=[...document.querySelectorAll('#dockHost .dock-body iframe')];
      return frames.length===2 && frames.every(f=>f.contentDocument?.body?.textContent.includes('Section 99') && f.contentDocument.querySelector('button'));
    });
    assert.equal(await scroll(names[0],170),170);
    assert.equal(await scroll(names[1],null),0);
    for(const [side,axis,first,x,y] of [
      ['left','x',names[1],.05,.5],['right','x',names[0],.95,.5],
      ['top','y',names[1],.5,.15],['bottom','y',names[0],.5,.9],
    ]){
      await drag(tab(names[1]),panel(names[0]),.5,.5);
      const merged=await layout();
      assert.deepEqual(new Set(merged.tabs),new Set(names),side+' merge');
      await tab(names[0]).click();
      assert.equal((await layout()).active,names[0]);
      await drag(tab(names[1]),hostView,x,y);
      const divided=await layout();
      assert.equal(divided.axis,axis,side+' axis');
      assert.equal(divided.first.tabs[0],first,side+' placement');
      assert.equal(await scroll(names[0],null),170,side+' split should preserve first card scroll');
    }
    const splitter=hostView.getByRole('separator');
    const r=await splitter.boundingBox();
    await page.mouse.move(r.x+r.width/2,r.y+r.height/2);await page.mouse.down();
    await page.mouse.move(r.x+r.width/2,r.y+r.height/2-67,{steps:7});await page.mouse.up();
    const saved=await layout();
    assert(saved.ratio<.48 && saved.ratio>.15);
    await drag(tab(names[1]),panel(names[0]),.5,.5,false);
    await page.keyboard.press('Escape');await page.mouse.up();
    assert.deepEqual(await layout(),saved,'cancel must preserve layout');
    assert(await page.locator('#cardWorkspace').isVisible(),'cancel must keep the workspace open');
    await page.locator('#dockDone').click();await page.reload();await openWorkspace();
    assert.deepEqual(await layout(),saved,'reopen after reload');
    assert(await panel(names[0]).isVisible() && await panel(names[1]).isVisible());
    console.log('PASS dual-card independent scroll, four edge drops, tab merge, resize, cancel and restore');
  } finally { await browser.close(); }
};
