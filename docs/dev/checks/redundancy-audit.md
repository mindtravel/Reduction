# 全局重复实现、冗余设计与插件化审计

- 审计对象：worktree `~/reduction-tasks/redundancy-audit`，分支 `task/redundancy-audit`，基线 `arch/next`（`e476407d`，已合入授权、单会话库、能力调度、平台隔离、提示词目录、发布阶段清单、去重工具表和死代码审计）。
- 性质：只读审计。没有修改产品代码、没有删除文件、没有运行发布/安装/真实模型，没有 push。
- 证据方法：`git grep -w`、逐文件读定义与调用点、`wc -l`、`META-INF/services`、`settings.gradle.kts` 与各 `build.gradle.kts`、`dev/release/stages.json`。所有结论给 `文件:行`。
- 口径：产品代码指 `app/`、`platform/`、`runtime/`、`data/`、`logging/`、`plugin/` 下进入构建的 main source；`archive/` 不参与构建，单独说明。行数为 `wc -l`。

## 先说结论

1. **线索里“同名/双份概念”多数不是重复实现。** 7 组里只有 `Capability` 是同一职责的两套设计；`SearchResult`、`AssistantToolsBinding` 是别名，`ModelPlugin`、`SpeechController` 是接口/实现分层，`PromptVersion`、实时语音的 `ToolCall/ToolResult` 是不同概念。死代码审计把它判成“零引用”的 `runtime/api/src/capability/Capability.kt`，现在仍被生产 `TicketGrant.kt` 的一个无调用者重载引用，需连同该重载一起删。
2. **真正的重复在装配和事实来源，不在同名类型。** 最重的是：宿主手写两套工具装配（`ToolPlugins` / `WorkspaceBusinessTools`）、标准插件只报能力不贡献组件、任务计数有三种实现、两套对话历史、三个 supervisor、多个结果截断策略、多条卡片写入路径。
3. **插件化缺口是结构性的。** `StandardPlugin` 只声明 5 个 id 和 capabilities，`PluginHost` 只服务 harness 创建；工具、模型、设备、标准组件都由 app 直接构造或手工装配。`todo` 从未接上就是这个缺口的直接后果。
4. **“先删再抽象”优先级明确。** 零引用/不可达代码可先删；`CardPatch` 写入栈、旧 GitHub 链、重复结果策略可第二批；插件统一契约、任务计数/历史单一事实来源是结构改造，应与 beta 试用结论一起排期。

## 一、重复实现与冗余设计

### A. 线索中的同名/同概念逐条核实

| # | 概念 | 实现 A | 实现 B | 判定 | 证据 | 建议 |
| --- | --- | --- | --- | --- | --- | --- |
| 1 | `Capability` | `runtime/api/src/capability/Capability.kt`（184 行，9 个类型，无 `Capability` 类） | `runtime/tool/src/registry/Capability.kt`（65 行，`Capability`/`CapabilityAuthorizer`/`ConfirmationGate`） | **真重复，前一套已死** | A 只被 `runtime/permissions/src/TicketGrant.kt:3,79` 的 `permitsCapability(CapabilityId)` 重载引用，该重载无生产调用者；仅 `TicketGrantTest.kt:125-127` 覆盖。B 被 `ToolRegistry.kt:47`、`CapabilityDispatcher.kt:28-98` 使用 | 删 A；同时删 `TicketGrant.kt:3,79` 的无用重载、改测试、清 `docs/dev/role-names.md:202` 与 `dev/checks/docs/role-name-allowlist.json:1053` |
| 2 | `SearchResult` | `runtime/api/src/model/SearchGateway.kt:3` | `runtime/api/src/search/Search.kt:4` | **合理别名** | A 是 `typealias SearchResult = ...search.SearchResult`；仅 `DeepSeekSearchApi.kt:4` 走别名 | 保留；可选把 import 统一到 `search` 包后删别名 |
| 3 | `ModelPlugin` | `runtime/loading/src/plugin/Plugin.kt:71`（种类标记） | `runtime/model/src/ModelPlugin.kt:12`（模型会话契约） | **合理分层** | B 继承加载层标记，`runtime:model` 依赖 `runtime:loading` 避免环 | 保留 |
| 4 | `PromptVersion` | `runtime/api/src/prompt/PromptLibrary.kt:6`（id/model/text） | `plugin/harness/superagent/runtime/src/app/RuntimePrompts.kt:53`（revision/savedAt/source） | **同名不同物** | 字段、存储、生命周期完全不同 | 保留；可选改名减少搜索歧义 |
| 5 | `SpeechController` | `runtime/api/src/audio/SpeechController.kt:9`（接口） | `plugin/standard/voice/src/SpeechController.kt:17`（实现） | **接口/实现** | 实现类 `:22` 显式实现 API 接口 | 保留 |
| 6 | `AssistantToolsBinding` | `runtime/loading/src/tool/AssistantToolsBinding.kt:3` | `plugin/harness/superagent/runtime/src/host/assistant/AssistantTools.kt:52` | **合理别名** | B 是 `typealias` 到 loading 版本 | 保留；可选直接用 loading 类型 |
| 7 | 实时语音 `ToolCall`/`ToolResult` | `plugin/standard/voice/src/realtime/GptRealtimeSession.kt:71,81` | `runtime/api/src/model/ChatValues.kt:23`、`runtime/tool/src/ToolFactory.kt:58` | **不同层概念** | 实时协议参数是已解析 `Map` 且带 `responseId/turnId`；线协议参数是 JSON 字符串；执行结果含图片/快照 | 保留；可选改名 `RealtimeToolCall/RealtimeToolResult` |

结论：**推翻 6 条“重复”线索**。第 1 条成立，但死代码审计的“零引用”已过期（新增了 `TicketGrant` 的无用重载）。

### B. 新发现的真正重复/冗余（按“职责”归类）

#### B1. 会话/任务事实来源：同一事实多条读路径

