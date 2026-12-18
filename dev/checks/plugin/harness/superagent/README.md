# SuperAgent：评估和测试交接

用户说“分析这篇论文”，Assistant 把真实用户消息送入 Source。Engine 根据 Policy、Eval 和 Decision 建立 Ticket；worker 使用现有模型、工具和卡片能力执行。用户随后补充重点，按 Subscription 规则送达已有工作。Assistant 把出站结果带回原对话，并生成语音摘要。

**core 和 runtime 是 Reduction 自己维护的代码。** 它们最初移植自公开的 [SuperAgent 原型](https://github.com/deepseek-ai/dsh-superagent-prototype)，现在不再与上游对齐，也不再保留上游一致性基准；行为以本仓库的文档和测试为准，需要时直接修改。适配范围为 Assistant（含语音）、模型、工具和日志；生产不引入 TypeScript 或 Node sidecar。

每工作区装配一个 Engine，orchestrator 接 Main Session/Assessor，worker 接 Executor。Gate、Mandate、Policy、角色端口和事务边界由 core 与 runtime 共同负责。核心不依赖 Windows/Android 桥或界面。

## 关键语义与测试位置

下列行为是运行层和宿主依赖的语义。改动 core 或 runtime 时，先跑对应测试；行为确需改变时，同时改测试和文档。

| 行为 | 测试 |
| --- | --- |
| 同一 Trigger 只接收一次；同一线程一次只评估一批，后到的消息进入下一批 | `SuperAgentCoreEdgesTest.aTriggerIsStoredOnceAndOneEvaluationPerThreadLeavesLaterArrivalsForTheNextBatch` |
| 同一 Trigger 重复接受仍返回原 Decision 和原 Ticket，不重复派工 | `SuperAgentCoreEdgesTest.acceptingTheSameTriggerAgainReturnsItsOneTicket` |
| 人工停止结束工单并停掉执行；后续消息进入新评估，原工单不恢复 | `SuperAgentCoreEdgesTest.aHumanStopEndsTheTicketAndALaterMessageGoesToANewEvaluation`、`BetaDispatchIntegrationTest.endedTicketIsNotResumedAndANewTicketCanBeAccepted` |
| 评估超时、暂停顺延截止时间、推断授权不能停止工单 | `SuperAgentCoreEdgesTest` 中的 timeout、pause、inferred 用例 |
| 准入名单、Mandate 重验、评估结果转换、策略变化对工单的影响 | `plugin/harness/superagent/runtime/test/SuperAgentPolicyTest.kt` |
| 内存仓储的拷贝与回滚 | `SuperAgentDomainTest` |
| SQLite 持久化、事务、收件箱、出站、执行器 | `dev/checks/integration/superagent-runtime/test/` |
| 宿主端到端：派工、补充、停止、结果回原对话 | `app/desktop-superagent-host/test/BetaDispatchIntegrationTest.kt` |

## 运行层验证

定向 Kotlin/JDBC 测试覆盖 Effects、Outbox、Passes、WorkerSlots、候选评估、配置版本和会话收件箱等实际生产类。

独立审查还复现了调度失败后重试漏唤醒、其它来源同名消息误挡真实 relay 两项问题；`runtime-2` 留存两项真实失败，修复后 `runtime-3` 全部通过。去重键使用认可来源的 delivery_id，调度成功才记入活动实例的安排记录，持久化收件箱与模型运行事实分开处理。

会话和 Assistant 入站图使用真实 SQLite 与宿主回读生成轨迹：

```text
node dev/checks/plugin/harness/superagent/verify-session-traces.mjs <回执目录> <输出.json>
node dev/checks/plugin/harness/superagent/verify-assistant-traces.mjs <回执目录> <输出.json>
```

[运行层设计](../../../../../docs/plugin/harness/agent-company/superagent-runtime.md)说明队列、提交和会话已读；[Assistant 来源接口](../../../../../docs/plugin/harness/agent-company/superagent-assistant.md)说明原消息身份及授权边界。配置保存时读取有序 JSON 原文，快照、当前指针和块修订在同一事务提交，避免重启后 policyVersion 漂移。

AssistantIngress 测试调用真实 Engine/Store，可信宿主仍为隔离的消息库与授权替身。真实 Desktop/Phone 的入口替换、工作区 Runtime、模型和工具会话装配、回原对话/语音、日志与最终 UI 旅程仍未完成。这些 JVM 测试也不代表运行层已在 Android 真机或模拟器实跑。

## 材料恢复与资源关闭回归

清空聊天后，宿主仍须核对已冻结材料的来源和真实内容对象；缺少未冻结的历史附件不能阻断无关主会话，任务 worker 则必须明确失败。模型关闭失败时，原生会话保留真实资源和未完成的 idle 屏障。再次关闭只重试清理，全部资源退出后才释放数据库和工作区锁。

所属模块的 `test` 任务为实际 JUnit 用例设置下列回执目录。先运行用例，再执行通用状态机校验；缺文件、缺边或篡改观测均失败，脚本不会补造成功轨迹。

```text
node dev/checks/plugin/harness/superagent/verify-native-sessions.mjs plugin/harness/superagent/runtime/build/reports/superagent-native-sessions <native-output.json>
node dev/checks/plugin/model/verify-model-selection.mjs runtime/lifecycle/build/reports/model-selection <model-output.json>
node dev/checks/plugin/harness/superagent/verify-runtime-shutdown.mjs plugin/harness/superagent/runtime/build/reports/superagent-workspace-runtime <runtime-output.json>
node dev/checks/plugin/harness/superagent/verify-frozen-materials.mjs dev/checks/integration/desktop-superagent/build/reports/superagent-desktop-host <material-output.json>
```

轨迹分别来自 `SuperAgentNativeSessionsTest`、`SelectingModelSessionTest`、`SuperAgentWorkspaceRuntimeTest` 和 `app/desktop-superagent-host` 的 `BetaWorkspaceTest`。NS01–NS11 核对真实收件箱、实际模型请求和资源线程；MR01–MR07 核对替换前后模型，包括未投入使用但关闭失败的新实例；RT01–RT07 核对实际数据库可读性、清理重试和操作系统锁；FM01–FM05 覆盖真实聊天清空、当前消息重建、身份字段篡改与对象内容损坏。图定义在[原生会话](../../../../../docs/plugin/harness/agent-company/superagent-sessions.md)、[Desktop 宿主](../../../../../docs/plugin/harness/agent-company/superagent-desktop-host.md)和[工作区运行层](../../../../../docs/plugin/harness/agent-company/superagent-runtime.md)。

## 工作区管理入口

[管理入口](../../../../../docs/plugin/harness/agent-company/superagent-management.md)说明调用链、回执与必要的本机授权差异。所属 JVM 测试 SuperAgentWorkspaceManagementTest 使用实际 SQLite、Engine、RuntimeServices 和 NativeSessions，测试属性 superagentManagementEvidence 指定输出目录；其中 exchanges-*.json 保存完整请求和响应，供界面回放。

JVM 模块的 `check` 会运行 `verifyWorkspaceManagement`。也可以用已有的测试回执单独复核。

~~~text
node dev/checks/plugin/harness/superagent/verify-workspace-management.mjs <superagentManagementEvidence> <输出.json>
~~~

MA01–MA11 核对完整块、乐观版本、真实 notice/restart 回执、下一次模型请求使用的提示词，以及授权和提交的原子边界。权限竞争必须同时有成功返回、实际写入点观察和独立数据库读回；错误后的当前值不能伪装成一次未发生的提交。


## 桌面集成验收

在仓库根目录的 WSL 环境运行以下命令。Gradle 装配 Desktop 应用和 WSL 平台，并把设备配置、数据和工具目录隔离到该测试项目的临时目录。原生会话、工具、交付和进程监督器使用这套装配。

```sh
./gradlew :dev:checks:integration:desktop-superagent:check
```

Windows 原生 Git 校验需从 Windows JVM 运行。将 `$bundle` 设为待验候选解包后的 `bundle` 目录，在同一 PowerShell 中运行以下命令。测试使用候选的工作区原生助手和本机 Git for Windows，在临时工作区验证 Git 初始化和本地凭据拒绝。

```powershell
$env:REDUCTION_WORKSPACE_SUPERVISOR = Join-Path $bundle 'shell/ReductionWorkspace.exe'
$env:REDUCTION_GIT = (Get-Command git.exe).Source
.\gradlew.bat :dev:checks:integration:desktop-superagent:test --tests com.mindtravel.reduction.checks.desktopsuperagent.integration.WindowsWorkspaceCommandTest
```

JUnit XML 位于 `dev/checks/integration/desktop-superagent/build/test-results/test/`。同一项目的 `build/reports/` 保存 Shell 退出、冻结材料、命令和会话交付的证据。WSL 报告里按操作系统跳过的 Windows 原生 Git 用例以 Windows 那次 JUnit 回执为准。

若改动触及桌面对话或工单入口，运行 `./gradlew :app:desktop-superagent-host:test`；beta 的对话、派工和中继回归都在这个模块里，不再有独立的旧两层入口任务。