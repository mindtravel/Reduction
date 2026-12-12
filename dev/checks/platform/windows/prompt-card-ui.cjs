const { postCards } = require('../../support/card-write-fixture.cjs');
const assert = require('node:assert/strict');
module.exports = async function verifyPromptCardEditor(host,post) {
  const { chromium } = require('playwright');
  const index='提示词/目录',target='提示词/工作流/dictation';
  const doc=body=>'<!doctype html><html><body>'+body+'</body></html>';
  await postCards(post).put(index, '', doc('<a href="#card='+encodeURIComponent(target)+'">听写原文</a>'));
  await postCards(post).put(target, '', doc('<pre data-workflow-prompt="1">初稿 {{name}}</pre>'));
  const browser=await chromium.launch({headless:true,executablePath:process.env.REDUCTION_TEST_BROWSER});
  try{
    const page=await browser.newPage();
    await page.goto(host+'/#card='+encodeURIComponent(index));
    const reader=page.frameLocator('#cardBody iframe');
    await reader.getByText('听写原文',{exact:true}).click();
    await reader.locator('pre[data-workflow-prompt]').click({position:{x:10,y:10}});
    const editor=page.frameLocator('#cardLivePreview iframe').locator('[data-reduction-field]').first();
    await editor.fill('由我调整 {{name}}');
    await page.waitForFunction(t=>window.Android.readCard(t).includes('由我调整 {{name}}'),target);
    const saved=(await post('/bridge/readCard',[target])).result;
    assert(saved.includes('由我调整 {{name}}') && !saved.includes('初稿'));
    console.log('PASS direct card link, editable prompt directory navigation and native editor autosave');
  }finally{await browser.close();}
};