| 职责 | 实现 A | 实现 B | 行为差异 | 证据 | 建议 | 需要的测试 |
| --- | --- | --- | --- | --- | --- | --- |
| 四个任务数（成功/进行中/等你/中断） | 只读 SQL 直查 `orchestrator.sqlite` 的 `ticket` 表 | `SessionProjection.taskCounts` 从 `session_event` 重建 | SQL 与 Kotlin 分类规则略有差异（`waiting` 只在 SQL 里要求 `open=1`）；`task.snapshot` 从无生产写入，重建实际不可用 | `app/desktop-superagent-host/src/superagent/WorkspaceTaskCounts.kt:30-52`；`app/desktop-superagent-host/src/superagent/SessionStore.kt:125-150`；`app/desktop-superagent-host/src/host/DesktopSuperAgent.kt:1079-1082`；`plugin/harness/shared/src/SessionSchema.kt:150-169` | 二选一：声明 `orchestrator.sqlite` 是唯一来源并删投影重建；或从引擎提交点写 `task.snapshot` 只读投影。计数与明细改读同一快照 | 同一工单集下 SQL 计数 == 投影计数；重启、结束、等待、失败四态一致 |
| 工单明细 | `runtime.store.tickets.list()` | 原始 SQL 计数/`hasOpenAttention` | 计数与明细两条读路径，可能给出一致性不同的结果 | `app/desktop-superagent-host/src/host/DesktopSuperAgent.kt:1047-1068`；`app/desktop-superagent-host/src/superagent/DesktopWorkspaces.kt:60-68`；`WorkspaceTaskCounts.kt:14-28` | 由引擎 store 暴露一个 `TicketFacts`（list+counts），宿主不再直开库 | 统计与列表在同一时刻一致 |
| 应用会话状态 | `native-runtime/session-log.sqlite3`（声明唯一事实） | `orchestrator.sqlite` / `sessions.sqlite`（声明可重建缓存） | `sessions.sqlite` 实际保存唯一模型历史与轮次状态，无法从日志重建；`orchestrator.sqlite` 也是唯一工单账本 | `SessionStore.kt:62-71`；`docs/data/storage.md:13-22`；`plugin/harness/superagent/runtime/src/app/SessionInbox.kt:46-94,146-150`；`NativeSessions.kt:213-232`；`Store.kt:67-82` | 要么让 `sessions.sqlite` 真正可重建，要么在文档改称“引擎私有主存储”；任务账本同理 | 关闭再开、只留日志、只留引擎库三种恢复路径 |
| 对话交付回执 | `session-log.conversation_receipt` | 个人库 `history.workspace.delivery.v1.*` | 两个设备本地“已保存/已清空”事实，`offer()` 时比对不一致会抛错 | `SuperAgentConversationDelivery.kt:285-340,459-499`；`ConversationDeliveryDesktop.kt:14-19`；`HistoryRepository.kt:202-259` | 定一个事实，另一个做派生投影；删掉会抛错的跨库比对 | 交付、镜像、断线重试、清空后重开 |
| 待答问题 | 引擎工单 attention（`orchestrator.sqlite`） | `session-log.super_question` 投影 | UI 待答读 attention，而聊天澄清写 `super_question`；`QuestionStore.pending()` 无生产调用者 | `DesktopSuperAgent.kt:950-967`；`SuperAgentHarness.kt:40-52`；`plugin/harness/shared/src/QuestionStore.kt:8-45,123-132`；`plugin/standard/tasks/ui/workspace/workspace-questions.js:316` | 一个宿主查询返回两类问题并标 kind，或删未用 pending 路径 | 工单提问、聊天提问、旧 harness 遗留答案各一条 |
| 对话历史 | 个人库对话（同步、给用户看） | 引擎 `sessions.sqlite`（模型看） | 引擎含工具调用/结果与轮次，个人库不含；ID 不对齐；beta 用最后一条 assistant id 桥接 | `Conversation.kt:500-504`；`HistoryRepository.kt:393-430`；`NativeSessions.kt:213-232`；`BetaConversationRelay.kt:136-149`；`docs/plugin/harness/superagent-beta.md:278` | 明确“用户可见历史”和“模型上下文”两套用途，写清不可互相替代；去掉“缓存”措辞 | 手机离线、主线工具轮、并回主线三种场景 |
| 老/新 harness 隔离 | 旧插件与 beta 插件状态目录分离 | 共用 `session-log.sqlite3`、绑定日志、工单授权、请求附件 | 文档说 beta 不读写旧数据，实际 session-log/问题/交付共用 | `SuperAgentHarnessPlugin.kt:30`；`SuperAgentBetaHarnessPlugin.kt:45`；`DesktopSuperAgent.kt:188-198,474`；`docs/plugin/harness/superagent-beta.md:248,313` | 给 session-log 加 harness 范围列或给 beta 独立库；否则改正文档 | 切换 harness 后旧问题/回执不出现在新会话 |

补充：**“beta 不再直接打开工单库”尚未实现**。beta 复用 `DesktopSuperAgent`，`taskCounts` 仍走 `DesktopWorkspaces` 的只读 SQL；`docs/plugin/harness/superagent-beta.md:241` 与 `docs/plugin/standard/tasks.md:75` 是过期描述。另外 `runtime/api/resources/desktop-defaults.json:10` 已把默认 harness 设成 `superagent-beta`，所以“旧链路试用通过前不删”仍是策略，但 beta 已经是默认。

#### B2. 工具装配第二条路径与声明/实例漂移

