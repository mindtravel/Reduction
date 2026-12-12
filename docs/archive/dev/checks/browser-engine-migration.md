# 浏览器自动化双引擎清点与迁移

`dev/checks` 里的浏览器回归有两种写法：一部分检查自己 `require`/`import` `puppeteer-core` 后 `launch`，另一部分调用 `support/browser/browser-fixture.mjs` 的 `openPreview`，由夹具代为启动。少量脚本已经使用 Playwright。两套引擎的等待语义、选择器默认状态、设备模拟和请求拦截位置都不一样，同一个检查换引擎后容易出现“代码还写着旧参数、却按新语义运行”的隐性偏差。统一到 Playwright 后，写检查的人只需要记一套 API：通过 `support/browser/playwright-fixture.mjs` 的 `openPreview` 打开预览，用 `page.addInitScript`、`page.route`、`page.goto(..., {waitUntil: 'networkidle'})` 等 Playwright 写法；不用再判断当前文件属于哪套夹具。已经直接写 Puppeteer 的文件可以分批迁移，未迁移的旧夹具继续可用。

本次清点范围是 `dev/checks` 下除 `node_modules` 以外的 `.mjs`/`.js`/`.cjs`。迁移前直接引用引擎的业务文件共 43 个：Puppeteer 25 个（含旧夹具本身），Playwright 18 个，两者都用 0 个；另有 29 个文件不直接引用引擎，只通过旧 `openPreview` 间接使用 Puppeteer。完成本任务后，新增的 `playwright-fixture.mjs` 增加一个直接 Playwright 入口，`card-directory-folding.mjs` 改经它启动，旧夹具消费方还剩 28 个。下面的清点表按迁移前状态记录，已迁移文件单独列出。`support/check-layout.mjs` 只出现字符串 `playwright-report`，不是浏览器调用，未计入。

## 清点表

### 直接使用 Puppeteer（25）

这些文件自己启动浏览器，没有经过夹具。

