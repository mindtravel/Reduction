import assert from 'node:assert/strict';
import {openPreview, previewTaskActivity} from '../../../support/browser/playwright-fixture.mjs';
import {previewSettings} from '../../../support/browser/settings-fixture.mjs';
import {readDocumentedMachine} from '../../../support/model/documented-machine.mjs';

const preview = await openPreview();
try {
  const capabilities = {inputs:['text','image'], outputs:['text'], tools:true, source:'fixture'};
  function makePlugins() {
    return [
      {id:'mcp-xhs', kind:'tool', name:'小红书', mark:'红', description:'搜索、浏览首页和查看笔记详情。需要在本机扫码登录。',
        tools:[], mcp:{}, enabled:true, installed:false, accountMode:'login'},
      {id:'mcp-outlook', kind:'tool', name:'Outlook 邮件', mark:'邮', description:'查询邮件列表或读取一封邮件，需要先授权微软账号。',
        tools:[], mcp:{}, enabled:true, installed:true, accountMode:'login'},
      {id:'mcp-keyed', kind:'tool', name:'密钥示例', mark:'K', description:'需要密钥的测试服务',
        tools:[], mcp:{}, enabled:true, installed:true, keyRequired:true, keyConfigured:false},
      {id:'mcp-keyed-absent', kind:'tool', name:'待装密钥服务', mark:'A', description:'安装后还要填写密钥。',
        tools:[], mcp:{}, enabled:true, installed:false, keyRequired:true, keyConfigured:false},
      {id:'mcp-extra', kind:'tool', name:'额外服务', mark:'E', description:'另一个带密钥的工具。',
        tools:[], mcp:{}, enabled:true, installed:true, keyRequired:true, keyConfigured:true},
      {id:'mcp-rss', kind:'tool', name:'公众号订阅', mark:'订', description:'通过本机 TrendRadar 搜索订阅文章。',
        tools:[], mcp:{}, enabled:true, installed:true, accountMode:'connection'},
      {id:'mcp-demo', kind:'tool', name:'MCP 回声', mark:'声', description:'测试回声。',
        tools:[], mcp:{}, enabled:true, installed:false},
    ];
  }

  async function setup(options = {}) {
    const {
      desktop = true, codexInstalled = true, codexLogin = 'signed_out',
      plugins = makePlugins(), modelRoute = 'local', assistantConfigured = true,
      outlookIdentity = 'required', outlookHealth = 'ready',
      xhsIdentity = 'required', xhsHealth = 'ready',
    } = options;
    const page = await preview.newPage();
    await page.setViewportSize({width:desktop ? 900 : 390, height: 844});
    const state = {
      plugins, codexInstalled, codexLogin, modelRoute, assistantConfigured,
      outlookIdentity, outlookHealth, xhsIdentity, xhsHealth,
      harnessReads: 0, accountActions: [], pluginActions: [], keyActions: [], lastConfiguration: null,
    };
    page.fixtureState = state;
    await page.addInitScript(({settings, activity, modelRoute, language}) => {
      try { localStorage.setItem('reduction.lang', language); } catch (_) {}
      const mark = () => {
        if (!document.documentElement) return false;
        document.documentElement.classList.add('desktop-client');
        return true;
      };
      if (!mark()) {
        const observer = new MutationObserver(() => { if (mark()) observer.disconnect(); });
        observer.observe(document, {childList:true});
      }
      window.__saves = [];
      window.__copied = [];
      window.__settingsGuideBlocked = [];
      window.Android = {
        loadSettings:() => settings,
        loadHistory:() => '[]',
        listCards:() => '[]',
        agentActivity:() => activity,
        agentActivityHistory:() => activity,
        publicCardPrivacy:() => 'redact-private',
        capabilitySettings:() => '[]',
        voiceState:() => '{"state":"IDLE"}',
        updateState:() => 'idle',
        updateVersion:() => '',
        getAppInfo:() => '',
        pcState:() => 'disconnected',
        pcConnected:() => false,
        requestMicPermission:() => {},
        hasMicPermission:() => false,
        copyText: text => { window.__copied.push(text); },
        settingsGuideBlocked: blocked => { window.__settingsGuideBlocked.push(blocked); },
        saveSettings: raw => {
          window.__saves.push(raw);
          return JSON.stringify({version:1, ok:true, settings: JSON.parse(settings)});
        },
        resolveModelProfile: (role, raw) => {
          const draft = JSON.parse(raw);
          const route = modelRoute;
          return JSON.stringify({version:1, plugin:draft.plugin,
            localReady: route === 'local', known:true, model:draft[draft.plugin]?.model || '',
            route, reason: route === 'none' ? 'missing_key' : ''});
        },
      };
    }, {settings: JSON.stringify(previewSettings()), activity: previewTaskActivity(), modelRoute, language: options.language || 'zh'});

    await page.route('**/chief/voice-service-settings', r => r.fulfill({json:{
      ok:true, service:'separate', revision:0, doubaoVoice:'', doubaoCredentialSet:false}}));
    await page.route('**/chief/local-api-settings', r => r.fulfill({json:{
      ok:true, id:'asr', endpoint:'https://asr.example', credentialSet:false, revision:0}}));
    await page.route('**/chief/integration-api-settings', r => r.fulfill({json:{ok:true, configured:false}}));
    for (const path of ['/chief/directory','/chief/questions','/chief/topics'])
      await page.route('**' + path, r => r.fulfill({json:[]}));
    await page.route('**/capture/v2/microphones', r => r.fulfill({json:{
      selected:'system', devices:[{id:'system', name:'系统默认'}]}}));
    await page.route('**/chief/tool-plugins', async route => {
      const change = route.request().postDataJSON();
      if (change?.action) state.pluginActions.push(change);
      if (change?.action === 'install-mcp') {
        const found = state.plugins.find(item => item.id === change.id);
        if (found) found.installed = true;
      }
      await route.fulfill({json:{plugins: state.plugins}});
    });
    await page.route('**/mcp-account', async route => {
      const change = route.request().postDataJSON();
      state.accountActions.push(change);
      if (change.action === 'login') {
        if (change.id === 'mcp-outlook') state.outlookIdentity = 'ready';
        if (change.id === 'mcp-xhs') state.xhsIdentity = 'ready';
      }
      if (change.id === 'mcp-rss') return route.fulfill({json:{identity:'unknown', health:'ready'}});
      if (change.id === 'mcp-outlook') {
        return route.fulfill({json:{identity: state.outlookIdentity, health: state.outlookHealth}});
      }
      if (change.id === 'mcp-xhs') {
        return route.fulfill({json:{identity: state.xhsIdentity, health: state.xhsHealth}});
      }
      return route.fulfill({json:{identity:'required', health:'unknown'}});
    });
    await page.route('**/mcp-key', async route => {
      const change = route.request().postDataJSON();
      state.keyActions.push({...change, key: change.key ? '<redacted>' : ''});
      const plugin = state.plugins.find(item => item.id === change.id);
      if (!plugin) return route.fulfill({status:400, json:{error:'未知插件'}});
      if (change.action === 'save') plugin.keyConfigured = true;
      if (change.action === 'clear') plugin.keyConfigured = false;
      await route.fulfill({json:{configured: plugin.keyConfigured}});
    });
    await page.route('**/task-harness', async route => {
      state.harnessReads++;
      const models = [
        {provider:'codex-subscription', name:'Codex', model:'gpt-6.3-astra', installed:true,
          login: state.codexLogin, available: state.codexLogin === 'ready', reason:''},
        {provider:'codex-subscription', name:'Codex', model:'gpt-6.3-astra-alt', installed:true,
          login: state.codexLogin, available: state.codexLogin === 'ready', reason:''},
      ];
      const configuration = {
        workspace:{project:'test', workspaceId:'ws-1', workspaceBinding:'scope-1'},
        models,
        roles:{
          assistant:{provider:'deepseek', model:'deepseek-flash', configured: state.assistantConfigured, revision:3, capabilities, reason:''},
          worker:{provider:'deepseek', model:'deepseek-flash', configured:true, revision:3, capabilities, reason:''},
        },
        roleSettings:{
          assistant:{locked:false, override:false},
          worker:{locked:false, override:false},
        },
        tools:[
          {id:'codex', name:'Codex CLI', provider:'codex-subscription', installed:state.codexInstalled,
            enabled:state.codexInstalled, available:state.codexLogin === 'ready',
            reason: state.codexInstalled ? '' : '未找到本机 Windows Codex 程序，请设置程序路径并使用 ChatGPT 登录'},
          {id:'claude', name:'Claude Code', installed:false, enabled:false},
        ],
      };
      state.lastConfiguration = configuration;
      await route.fulfill({json:{kind:'selected', active:'selected',
        providers:[{id:'selected', label:'当前任务'}], configuration}});
    });
    await page.goto(preview.origin + '/?capture=1', {waitUntil:'load'});
    await page.waitForSelector('#splash', {state:'hidden'});
    await page.waitForSelector('#settingsBtn', {visible:true});
    page.setDefaultTimeout(5000);
    return page;
  }

  async function openSettings(page) {
    await page.click('#settingsBtn');
    await page.waitForSelector('#settingsSheet', {state:'visible'});
    await page.waitForSelector('#connectAccounts:not([hidden])');
  }

  // Scenario 1: connections block derived from catalog, statuses, and existing action paths.
  {
    const page = await setup();
    await openSettings(page);
    const block = page.locator('#connectAccounts');
    assert.equal(await block.locator('h2').textContent(), '连接账号');
    assert(await page.evaluate(() => {
      const connect = document.querySelector('#connectAccounts').getBoundingClientRect();
      const tabs = document.querySelector('.settings-page-tabs').getBoundingClientRect();
      return connect.top <= tabs.top;
    }), '连接账号 is at the top of settings');
    const ids = await block.locator('[data-connect-id]').evaluateAll(nodes => nodes.map(n => n.dataset.connectId));
    assert.deepEqual(ids, ['mcp-xhs','mcp-outlook','mcp-keyed','mcp-keyed-absent','mcp-extra','mcp-rss','local-codex']);
    assert(!ids.includes('mcp-demo'), 'a tool without account or key stays out of the connect block');
    const row = id => block.locator(`[data-connect-id="${id}"]`);
    const waitIdle = () => page.waitForFunction(() => !document.querySelector('[data-retry-plugins]')?.disabled);
    const waitState = (id, state) => page.waitForFunction(({id, state}) =>
      document.querySelector(`[data-connect-id="${id}"]`)?.dataset.connectState === state, {id, state});
    await row('mcp-xhs').locator('.connect-account-status').filter({hasText:'未安装'}).waitFor();
    assert.equal(await row('mcp-xhs').locator('[data-connect-action]').textContent(), '安装');
    assert.match(await row('mcp-xhs').locator('.connect-account-purpose').textContent(), /扫码登录/);
    await row('mcp-keyed').locator('.connect-account-status').filter({hasText:'需要填写密钥'}).waitFor();
    assert.equal(await row('mcp-keyed').locator('[data-connect-action]').textContent(), '填写密钥');
    await row('mcp-outlook').locator('.connect-account-status').filter({hasText:'需要登录'}).waitFor();
    assert.equal(await row('mcp-outlook').locator('[data-connect-action]').textContent(), '登录');
    await row('mcp-extra').locator('.connect-account-status').filter({hasText:'已就绪'}).waitFor();
    assert.equal(await row('mcp-extra').locator('[data-connect-action]').textContent(), '检查连接');
    await row('mcp-rss').locator('.connect-account-status').filter({hasText:'已就绪'}).waitFor();
    await row('local-codex').locator('.connect-account-status').filter({hasText:'需要登录'}).waitFor();
    assert.equal(await row('local-codex').locator('[data-connect-action]').textContent(), '我已登录，重新检查');
    await row('local-codex').locator('[data-login-command]').filter({hasText:'codex login'}).waitFor();
    await row('local-codex').locator('[data-copy-command]').click();
    assert.deepEqual(await page.evaluate(() => window.__copied), ['codex login']);
    const harnessBefore = page.fixtureState.harnessReads;
    await row('local-codex').locator('[data-connect-action]').click();
    for (const deadline = Date.now() + 3000; page.fixtureState.harnessReads <= harnessBefore && Date.now() < deadline;)
      await new Promise(resolve => setTimeout(resolve, 30));
    assert(page.fixtureState.harnessReads > harnessBefore, 'recheck reads the task harness again');
    await waitIdle();

    // The existing plugins → tools rows still exist and work.
    assert.equal(await page.locator('[data-tool-plugin="mcp-xhs"]').count(), 1);

    const connectionsTrace = [];
    const record = (trace, event, state) => trace.push({event, state});

    // CC02 + CC04 + CC05 + CC06: install, log in, read failure, recover.
    const installsBefore = page.fixtureState.pluginActions.length;
    await row('mcp-xhs').locator('[data-connect-action]').click();
    await waitState('mcp-xhs', 'login-required'); await waitIdle();
    record(connectionsTrace, 'CC02', 'NeedLogin');
    assert(page.fixtureState.pluginActions.slice(installsBefore).some(change =>
      change.action === 'install-mcp' && change.id === 'mcp-xhs'));
    await row('mcp-xhs').locator('[data-connect-action]').click();
    await waitState('mcp-xhs', 'ready'); await waitIdle();
    record(connectionsTrace, 'CC04', 'Ready');
    assert(page.fixtureState.accountActions.some(change =>
      change.id === 'mcp-xhs' && change.action === 'login'));
    page.fixtureState.xhsHealth = 'offline';
    await row('mcp-xhs').locator('[data-connect-action]').click();
    await waitState('mcp-xhs', 'unavailable'); await waitIdle();
    assert.match(await row('mcp-xhs').locator('.connect-account-status').textContent(), /不可用.*连接失败/);
    record(connectionsTrace, 'CC05', 'Unavailable');
    page.fixtureState.xhsHealth = 'ready';
    await row('mcp-xhs').locator('[data-connect-action]').click();
    await waitState('mcp-xhs', 'ready'); await waitIdle();
    record(connectionsTrace, 'CC06', 'Ready');

    // CC01 + CC03: install a key-requiring tool, then fill the key through the existing row.
    await waitIdle();
    await row('mcp-keyed-absent').locator('[data-connect-action]').click();
    await waitState('mcp-keyed-absent', 'key-required'); await waitIdle();
    const keyTrace = [{event:'CC01', state:'NeedKey'}];
    await row('mcp-keyed-absent').locator('[data-connect-action]').click();
    await page.waitForFunction(() => document.activeElement?.matches('[data-tool-plugin="mcp-keyed-absent"] input[name=key]'));
    assert.equal(await page.getAttribute('#settings-page-tab-1', 'aria-selected'), 'true');
    await page.fill('[data-tool-plugin="mcp-keyed-absent"] input[name=key]', 'fixture-key');
    await page.click('[data-tool-plugin="mcp-keyed-absent"] .mcp-key-form button[type=submit]');
    await waitState('mcp-keyed-absent', 'ready');
    assert.deepEqual(page.fixtureState.keyActions.at(-1), {action:'save', id:'mcp-keyed-absent', key:'<redacted>'});
    record(keyTrace, 'CC03', 'Ready');
    const leakedKey = await page.evaluate(() => {
      const secret = 'fixture-key';
      const values = [...document.querySelectorAll('input, textarea')]
        .filter(el => (el.value || '').includes(secret))
        .map(el => `${el.tagName.toLowerCase()}#${el.id}[name=${el.name}]`);
      const text = [];
      const walker = document.createTreeWalker(document.body, NodeFilter.SHOW_TEXT);
      for (let node = walker.nextNode(); node; node = walker.nextNode())
        if ((node.nodeValue || '').includes(secret)) text.push(node.nodeValue);
      return {values, text};
    });
    assert.deepEqual(leakedKey, {values: [], text: []}, 'saved key never comes back to the page');

    const {machine: connectionMachine} = await readDocumentedMachine(
      new URL('../../../../../docs/plugin/standard/settings/connect-accounts.md', import.meta.url),
      {section:'连接账号状态', labels:{
        CC01:'安装后读回需要填写密钥', CC02:'安装后读回需要登录',
        CC03:'在工具行保存密钥并读回', CC04:'点击登录并收到已就绪',
        CC05:'重新检查读到连接失败', CC06:'重新检查恢复已就绪',
      }});
    connectionMachine.verifyCoverage([connectionsTrace, keyTrace]);
    assert.throws(() => connectionMachine.verifyTrace([{event:'CC04', state:'Ready'}]));

    // 填写密钥 for an already-installed row still jumps to that row's key field.
    await page.click('#settings-page-tab-0');
    await row('mcp-keyed').locator('[data-connect-action]').click();
    await page.waitForFunction(() => document.activeElement?.matches('[data-tool-plugin="mcp-keyed"] input[name=key]'));
    assert.equal(await page.getAttribute('#settings-page-tab-1', 'aria-selected'), 'true');
    assert.equal(await page.$eval('[data-tool-plugin="mcp-keyed"] details.catalog-info', el => el.open), true);

    // Login on Outlook also reuses /chief/mcp-account.
    await page.click('#settings-page-tab-0');
    const actionsBefore = page.fixtureState.accountActions.length;
    await row('mcp-outlook').locator('[data-connect-action]').click();
    await waitState('mcp-outlook', 'ready'); await waitIdle();
    assert(page.fixtureState.accountActions.slice(actionsBefore).some(change =>
      change.id === 'mcp-outlook' && change.action === 'login'));
    assert.deepEqual(page.previewErrors, []);
    await page.close();
  }

  // Scenario 2: Codex install steps and ready-to-model flow without saving.
  {
    const page = await setup({codexInstalled:false});
    await openSettings(page);
    const codex = page.locator('[data-connect-id="local-codex"]');
    await codex.locator('.connect-account-status').filter({hasText:'未安装'}).waitFor();
    await codex.locator('[data-guide="install"]').waitFor();
    assert.match(await codex.locator('[data-guide="install"]').textContent(), /REDUCTION_CODEX_EXE/);
    assert.match(await codex.locator('[data-guide="install"]').textContent(), /codex\.exe/);
    await page.close();

    const ready = await setup({codexInstalled:true, codexLogin:'ready'});
    await openSettings(ready);
    const row = ready.locator('[data-connect-id="local-codex"]');
    await row.locator('.connect-account-status').filter({hasText:'已就绪'}).waitFor();
    assert.equal(await row.locator('[data-connect-action]').textContent(), '用它做助手模型');
    assert.equal(await ready.evaluate(() => window.__saves.length), 0);
    await row.locator('[data-connect-action]').click();
    await ready.waitForFunction(() => document.querySelector('#assistantProfile')?.value === 'task:codex-subscription/gpt-6.3-astra');
    assert.equal(await ready.getAttribute('#settings-page-tab-0', 'aria-selected'), 'true');
    assert.equal(await ready.$eval('[data-model-role="assistant"]', el => el.open), true);
    assert.equal(await ready.evaluate(() => window.__saves.length), 0, 'choosing the assistant model must not auto-save');
    assert.deepEqual(ready.previewErrors, []);
    await ready.close();
  }

  // Scenario 3: the main-screen hint appears only when the selected model is unavailable.
  {
    const none = await setup({codexInstalled:false, codexLogin:'signed_out',
      plugins: makePlugins().map(p => ({...p, installed:false}))});
    await none.waitForTimeout(300);
    assert.equal(await none.$eval('#connectHint', el => el.classList.contains('hidden')), true,
      'no connected accounts alone must not show the main hint');
    assert.equal(await none.$eval('#settingsSheet', el => el.classList.contains('hidden')), true);
    await none.close();

    const optional = await setup({codexLogin:'signed_out', outlookIdentity:'required'});
    await optional.waitForTimeout(300);
    assert.equal(await optional.$eval('#connectHint', el => el.classList.contains('hidden')), true,
      'optional accounts such as Outlook not connected must not show the main hint');

    const model = await setup({codexLogin:'ready', modelRoute:'none', assistantConfigured:false});
    await model.waitForFunction(() => !document.getElementById('connectHint').classList.contains('hidden'));
    assert.equal(await model.$eval('#connectHint', el => el.tagName), 'BUTTON');
    assert.match(await model.$eval('#connectHint', el => el.textContent), /模型不可用/);
    await model.click('#connectHint');
    await model.waitForSelector('#settingsSheet', {state:'visible'});
    await model.waitForSelector('#connectAccounts:not([hidden])');
    assert.deepEqual(model.previewErrors, []);
    await model.close();
    await optional.close();
  }

  // Scenario 4: the assistant can open Settings at one connect row (native and stream events).
  {
    const {machine: guideMachine} = await readDocumentedMachine(
      new URL('../../../../../docs/plugin/standard/settings/connect-accounts.md', import.meta.url),
      {section:'助手带路', labels:{
        OS01:'调用带目标的只读工具', OS02:'调用不带目标的只读工具', OS03:'再次调用带目标的只读工具',
        OS04:'设置保存中或有冲突时调用',
      }});
    const page = await setup();
    await page.evaluate(() => window.Native.onOpenSettings('outlook'));
    await page.waitForSelector('#settingsSheet', {state:'visible'});
    await page.waitForFunction(() =>
      document.querySelector('[data-connect-id="mcp-outlook"]')?.dataset.located === 'true');
    assert.equal(await page.$eval('[data-connect-id="mcp-outlook"] [data-connect-action]',
      el => el === document.activeElement), true);
    await page.close();

    const stream = await setup();
    await stream.waitForFunction(() => Boolean(window.ReductionChatStream));
    await stream.evaluate(() => window.ReductionChatStream.applyEvent({fn:'onOpenSettings', args:['小红书']}));
    await stream.waitForSelector('#settingsSheet', {state:'visible'});
    await stream.waitForFunction(() =>
      document.querySelector('[data-connect-id="mcp-xhs"]')?.dataset.located === 'true');
    await stream.close();

    const openOnly = await setup();
    await openOnly.evaluate(() => window.Native.onOpenSettings('connect'));
    await openOnly.waitForSelector('#settingsSheet', {state:'visible'});
    await openOnly.waitForSelector('#connectAccounts:not([hidden])');
    assert.equal(await openOnly.locator('[data-connect-id][data-located="true"]').count(), 0);
    await openOnly.fill('#assistantName', 'keep-this-draft');
    await openOnly.evaluate(() => window.Native.onOpenSettings('小红书'));
    await openOnly.waitForFunction(() =>
      document.querySelector('[data-connect-id="mcp-xhs"]')?.dataset.located === 'true');
    assert.equal(await openOnly.inputValue('#assistantName'), 'keep-this-draft',
      'locating a row while settings is open keeps the current draft');
    await openOnly.close();

    guideMachine.verifyCoverage([
      [{event:'OS01', state:'Located'}],
      [{event:'OS02', state:'Opened'}, {event:'OS03', state:'Located'}],
      [{event:'OS04', state:'Busy'}],
    ]);
    assert.throws(() => guideMachine.verifyTrace([{event:'OS03', state:'Located'}]));
  }

  // Scenario 4b: while Settings is saving, open_settings refuses and the page reports it as busy.
  {
    const page = await setup({codexInstalled:true, codexLogin:'ready'});
    await openSettings(page);
    await page.locator('[data-connect-id="local-codex"] [data-connect-action]').click();
    await page.waitForFunction(() =>
      document.querySelector('#assistantProfile')?.value === 'task:codex-subscription/gpt-6.3-astra');
    let releaseSave;
    const saveGate = new Promise(resolve => { releaseSave = resolve; });
    await page.route('**/task-harness/models', async route => {
      await saveGate;
      await route.fulfill({json: page.fixtureState.lastConfiguration});
    });
    await page.click('#saveSettings');
    await page.waitForFunction(() => document.getElementById('settingsSheet')?.dataset.modelState === 'Saving');
    assert.equal(await page.evaluate(() => window.__settingsGuideBlocked.at(-1)), true,
      'the page tells the host that Settings cannot be opened while saving');
    const busyOpen = await page.evaluate(async () =>
      (await import('/js/features/settings/settings.js')).openSettingsAt('outlook'));
    assert.equal(busyOpen, false, 'openSettingsAt refuses while saving');
    assert.equal(await page.$eval('[data-connect-id="mcp-outlook"]', el => el.dataset.located), undefined);
    releaseSave();
    await page.waitForSelector('#settingsSheet', {state:'hidden'});
    await page.waitForFunction(() => window.__settingsGuideBlocked.at(-1) === false);
    const openedAfterSave = await page.evaluate(async () =>
      (await import('/js/features/settings/settings.js')).openSettingsAt('outlook'));
    assert.equal(openedAfterSave, true, 'openSettingsAt works again once saving finishes');
    await page.waitForFunction(() =>
      document.querySelector('[data-connect-id="mcp-outlook"]')?.dataset.located === 'true');
    assert.deepEqual(page.previewErrors, []);
    await page.close();
  }

  // Scenario 5: repeated /task-harness probes from opening and closing Settings are throttled.
  {
    const page = await setup({codexInstalled:true, codexLogin:'signed_out'});
    const initialReads = page.fixtureState.harnessReads;
    await openSettings(page);
    await page.waitForFunction(() =>
      document.querySelector('[data-connect-id="local-codex"] .connect-account-status')?.textContent.includes('需要登录'));
    const openedReads = page.fixtureState.harnessReads;
    assert.equal(openedReads - initialReads, 1, 'opening Settings probes the task harness once');
    await page.click('#closeSettings');
    await page.waitForSelector('#settingsSheet', {state:'hidden'});
    await page.waitForTimeout(250);
    assert.equal(page.fixtureState.harnessReads, openedReads,
      'closing Settings does not probe the task harness again');
    await openSettings(page);
    await page.waitForTimeout(250);
    assert.equal(page.fixtureState.harnessReads, openedReads,
      'reopening Settings within the interval reuses the recent probe');
    const beforeRecheck = page.fixtureState.harnessReads;
    await page.locator('[data-connect-id="local-codex"] [data-connect-action]').click();
    for (const deadline = Date.now() + 3000; page.fixtureState.harnessReads <= beforeRecheck && Date.now() < deadline;)
      await new Promise(resolve => setTimeout(resolve, 30));
    assert(page.fixtureState.harnessReads > beforeRecheck,
      'an explicit recheck bypasses the throttle and probes the task harness again');
    assert.deepEqual(page.previewErrors, []);
    await page.close();
  }

  // Scenario 6: new settings text has English entries.
  {
    const page = await setup({language:'en', codexLogin:'ready'});
    await openSettings(page);
    await page.locator('[data-connect-id="local-codex"] .connect-account-status').filter({hasText:'Ready'}).waitFor();
    assert.equal(await page.locator('[data-connect-id="local-codex"] [data-connect-action]').textContent(), 'Use as assistant model');
    assert.equal(await page.locator('#connectAccounts h2').textContent(), 'Connect accounts');
    await page.close();
  }

  console.log('PASS connect accounts, Codex guidance, main hint and assistant guidance');
} finally {
  await preview.close();
}