| 职责 | 实现 A | 实现 B | 行为差异 | 证据 | 建议 |
| --- | --- | --- | --- | --- | --- |
| 助手工具装配 | `ToolPlugins.assistantTools`：扩展包 + `nativeTools()` | `registerWorkspaceTools`：按 id 找 `search`/`calculator`/`github` + 再注册原生工具 | 两处枚举不同来源、不同 enable 闭包；新工具要改多处 | `app/desktop-host/src/host/ToolPlugins.kt:47-52,137-155`；`app/desktop-superagent-host/src/host/WorkspaceBusinessTools.kt:23-59` | 收敛成一个组合根调用；工具由插件贡献，宿主不再按 id 点菜 |
| 业务工具装配 | `registerWorkspaceBusiness` 手写 card/research/material 规格 | 各标准/工具插件自己的 `tools(context)` | 声明列表与实例列表可能漂移；`ZhihuPlugin.tools` 声明 `zhihu_cli`，工厂只产 `ZhihuTool`，`ZhihuCliTool` 由 app 直接构造 | `WorkspaceBusinessTools.kt:62-94`；`plugin/tool/zhihu/src/ZhihuPlugin.kt:12,17`；`app/desktop-host/src/integrations/ZhihuStaffMcp.kt:19` | 装配时校验“声明名 == 实例名”，失败即启动失败 |
| 工具目录 | 打包 `tool-catalog.json` + `ToolPlugins.owner` | 运行期 `ToolPlugin` 实现/设置包 | `permits` 对未知名字回退 `true`；search/calculator/email 等不在目录里 | `plugin/standard/ui/resources/plugins/tool-catalog.json`；`ToolPlugins.kt:104,289-321`；`plugin/tool/calculator/src/CalculatorPlugin.kt:9-11` | 目录由插件元数据生成，删 `?: true` |
| 注册唯一性 | `WorkspaceTools` 检查重名 | `CapabilityDispatcher` 再检查重名 | 同一名字两层各查一次，错误信息/时机不同 | `plugin/tool/workspace/src/WorkspaceTools.kt:31-63`；`CapabilityDispatcher.kt:33-35` | 明确只有一层负责重名，另一层不重复 |

**`todo` 缺口的具体证据**：`MemoTool` 存在且声明 `name = "todo"`（`plugin/standard/tasks/src/tools/MemoTool.kt:21,28`），`TasksPlugin` 只报 `memo` 能力、不报 tools（`plugin/standard/tasks/src/TasksPlugin.kt:6-8`），全仓库没有生产构造点（只有 `MemoStoreTest.kt:56`）；`app/desktop-superagent-host/build.gradle.kts:33-46` 甚至不依赖 `:plugin:standard:tasks`。所以模型永远调不到 `todo`。

#### B3. 权限：单一事实与重复判断

| 判断 | 事实来源 | 重复/遗漏 | 证据 | 建议 |
| --- | --- | --- | --- | --- |
| 工单能力授权 | `TicketGrant.capabilities` + `workspace` 卡范围 | 宿主绑定、`WorkspaceTools`、beta 工具栏各查一次；基本一致但起点不同 | `TicketGrant.kt:75-81`；`WorkspaceToolBindings.kt:155-157,219,326`；`WorkspaceTools.kt:66-82`；`BetaHarnessTools.kt:32` | 保留持久授权为唯一来源，每次调用只查一处 |
| 文件夹/网络/不可逆 | `TicketGrant.folders/network/irreversible` | 这些字段被持久化但生产不执行；真正生效的是 `AppSettings.agentDirectories` / `WorkspaceAccess` | `TicketGrant.kt:53-57,66-73,83`（仅测试调用）；`WorkspaceAccess.kt:10-16,25-33`；`WorkspaceFileAccess.kt:36-72` | 要么在同一决策点执行，要么删掉这些字段，避免“看起来是单一事实” |
| 角色工具表 | `WorkflowRole.supported` | `tools.json`、`freshCapabilities`、`WORKSPACE_BASELINE`、`MAIN_SESSION_CAPABILITIES` 四份 | `WorkflowPolicy.kt:19-24,106`；`runtime/permissions/resources/workflow/tools.json:8-14`；`TicketGrant.kt:114-166` | 合成一张权威表，其余派生；修 `worker` 的 `read` 与 baseline `shell/bash` 漂移 |
| 工具风险/资源/确认 | `CapabilityMetadata` | `resources` 只存不执行；`IRREVERSIBLE` 无生产工具，确认门默认放行 | `runtime/loading/src/tool/CapabilityDeclaration.kt:22-32`；`ToolRegistry.kt:46-54`；`CapabilityDispatcher.kt:85-96` | 执行或删除未用字段/门；不要留“声明了但不生效”的权限面 |
| 按名字的授权/启用 | 能力/工单表 | 文件工具、绑定、策略、shell 作业、卡工具、研究工具各自硬编码名字 | `WorkspaceFileTools.kt:12`；`WorkspaceToolBindings.kt:245-246`；`WorkspaceToolPolicy.kt:14,35-63`；`SuperAgentShellJobs.kt:28-34`；`ManagedCardOperations.kt:83-84` | 从一次注册派生启用、声明、执行 |

#### B4. 结果大小/截断：一套长结果机制，多种上限

| 职责 | 实现 | 行为差异 | 证据 | 建议 |
| --- | --- | --- | --- | --- |
| 模型可见长结果 | `LongResults`：6000 字/片，保留 12 片，`read_more` | 统一入口 | `runtime/tool/src/registry/LongResults.kt:32-90`；`CapabilityDispatcher.kt:75-76` | 保留 |
| Shell 输出 | `WorkspaceBash` 64 KiB 截断 | 超过 64 KiB 标 `truncated`，`read_more` 无法恢复 | `plugin/tool/workspace/src/WorkspaceBash.kt:158-170,315,343` | 把完整输出交给 `LongResults` 或落文件，删 64 KiB 模型上限 |
| 进程执行器 | `WorkspaceProcessRunner` stdout 2 MiB / stderr 64 KiB，超限抛错 | 一个抛错一个给部分结果 | `WorkspaceProcessRunner.kt:52,78,106-116` | 统一“截断/报错/分页”策略 |
| 工具各自裁剪 | Zhihu 20k、CLI 4 MiB、能力包 64k、PDF 12k、源页 4k | 有的静默裁剪，有的报错，有的分页 | `ZhihuTool.kt:152,222`；`ZhihuCliTool.kt:79-101`；`CapabilityPackages.kt:232-236`；`WorkspaceReadTool.kt:33`；`WorkspaceSourcePages.kt:42,278-305` | 把上限/行为写进能力元数据或一个共享策略 |
| Schema 校验 | 中央 `inspectModelCalls` | 各工具又手写 key 白名单；`workspace_summary` 只接受 `text`，而注册器统一注入 `summary`，会拒掉合法调用 | `runtime/api/src/model/ToolCallValidation.kt:19-65`；`ToolRegistry.kt:69-75`；`WorkspaceSummaryTool.kt:24` | 删每个工具的 key 集合检查，只信声明；保留一个 summary 感知的辅助 |

