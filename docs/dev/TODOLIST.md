# Reduction 实现待办

用户从 Assistant 发出「调研 Orca 这个 AI workflow 项目」后，消息进入指定工作区。该工作区的 SuperAgent Engine 接单，执行者用获准工具核对公开资料，由子 Agent 写出有出处的完整报告。报告和语音摘要回到发出请求的对话，手机端也能读到原文和当前工单状态。

本清单覆盖 Kotlin SuperAgent、独立 DSH 运行时接入、模块与平台边界、Android 本地开发，以及候选验收和发版。Kotlin 行为对照固定上游 `deepseek-ai/dsh-superagent-prototype@8c32a9dc5d72c033816c6a8110b37f40cf94fba4`。每个工作区一个活跃 Engine。Assistant 负责原消息和语音回传，模型模块复用 Reduction 模型接口，工具模块复用卡片、授权和原生能力，诊断模块记录运行证据。保留现有卡片、个人库、设置、聊天与配对。旧任务语义和旧读取入口按既定要求退出。 [固定上游](https://github.com/deepseek-ai/dsh-superagent-prototype/tree/8c32a9dc5d72c033816c6a8110b37f40cf94fba4)

每项验收记录源码提交或冻结摘要、平台、运行入口、预期与实际结果、回执位置。只有对应证据齐备才勾选。出现缺陷，从实际派工找到第一条偏离的状态边，对照固定的上游实现，补复现后修正。若上游行为和现有宿主接口有冲突，记录双方证据及需决策的边界。

## 1. Kotlin SuperAgent 与真实 Orca

- [x] **SA-01 工作区生命周期。** 对照上游任务、Ticket、派工、并发、订阅、反馈、重试、停止、恢复、存储和状态展示。用同一输入序列比对原生记录及产出，核对两个工作区同时运行、授权变更、重新打开和停止后晚到回执。 固定上游 8c32a9d 的 20 个场景共 160 步与基准逐步匹配，Windows 原生 Kotlin/JDBC 运行同一摘要的语料，191 项测试通过。Windows 宿主独立回归通过 6 项。回执见 `sa01-core-current/reference-run.json`、`sa01-core-current/kotlin-3/junit.json` 和 `sa01-core-current/host-lifecycle.xml`。
  - Windows 桌面入口额外覆盖 WL01–WL05。两个 Worker 同时运行，甲收回写权限后旧授权请求被拒，停止时模型实际尝试发送的晚到报告被丢弃，乙完成并只写回一次。重开读回两个 Ticket 的原有身份。固定上游复测 22 项、Kotlin 核心 36 项及运行时 327 项均通过。源码冻结摘要 `7982f1ef6205`，回执见 `sa01-lifecycle-20261202/parallel-model.json`。
- [ ] **SA-02 Assistant 路由和原件。** 从桌面对话、语音和手机配对入口发出原消息。核对显式目标、个人卡片默认 `personal`、授权目录的只读或读写、消息身份和原件摘要。目录按授权轻量开放，显式附件以不可变原件进入 Ticket，回归大目录启动和已移除的旧读取入口。
- [ ] **SA-03 Ticket 准备与执行。** 验证每 Ticket 独立目录、可选首次 prepare、重试复用和自动识别或初始化授权范围内的 Git。大项目核验记录实际文件访问量、启动延迟和凭据拒绝。Windows 真机确认 Shell 启动、授予的读写、断网和停止时本次进程树实际退出。用无 Windows 程序与盘符的环境验证 Linux/WSL 路径。
  - Windows 桌面经 WSL 通道的完整派工复验通过，原件字节一致且只执行一次。目录校验用文件系统身份识别路径别名，真实私有目录重叠和原件写入请求在启动前被拒绝。启动诊断与进程退出共 7 项回归通过。无 Windows 程序和盘符的 Linux 探针核对了 Git 准备、Shell 文件读写与 CARD 请求。Windows AppContainer 普通 Shell 的子进程和管道仍待验收。回执汇总见 `sa03-shell-20261202/shell-behavior-summary.json`。
- [ ] **SA-04 模型与工具。** 接入现有模型服务和可授权工具。实测角色工具清单、实际联网检索、至少两个子 Agent 并发产生有效工具回执。验证只读、撤权、禁止重放副作用及失败后的重新派工。在渠道准备中按现有门禁核对真实 DeepSeek HTTP 并发。
- [ ] **SA-05 原对话交付。** 核对原始消息、触发记录、Ticket、Assignment、报告原文和语音摘要的身份。桌面与手机能打开完整报告。测试重启后回执和摘要持久、失败补送、重复确认及错误配对拒绝。
- [x] **SA-06 真实 Orca 验收。** 从正式产品入口在同一冻结预览提交新的调研需求。保存公开来源链接、派工和子 Agent 写作回执、完整报告、进程退出证据与原对话实读结果。记录实际模型和平台。固定资料的 Orca 发布回归继续每版执行，真实联网验收另附实测证据。
  - R6 在隔离 Windows 冻结预览使用真实 `deepseek-flash`。工单 `27638c92f4e8534ecc3b4bf420570734` 的两个子代理均已回稿，撰稿者独立核对了两份固定提交 README，Shell 进程树退出已核验。原对话收到 1615 字交付和独立口语摘要，正文缺少来源链接，13063 字节的完整稿保存在工单文件。首轮交付门槛未通过，详见 `sa06-orca-live-20261202/preview-8549a75c/delivery-audit.json` 和 `verified.json`。
  - R7 在 Windows 隔离预览（冻结标识 `aba86633fc1b`，Shell 经 WSL）从原对话提交工单 `136135627e21b680ff4c6e84c557b9aa`。两名子代理均独立读源并回稿，原对话读回带两份固定提交来源的完整报告（6770 字节）和单独的口语摘要。实际 `deepseek-flash` 有 32 次 HTTP 200 且响应结束，两条 Shell 退出回执所列的 6 个进程均已退出。报告、派工与读源回执、进程退出和原对话读回见 `sa06-orca-live-20261202/preview-b5d382a3/verified.json`。

## 2. DSH + Playwright

Reduction 由 `TaskHarness` 选择 Kotlin `superagent` 或外部 `dsh`。`DshHarness` 通过本机认证 RPC 连接 DSH / Node。DSH 负责生命周期和工具声明，`dsh-superagent` 负责工作区运行。Playwright 通过 DSH profile 托管的 stdio MCP 子进程提供，工具仅进入执行者的 Session。 [Playwright MCP 上游](https://github.com/microsoft/playwright-mcp)

DSH-01 的接入点、状态图及待验证的原生启动限制见 [DSH Harness 接入契约](../plugin/harness/dsh-bridge.md)。

- [ ] **DSH-01 独立桥。** 在独立 harness 模块实现 `TaskHarness` 并登记 provider。定义进程启动、就绪、协议版本、本机认证、超时、取消、断线重连和关闭语义。只经 RPC 提交已保存的原消息及授权引用、查询 Ticket/Attention/Result 并领取回执。验证错误认证、重复提交与丢失回执，确认独立状态目录和经 RPC 重启恢复。检查源码依赖，Kotlin 只包含 RPC 和生命周期，DSH SQLite 由 Node 进程持有。
- [x] **DSH-02 确定 MCP 接法。** DSH `0.2.1-alpha.2` 支持按 Session 注册工具。`reduction-playwright` TypeScript profile 在 Worker 预执行阶段注册工具，启动锁定的 `@playwright/mcp@0.0.86` stdio 服务，转发工具并回收进程。Windows 和 WSL 已实测真实 DSH Session 注册及 MCP 调用，Kotlin SuperAgent core 保持独立。
- [x] **DSH-03 工具暴露与权限。** worker preset 声明 `browser_snapshot`、`browser_navigate`、`browser_click`、`browser_type`、`browser_press_key`、`browser_wait_for` 所需能力。工具名以锁定版本的 `tools/list` 为准，逐一核对。验证 main Session、Assistant、禁用工具的 Worker 均无法列出或直接调用浏览器工具。沿用工作区授权、目标地址和文件范围约束，网页内容作为外部数据处理。
  - Windows 和 WSL 的真实 DSH Session 均读回授权 Worker 的六项工具。主控、Assistant 和禁用的 Worker 工具清单为空，直接调用返回 `UNKNOWN_TOOL`。实际 MCP 验证来源和文件输出范围，网页结果标记为外部数据。Windows 桌面设置回归核对 64 个来源保存并启动、无效来源拒绝、关闭联网后旧授权拒绝及清除后读回。状态图回执为 `dsh-rpc/desktop-browser-settings-20261202/browser-grants-model.json`。
- [x] **DSH-04 Assignment 浏览器隔离。** 每个 Assignment 拥有独立、默认临时的 browser context。两个 Ticket 和同 Ticket 的不同 Assignment 不共享 Cookie、localStorage 或登录态。重试开新上下文，Assignment 终止和 Ticket 结束回收各自资源，宿主重启或授权撤销后清理遗留进程。用真实 MCP 进程读回隔离证据，覆盖正常完成、超时、取消和崩溃。优先系统 Chrome/Edge，平台安装包不强带第二份 Chromium。
  - `tests/plugin/harness/dsh/browser/browser-profile.test.mjs` 在 Windows 与 WSL 各通过 4 项。用真实 DSH Session、受控 Ticket、实际 MCP 与系统浏览器核对存储隔离、越界跳转、撤权、重试、取消、超时及崩溃后整个受管进程树退出。真实任务端到端在 DSH-05 单独验收。本机日志为 `dsh-rpc/browser-contract-verified-windows.log` 和 `dsh-rpc/browser-contract-verified-wsl.log`。
- [ ] **DSH-05 端到端。** 通过 DshHarness 从 Assistant 提交公开资料任务，验证 Worker 使用 MCP 查阅指定来源，产出报告回到同一对话。测试两种 harness 的选择、恢复及结果互不串写。首批范围为浏览器工具，Windows UIA 与 Android Accessibility 留待单独需求。
  - Windows 冻结源码运行 `TaskHarnessSwitchTest` 通过。真实 Assistant 派工回执显示 `received=stored`、`configured=false` 和 `setupProblem.code=repositoryUnset`，当前上游要求 GitHub 仓库和可推送账号。真实 Worker 派工、获准来源上的实际研究及同一对话交付仍待验证。本机回执位于 `dsh-rpc/readiness-desktop-20261202`。

## 3. 模块和平台边界

预览中的 `app:superagent`、`app:workspace-tools`、Legacy core/node/host 和 CARD tools/privacy 拆分是已有工作。以当前主树、预览树和候选的模块依赖图为准复核，按文件归属和实际依赖验收。

- [ ] **MOD-01 迁移与宿主拆分。** 核对两树中 `agent-company/jvm` 剩余文件。SuperAgent 宿主归 SuperAgent，CARD 工具归 CARD，Chief、Staff 和管理归 Legacy。将 `app/superagent` 适配包调整为 `com.mindtravel.reduction.app.superagent`，按工作区生命周期、工具绑定、卡片/工作区策略、Shell/子代理和诊断拆分。
- [ ] **MOD-02 交付与原生绑定。** 按协议、持久化、设备授权、确认与重放职责拆分 ConversationDelivery，明确 Shell jobs 和 Children 的宿主/原生绑定。测试完整报告、语音摘要、停止和重启在现有入口仍按合同工作。
- [ ] **MOD-03 依赖方向。** 清除 Legacy node → `app:assembly`、Legacy host → `app:workspace-tools`、标准 Chat → `app:assembly` 等反向依赖。将共享契约移至正确的 runtime/API 或能力所有者。拆分 workspace、CARD 与 integrations，SuperAgent 只装配其使用的工具。用 Gradle 依赖边、provider 注册和现有回归证明边界。
- [ ] **MOD-04 平台编译边界。** 把 Windows 与 Linux/WSL 的执行器、进程、文件系统和启动适配放进各自的平台模块。通用功能归其共享模块。Windows 构建和运行在没有 WSL 的环境验证，Linux/WSL 构建和运行在看不到 Windows 程序的环境验证。Android 和 Apple 分别核对平台依赖与可用的宿主验证环境，记录真实运行、编译或待验证的范围。
- [ ] **MOD-05 待答事实源。** 检查 AssistantQuestionStore、历史 WorkOrders 与 SuperAgent Attention 的实际使用。对同一待答事项确立一个权威状态，手机列表从授权视图读取。覆盖回复、重复、归档、撤权、重启，与原对话恢复。需要迁移待答数据时先列出映射和读回证据。

## 4. 本地开发、预览与发版

- [x] **DEV-01 分支与文档。** Android debug 构建、设备选择、配对联调与交接规范已写入中英文开发说明。本地三条旧发布分支已清理，原工作树固定在原提交，远端原有分支和提交已比对。
- [x] **DEV-02 Android 原生本机验证。** Windows 冻结快照通过 debug 单测、lint 和组装，独立测试模拟器 ReductionDev02（emulator-5588）安装同一 APK（SHA-256 `c01c71e81fd7f0f93a19e5d6b597dd2da15300471573b1b7e2c3bf4bd3c52d40`）。冷启动 2276 ms，WebView 124 通过缩放和卡片编辑回读。AudioRecord 从唤醒切到会话时只使用一个录音器。加密配对、双向原件、断线补送和重启去重均已验证。测试模拟器已关闭。回执在本机验收目录 `android-dev-verification-20261202` 的 `android-verified.json` 和 `device-5588/summary.json`。 [本地 Android 规范](DEVELOPMENT.md#本地-android-开发)
- [ ] **DEV-03 固定预览。** 沿用统一入口与 `127.0.0.1:18881`，记录源码身份。核对同一窗口的前端热刷新、原生构建后同端口更新、构建失败保留上次可用版本、保留原预览数据及工作区隔离。
- [ ] **DEV-04 审核与推送。** 短期任务按可独立验证的提交推送。纯移动、行为修复、发版工具分别可审。同一个文件由单一负责人修改，集成候选每次刷新前像并验证并行的主树改动。原有远端分支按用户指定的范围维护。每次推送检查提交内容、目标引用和远端回读。
- [ ] **DEV-05 异步候选与发版。** 预览验收同一源码候选后再进入集成。用现有 `internal`、`prepare`、`promote` 入口，沿用同一候选摘要、真实 Orca/并发回执及渠道规则。下一批开发在独立工作树继续。正式渠道切换按用户授权执行。 [标准发版流程](release-workflow.md)
- [ ] **DEV-06 UI 与底层状态对照。** 先为受影响的界面列出状态图和稳定边编号，再按实际交互编写会失败的回归，随后实现并复跑。为每条边记录用户动作、宿主命令、权威状态或持久化回执，以及应出现的文案、控件可用性和最终页面。首批覆盖工作区列表和派工、运行与停止、失败重试与恢复、待答和完整结果、设置保存与重开。至少有一次回归从真实界面操作到宿主读回，核对正常、失败、迟到响应和重开。桌面浏览器与 Android WebView 沿用同一行为合同，按各端能力验证布局、键盘和无障碍表现。 [测试目录约定](checks/test-layout.md) · [状态机测试套件](../../dev/checks/support/model/README.md)
  - Windows 冻结桌面宿主的 W01–W09 已逐边比对 SQLite。停止和恢复使用宿主发出的工作区授权。W08 记录停止请求与随后确认的执行结束，执行代数只递增一次。另有桌面真实浏览器回执覆盖列表、迟到响应、撤权和重开，Android 15 WebView 回执覆盖设置页键盘导航、无障碍角色、草稿保留、过期保存和放弃草稿。见 `dev06-ui-20261202/lifecycle-host-final.json`、`native-workspace.json` 与 `android/webview.json`。手机配对工单的完整界面链路继续验收。
  - Android 15 模拟器用当前手机收件实现复验 FR02。同一合成 Source 交付重复接收只出现一条对话记录，冷启动仍读到相同的 6659 字符正文与独立口语摘要，WebView 及无障碍树均读到报告首尾。安装 APK 与三阶段回执见 `dev06-ui-20261202/android-complete-r4/full-report-verified.json`。待答夹具在 WebView 初始化时超时，真实的手机配对、待答和工单控制链路继续验收。
- [ ] **DEV-07 设置页统一管理配置。** 盘点所有用户可编辑的持久配置，逐项记录归属页、适用平台、作用域、权威设置接口和旧入口。将入口按用途归到现有设置页，包括模型、工具和 Harness、工作区权限、配对、界面与语音以及更新相关配置。其它页面需要引导时直接打开目标设置位置。以清单逐项验收查找、校验、保存、撤销、重开读回和两端同步。测试角色权限、密钥掩码和旧配置升级，保留既有数据与设置值。 [插件与设置页](../plugin/standard/settings/plugin-pages.md)
- [ ] **DEV-08 固定发布环境。** 在既有发布机上固定入口、执行环境及回执目录。每次发布从待验源码生成独立冻结候选，然后在后台运行所需阶段。以候选摘要记录阶段、原进程、日志、退出码、制品摘要及验收回执，换会话可查回状态并恢复同一候选。实测再次提交同一阶段、构建期间继续开发、模拟中断后恢复和冻结件不变；用现有发布流程验证，公开切换依旧需要对应授权。 [标准发版流程](release-workflow.md)
- [x] **DEV-09 电脑上的手机模拟测试与 Mika。** 独立 Android 15 模拟器的冷启动复跑已核对设备身份与 APK 摘要。Reduction 通过实际工具注册表和 Mika 完成打开应用、输入并保存、重开读回和应用内返回。取消、停用插件与设备离线都读回了预期状态。 [模拟器入口](../../dev/checks/platform/android/android-debug.md#mika-模拟器验收)
- [x] **DEV-10 OpenCode 与 Hermes。** 用开发版的 DeepSeek 配置分别运行真实 OpenCode 和 Hermes。用隔离目录和普通文本任务验证模型响应、获准文件读取和结果回到调用入口。每个插件分别记录版本、模型、目标服务、工具调用和终态。测试插件关闭或凭据不可用时的明确反馈，覆盖已有 OpenCode 会话的独立性。 OpenCode 1.19.5 从 Reduction 调用入口、Hermes v0.23.5 从独立开发 CLI 使用 `deepseek-flash` 完成授权文件读取、回传及会话续接。缺少凭据和停用工具的回执见 `dev10-11-20261202-025837/summary.json`。Windows 冻结源码复验确认 OpenCode 停用时终止运行，工单计数为零，回执见 `prompt-migration-20261202/opencode-entry-post-layout.log`。 [OpenCode Harness](../plugin/harness/opencode.md)
- [x] **DEV-11 开发版与发行版模型配置隔离。** 开发版从 OpenCode 当前使用的 DeepSeek 配置取得开发凭据，并在授权的开发进程内复用，包括模拟器联调、Mika 所用的模型和 Hermes。发行版继续使用各自已保存的设置。借助独立配置或进程内注入实现，密钥禁止进源码、提交、APK、日志及回执。使用不同的测试值验证各自读取、重开、缺失凭据时行为及不互相写入，再用真实开发凭据验证模型服务响应。
  - Windows 三项 JVM 回归覆盖开发凭据优先级、发行身份、缺失和双库重开，见 `prompt-migration-20261202/desktop-development-credential-precedence-replay.log`。同一隔离 Android 模拟器内，Reduction 应用首次启动与重开各完成一次 `deepseek-flash` 流式请求，解除回环绑定后读回已保存的配置。Mika 用同一 OpenCode 开发凭据读回 QA Notes 的标题和保存按钮。Android 两次与 Mika 九次请求均为 HTTP 200。设备回执及凭据扫描见 `dev10-11-20261202-025837` 下的 `android-deepseek-live-00b425a3/result.json`、`mika-deepseek-smoke-7b5893ac/result.json` 和 `live-credential-audit.json`，扫描命中为零。

## 5. Assistant 提示词版本与体验测试

- [ ] **PROMPT-01 提示词留版。** 先核对提示词卡片、`PromptLibrary` 和现有历史机制。按用途管理对话、派工、交付和语音摘要等提示词组。保留稳定的版本标识、正文摘要、上一个版本、变更说明及草稿、启用和归档状态。正式提示词由用户在原有卡片流程定稿。测试某一轮绑定固定版本、保存草稿、启用、重开读回和回滚，诊断记录本次实际使用的版本。
  - 语音摘要原文已逐字纳入 `PromptPack`，使用固定资源 ID `assistant/chief-delivery-summary`。隔离库回归核对草稿隔离、正式卡替换、重开读回、请求正文及 SHA-256 固定和回退随包资源。四条状态边回执为 `prompt-summary-resource-20261202/summary-prompt-model.json`。共享的草稿启用、历史选择和跨设备迁移仍待验收。
  - 个人库已保存按资源身份隔离的不可变正文、来源 `CardId`、选择修订、上次选择和变更说明。冻结源码覆盖 PV01–PV08，并以两个隔离库核对合并保留电脑选择、手机候选及关闭决定。回执位于 `prompt-personal-history-frozen-20261202/data-check.log`。
  - 已接入加密的提示词历史能力协商。双 SQLite 库验证 PX01–PX05，包括缺少能力时拒绝交换、丢失回执后重开重试、原件和候选读回、重复提交及关闭决定。旧目录继续用于没有提示词历史的库。回执位于 `prompt-history-exchange-verified-20261202/exchange-final-native.log`。
  - 卡片阅读页已接入提示词版本面板，Windows 与 Android 共用卡片启用、历史预览和回滚的宿主入口。隔离库覆盖 PC01–PC05，验证过期拒绝、改名和编辑后保留正式正文、重开读回、回滚及来源删除后暂停解析。浏览器验收覆盖配对手机只读入口。回执位于 `prompt-card-activation-20261202/card-prompt-verified-browser.log`。
  - 离线转换入口覆盖 PM01–PM03。通过旧库副本验证正式卡、待选候选和本机别名、Assistant 历史版本及关闭选择、附件与配对元数据。拒绝覆盖现有目标，重跑读回相同转换回执，原库字节保持一致。回执位于 `prompt-migration-20261202/prompt-migration-model.json`。
  - Android 开发版在隔离模拟器覆盖 PA01–PA04。使用同一临时调试签名从构建号 150 升级到 151，连续两次冷启动都读回相同的规划提示词、Assistant 补充提示词和原附件。待选提示词状态、旧配置文件及原库备份摘要均已核对。回执位于 `prompt-migration-20261202/prompt-migration-device-model.json`。真机实装仍待验收。
  - Windows 隔离安装覆盖 PW01–PW04。用旧包 1.0.158 和本地候选包 1.0.160 验证 `-MigratePrompts`。拒绝损坏的恢复检查点后，使用完好的检查点恢复旧程序和原库，保留候选编辑。再次安装读回同一提示词修订，原卡 ID、附件 ID 和原件摘要一致。回执位于 `prompt-migration-20261202/prompt-migration-cross-platform-model.json`。
- [ ] **PROMPT-02 语音摘要双版本体验。** 在同一份交付原文上比较当前提示词和改进草稿，保持模型及朗读设置一致。改进草稿在交付前检查用户只听一遍能否理解任务结果、关键事实、限制和需要采取的行动，删去寒暄和重复句。摘要只使用已核对事实，完整报告保持可打开。用完成、部分完成、失败和需要用户决定的样例验证；随机呈现两版音频，记录听众记住的事实、误解、漏项、听完耗时和选择。分别保留两版及回执，由用户决定启用哪一版。

## 执行顺序与负责人

| 负责人 | 实施项与交接 |
|---|---|
| 当前会话 | 负责 SA-01 至 SA-06 的业务行为和最终验收，牵头 DSH-01 至 DSH-05 的桥与真实任务、DEV-06/07 的行为与配置契约、DEV-10/11 的插件和开发凭据验证，以及 PROMPT-01/02 的草稿与体验流程。优先写独立 DSH 进程/RPC，再接 MCP、worker 工具、浏览器隔离。把真实 Orca 缺陷留在主验收线上并跟进。 |
| 另一个会话「评估项目采用 Rust 的选型」 | 先交接完整报告与语音恢复现有修复，再负责 MOD-01 至 MOD-03 的纯重构。交付前像、按职责拆分的补丁和回归。涉及验收行为的改动由当前会话接收后独立跟踪。 |
| Windows 原生执行子代理 | 负责 SA-03 和 MOD-04 的 Windows 执行证据，交接大目录 Git 检查、授权、取消和进程回收。 |
| Android / Linux 验证子代理 | 负责 DEV-02、DEV-09 与 MOD-04 的 Android、Mika、Linux/WSL 原生复验，按 DEV-06 验证 Android WebView 的真实状态回执。交接构建产物、工具链和设备结果。 |
| 集成候选子代理 | 负责 DEV-04 的冻结候选、模块依赖检查、服务发现、主树差异及审核索引，并核对 DEV-08 的发布环境、候选状态和恢复证据。用同一候选跑定向验证，报告未覆盖和失败。 |

DSH 新链路依次完成 DSH-01 至 DSH-05。可并行完成 Kotlin Orca 验收与候选审查。模块迁移以其独立回归接入集成。最终以真实 Orca 完整交付、上下游合同通过和各平台回执为准。