| 文件 | 启动方式 | 用到的主要 API |
| --- | --- | --- |
| `integration/desktop-phone-qr-contract.mjs` | 直接 `puppeteer.launch` | `goto`、`newPage`、`evaluate`、`evaluateHandle`、`$`、`setViewport`、`setRequestInterception`、`waitForFunction`、`click`、`screenshot` |
| `integration/frontend-journey.mjs` | 直接 `require('puppeteer-core').launch` | `newPage`、`createBrowserContext`、`evaluate`、`screenshot`、`setRequestInterception`、`setDefaultTimeout`、`setDefaultNavigationTimeout` |
| `integration/workspace-preview-parity.mjs` | 直接 `puppeteer.launch` | `goto`、`newPage`、`createBrowserContext`、`$eval`、`waitForSelector`、`click` |
| `platform/windows/camera-debug.mjs` | 直接 `puppeteer.launch({pipe:true})` | `goto`、`newPage`、`evaluate`、`evaluateOnNewDocument`、`waitForFunction`、`waitForSelector`、`$eval`、`$$eval`、`$`、`click`、`keyboard`、`select`、`reload`、`setRequestInterception`、`setDefaultTimeout` |
| `platform/windows/card-lifecycle-ui.mjs` | 直接 `puppeteer.launch` | `goto`、`newPage`、`evaluate`、`waitForFunction`、`waitForSelector`、`$eval`、`$$eval`、`$`、`$$`、`click`、`tap`、`select`、`reload`、`setViewport` |
| `platform/windows/chat-stream-recovery.cjs` | 直接 `puppeteer.launch` | `newPage`、`createBrowserContext`、`evaluate`、`$`、`click`、`focus`、`type`、`setOfflineMode`、`isClosed`、`version` |
| `platform/windows/gaze-webgazer.mjs` | 直接 `puppeteer.launch({pipe:true,dumpio:true})` | `goto`、`newPage`、`evaluate`、`waitForFunction`、`waitForSelector`、`$`、`click`、`frames` |
| `platform/windows/pet-reply-theme.mjs` | 直接 `puppeteer.launch` | `goto`、`newPage`、`evaluate`、`evaluateOnNewDocument`、`waitForFunction`、`$eval`、`$`、`click`、`setViewport`、`screenshot`、`setRequestInterception` |
| `platform/windows/phone-invitation-host.mjs` | 直接 `puppeteer.launch({pipe:true})` | `goto`、`newPage`、`evaluate`、`waitForFunction`、`waitForSelector`、`$eval`、`$`、`click` |
| `platform/windows/role-model-ui.mjs` | 直接 `puppeteer.launch` | `goto`、`newPage`、`evaluate`、`waitForSelector`、`$eval`、`$$eval`、`$`、`$$`、`click`、`select`、`reload`、`screenshot`、`setViewport` |
| `platform/windows/run.mjs` | 直接 `puppeteer.launch` | `goto`、`newPage`、`evaluate`、`waitForSelector`、`$eval`、`click`、`type`、`keyboard`、`mouse`、`reload`、`screenshot`、`setViewport` |
| `platform/windows/saved-api-ui.cjs` | 直接 `puppeteer.launch({pipe:true})` | `goto`、`newPage`、`waitForFunction`、`waitForSelector`、`$eval`、`$`、`click` |
| `platform/windows/source-documents-ui.mjs` | 直接 `puppeteer.launch` | `goto`、`newPage`、`createBrowserContext`、`evaluate`、`evaluateOnNewDocument`、`waitForFunction`、`waitForSelector`、`$eval`、`$$eval`、`click`、`keyboard`、`setViewport`、`setDefaultTimeout`、`setDefaultNavigationTimeout` |
| `platform/windows/synced-providers.mjs` | 直接 `puppeteer.launch` | `goto`、`newPage`、`evaluate`、`evaluateOnNewDocument`、`waitForFunction`、`waitForSelector`、`$eval`、`$`、`click`、`setRequestInterception`、`setDefaultTimeout`、`workers` |
| `platform/windows/task-result-delivery.cjs` | 直接 `puppeteer.launch` | `goto`、`newPage`、`evaluate`、`waitForSelector`、`$eval`、`$`、`$$`、`click`、`getAttribute`、`setDefaultTimeout`、`setRequestInterception` |
| `platform/windows/tool-plugins-ui.mjs` | 直接 `puppeteer.launch` | `goto`、`newPage`、`evaluate`、`waitForFunction`、`waitForSelector`、`$eval`、`$$eval`、`$`、`$$`、`click`、`setViewport`、`setRequestInterception`、`defaultBrowserContext` |
| `plugin/standard/ui/computer-readiness-contract.mjs` | 直接 `puppeteer.launch` | `goto`、`newPage`、`evaluate`、`waitForFunction`、`$eval`、`$`、`click`、`setViewport`、`screenshot`、`setRequestInterception`、`addScriptTag`、`version` |
| `plugin/standard/ui/control-contract.mjs` | 直接 `puppeteer.launch` | `newPage`、`evaluate`、`$eval`、`$`、`click`、`focus`、`select`、`setViewport`、`screenshot`、`addScriptTag`、`addStyleTag`、`emulateMediaFeatures`、`setContent` |
| `plugin/standard/ui/history-arrows.mjs` | 直接 `puppeteer.launch` | `goto`、`newPage`、`evaluate`、`evaluateOnNewDocument`、`focus`、`type`、`setViewport` |
| `plugin/standard/ui/paired-api.mjs` | 直接 `puppeteer.launch` | `goto`、`newPage`、`evaluate`、`evaluateOnNewDocument`、`waitForSelector`、`$eval`、`click`、`type`、`setViewport` |
| `plugin/standard/ui/performance-browser.mjs` | 直接 `puppeteer.launch` | `goto`、`newPage`、`createBrowserContext`、`evaluate`、`evaluateOnNewDocument`、`waitForFunction`、`waitForSelector`、`$eval`、`$`、`click`、`reload`、`setViewport`、`setUserAgent`、`setCacheEnabled`、`createCDPSession`、`setRequestInterception`、`setDefaultTimeout`、`screenshot` |
| `plugin/standard/ui/phone-connection-contract.mjs` | 直接 `puppeteer.launch` | `goto`、`newPage`、`evaluate`、`waitForFunction`、`$eval`、`$`、`click`、`type`、`focus`、`setViewport`、`screenshot`、`setRequestInterception`、`emulateMediaFeatures` |
| `plugin/standard/ui/phone-invitation-reopen.mjs` | 直接 `puppeteer.launch({pipe:true})` | `goto`、`newPage`、`evaluate`、`waitForFunction`、`waitForSelector`、`$`、`click`、`reload`、`setDefaultTimeout`、`setRequestInterception` |
| `plugin/standard/ui/phone-ui-performance.mjs` | 直接 `puppeteer.launch` | `goto`、`newPage`、`createBrowserContext`、`evaluate`、`evaluateOnNewDocument`、`waitForFunction`、`waitForSelector`、`$eval`、`$`、`click`、`setViewport`、`setUserAgent`、`setCacheEnabled`、`createCDPSession`、`setRequestInterception`、`screenshot` |
| `support/browser/browser-fixture.mjs` | 直接 `puppeteer.launch` | `newPage`、`createBrowserContext`、`setRequestInterception`、`page.on('pageerror')`、`page.on('response')` |