#### B5. 平台执行：三个 supervisor、两套 staging

| 职责 | 实现 A | 实现 B | 行为差异 | 证据 | 建议 |
| --- | --- | --- | --- | --- | --- |
| 命令监督 | Windows：`workspace_command.py` + `workspace-command.cs`（AppContainer + Job Object，32 进程/384 MB） | WSL：`LinuxWorkspaceCommandSupervisor` 内嵌 Python（subreaper + cgroup，32 进程/2 GB） | 限制、kill 顺序、blocked-command 策略不同 | `platform/windows/native/workspace_command.py:228-274,322-375`；`platform/windows/native/workspace-command.cs:20,209-215`；`platform/wsl/src/LinuxWorkspaceCommandSupervisor.kt:36-141` | 抽一份共享 receipt/limit 契约；平台差异显式登记 |
| Shell 监督 | 默认 Windows supervisor 读 `argv/cwd` | WSL `sandbox.py` 读 shell 帧（`command/input/work/outputMarker/exitToken`） | `WorkspaceBash` 总写 shell 帧，但 Windows 没有 shell 模式；疑似 Windows shell 协议不匹配 | `plugin/tool/workspace/src/WorkspaceBash.kt:134,242-253,364`；`platform/wsl/src/WslCompanyPlatform.kt:22-23`；`platform/windows/native/workspace_command.py:241,253` | 先补 Windows shell supervisor 或 `shell` 模式；用同一契约测试 |
| 第三套 bubblewrap | WSL `LinuxWorkspaceCommandSupervisor` | `plugin/tool/workspace/resources/card-cli/sandbox.py` | 重复 blocked-command shim、cgroup、reaping | `LinuxWorkspaceCommandSupervisor.kt:45-74`；`sandbox.py:75-176,250,277-313` | 合成一个 Linux supervisor，带 `command`/`shell` 两模式 |
| staging 根 | Windows `<data>/native-runtime/command-staging`，排除在挂载外 | WSL `null` + bubblewrap `/tmp` | 只有 Windows 有显式 staging 与重叠拒绝；1.0.182 事故正是缺这条排除 | `DesktopSuperAgent.kt:327-328`；`DesktopCommandAccess.kt:22-42`；`WorkspaceProcessRunner.kt:49`；`workspace_paths.py:45-61`；`LinuxWorkspaceCommandSupervisor.kt:45-47` | 每平台显式传 staging 根，共用同一 reachability 规则 |
| 本地 shell | `LocalShell` 无限制 `sh -c`，零生产引用 | 工作区走受限 supervisor | 两套执行入口，LocalShell 绕过限制 | `app/desktop-host/src/host/execution/LocalShell.kt:7` | 删 `LocalShell`；不要保留第二套进程入口 |

#### B6. 提示词与发布清单

| 职责 | 现状 | 是否唯一 | 证据 | 建议 |
| --- | --- | --- | --- | --- |
| 模型文本目录 | `runtime/api/resources/prompts/catalog`：124 条、id 唯一、sha256 匹配 | 只对 `ModelText` 唯一 | `catalog.json:2`；`ModelText.kt:48-49,82-83`；`ModelTextCatalogTest.kt:13-30` | 保留，但不要说成“全局提示词唯一来源” |
| 用户提示词/技能 | `plugin/skill/prompt-pack.json`：7 prompt + 16 workflow + 4 SKILL | 唯一 PromptPack 清单 | `plugin/skill/prompt-pack.json:3-40`；`PromptPack.kt:10-29`；`prompt-resources.gradle.kts:3-16` | 保留 |
| 引擎提示词 | 8 个 Reduction 覆盖 + 15 个 pinned upstream；同名文件字节不同，Reduction 胜 | 覆盖模型明确 | `RuntimePrompts.kt:109-143`；`upstream/provenance.json` | 保留；写清 8 个覆盖名 |
| 内联工具文案 | 13 个生产 Kotlin 文件、约 131 处 `ToolSpec/ToolParam` 字面量 | 不在 catalog，catalog 不是全局 | `MemoTool.kt:29-37`；`CardTool.kt:62-70`；`MikaPhoneTools.kt:21-55`；`AssistantTools.kt:88-120`；`docs/plugin/prompts/catalog.md:70-76` | 要么迁入 catalog，要么登记显式 allowlist；否则“集中”只是口号 |
| 发布阶段 | `dev/release/stages.json`：13 个 stage、4 个 surface | stage 名唯一 | `dev/release/stages.json`；`stages.py:24-65`；`test_stage_manifest.py:32-85` | 保留 |
| 阶段顺序 | `stages.json` 没有顺序 | `ship()` 和 `release()` 各自硬编码顺序 | `release.sh:556-630`（doctor→internal→prepare→install→promote→verify）；`release.sh:726-729`（prepare→install→promote→verify） | 把顺序写进 manifest 或由 manifest 派生 |
| Windows 检查 | `dev/checks/platform/windows/checks.json`：7 个当前 ID | 当前 ID 唯一 | `checks.json:3-90`；`verify_windows_receipts.py:10-35` | 保留 |
| Windows suite/旧集合 | `Package`/`Interactive` 在 5 处枚举；`verify_windows_receipts.py:38-39` 另有 8 个旧 ID | 有两份集合 | `verify_windows_receipts.py:11,38-39`；`windows_checks.py:411`；`windows_candidate.py:239,253`；`windows-contracts.ps1:6,251-267`；`.github/workflows/verify-release.yml:641,697` | suite 由一处派生；旧集合明确隔离 |

