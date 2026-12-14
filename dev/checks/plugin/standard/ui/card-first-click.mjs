import assert from 'node:assert/strict';
import {previewSettings} from '../../../support/browser/settings-fixture.mjs';
import {installPreviewCardWrites} from '../../../support/browser/card-write-fixture.mjs';
import {openPreview, previewTaskActivity} from '../../../support/browser/playwright-fixture.mjs';
import {readDocumentedMachine} from '../../../support/model/documented-machine.mjs';
import {installTaskPreviewFixture} from '../tasks/task-preview-fixture.mjs';

const {machine, location} = await readDocumentedMachine(
  new URL('../../../../../docs/plugin/standard/cards/card-page-mode.md', import.meta.url),
  {section:'卡片页模式状态', labels:{
    PM01:'点开目录里的卡片', PM02:'在卡片里再打开一张卡片', PM03:'在编辑中用路径打开另一张卡片',
    PM04:'从原件或路径回到卡片', PM05:'点开目录里的原件', PM06:'阅读时打开任务里的原作',
    PM07:'编辑时打开任务里的原作', PM08:'换一个原件', PM09:'从目录新建卡片或恢复新草稿',
    PM10:'恢复卡片后又恢复新草稿', PM11:'点卡片正文进入编辑', PM12:'新卡片第一次保存',
    PM13:'返回目录或删除卡片', PM14:'编辑后返回目录或删除卡片', PM15:'新建后返回目录', PM16:'从原件返回目录'
  }});

const preview = await openPreview();
try {
  for (const locked of [false, true]) {
    const page = await preview.newPage({viewport:{width:412, height:915}, isMobile:true, hasTouch:true});
    await page.addInitScript(({settings, activity, locked}) => {
      window.__cards = {'检索':{purpose:'', text:'<html><body><p>改过的正文</p><img src="/card-media/pending.png"></body></html>', locked}};
      window.Android = {loadSettings:()=>JSON.stringify(settings), loadHistory:()=>'[]',
        voiceState:()=>'{"state":"IDLE"}', agentActivity:()=>activity, pcConnected:()=>true,
        updateState:()=>'idle', getAppInfo:()=>''};
    }, {settings:previewSettings(), activity:previewTaskActivity(), locked});
    await page.addInitScript(installPreviewCardWrites);
    await page.addInitScript(installTaskPreviewFixture);
    await page.goto(preview.origin+'/?capture=1', {waitUntil:'networkidle'});
    await page.route('**/card-media/pending.png', () => {});
    await page.locator('#tabCards').click();
    await Promise.all([
      page.waitForRequest('**/card-media/pending.png', {timeout:5000}),
      page.locator('#cardList .card-row').getByText('检索', {exact:true}).click({timeout:5000})
    ]);
    const state = () => page.locator('#cardEditor').evaluate(el => el.classList.contains('hidden') ? 'Reading' : 'Editing');
    const text = page.frameLocator('#cardBody iframe').getByText('改过的正文', {exact:true});
    assert(await text.isVisible(), location('PM01'));
    const trace = [{event:'PM01', state:await state()}];
    await text.tap({timeout:5000});
    const after = await state();
    if (locked) assert.equal(after, 'Reading', location('PM11'));
    else trace.push({event:'PM11', state:after});
    machine.verifyTrace(trace);
    console.log(location('PM11'), {locked, after});
    assert.deepEqual(page.previewErrors, []);
    await page.context().close();
  }
} finally {
  await preview.close();
}