### 直接使用 Playwright（18）

这些文件已经直接启动 Playwright Chromium。`support/check-layout.mjs` 的 `playwright-report` 只是忽略目录名，不计入。

| 文件 | 启动方式 | 用到的主要 API |
| --- | --- | --- |
| `integration/application/plugin-tools/github-feedback-card.cjs` | 直接 `chromium.launch` | `goto`、`newPage`、`locator`、`frameLocator`、`waitForFunction`、`screenshot`、`version` |
| `platform/windows/card-delivery-links.cjs` | 直接 `chromium.launch` | `goto`、`newPage`、`locator`、`frameLocator`、`evaluate`、`waitForFunction` |
| `platform/windows/card-organization-approval.cjs` | 直接 `chromium.launch` | `goto`、`newPage`、`locator`、`getByRole`、`on` |
| `platform/windows/card-organizer-ui.cjs` | 直接 `chromium.launch` | `goto`、`newPage`、`locator`、`frameLocator`、`getByRole`、`getByText`、`reload` |
| `platform/windows/card-presentation.cjs` | 直接 `chromium.launch` | `goto`、`newPage`、`locator`、`getByRole`、`evaluate`、`emulateMedia`、`screenshot`、`mainFrame`、`contexts`、`version` |
| `platform/windows/card-read-references.cjs` | 直接 `chromium.launch` | `goto`、`newPage`、`locator`、`frameLocator`、`evaluate`、`waitForFunction` |
| `platform/windows/chat-scroll-ui.cjs` | 直接 `chromium.launch` | `goto`、`newPage`、`locator`、`evaluate`、`waitForFunction`、`route` |
| `platform/windows/directory-overrides.cjs` | 直接 `chromium.launch` | `goto`、`newPage`、`locator`、`route` |
| `platform/windows/dock-workspace-ui.cjs` | 直接 `chromium.launch` | `goto`、`newPage`、`locator`、`evaluate`、`waitForFunction`、`reload`、`keyboard`、`mouse` |
| `platform/windows/markdown-drop-host.cjs` | 直接 `chromium.launch` | `goto`、`newPage`、`locator`、`evaluate`、`waitForEvent`、`waitForFunction`、`reload`、`context`、`version` |
| `platform/windows/order-paper-ui.cjs` | 直接 `chromium.launch` | `goto`、`newPage`、`locator`、`waitForEvent` |
| `platform/windows/pane-drag-ui.cjs` | 直接 `chromium.launch` | `goto`、`newPage`、`locator`、`frameLocator`、`getByRole`、`waitForFunction`、`reload`、`mouse` |
| `platform/windows/prompt-card-ui.cjs` | 直接 `chromium.launch` | `goto`、`newPage`、`frameLocator`、`waitForFunction` |
| `platform/windows/question-card-answer.cjs` | 直接 `chromium.launch` | `goto`、`newPage`、`locator`、`getByText`、`evaluate`、`frames`、`waitForFunction`、`waitForRequest`、`waitForResponse`、`reload`、`screenshot`、`newContext`、`setDefaultTimeout`、`version` |
| `platform/windows/retention-boundaries.cjs` | 直接 `chromium.launch` | `goto`、`newPage`、`locator`、`route`、`waitForFunction`、`waitForResponse` |
| `platform/windows/table-click-ui.cjs` | 直接 `chromium.launch` | `goto`、`newPage`、`locator`、`frameLocator`、`evaluate`、`addInitScript`、`screenshot`、`waitForTimeout`、`mouse` |
| `platform/windows/text-field-ui.cjs` | 直接 `chromium.launch` | `goto`、`newPage`、`locator`、`evaluate`、`reload`、`context` |
| `platform/windows/workspace-attempt-history.cjs` | 直接 `chromium.launch` | `goto`、`newPage`、`locator`、`evaluate`、`addInitScript`、`waitForFunction`、`waitForResponse`、`route`、`screenshot`、`evaluateHandle`、`version`、`keyboard` |

