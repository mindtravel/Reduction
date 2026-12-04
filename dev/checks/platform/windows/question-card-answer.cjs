const { fixtureCards } = require('../../support/card-write-fixture.cjs');
// Run against an isolated desktop distribution with REDUCTION_TEST_LIBRARY and REDUCTION_TEST_JAVA.
// REDUCTION_TEST_WEB_ASSETS optionally places candidate assets ahead of the packaged resources.
// Set REDUCTION_QUESTION_LEGACY_SETTINGS=1 only for distributions using the legacy settings payload.
const assert = require('node:assert/strict');
const {spawn} = require('node:child_process');
const {createHash} = require('node:crypto');
const {once} = require('node:events');
const fs = require('node:fs');
const http = require('node:http');
const os = require('node:os');
const path = require('node:path');
const {setTimeout: delay} = require('node:timers/promises');
const {chromium} = require('playwright');

const repo = path.resolve(__dirname, '../../../..');

async function listen(server) {
  server.listen(0, '127.0.0.1');
  await once(server, 'listening');
  return server.address().port;
}

async function until(label, probe) {
  const deadline = Date.now() + 30000;
  while (Date.now() < deadline) {
    const result = await probe();
    if (result) return result;
    await delay(100);
  }
  throw Error('Timed out waiting for ' + label);
}