#### B7. 卡片读写路径

| 职责 | 路径 A | 路径 B | 差异 | 证据 | 建议 |
| --- | --- | --- | --- | --- | --- |
| 正文保存 | 用户编辑器 `submitCardWrite` | Agent `CardCommit.save` → `submitCardWrite` | 同一事务/修订检查，但 agent 重试每次新建 operationId，回执键变化；仅 table/附件删除用确定性 token | `CardRepository.kt:255-278`；`CardCommit.kt:48-59`；`CardTool.kt:397,445`；`CardWriteTarget.kt:7-17` | agent 重试复用宿主 operation id 或正文摘要 |
| 新建 | 用户 create（默认不拒绝已存在路径） | Agent `CardTool` create（`CardWriteTarget.request` 置 `rejectExistingPath=true`），但直接调 `cards.create`，重复路径不拒 | 用户/agent/`CardCommit.save` 三种路径策略不一致 | `EditorCardWrite.kt:45-56`；`editor-session.js:96-97`；`CardRepository.kt:288-296`；`CardWriteTarget.kt:14-16`；`CardTool.kt:201-208` | 全部走一个 create 策略并加对照测试 |
| 移动 | 用户显式 move / 保存并移动 | Agent `card.move` / `CardPatch.Move` | 显式 move 全有或全无；保存并移动先存正文再返回 `saved-move-rejected`；`CardPatch` 无修订/回执 | `CardRepository.kt:302-314,405-413`；`ManagedCardOperations.kt:267`；`PersonalTransaction.kt:265-283` | 保留显式 move 语义，删 `CardPatch` |
| 删除/恢复 | 用户 editor | Agent `card.delete/restore` | 删除都进回收站；`CardPatch.Delete`/`CardRepository.delete` 用随机 operationId，重试不安全 | `PersonalTransaction.kt:308-326,360-375`；`CardRepository.kt:347-355,415-420`；`ManagedCardOperations.kt:268-269` | 删不可重试的写入路径 |
| 批量补丁 | — | `CardPatch` + `CardRepository.patch` | 独立解析/应用引擎，无修订、无 operationId、无工单授权；**生产无调用者**，只有 4 个测试文件调用 | `CardPatch.kt:24`；`CardRepository.kt:371-435`；测试 `CardPatchTest.kt:26`、`CardRepositoryTest.kt:47`、`CardTransactionTest.kt:24`、`CardLibraryCutoverTest.kt:30` | 删 `CardPatch` 和 `patch`；若需要批量，在 `ManagedCardOperations` 上做 |
| `提示词/` 限制 | `WorkflowPromptCards.agentEditable` 单一谓词 | `CardRepository`、`CardBlocksTool`、`CardFileOperations`、`CardTool`、`ManagedCardOperations`、`CardPatch` 各自调用 | 谓词本身一致；但 agent 能新建 `提示词/草稿/*` 却不能编辑/移动/删除；用户可移入草稿；正式子目录只有 3 个但谓词拦全部 `提示词/` | `WorkflowPromptCards.kt:11-15,44-49`；`CardRepository.kt:99-100,387,407`；`CardTool.kt:201-223`；`ManagedCardOperations.kt:95-98,211-214`；`docs/data/storage/card-management.md:203` | 用共享常量 + 正式卡身份而非路径前缀；写清草稿编辑规则 |

## 二、插件化缺口

### 现状

| 插件种类 | 注册 | 实例化 | 生命周期 | 授权 | 错误处理 |
| --- | --- | --- | --- | --- | --- |
| harness | ServiceLoader（`Plugin` 文件 1-2 行） | `pluginHost.create(...)` 后 `plugin.create(context)` | 有 create/refresh/retire/close | exclusive group | 打开失败无 catch，由 owner 记录 |
| model | ServiceLoader | `RoutingChatGateway` 遍历已安装插件，直接 `gateway(...)` | 无 close | 按 profile 选择 | 未知模型抛 `ApiException` |
| tool | ServiceLoader | 宿主直接 `plugin.tools(context)` | 每次新建实例，无 close | `ToolPlugins.permits/enabled/guard` + 角色策略 | 缺服务返回空表；停用抛 `ToolProblem` |
| device | ServiceLoader | 宿主 `all(DevicePlugin)` + `tools(context)` | 插件是单例，transport 无关闭 | 同工具 | transport 错误 `runCatching` 吞成 null |
| standard | ServiceLoader | **宿主从不 `create`**，只有测试枚举 | 宿主拥有 | 无插件级授权 | 构造失败直接中止 `Desktop` 初始化 |
| skill | 无 service | 不实例化；读 `PromptPack` | 无 | 无 | 无 |
| skin | 无 service | 不实例化；读 `skin-catalog.json` | 无 | 无 | 无 |

证据：`runtime/loading/src/plugin/Plugin.kt:19-103`；`PluginHost.kt:24-29,81-88`；`app/desktop-common/src/host/ConversationAssembly.kt:84-92`；`runtime/model/src/RoutingChatGateway.kt:40-58`；`app/desktop-host/src/host/ToolPlugins.kt:70-78,104,137-180,286-288`；`plugin/device/tailscale/src/TailscalePlugin.kt:16`；`app/desktop-host/test/host/PluginHostTest.kt:33-36`。

### 具体缺口