### 经旧 `openPreview` 间接使用 Puppeteer（28）

这些文件不直接写引擎，浏览器由 `support/browser/browser-fixture.mjs` 的 `openPreview` 启动。迁移时改导入口即可，页面 API 仍要按 Playwright 语义调整。

| 文件 | 用到的主要页面 API |
| --- | --- |
| `integration/application/plugin-tools/mika-settings-contract.mjs` | `goto`、`evaluate`、`evaluateOnNewDocument`、`waitForFunction`、`waitForSelector`、`$`、`$eval`、`click`、`type`、`tap`、`setViewport`、`screenshot`、`emulateMediaFeatures`、`setDefaultTimeout`、`setDefaultNavigationTimeout`、`version` |
| `platform/android/android-update-editors.mjs` | `goto`、`evaluate`、`evaluateOnNewDocument`、`waitForFunction`、`waitForSelector`、`$eval`、`click`、`reload` |
| `platform/android/android-update-feedback.mjs` | `goto`、`evaluate`、`evaluateOnNewDocument`、`waitForFunction`、`waitForSelector`、`$eval`、`click`、`setViewport`、`setUserAgent`、`screenshot`、`mainFrame` |
| `platform/windows/windows-microphones-contract.mjs` | `goto`、`evaluate`、`evaluateOnNewDocument`、`waitForFunction`、`waitForSelector`、`$eval`、`click`、`select` |
| `plugin/standard/settings/shared-model-settings-ui.mjs` | `goto`、`evaluate`、`evaluateOnNewDocument`、`waitForFunction`、`waitForSelector`、`$`、`$eval`、`$$eval`、`click`、`select`、`setViewport`、`screenshot`、`addScriptTag` |
| `plugin/standard/tasks/question-inbox-contract.mjs` | `goto`、`evaluate`、`evaluateOnNewDocument`、`evaluateHandle`、`waitForFunction`、`waitForSelector`、`$`、`$$`、`$eval`、`$$eval`、`click`、`focus`、`select`、`setViewport`、`screenshot`、`addStyleTag`、`emulateMediaFeatures`、`setDefaultTimeout`、`isClosed`、`dispose`、`asElement` |
| `plugin/standard/ui/accessibility-contract.mjs` | `goto`、`evaluate`、`evaluateOnNewDocument`、`waitForFunction`、`waitForSelector`、`$eval`、`setViewport`、`screenshot`、`addScriptTag`、`emulateMediaFeatures`、`setDefaultTimeout`、`setDefaultNavigationTimeout`、`version` |
| `plugin/standard/ui/account-ui-contract.mjs` | `goto`、`evaluate`、`evaluateOnNewDocument`、`waitForFunction`、`waitForSelector`、`$eval`、`click`、`setViewport` |
| `plugin/standard/ui/chat-attachments.test.mjs` | `goto`、`evaluate`、`evaluateOnNewDocument`、`waitForFunction`、`$`、`$$eval`、`click` |
| `plugin/standard/ui/chat-composer-contract.mjs` | `goto`、`evaluate`、`evaluateOnNewDocument`、`waitForSelector`、`$eval`、`click`、`reload`、`setViewport`、`screenshot`、`version`、`isClosed` |
| `plugin/standard/ui/chat-diagnostics-contract.mjs` | `goto`、`evaluate`、`evaluateOnNewDocument`、`waitForFunction`、`$eval`、`reload`、`setViewport`、`createCDPSession`、`newPage`、`on`、`once` |
| `plugin/standard/ui/chat-history-images.mjs` | `goto`、`evaluate`、`evaluateOnNewDocument`、`waitForFunction`、`createBrowserContext`、`newPage`、`setViewport`、`setRequestInterception`、`on` |
| `plugin/standard/ui/chat-input-performance-contract.mjs` | `goto`、`evaluate`、`evaluateOnNewDocument`、`waitForFunction`、`waitForSelector`、`$eval`、`click`、`reload`、`setViewport`、`createCDPSession`、`version` |
| `plugin/standard/ui/chat-resilience-contract.mjs` | `goto`、`evaluate`、`waitForFunction`、`$eval`、`click`、`screenshot`、`version`、`isClosed` |
| `plugin/standard/ui/chat-stream-recovery.test.mjs` | `goto`、`evaluate`、`evaluateOnNewDocument`、`waitForFunction`、`setViewport`、`addScriptTag` |
| `plugin/standard/ui/contracts/host-payload.test.mjs` | `goto`、`evaluate`、`evaluateOnNewDocument`、`setViewport` |
| `plugin/standard/ui/design-regression.mjs` | `goto`、`evaluate`、`evaluateOnNewDocument`、`waitForSelector`、`$eval`、`click`、`type`、`tap`、`setViewport`、`screenshot`、`addStyleTag`、`emulateMediaFeatures`、`setDefaultTimeout`、`setDefaultNavigationTimeout`、`version` |
| `plugin/standard/ui/markdown-rendering.test.mjs` | `goto`、`evaluate`、`evaluateOnNewDocument`、`waitForFunction`、`newPage`、`setViewport` |
| `plugin/standard/ui/optional-model-setup-contract.mjs` | `goto`、`evaluate`、`evaluateOnNewDocument`、`waitForFunction`、`waitForSelector`、`$`、`$eval`、`click`、`type`、`setViewport` |
| `plugin/standard/ui/phone-workspaces-contract.mjs` | `goto`、`evaluate`、`evaluateOnNewDocument`、`waitForFunction`、`waitForSelector`、`$`、`$eval`、`click`、`tap`、`select`、`setViewport`、`emulateMediaFeatures`、`setDefaultTimeout` |
| `plugin/standard/ui/plugin-pages-contract.mjs` | `goto`、`evaluate`、`evaluateOnNewDocument`、`evaluateHandle`、`waitForFunction`、`waitForSelector`、`$eval`、`$$eval`、`click`、`select`、`setViewport`、`screenshot`、`addScriptTag`、`content`、`emulateMediaFeatures`、`setDefaultTimeout`、`version`、`dispose`、`asElement` |
| `plugin/standard/ui/refactor-check.mjs` | `goto`、`evaluate`、`evaluateOnNewDocument`、`waitForFunction`、`setViewport`、`addStyleTag`、`on` |
| `plugin/standard/ui/run.js` | `goto`、`evaluate`、`evaluateOnNewDocument`、`waitForSelector`、`click`、`type`、`setViewport`、`screenshot`、`on` |
| `plugin/standard/ui/speech-message-menu.test.mjs` | `goto`、`evaluate`、`evaluateOnNewDocument`、`waitForFunction`、`waitForSelector`、`$eval`、`click`、`setViewport`、`setDefaultTimeout` |
| `plugin/standard/ui/superagent-management-contract.mjs` | `goto`、`evaluate`、`evaluateOnNewDocument`、`waitForFunction`、`waitForSelector`、`$`、`$eval`、`$$eval`、`click`、`locator`、`setViewport`、`screenshot`、`emulateMediaFeatures`、`setDefaultTimeout` |
| `plugin/standard/ui/superagent-workspace-contract.mjs` | `goto`、`evaluate`、`evaluateOnNewDocument`、`waitForFunction`、`waitForSelector`、`$`、`$eval`、`$$eval`、`click`、`focus`、`select`、`locator`、`setViewport`、`screenshot`、`emulateMediaFeatures`、`createCDPSession`、`setDefaultTimeout`、`checkVisibility`、`contains` |
| `plugin/standard/ui/workspace-originals-contract.mjs` | `goto`、`evaluate`、`waitForFunction`、`waitForSelector`、`$eval`、`$$eval`、`setContent`、`setDefaultTimeout`、`addScriptTag` |
| `support/browser/card-write-fixture.test.mjs` | `goto`、`evaluate`、`evaluateOnNewDocument`、`waitForFunction`、`waitForSelector`、`click`、`reload` |

