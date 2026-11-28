const assert = require('node:assert/strict');
const { chromium } = require('playwright');

module.exports = async function checkTextFields(host) {
  const isolatedClipboard = process.platform === 'linux' && !process.env.DISPLAY && !process.env.WAYLAND_DISPLAY;
  const browser = await chromium.launch({
    executablePath: process.env.REDUCTION_TEST_BROWSER,
    headless: true,
    args: isolatedClipboard ? ['--ozone-platform=headless'] : []
  });
  try {
    const page = await browser.newPage();
    await page.goto(host);
    await page.evaluate(async () => {
      const ui = await import('./js/ui/ui.js');
      ui.showTextMode();
      const reading = document.createElement('div');
      reading.id = 'textFieldReadingProbe';
      reading.className = 'bubble';
      reading.append(document.createElement('textarea'));
      document.body.append(reading);
    });
    const composer = page.locator('#textInput');
    const reading = page.locator('#textFieldReadingProbe');
    const textFields = page.locator('textarea,input:not([type]),input:is([type=text],[type=url],[type=email],[type=tel],[type=number],[type=password],[type=search])');
    async function verifyFields() {
      const sizes = await textFields.evaluateAll(fields => fields.map(field => [field.id || field.tagName,getComputedStyle(field).fontSize]));
      assert(sizes.length > 15);
      assert.deepEqual(sizes.filter(([,size]) => size !== '15px'), []);
    }
    const size = locator => locator.evaluate(el => parseFloat(getComputedStyle(el).fontSize));
    await composer.fill('输入草稿');
    await composer.press('Shift+Enter');
    await composer.press('a');
    const draft = await composer.inputValue();
    assert.equal(draft,'输入草稿\na');
    await verifyFields();
    await composer.press('Control+=');
    assert.equal(await size(reading),16);
    await verifyFields();
    for(let i=0;i<7;i++)await composer.press('Control+-');
    assert.equal(await size(reading),10);
    await verifyFields();
    assert.equal(await composer.inputValue(),draft);
    for(let i=0;i<22;i++)await composer.press('Control+=');
    assert.equal(await size(reading),32);
    await verifyFields();
    if(isolatedClipboard) {
      await page.context().grantPermissions(['clipboard-read','clipboard-write'],{origin:new URL(host).origin});
      const markdown='第一行\n**第二行**';
      await page.evaluate(text => navigator.clipboard.writeText(text),markdown);
      await composer.press('Control+a');
      await composer.press('Control+v');
      assert.equal(await composer.inputValue(),markdown);
    }
    await page.reload();
    assert.equal(await size(page.locator('#cardBody')),32);
    await verifyFields();
    console.log('PASS native text fields kept 15px as reading text changed from 10px to 32px and after reload'+
      (isolatedClipboard?', including multiline clipboard paste':''));
    await require('./markdown-drop-ui.cjs')(page);
  } finally { await browser.close(); }
};