1. **`StandardPlugin` 只报能力，不贡献组件。** 5 个实现都只写 `id` + `capabilities`：`CardsPlugin.kt:6-8`、`ChatPlugin.kt:6-8`、`SettingsPlugin.kt:6-8`、`TasksPlugin.kt:6-8`、`VoicePlugin.kt:6-8`。真正的 `CardRepository`、`ChatController`、`Conversation`、`LibrarySettings`、`MemoStore`、`SpeechController` 全由 app 直接构造（`Desktop.kt:159-177,212-267,474-476`；`ConversationAssembly.kt:115-142`）。`todo` 没接上就是这条的结构性后果。
2. **app 直接依赖具体插件，插件不依赖 app。** 插件→app 没有依赖（好）；app→具体插件很重：`app/desktop-common/build.gradle.kts:24-29`、`app/desktop-host/build.gradle.kts:33-56`、`app/desktop-superagent-host/build.gradle.kts:33-46`、`platform/android/build.gradle.kts:217-229`。这使“换插件”实际要改宿主依赖。
3. **按名字硬编码的清单很多。** 例如 `WorkspaceBusinessTools.kt:35-50` 的 `"search"/"calculator"/"github"`、`SuperAgentTools.kt:78` 的 `"search"`、`ToolPlugins.kt:291` 的 kind 列表、`Desktop.kt:195` 的 `deepseek`、`ProfileTemplate.kt:46` 的 `deepseek`、`DesktopHttpRoutes.kt:370` 的 `"tailscale"`。这些不是用户可见配置，属于“分类表缺陷”。
4. **UI 不是插件贡献。** `plugin/standard/ui` 资源来自 `assembleWebAssets`，`dev/build/web-layout.json:1711-1751` 写死 `tasks/voice/chat/cards/settings` 片段，`index.template.html:104-106` 直接包含固定 id。这与 `docs/overview/plugin-architecture.md:8` 的“只经 PluginHost 取得”矛盾。
5. **BM13 只覆盖 ServiceLoader 的静态/元数据。** `pluginStateProblems` 检查 object/无参构造/顶层 var（`module-boundaries.mjs:398-490`），`RegistryStatelessnessTest` 比较两次元数据、工具名、provider（`RegistryStatelessnessTest.kt:27-62`）。漏了：StandardPlugin 分支、直接构造的组件、harness `create` 的状态、`PluginHost.create` 本身、实例字段（如 `TailscalePlugin.kt:16` 的 `configStore`）、工具实际执行。
6. **skill/skin 不是插件实例。** `SkillPlugin`/`SkinPlugin` 有接口无实现（`Plugin.kt:91-98`），数据分别走 `PromptPack` 和 `skin-catalog.json`。契约面保留可以，但要说明它们不是可加载插件。

### 目标形态

**一个组合根、一个贡献契约、一个能力来源。**

```text
DesktopComposition (app/desktop-common)
  └─ 唯一 PluginHost + 唯一 PluginContext
       ├─ harness 贡献：DesktopTaskHarness + 服务
       ├─ standard 贡献：cards/chat/settings/tasks/voice 的组件与工具
       ├─ tool/device 贡献：ChatTool / DeviceTransport
       ├─ model 贡献：gateway/session/options
       └─ skill/skin 贡献：提示词资源 / 皮肤资源
```

贡献契约（最小改动形态）：

```kotlin
interface Plugin {
    val id: String
    val kind: PluginKind
    val capabilities: Set<String>
    fun contribute(context: PluginContext): PluginContribution
}

data class PluginContribution(
    val capabilities: Set<String>,
    val tools: List<ChatTool> = emptyList(),
    val components: Map<Class<*>, Any> = emptyMap(),
)
```

做法：

- `PluginHost.create(kind,id,context)` 返回 `PluginContribution`，不再返回注册表对象（`PluginHost.kt:24-29`）。
- `ToolPlugin`/`DevicePlugin`/`StandardPlugin`/`ModelPlugin`/`HarnessPlugin` 退化成 `contribute` 的类型视图或直接删除。
- `StandardPlugin` 真正贡献组件：cards→`CardRepository`/`CardReadTools`/`CardTool`；chat→`ChatController`/`Conversation`/`SubmitReplyTool`；tasks→`MemoStore`/`MemoTool`；voice→`SpeechController`/`TtsSynthesizer`；settings→`LibrarySettings`/`InstalledSkins`。
- `DesktopHarnessPlugin`/`DesktopHarnessServices` 从 `app/desktop-common` 移到 `runtime/loading` 或 `runtime/api`，让插件模块不必依赖 app。
- 宿主只保留一个装配点；`WorkspaceBusinessTools` 的按 id 循环和 `ToolPlugins` 的第二份目录/`owner` 映射删除。

要删/要改的类与装配点：

| 类/装配点 | 证据 | 动作 |
| --- | --- | --- |
| `ToolPlugins` 第二份目录/owner 逻辑 | `ToolPlugins.kt:289-321` | 删；目录由插件元数据生成 |
| `WorkspaceBusinessTools` 手写循环 | `WorkspaceBusinessTools.kt:23-94` | 删；工具自己贡献 |
| `InstalledPlugins` 全局访问器 | `app/desktop-common/src/host/InstalledPlugins.kt:7-14` | 删；组合根持有 |
| `DesktopHarnessPlugin`/`DesktopHarnessServices` | `DesktopHarnessPlugin.kt:23-55` | 移到 runtime 契约 |
| `SuperAgentHarnessPlugin`/`SuperAgentBetaHarnessPlugin` 放在 app host | `SuperAgentHarnessPlugin.kt:11`；`SuperAgentBetaHarnessPlugin.kt:18` | 移到 harness 插件模块 |
| `ArxivPlugin`/`AlphaXivPlugin` 只声明 | `plugin/tool/search/src/research/ResearchCatalogPlugins.kt:11-22` | 折进 `SearchPlugin` |
| UI 固定片段 | `dev/build/web-layout.json:1711-1751`；`index.template.html:104-106` | 由插件贡献的 slot 生成 |
| `AskUserTool` 无引用 | `AskUserTool.kt:8` | 删或由 chat 贡献 |

## 三、更早发现 bug（用这两天的事故反推）