### 已迁移到新 Playwright 夹具（1）

| 文件 | 启动方式 | 用到的主要 API |
| --- | --- | --- |
| `plugin/standard/ui/card-directory-folding.mjs` | `playwright-fixture.mjs` 的 `openPreview` | `goto`、`newPage`、`evaluate`、`addInitScript`、`waitForFunction`；新 `newPage` 的 context 选项设置移动端视口 |

## 两套 API 对照（只列本仓库实际用到）

| 用途 | Puppeteer 写法 | Playwright 写法 | 迁移注意 |
| --- | --- | --- | --- |
| 启动 | `puppeteer.launch({executablePath, headless:true})` | `chromium.launch({executablePath, headless:true})` | 同一系统 Chrome 路径，继续读 `CHROME_PATH` / `REDUCTION_TEST_BROWSER` |
| 新建隔离上下文 | `browser.createBrowserContext()` | `browser.newContext(options)` | Playwright 的设备/UA/viewport 在 context 上定 |
| 新页面 | `context.newPage()` | `context.newPage()` | 相同 |
| 导航 | `page.goto(url, {waitUntil:'networkidle0'})` | `page.goto(url, {waitUntil:'networkidle'})` | `networkidle0` 没有同名值，必须改成 `networkidle` |
| 页面脚本 | `page.evaluate(fn, a, b)` | `page.evaluate(fn, arg)` | Playwright 只传一个参数，多个值要包成对象/数组 |
| 新文档脚本 | `page.evaluateOnNewDocument(fn, a, b)` | `page.addInitScript(fn, arg)` | 单参数；`addInitScript` 同样在每次导航前执行 |
| 等待函数 | `page.waitForFunction(fn, opts, ...args)` | `page.waitForFunction(fn, arg, opts)` | 参数顺序不同，多参数要包起来 |
| 等待选择器 | `page.waitForSelector(sel, {visible:true})` | `page.waitForSelector(sel, {state:'visible'})` | Playwright 默认就是 `visible`，Puppeteer 默认只要求存在 |
| 查询 | `page.$(sel)`、`page.$$(sel)` | `page.$(sel)`、`page.$$(sel)` | Playwright 对应方法可用，返回 ElementHandle |
| 查询并执行 | `page.$eval`、`page.$$eval` | `page.$eval`、`page.$$eval` | 名称相同，但 Playwright 的 `$eval` 不用传额外参数时更常见 |
| 点击/输入 | `page.click`、`page.type`、`page.tap` | `page.click`、`page.fill`/`page.type`、`page.tap` | `fill` 会先清空，`type` 保留逐字输入语义 |
| 键盘/鼠标 | `page.keyboard`、`page.mouse` | `page.keyboard`、`page.mouse` | 相同 |
| 选择下拉 | `page.select(sel, value)` | `page.selectOption(sel, value)` | Playwright 方法名是 `selectOption` |
| 重载 | `page.reload({waitUntil:'load'})` | `page.reload({waitUntil:'load'})` | 相同 |
| 视口/设备 | `page.setViewport({width,height,deviceScaleFactor,isMobile,hasTouch})` | `browser.newContext({viewport,deviceScaleFactor,isMobile,hasTouch})` | Playwright 只能在建 context 时给 `isMobile`/`hasTouch`；页面级只有 `setViewportSize` |
| UA | `page.setUserAgent(ua)` | `browser.newContext({userAgent})` | Playwright 页面级没有 `setUserAgent` |
| 请求拦截 | `page.setRequestInterception(true)` + `page.on('request')` | `page.route('**/*', handler)` | handler 里 `route.continue()` / `route.abort()` |
| 响应错误 | `page.on('response', r => r.status())` | `page.on('response', r => r.status())` | 相同 |
| 页面异常 | `page.on('pageerror', e => e.message)` | `page.on('pageerror', e => e.message)` | 相同 |
| console | `page.on('console', m => m.text())` | `page.on('console', m => m.text())` | 相同 |
| 截图 | `page.screenshot()` | `page.screenshot()` | 相同 |
| 注入脚本/样式 | `page.addScriptTag`、`page.addStyleTag` | `page.addScriptTag`、`page.addStyleTag` | 相同 |
| 媒体模拟 | `page.emulateMediaFeatures([{name,value}])` | `page.emulateMedia({colorScheme, reducedMotion, forcedColors})` | Playwright 用固定字段对象，不再接受任意 feature 数组 |
| 直接设内容 | `page.setContent(html)` | `page.setContent(html)` | 相同 |
| 默认超时 | `page.setDefaultTimeout(ms)`、`page.setDefaultNavigationTimeout(ms)` | `page.setDefaultTimeout(ms)`、`page.setDefaultNavigationTimeout(ms)` | 相同 |
| 等待事件/响应 | `page.waitForResponse`、`page.waitForRequest` | `page.waitForResponse`、`page.waitForRequest` | 相同 |
| CDP | `page.createCDPSession()` | `context.newCDPSession(page)` | 句柄从 page 移到 context |
| 关闭判断 | `page.isClosed()` | `page.isClosed()` | 相同 |
| 版本 | `browser.version()` | `browser.version()` | 相同 |
| 离线 | `page.setOfflineMode(true)` | `context.setOffline(true)` | 状态在 context |
| 默认上下文 | `browser.defaultBrowserContext()` | `browser.contexts()[0]` | Playwright 不单独暴露默认 context |
| 定位器 | 无内置等价物 | `page.locator`、`page.getByRole`、`page.getByText`、`page.frameLocator` | 已用 Playwright 的文件可继续用；Puppeteer 侧需手写选择器 |
| 固定等待 | `page.waitForTimeout(ms)` | `page.waitForTimeout(ms)` | 都存在，但不是推荐等待方式 |

