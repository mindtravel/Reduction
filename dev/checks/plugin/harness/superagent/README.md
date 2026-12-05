# SuperAgent Kotlin 移植：评估和测试交接

用户说“分析这篇论文”，Assistant 把真实用户消息送入 Source。Engine 根据上游的 Policy、Eval 和 Decision 建立 Ticket；worker 使用现有模型、工具和卡片能力执行。用户随后补充重点，按上游 Subscription 规则送达已有工作。Assistant 把出站结果带回原对话，并生成语音摘要。

**实施方向：Kotlin 等价移植，以公开 SuperAgent 为准，不在架构上创新。** 适配范围为 Assistant（含语音）、模型、工具和日志；生产不引入 TypeScript 或 Node sidecar。

## 基准与计划修正

行为基准是 [deepseek-ai/dsh-superagent-prototype](https://github.com/deepseek-ai/dsh-superagent-prototype/tree/8c32a9dc5d72c033816c6a8110b37f40cf94fba4)，固定提交 `8c32a9dc5d72c033816c6a8110b37f40cf94fba4`。这是公开研究原型。知乎文章访问返回 403，未作为已读证据。阅读顺序是上游 [领域](https://github.com/deepseek-ai/dsh-superagent-prototype/blob/8c32a9dc5d72c033816c6a8110b37f40cf94fba4/docs/001-domain.md)、[执行](https://github.com/deepseek-ai/dsh-superagent-prototype/blob/8c32a9dc5d72c033816c6a8110b37f40cf94fba4/docs/003-execution.md)、[架构](https://github.com/deepseek-ai/dsh-superagent-prototype/blob/8c32a9dc5d72c033816c6a8110b37f40cf94fba4/docs/007-architecture.md)，再读对应 core 方法。

[原移植计划](../../../../../docs/plugin/harness/agent-company/superagent-kotlin-plan.md)保留了早期方案。以下差异按最终决定修正：

| 原计划条款 | 本次验收口径 |
| --- | --- |
| 单 Trigger 多 Ticket、parent/coordinator、依赖型 Ticket | 不实现；同一 Trigger 重复接受仍得到原 Ticket。独立接受的 Ticket 可以并发 |
| 多订阅者的反馈统一转协调 Ticket | 保留上游多对多 Subscription 和 handback 规则 |
| 所有 ready 均须 orchestrator 二次验收 | 保留上游完成规则；没有 follows 时 ready 直接完成，有 follows 时按上游 followsDone 规则结束或等待 |
| 删除 queued、核心加入 STALE/lease/deadline 状态机 | 保留上游 Assignment 与派生 Stage。宿主活性和动画问题在适配层验证，不能凭数据库 running 宣称真实执行 |
| 同时从空库启动并复用 ChiefTickets 状态存储 | 新核心只读写新的存储；复用工具、权限和执行原语，不能保留旧 ChiefOffice 调度及 recover 路径作为第二套状态真值 |

每工作区装配一个 Engine，orchestrator 接 Main Session/Assessor，worker 接 Executor。Gate、Mandate、Policy、角色端口和事务边界都属于移植内容，不能只移植 Ticket 字段。核心不依赖 Windows/Android 桥或界面。

保留卡片、卡片历史与权限、个人库、设置、聊天、配对和原生能力。未来切换须停用旧数据生产者、取得一致备份并核验，再停止加载旧任务数据。**当前已进入实现：核心、领域存储和类型化 SQLite 接口已落地；工作区运行组装及适配仍在继续，尚未切换真实任务数据。**

## 已交付的三层测试

| 层 | 文件 | 本次证据 |
| --- | --- | --- |
| 官方核心参考运行 | [reference-conformance.test.mjs](../../../../../tests/plugin/harness/superagent/core/reference-conformance.test.mjs)、[reference-lock.json](../../../../../tests/plugin/harness/superagent/core/reference-lock.json) | 真实运行外部固定源码，20 场景、160 步骤通过 |
| Kotlin 重放合同 | [SuperAgentCoreReplayContract.kt](../../../../../plugin/harness/superagent/core/testFixtures/SuperAgentCoreReplayContract.kt)、[golden](../../../../../plugin/harness/superagent/core/testFixtures/resources/superagent/upstream-conformance.json) | 已接真实 Kotlin Engine，内存和 SQLite 两套仓储分别通过 20 场景、160 步骤 |
| 当前 Assistant 边界 | [SuperAgentAssistantToolsTest.kt](../../../integration/superagent-runtime/test/SuperAgentAssistantToolsTest.kt) | 真实 AssistantTools、AssistantIngress、Engine 和 SQLite；模型不能伪造消息身份/actor，读卡授权有效且读卡不触发派工 |

SA-B01 使用真实 AssistantTools 和 ToolRegistry，外部 provider 仅记录调用；不声称 Ticket 已写库。SA-B02–SA-B05 由 SuperAgent 工具测试覆盖，验证模型不能伪造消息身份或 actor，获准读卡返回正文且不触发派工，未获准读卡不返回正文。后续还须验证真实 Source 的身份、幂等、工作区隔离和回原对话，包括语音入口；这些不能代替集成测试。

参考测试使用真实上游 Engine、MemoryRepositories、stage/retry 函数。Assessor/Executor/Outbox 仅记录端口调用，生命周期回调由步骤显式提供。日志是调用尝试，包括回滚前的尝试，不代表外部效果已经提交。SA-006 证明核心容纳两张同时 running 的 Assignment，不证明真实 worker slots 或进程物理并行。

## 状态变化与证据

下面沿用上游语义，编号对应脚本断言和 golden 场景；没有新增工单状态。每步保存真实返回或错误、仓储记录、派生状态和端口观察，失败可定位到“场景 ID / 步骤 / 方法 / 字段路径”。

| 场景 | 初态、事件和去向 | 区分结果的实际观察 |
| --- | --- | --- |
| SA-001 | 未接收 → receive → 已存；重放 → 原记录 | stored/duplicate、唯一 Trigger、规范化时间 |
| SA-002 | 已接受 → 再次 decide/reevaluate → 原 Ticket | 同一 Decision、单次 start、标题不改 |
| SA-003 | Eval 进行中 → 新消息到达 → 下一批；接受一批 → 一张 Ticket | 当前 Eval 数、pending、origin.triggerIds |
| SA-004 | 多 Thread 输入 → 主 Thread Eval，其他仅关联 | assessments、相关 Thread 无 pending |
| SA-005 | 已有 worker → 人类补充 → worker；另行 decide 被拒绝 | Input、workerDecides、Ticket 数不增 |
| SA-006 | 两个独立 Thread 各获接受 → 两个 running Assignment | 两个 Ticket、两次 start、各一个 running |
| SA-007 | blocked → 自动消息仍等待；人类回答 → working | undelivered、deliver、waitsForPerson |
| SA-008 | 无 follows → ready → completed | ended、Assignment ended、stop 调用 |
| SA-009 | 有开放 follows → ready → review；Source 关闭 → ended | follow.closed、Ticket outcome |
| SA-010 | 人工停止 → 后续消息 → 新 Eval，原 Ticket 不恢复 | 原记录不变、fanout 为空 |
| SA-011 | 已结束 → context-only 人类消息 → 不恢复 | 无 start、无拥有者、可独立 Eval |
| SA-012 | failed → retry → 新 Assignment；旧回调 → 无变化 | 四类迟到回调前后完整快照相同 |
| SA-013 | 等待决定 → prepareTicket 失败 → 接受事务回滚 | 无 Ticket/Decision/start/ack，原 Thread 保留 |
| SA-014 | Policy 改变 → 替换 Eval；旧决定 → evalFinished | 新 Eval ID、新 Mandate 版本 |
| SA-015 | 未通知的 Policy 版本变化 → 旧评估返回 unavailable | reason、原批次重新 pending、无 Ticket |
| SA-016 | 多项事实并存 → 按上游优先级派生 Stage/retry | 12 组相互竞争的事实、24 次纯函数结果 |
| SA-017 | 多 Ticket 拥有补充 → 全部 handback 后 → Eval | 首次不入队、最后入队、重复 handback 拒绝 |
| SA-018 | 补充未被读取 → Ticket 结束 → 重新 Eval | pending、下一批 Trigger |
| SA-019 | 已送达 → 已读取 → turnEnded → Ticket 结束 | readAt、无重新入队；送达本身不等于读取 |
| SA-020 | 正常完成 → 自有 Thread 人类补充 → 原授权下恢复 | 原 Mandate/Decision、新 Assignment、revalidate |

## 运行参考测试

准备固定提交的完整外部源码目录，放在 Reduction 仓库之外。`reference-lock.json` 列出全部 15 个 core 文件 SHA256；先逐字节验证再 import。引用缺失或源码变化直接失败，不跳过。Node 只用于开发测试。

```powershell
$env:SUPERAGENT_REFERENCE_ROOT = 'D:/Reduction-review/superagent-reference-20261130'
$env:SUPERAGENT_REPORT_DIR = 'D:/Reduction-review/superagent-tests-20261130/my-reference-run'
node --experimental-transform-types --test tests/plugin/harness/superagent/core/reference-conformance.test.mjs
```

使用 Node 24。默认运行重新执行所有断言并与 golden 比对；仅显式设置 `SUPERAGENT_UPDATE_GOLDEN=1` 才在断言全部通过后更新 golden。升级基准应一起评审固定提交、lock、断言及 golden，不能用更新快照掩盖 Kotlin 差异。

本次参考回执目录：`D:/Reduction-review/superagent-tests-20261130/reference-1`。20 场景之外，Node 汇总还计入父测试和 golden 比对，共 22 passed、0 failed、0 skipped。篡改源码副本和缺失引用两个负例均在 import 前失败。目录布局检查及其 11 项单测已通过。

Assistant 定向编译/运行回执：`D:/Reduction-review/2026-11-30/superagent-assistant-boundary-60b29597`。编译了当时实际生产源码，依赖 JAR 使用冻结摘要；不是全仓 Gradle 绿。

## Kotlin 如何接入

`SuperAgentCoreConformanceTest` 和 `SuperAgentPersistentConformanceTest` 已继承 `SuperAgentCoreReplayContract`，在 `open(initial)` 中创建真实 Kotlin Engine、空仓储、可控时钟及相同端口 spy。一次场景一个全新实例，结束时关闭资源；不使用真实个人库。

继承的 20 项 JUnit 测试逐步调用 `setTime`、`invoke(method,args)`、`snapshot`。适配器只收到输入，不收到 expected。`invoke` 只负责参数映射；业务决定必须来自被测核心。`setPolicy` 改受控 Policy 响应，`ticketStage/canRetry` 调用移植后的生产纯函数，其余方法调用真实 Engine。

返回值统一为 `{"result":值}`，void 为 JSON null；已知领域异常映射为 `{"error":{"name":...,"message":...,"code":...}}`，没有 code 时省略。未知方法、缺失实现或环境错误直接失败。不得返回 golden 中的结果。

`snapshot` 按参考脚本的投影读取当前仓储：已接收 ID 的 Trigger/Disposition、按 key 排序的 Thread、按 ID 排序的 Ticket/Decision、实际 Stage/retry、当前 Policy 和累计端口调用。保留数组顺序、缺省字段与显式 null 的差异；只忽略对象键排列。固定时钟输出毫秒精度 UTC；稳定 ID 沿用上游 SHA 算法。

**抽象合同编译成功不等于 Kotlin 行为通过。** 本次实际运行具体测试并逐步比对。物理并发、停止后资源退出、设备桥和语音回传仍需用真实适配器集成测试验证。旧 WO01–WO10 的 UNIMPLEMENTED_DRIVER 属于测试接入缺口，不应计入行为失败。

## 2026-12-01 原生实现验证

- JDBC：77 项通过，包括内存重放 20、SQLite 重放 20、领域/编码 3、核心边界 12、Store 7、共享数据库契约 15。
- Android API 35 / SQLite 3.44.3 / x86_64：独立测试 APK 实跑 55 项，通过共享契约 15、内存重放 20、SQLite 重放 20；已回读安装包核对 SHA256，并移除测试包。
- 这两组均未代表完整 Reduction 应用的四处适配已经接通；目标仍在进行。

## 工作区运行层的后续验证

当前定向 Kotlin/JDBC 汇总为 188 项，通过 Effects、Outbox、Passes、WorkerSlots、候选评估、配置版本和会话收件箱等实际生产类。回执为 `D:/Reduction-review/superagent-implementation-20261130/runtime-3`。其中 Policy 的 15 项用例比较固定官方 `policy.ts` 实跑的 1,096 条观测（558 入站判定、432 授权重验、30 schema、66 assessment、10 policyEffects）。候选上下文的图片解析异常先有失败反例，再按上游修正。

独立审查还复现了调度失败后重试漏唤醒、其它来源同名消息误挡真实 relay 两项问题；`runtime-2` 留存两项真实失败，修复后 `runtime-3` 全部通过。去重键使用认可来源的 delivery_id，调度成功才记入活动实例的安排记录，持久化收件箱与模型运行事实分开处理。

原型 Policy 的可复跑入口为 [policy-conformance.mjs](policy-conformance.mjs)。指定 `SUPERAGENT_POLICY_REFERENCE_ROOT` 为仓库外的固定源码与 Zod 4.4.3 目录，用 Node 24 的 `--experimental-transform-types` 执行。22 个实际源码文件和 718 个 Zod 包文件在加载前后校验；默认只核对 golden。只有显式 `SUPERAGENT_UPDATE_GOLDEN=1` 才重新生成，缺少或改变引用直接失败。[固定摘要](policy-reference-lock.json)

会话和 Assistant 入站图使用真实 SQLite 与宿主回读生成轨迹：

```text
node dev/checks/plugin/harness/superagent/verify-session-traces.mjs <回执目录> <输出.json>
node dev/checks/plugin/harness/superagent/verify-assistant-traces.mjs <回执目录> <输出.json>
```

[运行层设计](../../../../../docs/plugin/harness/agent-company/superagent-runtime.md)说明队列、提交和会话已读；[Assistant 来源接口](../../../../../docs/plugin/harness/agent-company/superagent-assistant.md)说明原消息身份及授权边界。配置保存时读取有序 JSON 原文，快照、当前指针和块修订在同一事务提交，避免重启后 policyVersion 漂移。

AssistantIngress 测试调用真实 Engine/Store，可信宿主仍为隔离的消息库与授权替身。真实 Desktop/Phone 的入口替换、工作区 Runtime、模型和工具会话装配、回原对话/语音、日志与最终 UI 旅程仍未完成。这里的 188 项也不代表新增运行层已在 Android 真机或模拟器实跑；前述 55 项只证明当时的核心和数据库范围。

JDBC 固定入口为 [verify-kotlin-core.ps1](verify-kotlin-core.ps1)。当前 188 项回执在 `D:/Reduction-review/superagent-implementation-20261130/runtime-3`；早期 77 项数据库与核心回执保留在 `typed-sql-5`。源码、依赖、实际编译参数和运行时类来源均记录；不复用旧编译输出。

Android 构建/执行入口及数据库接口约定见 [SQLite 文档](../../../../../docs/data/storage/sqlite-interface.md)。前述 55 项实跑构建位于 `D:/Reduction-review/superagent-implementation-20261130/android-native-2/build`，原生结果位于相邻 `run`。新增运行层源码另已通过 `runtime-android-build-1` 的独立 APK 编译和 D8 打包，尚未安装执行。此前的失败日志保留，区分编译/测试入口错误与真实实现错误。

## 材料恢复与资源关闭回归

清空聊天后，宿主仍须核对已冻结材料的来源和真实内容对象；缺少未冻结的历史附件不能阻断无关主会话，任务 worker 则必须明确失败。模型关闭失败时，原生会话保留真实资源和未完成的 idle 屏障。再次关闭只重试清理，全部资源退出后才释放数据库和工作区锁。

所属模块的 `test` 任务为实际 JUnit 用例设置下列回执目录。先运行用例，再执行通用状态机校验；缺文件、缺边或篡改观测均失败，脚本不会补造成功轨迹。

```text
node dev/checks/plugin/harness/superagent/verify-native-sessions.mjs plugin/harness/superagent/runtime/build/reports/superagent-native-sessions <native-output.json>
node dev/checks/plugin/model/verify-model-selection.mjs runtime/lifecycle/build/reports/model-selection <model-output.json>
node dev/checks/plugin/harness/superagent/verify-runtime-shutdown.mjs plugin/harness/superagent/runtime/build/reports/superagent-workspace-runtime <runtime-output.json>
node dev/checks/plugin/harness/superagent/verify-frozen-materials.mjs dev/checks/integration/desktop-superagent/build/reports/superagent-desktop-host <material-output.json>
```

轨迹分别来自 `SuperAgentNativeSessionsTest`、`SelectingModelSessionTest`、`SuperAgentWorkspaceRuntimeTest` 和 `DesktopSuperAgentWorkspaceHostTest`。NS01–NS11 核对真实收件箱、实际模型请求和资源线程；MR01–MR07 核对替换前后模型，包括未投入使用但关闭失败的新实例；RT01–RT07 核对实际数据库可读性、清理重试和操作系统锁；FM01–FM05 覆盖真实聊天清空、当前消息重建、身份字段篡改与对象内容损坏。图定义在[原生会话](../../../../../docs/plugin/harness/agent-company/superagent-sessions.md)、[Desktop 宿主](../../../../../docs/plugin/harness/agent-company/superagent-desktop-host.md)和[工作区运行层](../../../../../docs/plugin/harness/agent-company/superagent-runtime.md)。

## 工作区管理入口

[管理入口](../../../../../docs/plugin/harness/agent-company/superagent-management.md)与[固定上游对照](../../../../../docs/plugin/harness/agent-company/superagent-management-upstream-review.md)说明原型调用链、原回执与必要的本机授权差异。所属 JVM 测试 SuperAgentWorkspaceManagementTest 使用实际 SQLite、Engine、RuntimeServices 和 NativeSessions，测试属性 superagentManagementEvidence 指定输出目录；其中 exchanges-*.json 保存完整请求和响应，供界面回放。

JVM 模块的 `check` 会运行 `verifyWorkspaceManagement`。也可以用已有的测试回执单独复核。

~~~text
node dev/checks/plugin/harness/superagent/verify-workspace-management.mjs <superagentManagementEvidence> <输出.json>
~~~

MA01–MA11 核对完整块、乐观版本、真实 notice/restart 回执、下一次模型请求使用的提示词，以及授权和提交的原子边界。权限竞争必须同时有成功返回、实际写入点观察和独立数据库读回；错误后的当前值不能伪装成一次未发生的提交。

## 独立 Core 的编译与测试归属

Core 生产与纯领域测试现归 [superagent-core](../../../../../tests/plugin/harness/superagent/core/README.md)。应用和 SQL 持久化对照归 SuperAgent runtime，使用新 Core 的 test-fixtures 驱动与唯一 golden；不是把 Core 源码再次编译进应用。上面的历史回执保持原样，不能把旧单模块结果当作新边界的验证。

verify-kotlin-core.ps1 的隔离综合回归先用标准库与 JSON 独立编译 Core，再把该输出作为应用/测试的 classpath；CoreJUnitRunner 分别核对两类实际 class origin。isolated-inputs.json 是两阶段源码、fixture 和 golden 路径的共同清单，Android SQLite 独立脚本也从它读取测试输入。该 Android 测试 APK 不替代正式 Gradle 模块边界检查。

## 桌面集成验收

在仓库根目录的 WSL 环境运行以下命令。Gradle 装配 Desktop 应用和 WSL 平台，并把设备配置、数据和工具目录隔离到该测试项目的临时目录。原生会话、工具、交付和进程监督器使用这套装配。

```sh
./gradlew :dev:checks:integration:desktop-superagent:check
```

Windows 原生 Git 校验需从 Windows JVM 运行。将 `$bundle` 设为待验候选解包后的 `bundle` 目录，在同一 PowerShell 中运行以下命令。测试使用候选的工作区监督器、Python 和本机 Git for Windows，在临时工作区验证 Git 初始化和本地凭据拒绝。

```powershell
$env:REDUCTION_WORKSPACE_SUPERVISOR = Join-Path $bundle 'shell/workspace_command.py'
$env:REDUCTION_WORKSPACE_PYTHON = Join-Path $bundle 'card-runtime/python/python.exe'
$env:REDUCTION_GIT = (Get-Command git.exe).Source
.\gradlew.bat :dev:checks:integration:desktop-superagent:test --tests com.mindtravel.reduction.checks.desktopsuperagent.integration.WindowsWorkspaceCommandTest
```

JUnit XML 位于 `dev/checks/integration/desktop-superagent/build/test-results/test/`。同一项目的 `build/reports/` 保存 Shell 退出、冻结材料、命令和会话交付的证据。WSL 报告里按操作系统跳过的 Windows 原生 Git 用例以 Windows 那次 JUnit 回执为准。

若改动触及用户从 Assistant 或工作区页面派单的入口，还需运行 `./gradlew :dev:checks:integration:desktop-windows:verifySuperAgentDesktopEntry :dev:checks:integration:desktop-windows:verifySuperAgentWorkspaceUi`。两个任务分别回读桌面入口的实际会话与工具记录、浏览器交互结果，证据在 `dev/checks/integration/desktop-windows/build/reports/superagent-desktop-entry/` 和 `superagent-workspace-ui/`。