| 事故 | 本可更早抓住的层 | 最小可行测试 |
| --- | --- | --- |
| `todo` 工具从未被实例化，计划卡写不进去 | **真实装配测试**：不是手搓 fake，而是从产品默认组合根组装，断言每个注册 `ToolPlugin`/`StandardPlugin` 声明的工具真的出现在对应会话 | 用 `ProductDefaultAssemblyTest` 的入口启动默认 harness，列出会话工具名，断言包含 `todo`；再用真实 `ToolRegistry` 调一次 `action=list`。当前 `ProductDefaultAssemblyTest.kt` 没有覆盖标准插件工具 |
| 提示词文件夹用户移不动（用户操作被当成 agent） | **边界契约测试**：用户入口和 agent 入口的授权谓词分别测；同一动作在两条路径的结果必须可区分 | 用户编辑 `提示词/工作流/x` 成功；agent 编辑被拒；agent 新建 `提示词/草稿/y` 成功；agent 改/移草稿按文档规则。现有 `WorkflowPromptCardContract.kt:50,107-124` 只测用户路径 |
| 05 第 7 轮 35 分钟无回复（standing reply 在中转里被漏掉） | **有界等待 + 证据链**：standing 的 `pending` 必须有 deadline 和失败原文；主线长时间无输出要落证据 | 在 beta relay 注入“未认领输出”，断言 1 次重试后要么写入对话、要么在 deadline 内以“未并入的 deliveryId/原因”失败；覆盖应用重启后 pending 重放。`BetaConversationRelay.kt:136-149` 的问题是无超时、无失败证据 |
| 02 四次无效模型输出（间歇、没有原文证据） | **证据链**：`ModelFailure` 必须保存原始内容/工具参数/流事件；不能只报 `INVALID_OUTPUT` | 给 `ModelResponseCollector` 注入 4 种坏输出（结束后续写、零工具却调工具、坏 JSON、缺必需工具），断言失败对象带原文摘要和调用 ID，并落诊断。现有 `ModelLoopTest` 只断言失败 |
| 03 执行者停问（模拟用户没回答“继续”） | **状态机边测试**：`ask` 后用户不答不能无限等；要覆盖超时/放弃/重开 | 用真实 `QuestionStore` 建问题，模拟用户不答，断言宿主侧问题仍在、执行者不被误判完成、重开后可答；再测 `answer` 的 origin/scope/version 校验（`SuperAgentHarness.kt:40-104`） |
| 1.0.182 文件夹列表为空、暂存目录重叠、Windows 包缺 Git/无浏览器检查 | **真实产物测试**：空 profile 安装包启动；staging 重叠拒绝；包内 Git/浏览器可用性 | 干净 Windows profile 启动安装包并列出文件夹；`native-workspace-command.py:295-325` 的 staging 重叠反例；`checks.json` 增“包内 Git/浏览器”检查项。当前 `checks.json` 没有浏览器检查 |

### 分层策略（每次提交 / 每日 / 发版前）

| 层 | 内容 | 何时跑 | 耗时目标 |
| --- | --- | --- | --- |
| **1. 真实装配** | 从产品默认入口组装，断言每个插件贡献的工具/能力/组件进入正确会话；声明的工具名 == 实例名；默认 harness 的工具集快照 | 每次提交 | < 60 秒（不启动真实模型） |
| **2. 边界契约** | 工具声明/schema、`TicketGrant` 与角色表、状态机每条边、存储 schema、提示词 id/摘要、插件无状态（扩展 BM13 到 standard/harness） | 每次提交 | < 2 分钟 |
| **3. 确定性回归** | 每个线上 bug 先写离线复现；坏模型输出、standing 漏并、停问、迁移失败都用夹具 | 每次提交 | < 3 分钟 |
| **4. 有界等待** | 所有 wait/await 有 deadline；超时带阶段、输入、已收事件失败 | 每次提交 | 随用例 |
| **5. 证据链** | 无效模型输入/输出、工具失败、standing 未并入、交付失败都保存原因原文（脱敏） | 每次提交 | 随用例 |
| **6. 真实产物** | 干净 Windows profile + 安装包启动；包内 Git/浏览器；staging 重叠；大范围授权夹具 | 每日 + 发版前 | 10–25 分钟 |
| **7. 夜间真实用例** | DeepSeek `deepseek-flash` 五个用例；失败自动落 evidence；不作为确定性门禁阻塞发版 | 夜间 + 发版前观察 | 10–20 分钟 |

原则：模型随机性只进 7，不进确定性门禁；线上 bug 先补 3 的离线复现，再修实现；真实产物检查（6）只在隔离 profile/CI，不在当前桌面开窗。

## 四、简洁规则（可写进仓库文档和检查）

| 规则 | 怎么检查 | 违反时怎么失败 |
| --- | --- | --- |
| R1 一个职责只有一条产品路径；新增第二条必须先删旧的 | 评审 + `module-layout`/`module-boundaries` 的 owner 规则；对同名职责加结构检查 | 检查报“重复职责 owner”并列出两条路径 |
| R2 配置/清单只允许一个事实来源（工具、阶段、提示词、授权、存储） | `stages.py check` 类校验；插件目录由元数据生成；`tools.json` 由角色表派生 | 第二份清单出现时测试比对失败 |
| R3 插件不得持有进程级可变状态，不得依赖 app | 扩展 BM13：object/companion/top-level var、实例字段白名单、Gradle 依赖反向检查 | `verifyPluginBoundaries` 失败 |
| R4 任何 `catch`/`runCatching` 不得静默吞掉可诊断错误 | 静态检查 catch 块是否记录/重抛；重点看 `runCatching{}.getOrDefault` | 检查列出吞错点；关键路径测试断言有诊断 |
| R5 任何等待必须有超时和可读失败 | 搜索 `await/join/sleep/wait`，要求 deadline；测试注入超时 | 超时用例必须给出阶段+原因，否则失败 |
| R6 任何“按名字列表”的分类表都视为缺陷（除非用户可见配置） | 搜索工具/插件 id 字面量；对照注册表 | 新名字未在单一注册表登记则失败 |
| R7 删除优先于抽象；新增抽象必须伴随删除同等体量代码 | 评审指标：净增行数、被删重复路径 | 无删除的“抽象”PR 退回 |
| R8 声明即执行：能力/风险/资源/工具声明必须被同一处执行，否则删除 | 能力元数据消费点检查 + 反例 | `resources`/`IRREVERSIBLE` 声明了却不生效则失败 |
| R9 插件声明与实例必须一致 | 装配时校验 `Plugin.tools` == `tools(context)` 名称 | 启动失败并列出差异 |
| R10 真实装配入口优先于手搓 fake | 评审 + 测试目录规则；产品默认组合根测试 | 新插件没有真实装配测试则失败 |