## 迁移批次建议

原则：先迁共享入口，再按“共用同一套页面初始化/夹具”的检查成组迁移。旧夹具在全部迁完前保留，因此不同组可以并行推进，不必一次性全量切换。

1. **批次 0（本任务已完成）**：抽取 `support/browser/preview-server.mjs`，新建 `playwright-fixture.mjs` 与自测；迁移 `plugin/standard/ui/card-directory-folding.mjs`。这一步验证静态服务、设备上下文、路由拦截和关闭语义。
2. **批次 1：夹具自测与 CARD 写事务组**。`support/browser/card-write-fixture.test.mjs` 与折叠检查共用 `installPreviewCardWrites` 和预览页初始化，建议紧随折叠检查迁移，先确认 `addInitScript` 多脚本顺序和 `reload` 行为。
3. **批次 2：聊天输入与流式组**。`chat-composer-contract.mjs`、`chat-diagnostics-contract.mjs`、`chat-history-images.mjs`、`chat-input-performance-contract.mjs`、`chat-resilience-contract.mjs`、`chat-stream-recovery.test.mjs`、`chat-attachments.test.mjs`、`markdown-rendering.test.mjs`、`speech-message-menu.test.mjs` 共用聊天页初始化、输入框等待和 CDP/路由用法，必须一起迁；否则同一套等待辅助函数会在两种引擎间漂移。
4. **批次 3：CARD/设置契约组**。`accessibility-contract.mjs`、`account-ui-contract.mjs`、`optional-model-setup-contract.mjs`、`phone-workspaces-contract.mjs`、`plugin-pages-contract.mjs`、`workspace-originals-contract.mjs`、`shared-model-settings-ui.mjs`、`question-inbox-contract.mjs` 共用 `previewSettings`、`installPreviewCardWrites` 和移动端视口；迁移时统一替换 `setViewport`/`evaluateOnNewDocument`。
5. **批次 4：性能与设备模拟组**。`performance-browser.mjs`、`phone-ui-performance.mjs`、`chat-input-performance-contract.mjs` 共用 `setUserAgent`、`setCacheEnabled`、`createCDPSession` 和性能探针；这三者必须一起迁，并在同一批核对 CDP 会话归属和缓存策略。
6. **批次 5：视觉与入口组**。`design-regression.mjs`、`run.js`、`refactor-check.mjs` 共用桌面/手机视口、`desktop.css` 注入和截图基准；一起迁，先核对截图尺寸和 `emulateMedia` 字段。
7. **批次 6：跨端契约组**。`android-update-editors.mjs`、`android-update-feedback.mjs`、`windows-microphones-contract.mjs`、`mika-settings-contract.mjs` 都通过 `openPreview` 驱动宿主桥接；它们可以独立于聊天组迁移，但彼此共用 Android/Windows 桥接夹具，建议同批。
8. **批次 7：直接 Puppeteer、自建启动的检查**。按功能分为：卡片（`card-lifecycle-ui`、`pet-reply-theme`、`saved-api-ui`、`task-result-delivery`）、手机（`desktop-phone-qr-contract`、`phone-connection-contract`、`phone-invitation-host`、`phone-invitation-reopen`）、角色/工具/文档（`role-model-ui`、`tool-plugins-ui`、`source-documents-ui`、`synced-providers`、`workspace-preview-parity`、`frontend-journey`）、视线/相机（`gaze-webgazer`、`camera-debug`）、聊天恢复（`chat-stream-recovery`）。这些文件没有共享夹具，可逐个小批迁移；优先改直连 `openPreview`，能一次消掉重复的静态服务与启动参数。
9. **批次 8：已用 Playwright、自建启动的检查**。`integration/application/plugin-tools/github-feedback-card.cjs` 与 `platform/windows/card-*`、`chat-scroll-ui`、`directory-overrides`、`dock-workspace-ui`、`markdown-drop-host`、`order-paper-ui`、`pane-drag-ui`、`prompt-card-ui`、`question-card-answer`、`retention-boundaries`、`table-click-ui`、`text-field-ui`、`workspace-attempt-history` 已是目标引擎，不需要换 API，只需按功能组逐步改用 `playwright-fixture` 以复用静态服务和错误收集；可与批次 7 交错进行。