async function runChecks(evidence, result) {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'reduction-question-cards-'));
  const originalPrompts = new Map(), answers = [], requestBodies = [];
  let modelError;
  const model = http.createServer(async (request, response) => {
    try {
      const chunks = [];
      for await (const chunk of request) chunks.push(chunk);
      const data = JSON.parse(Buffer.concat(chunks));
      requestBodies.push(JSON.stringify(data));
      const briefing = JSON.parse(data.messages.findLast(m => m.role === 'user').content);
      assert.equal(data.model,'fixture-chief');
      assert.equal(briefing.workspace,'alpha');
      const reply = originalPrompts.get(briefing.question) || '主管已收到本次合成答复。';
      if (!originalPrompts.has(briefing.question)) answers.push(briefing.question);
      response.writeHead(200, {'Content-Type':'text/event-stream'});
      response.end('data: ' + JSON.stringify({choices:[{index:0,delta:{content:reply},finish_reason:'stop'}]}) + '\n\ndata: [DONE]\n\n');
    } catch (error) {
      modelError = error;
      response.writeHead(400).end('{}');
    }
  });
  let desktop, browser;
  try {
    const modelPort = await listen(model);
    const reservation = http.createServer();
    const port = await listen(reservation);
    await new Promise(resolve => reservation.close(resolve));
    const base = 'http://127.0.0.1:' + port;
    const library = process.env.REDUCTION_TEST_LIBRARY || path.join(repo,'platform/windows/build/install/reduction/lib');
    const environment = Object.fromEntries(Object.entries(process.env).filter(([k]) => !k.startsWith('REDUCTION_') && k !== 'DEEPSEEK_API_KEY'));
    desktop = spawn(process.env.REDUCTION_TEST_JAVA || 'java', [
      '-Duser.home=' + path.join(dir,'home'), '-cp', [process.env.REDUCTION_TEST_WEB_ASSETS,path.join(library,'*')].filter(Boolean).join(path.delimiter),
      'com.mindtravel.reduction.app.desktophost.DesktopEntryKt', String(port)
    ], {cwd:repo,windowsHide:true,stdio:['ignore','ignore','pipe'],env:{
      ...environment, REDUCTION_ROOT:repo, REDUCTION_DATA_DIR:path.join(dir,'data'),
      REDUCTION_CONFIG_DIR:path.join(dir,'config'), REDUCTION_TOOLS_DIR:path.join(dir,'tools')
    }});
    let lastError = '';
    desktop.stderr.on('data', chunk => lastError = (lastError + chunk).slice(-1000));
    await until('isolated desktop', async () => {
      if (desktop.exitCode !== null) throw Error('Desktop exited: ' + lastError);
      try { return (await fetch(base+'/personal/health',{headers:{'X-Reduction':'1'}})).ok; } catch { return false; }
    });
    const identity = await (await fetch(base+'/runtime-identity.json')).json();
    const desktopJarSha256 = createHash('sha256').update(fs.readFileSync(path.join(library,'desktop.jar'))).digest('hex');
    if (identity.desktopJarSha256) assert.equal(identity.desktopJarSha256,desktopJarSha256);
    const assetHashes = {};
    for (const name of ['workspace-questions.js','js/features/cards/folder-menu.js','js/features/cards/card-link-text.js','js/ui/ui.js']) {
      const response = await fetch(base+'/'+name);
      assert(response.ok,name);
      const bytes = Buffer.from(await response.arrayBuffer());
      if (process.env.REDUCTION_TEST_WEB_ASSETS) assert.deepEqual(bytes,fs.readFileSync(path.join(process.env.REDUCTION_TEST_WEB_ASSETS,name)));
      assetHashes[name] = createHash('sha256').update(bytes).digest('hex');
    }
    async function post(route, payload) {
      const response = await fetch(base+route, {method:'POST',headers:{'X-Reduction':'1','Content-Type':'application/json'},body:JSON.stringify(payload)});
      const result = await response.json();
      assert(response.ok, route + ' ' + JSON.stringify(result));
      return result;
    }
    const bridge = async (method,...args) => (await post('/bridge/'+method,args)).result;
    const settings = JSON.parse(await bridge('loadSettings'));
    const original = structuredClone(settings);
    settings.autoSpeak = false;
    const workdir = path.join(dir,'alpha');
    fs.mkdirSync(workdir);
    settings.agentDirectories = [{projectId:'alpha',path:workdir,writable:false}];
    for (const [role, item] of Object.entries(settings.roleModels)) {
      item.plugin = 'deepseek';
      item.deepseek = {baseUrl:'http://127.0.0.1:'+modelPort+'/v1',model:'fixture-'+role,key:'fixture-only'};
    }
    const edit = process.env.REDUCTION_QUESTION_LEGACY_SETTINGS ? settings : {original,settings};
    await bridge('saveSettings', JSON.stringify(edit));
    assert.equal(JSON.parse(await bridge('loadSettings')).roleModels.assistant.deepseek.model,'fixture-assistant');

    async function ask(marker) {
      const question = '请核对' + marker + '的卡片？';
      originalPrompts.set(marker,question);
      await until('new question submission', () => bridge('submitText','@alpha '+marker));
      const saved = await until(question, async () => {
        if (modelError) throw modelError;
        return (await post('/chief/questions',{})).find(q => q.text === question);
      });
      assert.equal(saved.project,'alpha');
      assert.equal(saved.subject,'mention');
      return saved;
    }
    const other = await ask('切换草稿样本');
    browser = await chromium.launch({headless:true,executablePath:process.env.REDUCTION_TEST_BROWSER});
    Object.assign(result, {
      host:identity.releaseId || null, desktopJarSha256, browser:browser.version(),
      sharedAssetOverlay:process.env.REDUCTION_TEST_WEB_ASSETS || null, assetHashes
    });
    console.log('Desktop JAR', desktopJarSha256, 'Browser', browser.version(), JSON.stringify(assetHashes));
    for (const width of [390,1280]) {
      const context = await browser.newContext({viewport:{width,height:850}});
      const page = await context.newPage();
      page.setDefaultTimeout(10000);
      const leaf = '参考[甲] ('+width+')';
      const folder = '合成'+width;
      const cardBody = '此正文只属于目标卡 '+width;
      const cardFixture = fixtureCards((method,args) => bridge(method, ...args));
      const created = await cardFixture.create(folder+'/'+leaf, '', cardBody);
      assert.equal(created.status, 'created');
      const id = created.cardId;
      assert((await bridge('readCard',id)).includes(cardBody));
      assert.equal((await cardFixture.create('同名对照/'+leaf, '', '另一张同名卡')).status, 'created');
      const q = await ask('宽度'+width);
      const writes = [];
      page.on('request', request => {
        if (new URL(request.url()).pathname === '/chief/answer') writes.push(request.postDataJSON());
      });
      await page.goto(base,{waitUntil:'domcontentloaded',timeout:30000});
      await page.locator('#splash').waitFor({state:'hidden'});
      const composer = page.locator('#textInput');
      const placeholderZh = '输入消息、粘贴或拖入附件';
      assert.equal(await composer.getAttribute('placeholder'),placeholderZh);
      const composerDraft = placeholderZh + '\n<合成草稿> **保留**';
      if (await page.locator('#settingsSheet').isVisible()) await page.locator('#closeSettings').click();
      if (!await composer.isVisible()) await page.locator('#micBtn').click();
      await composer.fill(composerDraft);
      await page.locator('#settingsBtn').click();
      const language = page.locator('#languageSelect');
      if (!await language.isVisible()) await page.locator('#settings-page-tab-0').click();
      await language.selectOption('en');
      await page.waitForFunction(() => document.documentElement.lang === 'en');
      const languageEn = await page.locator('html').getAttribute('lang');
      const placeholderEn = await composer.getAttribute('placeholder');
      assert.equal(await composer.inputValue(),composerDraft);
      await language.selectOption('zh');
      await page.waitForFunction(() => document.documentElement.lang === 'zh-CN');
      assert.equal(await composer.inputValue(),composerDraft);
      assert.equal(await composer.getAttribute('placeholder'),placeholderZh);
      await page.locator('#closeSettings').click();
      await composer.fill('');
      await page.locator('#userQuestionButton').click();
      const dialog = page.locator('#userQuestionPopover[open]');
      const select = dialog.getByRole('combobox');
      await select.selectOption(JSON.stringify([q.project,q.order,q.version]));
      const input = dialog.getByRole('textbox');
      async function choose() {
        await dialog.getByRole('button',{name:'引用卡片',exact:true}).click();
        const menu = page.locator('dialog.card-folder-menu[open]');
        await menu.getByRole('button',{name:folder+' ›',exact:true}).click();
        await menu.getByRole('button',{name:leaf,exact:true}).click();
      }
      const full = '限'.repeat(2000);
      await input.fill(full);
      await choose();
      assert.equal(await input.inputValue(),full,'too-long insertion must leave the draft intact');
      assert.match(await dialog.getByRole('status').innerText(),/2000/);
      const before = '<b>只是文本</b> **字面星号** [普通](https://example.invalid/)\n'+'前文'.repeat(800)+'\n';
      const after = '\n原有结尾';
      await input.fill(before+after);
      await input.evaluate((el,pos) => el.setSelectionRange(pos,pos),before.length);
      await choose();
      const note = await input.inputValue();
      assert(note.startsWith(before) && note.endsWith(after),'insertion preserves text on both sides of the caret');
      const reference = note.slice(before.length,-after.length);
      assert(reference.includes('](#card='+encodeURIComponent(id)+')'), 'card reference targets stable ID: '+reference);
      assert(reference.includes('参考\\[甲\\]'), 'Markdown escapes literal brackets in the selected title');

      await select.selectOption(JSON.stringify([other.project,other.order,other.version]));
      assert.equal(await input.inputValue(),'');
      await select.selectOption(JSON.stringify([q.project,q.order,q.version]));
      assert.equal(await input.inputValue(),note);
      const refreshed = page.waitForResponse(r => new URL(r.url()).pathname === '/chief/questions');
      await page.evaluate(() => document.dispatchEvent(new Event('visibilitychange')));
      await refreshed;
      await dialog.getByRole('button',{name:'关闭',exact:true}).click();
      await page.locator('#userQuestionButton').click();
      await select.selectOption(JSON.stringify([q.project,q.order,q.version]));
      assert.equal(await input.inputValue(),note);
      assert.deepEqual(writes,[]);
      assert((await post('/chief/questions',{})).some(x => x.version === q.version && !x.answered));
      await dialog.getByRole('button',{name:'回复主管',exact:true}).click();
      const answerId = 'answer-'+q.version;
      const saved = await until('persisted question answer', async () => JSON.parse(await bridge('loadHistory')).find(m=>m.id===answerId));
      assert.equal(saved.content,note);
      assert.equal(writes.length,1);
      assert.equal(writes[0].note,note);
      assert.equal(writes[0].decision,'input');
      assert.equal(writes[0].version,q.version);
      await until('workspace Chief received the answer', () => {
        if (modelError) throw modelError;
        return answers.some(text=>text.includes(note));
      });
      assert.equal(answers.filter(text=>text.endsWith('用户答复：'+note)).length,1);
      assert(requestBodies.every(body=>!body.includes(cardBody)),'card body reached the model');
      await dialog.waitFor({state:'hidden'});
      async function openFromAnswer(phase) {
        const bubble = page.locator('.msg-row.user .bubble').filter({hasText:'原有结尾'});
        const row = bubble.filter({has:page.locator('a[href="#card='+encodeURIComponent(id)+'"]')});
        const link = row.getByRole('link');
        await link.waitFor();
        assert.equal(await row.locator('a').count(),1);
        assert.equal(await row.locator('b,strong').count(),0);
        assert((await row.textContent()).includes(before));
        assert((await link.textContent()).includes(leaf));
        assert((await row.textContent()).endsWith(after));
        // A persisted-history refresh can replace this message node while Chromium captures it.
        // Keep the exact link assertions above and capture its page without holding a stale element.
        if (evidence) await page.screenshot({path:path.join(evidence,width+'-'+phase+'-link.png')});
        const opened = page.waitForRequest(req => new URL(req.url()).pathname === '/bridge/readCard' && req.postDataJSON()[0] === id);
        await link.click();
        await opened;
        await page.locator('#cardBody').waitFor({state:'visible'});
        assert.equal(await page.evaluate(async () => (await import('./js/core/state.js')).state.cardName),id);
        await until('visible content of the selected card', async () => {
          for (const frame of page.frames()) {
            if (await frame.getByText(cardBody,{exact:true}).first().isVisible()) return true;
          }
          return false;
        });
        await page.locator('#tabStream').click();
      }
      await openFromAnswer('live');
      assert.equal((await cardFixture.move(id,folder+'/已改名')).status,'moved');
      await page.reload({waitUntil:'commit',timeout:30000});
      await page.locator('#splash').waitFor({state:'hidden'});
      await page.locator('#tabStream').click();
      await openFromAnswer('reloaded');
      assert.equal(JSON.parse(await bridge('loadHistory')).filter(m => m.id === answerId).length,1);
      assert.equal(writes.length,1);
      const observation = {width,project:q.project,subject:q.subject,stableId:id,submittedChars:note.length,answerPosts:writes.length,
        noteSha256:createHash('sha256').update(note).digest('hex'),answerId,chiefReceivedNote:true,cardBodySent:false,
        openedBeforeAndAfterReload:true,renamedCard:true,visibleContentChecked:true,composerDraftPreserved:true,placeholderZh,placeholderEn,languageEn};
      result.observations.push(observation);
      assert.equal(languageEn,'en');
      assert.equal(placeholderEn,'Type a message, paste or drop an attachment');
      await context.close();
    }
  } finally {
    if (browser) await browser.close();
    if (desktop && desktop.exitCode === null && desktop.signalCode === null) {
      const ended = once(desktop,'exit');desktop.kill();await ended;
    }
    model.closeAllConnections();await new Promise(resolve => model.close(resolve));
    const scratch = fs.realpathSync(dir);
    assert.equal(path.dirname(scratch),fs.realpathSync(os.tmpdir()));
    assert(path.basename(scratch).startsWith('reduction-question-cards-'));
    fs.rmSync(scratch,{recursive:true,force:true,maxRetries:5,retryDelay:100});
  }
}

async function main() {
  const evidence = process.env.REDUCTION_QUESTION_EVIDENCE;
  const result = {status:'running', observations:[]};
  function saveResult() {
    if (evidence) fs.writeFileSync(path.join(evidence,'result.json'),JSON.stringify(result,null,2)+'\n');
  }
  if (evidence) fs.mkdirSync(evidence,{recursive:true});
  saveResult();
  try {
    await runChecks(evidence, result);
    result.status = 'passed';
  } catch (error) {
    result.status = 'failed';
    result.error = error.message;
    throw error;
  } finally {
    saveResult();
  }
  for (const observation of result.observations) {
    console.log('PASS Chief answer', JSON.stringify(observation));
  }
}
main().catch(error => {console.error(error);process.exitCode=1;});