## 五、建议执行顺序

### 第一批：零引用/不可达，先删（低风险）

按“风险×体量”排序，逐条一行：

1. `runtime/api/src/capability/Capability.kt`（184 行）——删文件 + `TicketGrant.kt:3,79` 无用重载 + 测试/allowlist。证据：仅无用重载引用。
2. `CardPatch` 写入栈（`CardPatch.kt` 208 行 + `CardRepository.patch` 约 65 行）——生产无调用者，只有 4 个测试文件。证据：`CardRepository.kt:371-435`。
3. `data/src/sync/AppearancePreferences.kt` + 测试（79+114 行）——已被 `LibraryAppearance` 取代。证据：生产只读 `LibraryAppearance`。
4. 旧 GitHub 链（`GitHubTool.kt` 122 + `GitHubWrites.kt` 103 + `MaintainedCardLibrary.kt` 21）——产品只注册 `github_repository`。证据：`GitHubPlugin.kt:11`。
5. `platform/android/src/power/DeviceBattery.kt`（92 行）——零引用。
6. `app/desktop-host/src/host/execution/LocalShell.kt`（37 行）——零生产引用且绕过 supervisor。
7. `app/desktop-host/src/host/tools/ReductionDevelopmentTool.kt`（43 行）——零构造点。
8. `plugin/skill/src/jvm/WorkerSkillCatalog.kt`（28 行）——删时同步 allowlist/角色名文档。
9. `app/desktop-host/src/host/tools/AskUserTool.kt`（22 行）。
10. `runtime/loading/src/tool/WorkspaceBuiltinTools.kt`（9 行）、`data/src/sync/HistorySync.kt`（9 行）。
11. `logging/runtime-adapter/src/RecordedDiagnostics.kt` 只删 `RecordedDiagnostics` 类（12 行），保留 `span`/`RecordedSpan`/`RecordedCapture`。
12. `runtime/api/src/model/ModelTransport.kt` 两个只被 archive 用的类型别名（10 行），保留 `ModelTransportResponse`。

### 第二批：需要同步测试/清单/装配

1. `todo` 接入：让 `TasksPlugin.contribute` 产出 `MemoTool`，并在默认组合根真实装配测试中断言可调用。参照 beta 分支已有接线提交 `e3e1e033`（不在当前 HEAD）。
2. 统一任务计数：选 `orchestrator.sqlite` 或 `SessionProjection` 一个来源，删另一个；计数和明细读同一 `TicketFacts`。
3. 插件声明/实例一致性校验 + 目录由元数据生成，删 `permits ?: true`。
4. 结果上限统一：至少去掉 shell 的 64 KiB 模型上限，让 `LongResults` 能恢复。
5. 去掉按工具名的重复授权/启用表，改由一次注册派生。
6. 修 Windows shell supervisor 协议（`WorkspaceBash` 帧 vs Windows `argv`），补跨平台 supervisor 契约测试。
7. 发布：把 `ship`/`release` 顺序写进 manifest；suite 名一处派生。

### 第三批：等用户试用结论 / 结构改造

1. 删旧 `SuperAgentHarnessPlugin` + service 行 + 旧专用分支；保留共享的 `SuperAgentTools`/`WorkspaceBusinessTools`/`SuperAgentHarness`（beta 依赖）。
2. beta 与旧 harness 的 session-log/问题/交付真正隔离，或改正“不读写”文档。
3. 插件统一贡献契约 + 一个组合根；把标准组件和 harness 插件移出 app。
4. UI slot 化，去掉 `web-layout.json` 固定片段。
5. `archive/` 是否移出仓库由用户决定；`plugin/harness/opencode` 不存在，无需处理；`panel` 参与构建，不要误删。

### 报告给用户的清单

- **可删/可合并（风险×体量）**：Capability API（184，零引用）、CardPatch 栈（约 273，不可达）、旧 GitHub 链（约 246+测试）、AppearancePreferences（193 含测试）、DeviceBattery（92）、LocalShell（37）、ReductionDevelopmentTool（43）、WorkerSkillCatalog（28）、AskUserTool（22）、WorkspaceBuiltinTools/HistorySync（18）、RecordedDiagnostics 类（12）、ModelTransport 别名（10）。
- **推翻的线索**：6 组同名概念不是重复；`Capability` 仍是真重复但“零引用”已过期；`sessions.sqlite` 不是可重建缓存；beta 未实现“不直读工单库”且与旧 harness 共用 session-log；`stages.json` 唯一但顺序仍硬编码；`plugin/harness/opencode` 不存在。
- **插件化目标**：一个组合根、一个 `Plugin.contribute` 契约、一个能力来源；删除 `ToolPlugins` 第二注册表、`WorkspaceBusinessTools` 手写循环、`InstalledPlugins` 全局、app 内 harness 插件类；标准插件贡献真实组件与工具。
- **早发现分层**：每次提交跑真实装配 + 边界契约 + 确定性回归 + 有界等待 + 证据链；每日跑真实产物；夜间跑 DeepSeek 五用例，失败落 evidence，不阻塞确定性门禁。
- **简洁规则**：R1–R10 见上，每条有静态检查/测试/评审与失败方式。
- **执行顺序**：先删零引用（第一批），再接 `todo`/统一计数/声明校验/结果上限/shell 协议（第二批），最后统一插件契约、隔离 harness、UI slot 化，并等用户试用结论删旧链路。

## 验证

- 写报告前用 `git grep`、`wc -l`、`META-INF/services`、`stages.py`、`checks.json` 逐条核对；没有运行 Gradle 门禁、发布、安装或真实模型。
- 报告路径遵循 `dev/checks` 目录约定；写完后运行 `npm run test:layout --prefix dev/checks`，确认报告位置与链接/角色名/仓库约定没有破坏门禁。
