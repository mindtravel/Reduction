# 死代码与冗余设计审计

- 审计对象：worktree `~/reduction-tasks/dead-code-audit`，分支 `task/dead-code-audit`，基线 `arch/next`（`e4b3007f`）。
- 性质：只读审计。没有修改产品代码、没有删除文件、没有运行发布或安装、没有 push。
- 证据方法：`git grep -w` 全量被跟踪文件；读 `settings.gradle.kts`、各 `build.gradle.kts`、`META-INF/services`、`AndroidManifest.xml`；核对按全限定类名启动的脚本；运行 `npm run test:layout --prefix dev/checks`。

## 先说结论

真正“声明了、产品里没人调用、也没有被反射或清单接住”的代码不多，但体量最大的存量是 `archive/`：154 个被跟踪文件、约 1.9 MB、140 个 Kotlin 文件共 24,906 行，已经不参与构建。线上代码里最值得先删的是 `runtime/api/src/capability/Capability.kt`（184 行，和 `runtime/tool/src/registry/Capability.kt` 是两套同名设计，前者零引用），以及几个只被声明、连测试都不碰的小工具类。另有一组“只在测试/手工探针里活着”的产品代码（旧 GitHub 工具链、`SelectedPersonalCards`、`RunLedgerDatabase`、`WindowsRunGrants`），它们不是传统意义的死代码，但需要产品确认是否还保留。

线索里我推翻了 7 条：`DesktopPreviewModelKeys`、`DesktopPreviewProfile`、`Zhihu` 历史 MCP 入口、`MaintainedCardLibrary`、`RunLedgerDatabase`、`WindowsRunGrants`、`SelectedPersonalCards`。另外 6 组“同名/双份概念”里，只有第一组是真正的两套实现，其余都是合理的别名、分层或接口/实现关系。

## 口径

- “产品代码”指 `app/`、`platform/`、`runtime/`、`data/`、`logging/`、`plugin/` 下会被编进构建的 main source。
- “零引用”指除声明文件本身外，没有任何被跟踪文件以类型名、全限定名、字符串名、资源清单或脚本路径引用它。
- `archive/` 和 `docs/archive/` 是冻结记录，不按当前代码审查。
- 测试、fixture、`dev/checks` 是资产。只有“产品类只被测试构造，生产入口完全没有调用”时，才单列为“仅测试存活”，不直接算死代码。

## 模块级地图

`settings.gradle.kts:38` 只注册 `app`、`platform`、`runtime`、`data`、`logging`、`plugin`，以及 `dev/checks/integration` 下的测试模块。`archive/` 没有出现在 `include` 或任何根任务里，`dev/build/source-manifest.gradle.kts` 的打包 glob 也不包含 `archive/`。

| 类别 | 模块/目录 | 判定 |
| --- | --- | --- |
| 桌面/Android 根 | `:app:desktop-host`、`:app:desktop-superagent-host`、`:platform:android` | 生产根 |
| 由根任务打包或装载 | `:platform:windows`、`:platform:wsl`、`:plugin:harness:superagent:panel` | 生产模块；前两者通过 `META-INF/services` 和 `build.gradle.kts:309` 的 `installDist` 装载，panel 由 `build.gradle.kts:368` 的 bundle 任务打包 |
| 生产库 | `runtime/*`、`data`、`logging/*`、`plugin/**` 下其余模块 | 均能从三个生产根或根任务到达 |
| 仅测试 | `dev/checks/integration/*`、`dev/checks/data` 下的 instrumentation 源码、`tests/**/*.mjs` | 测试资产 |
| 非 Gradle 模块 | `services/account`（Go 服务）、`plugin/skin`（皮肤资源）、`platform/apple/README.md`（预留） | 不是死模块；`services/account` 由 `.github/workflows/verify-release.yml` 和发布脚本使用，`plugin/skin` 由 `dev/build/build-skins.mjs` 读取 |
| 上游原型/归档 | `archive/**` | 不参与构建；是否移出仓库等用户决定 |
| 线索中的 `plugin/harness/opencode` | 当前 worktree 不存在该目录，也无被跟踪文件 | 这条线索在本 worktree 无法复核 |

从生产根做可达性分析后，只有三个模块不是根的直接 `project(...)` 依赖：`:platform:windows`、`:platform:wsl`、`:platform:relay-supervisor`。前两个是平台 SPI，由根任务 `:platform:windows:installDist` / `:platform:wsl:installDist` 打包（`build.gradle.kts:309-310`）；后一个由 `:platform:windows` 依赖并随它打包，所以都不是死模块。

## ServiceLoader 注册清单

被跟踪的 service 文件共 24 个，登记 27 个类。去掉 `archive/` 的 2 个后正好是线索里说的 25 个；其中 1 个是测试类，实际生产注册 24 个。这些类不能按“名字出现次数”当死代码。

| service 文件 | 注册类 |
| --- | --- |
| `app/desktop-superagent-host/resources/META-INF/services/...Plugin` | `SuperAgentHarnessPlugin`、`SuperAgentBetaHarnessPlugin` |
| `archive/plugin/model/chatgpt-dot/.../Plugin` | `ChatGptDotPlugin`（归档，不打包） |
| `archive/plugin/model/chatgpt/.../Plugin` | `ChatGptPlugin`（归档，不打包） |
| `platform/windows/resources/META-INF/services/...DesktopPlatform` | `WindowsDesktopPlatform` |
| `platform/windows/resources/META-INF/services/...WorkspaceSupervisorFactory` | `WindowsWorkspaceCommandSupervisorFactory` |
| `platform/wsl/resources/META-INF/services/...DesktopPlatform` | `WslDesktopPlatform` |
| `platform/wsl/resources/META-INF/services/...WorkspaceSupervisorFactory` | `LinuxWorkspaceCommandSupervisorFactory` |
| `plugin/device/mika/.../Plugin` | `MikaPlugin` |
| `plugin/device/tailscale/.../Plugin` | `TailscalePlugin` |
| `plugin/model/completions/.../Plugin` | `CompletionsPlugin` |
| `plugin/model/deepseek/.../Plugin` | `DeepSeekPlugin` |
| `plugin/standard/cards/.../Plugin` | `CardsPlugin` |
| `plugin/standard/chat/.../Plugin` | `ChatPlugin` |
| `plugin/standard/settings/.../Plugin` | `SettingsPlugin` |
| `plugin/standard/tasks/.../Plugin` | `TasksPlugin` |
| `plugin/standard/voice/resources/plugin/META-INF/services/...Plugin` | `VoicePlugin`（`resources/plugin` 是资源根，映射到类路径根） |
| `plugin/tool/article/.../Plugin` | `ArticlePlugin` |
| `plugin/tool/calculator/.../Plugin` | `CalculatorPlugin` |
| `plugin/tool/email/.../Plugin` | `EmailPlugin` |
| `plugin/tool/github/.../Plugin` | `GitHubPlugin` |
| `plugin/tool/search/.../Plugin` | `SearchPlugin`、`ArxivPlugin`、`AlphaXivPlugin` |
| `plugin/tool/wechat/.../Plugin` | `WeChatPlugin` |
| `plugin/tool/zhihu/.../Plugin` | `ZhihuPlugin` |
| `runtime/loading/test/resources/META-INF/services/...Plugin` | `CountingPlugin`（仅测试） |

## 线索逐条核实

“结论”里 `死` 表示当前生产代码零调用，且没有被反射/清单/脚本接住；`仅测试` 表示生产入口不再使用，但仍有活测试或手工探针构造；`活` 表示线索被推翻。

| # | 文件/类型 | 行数 | 结论 | 证据 | 删除时要同步改 |
| --- | --- | --- | --- | --- | --- |
| 1 | `runtime/api/src/capability/Capability.kt`：`CapabilityId`、`CapabilityContext`、`CapabilityCallContext`、`EffectiveCapabilities` 等 | 184 | **死** | 全仓库只有本文件出现这些类型；唯一外部提及是 `docs/archive/plugin/tool/search.md:62,77`。活的登记/派发在 `runtime/tool/src/registry/Capability.kt`，被 `ToolRegistry.kt:34-36` 和 `CapabilityDispatcher.kt:29-30` 使用 | 无代码引用；可选给归档文档加“已被替代”注记 |
| 2 | `runtime/loading/src/tool/WorkspaceBuiltinTools.kt` | 9 | **死** | `git grep -w WorkspaceBuiltinTools` 只有声明 | 无 |
| 3 | `data/src/sync/HistorySync.kt` | 9 | **死** | `git grep -w HistorySync` 只有声明 | 无 |
| 4 | `app/desktop-host/src/host/tools/AskUserTool.kt` | 22 | **死** | 只有声明；工具名 `ask_user` 也没有第二处出现 | 无 |
| 5 | `app/desktop-host/src/host/tools/ReductionDevelopmentTool.kt` | 43 | **死**（新发现） | 只有声明；全仓库没有构造点，`develop_reduction` 只在本文件出现；`dev/maintenance/session/develop.py` 仍在，但没有任何构建/检查调用它 | 无；是否同时删 `develop.py` 需单独决定 |
| 6 | `data/src/sync/AppearancePreferences.kt` + `data/test/sync/AppearancePreferencesTest.kt` | 79 + 114 | **死 + 只测死代码** | 生产外观已走 `plugin/standard/settings/src/LibraryAppearance.kt`，由 `app/desktop-host/src/host/Desktop.kt:476` 装配；`appearance.json` 只在旧库迁移里被识别为历史文件（`plugin/standard/cards/src/OpenPersonalLibrary.kt:18`、`dev/checks/integration/application/test/kotlin/PersonalCutoverTest.kt:18`），不再由这个类读取 | 删两个文件即可；不要删迁移里对 `appearance.json` 的识别 |
| 7 | `app/desktop-host/src/host/execution/LocalShell.kt` | 37 | **死** | 当前活代码只有声明；`archive/app/desktop-host/src/host/DesktopLegacyActivity.kt:3` 和归档测试引用它。活测试里同名的 `LocalShell` 是另一个包里的 fixture（`dev/checks/integration/application/test/kotlin/feature/chat/model/tools/LocalShell.kt:12`） | 只影响归档；归档不构建 |
| 8 | `plugin/skill/src/jvm/WorkerSkillCatalog.kt` | 28 | **死（需清单同步）** | `WorkerSkillCatalog` 只有声明；同文件的 `PromptPack.archive` 也没有调用者。唯一外部提及是 `dev/checks/docs/role-name-allowlist.json:909` 和 `docs/dev/role-names.md:178` | 删文件；同时删 allowlist 条目和 `docs/dev/role-names.md` 对应行；`workflow` 资源仍被测试直接读取，不要误删 |
| 9 | `app/desktop-host/src/host/DesktopPreviewModelKeys.kt` | 62 | **活（推翻）** | `dev/maintenance/desktop-preview.mjs:276` 用全限定类名启动它 | 无 |
| 10 | `app/desktop-host/src/host/DesktopPreviewProfile.kt` | 166 | **活（推翻）** | `dev/maintenance/desktop-preview.mjs:98,274,375` 用全限定类名启动它；另有 `dev/checks/integration/desktop-windows/test/host/DesktopPreviewProfileTest.kt:67,85,93` | 无 |
| 11 | `Zhihu` 历史 MCP 入口（线索中的 `Zhihu*Mcp`） | 59 | **活（推翻，A 类历史入口）** | `dev/checks/integration/application/plugin-tools/plugin-calls.cjs:28` 用全限定类名启动；allowlist 把它登记为历史已注册客户端入口（`dev/checks/docs/role-name-allowlist.json:26-30`） | 无；删它会破坏旧客户端会话 |
| 12 | `plugin/standard/cards/tools/src/MaintainedCardLibrary.kt` | 21 | **仅测试/旧工具链（推翻“测试也不引用”）** | 活探针 `dev/checks/integration/desktop-wsl/test/LinuxDesktopUiProbe.kt:95` 构造它；生产里只被旧 `GitHubTool` 使用 | 和旧 GitHub 工具链一起处理，见 P1 |
| 13 | `data/src/storage/RunLedgerDatabase.kt` | 103 | **活（推翻“测试不引用”）** | 多个活测试构造：`dev/checks/integration/desktop-windows/test/integration/RunLedgerStorageContract.kt:56,136,194`、`dev/checks/integration/desktop-windows/test/support/TestAgentLedger.kt:10`；`docs/data/storage.md:61` 仍把它列为 `LedgerConnection` 的使用者 | 若要删，需同时改 `runtime/api/src/storage/RunLedger.kt`、上述测试和文档；不建议第一批删 |
| 14 | `platform/windows/src/WindowsRunGrants.kt` | 约 30 | **仅测试（推翻“测试不引用”）** | 活测试 `dev/checks/integration/desktop-windows/test/host/WindowsPermissionSaveContract.kt:77,86` 直接调用 `update/permits` | 先确认产品是否还应调用它；若要删，连带删这条测试路径 |
| 15 | `plugin/harness/shared/src/FrozenCards.kt` 中的 `SelectedPersonalCards` | 143-151（9 行） | **仅测试（推翻“测试不引用”）** | 活测试 `dev/checks/integration/superagent-runtime/test/FrozenCardsTest.kt:36` 使用；生产改用 `FrozenCards` / `WorkspaceCardExchange`（`plugin/harness/shared/src/WorkspaceCardExchange.kt:7-15`） | 若要删，先改 `FrozenCardsTest` |
| 16 | `runtime/api/src/model/ModelTransport.kt` 的 `ModelStreamingTransport` | 1 | **死（归档专用）** | 只在 `archive/plugin/model/chatgpt-dot/src/GptDotGateway.kt:12,19` 和 `GptDotModelSession.kt:10,24` 使用；归档不构建 | 同文件的 `ModelTransport` 也只被归档使用；`ModelTransportResponse` 仍是活接口，**不要**整文件删 |

补充：线索里的“同名/双份概念”核实结果见下一节；`plugin/harness/opencode` 在本 worktree 没有目录也没有被跟踪文件。

## 同名/同概念设计

| 组 | 判定 | 证据 | 建议 |
| --- | --- | --- | --- |
| `Capability`（`runtime/api/src/capability` vs `runtime/tool/src/registry`） | **同一职责的两套实现**，前一套已死 | 见上表 #1；活实现被 `ToolRegistryTest.kt`、`CapabilityDispatcherTest.kt` 覆盖 | 删 `runtime/api/src/capability/Capability.kt`；保留 registry 版本 |
| `SearchResult`（`runtime/api/src/model/SearchGateway.kt` vs `runtime/api/src/search/Search.kt`） | 合理别名，不是两份实现 | `SearchGateway.kt:3` 是 `typealias SearchResult = ...search.SearchResult` | 保留；若嫌别名绕，可在后续把 import 统一到 `search` 包 |
| `ModelPlugin`（`runtime/loading/src/plugin/Plugin.kt:71` vs `runtime/model/src/ModelPlugin.kt:12`） | 合理分层：前者是插件种类标记，后者是模型会话契约并继承前者 | `runtime/model/src/ModelPlugin.kt:12` 明确 `: PluginModelContract`；`ModelSelections`、`RoutingChatGateway` 用后者 | 保留 |
| `PromptVersion`（`runtime/api/src/prompt/PromptLibrary.kt:6` vs `plugin/harness/superagent/runtime/src/app/RuntimePrompts.kt:53`） | 同名不同物：一个是提示词库条目（id/model/text），一个是运行时修订快照（revision/savedAt/source） | 两处字段和调用方完全不同 | 保留；若想减少搜索歧义，可改名为 `PromptLibraryVersion` / `PromptRevision`，但不是死代码 |
| `SpeechController`（`runtime/api/src/audio/SpeechController.kt:9` vs `plugin/standard/voice/src/SpeechController.kt:17`） | 接口与实现，合理 | 实现类 `: com.mindtravel.reduction.runtime.api.audio.SpeechController`（`SpeechController.kt:22`） | 保留 |
| `AssistantToolsBinding`（`runtime/loading/src/tool/AssistantToolsBinding.kt:3` vs superagent runtime） | 合理别名 | `plugin/harness/superagent/runtime/src/host/assistant/AssistantTools.kt:52` 是 `typealias` 到 loading 版本 | 保留 |
| `GptRealtimeSession.ToolCall/ToolResult`（`plugin/standard/voice/src/realtime/GptRealtimeSession.kt:71,81`） | 实时语音协议自己的局部类型，和 `runtime/api/model/ChatValues.kt:23` 的 `ToolCall`、`runtime/tool/src/ToolFactory.kt:39` 的 `ToolResult` 不同物 | 调用点 `app/desktop-host/src/capture/OpenAiDesktopVoice.kt:57-65` 明确用 `GptRealtimeSession.ToolCall` | 保留；可选改名为 `RealtimeToolCall` / `RealtimeToolResult` 减少歧义 |

## 新发现（线索之外）

| 文件/类型 | 体量 | 结论 | 证据 |
| --- | --- | --- | --- |
| 旧 GitHub 工具链：`plugin/tool/github/src/GitHubTool.kt`、`GitHubWrites.kt`、`GitHubToolTest.kt`、`MaintainedCardLibrary.kt` | 120 + 103 + 42 + 21 行 | **产品不再注册，只剩手工探针和单测** | 活插件 `GitHubPlugin.kt:11` 只注册 `github_repository`（`PublicRepositoryTool`）；`GitHubTool` 只被 `LinuxDesktopUiProbe.kt:95` 和 `GitHubToolTest.kt:16` 构造。删除后 `runtime/loading/src/tool/ProgramCards.kt:10-25` 的 `MaintainedCards`/`MaintainedCard` 也会失去活使用者；`runtime/api/resources/prompts/catalog/tool/github/*` 和 `plugin/tool/github/build.gradle.kts:16` 的 jsoup 依赖可一并退场 |
| `platform/android/src/power/DeviceBattery.kt` | 92 行 | **死** | 全仓库只有本文件出现 `DeviceBattery`；不在 `AndroidManifest.xml`，也没有反射名 |
| `logging/runtime-adapter/src/RecordedDiagnostics.kt` 的 `RecordedDiagnostics` 类 | 12 行（类本身） | **死** | 只有声明；同文件的 `DiagnosticLog.span` 是活的（`app/desktop-host/src/host/ToolPlugins.kt:183`、`plugin/standard/chat/src/conversation/Conversation.kt:574` 等），`RecordedSpan`/`RecordedCapture` 也被 `span` 使用。只删类，不要整文件删 |
| `runtime/api/src/model/ModelTransport.kt` 的两个函数类型别名 | 10 行 | **仅归档使用** | `ModelTransport` 见 `archive/plugin/model/chatgpt*/...`；`ModelStreamingTransport` 只被 `GptDotGateway`/`GptDotModelSession` 使用 |
| `archive/` | 154 文件 / 约 1.9 MB / 24,906 行 Kotlin | **上游原型/归档，不参与构建** | `settings.gradle.kts:38` 不注册 `archive`；`dev/build/source-manifest.gradle.kts:5` 的打包 glob 不含它；`git grep` 没有构建脚本按路径引用它 |
| `plugin/harness/opencode` | 0 个被跟踪文件 | **本 worktree 不存在该目录** | `ls` 不存在，`git ls-files` 为空；线索描述无法在当前 worktree 复核 |

## 优先级与执行顺序

### P0：零引用、可一次删干净

按“删除风险 × 体量”从高到低：

1. `runtime/api/src/capability/Capability.kt`（184 行，零引用，概念重复）。
2. `data/src/sync/AppearancePreferences.kt` + 测试（193 行合计，已被 `LibraryAppearance` 取代）。
3. `platform/android/src/power/DeviceBattery.kt`（92 行，零引用）。
4. `app/desktop-host/src/host/tools/ReductionDevelopmentTool.kt`（43 行，零引用）。
5. `app/desktop-host/src/host/execution/LocalShell.kt`（37 行，只剩归档）。
6. `plugin/skill/src/jvm/WorkerSkillCatalog.kt`（28 行，删时同步 allowlist 和角色名文档）。
7. `app/desktop-host/src/host/tools/AskUserTool.kt`（22 行）。
8. `runtime/loading/src/tool/WorkspaceBuiltinTools.kt`（9 行）。
9. `data/src/sync/HistorySync.kt`（9 行）。
10. `runtime/api/src/model/ModelTransport.kt` 的两个类型别名（10 行）；保留 `ModelTransportResponse`。
11. `logging/runtime-adapter/src/RecordedDiagnostics.kt` 中只删 `RecordedDiagnostics` 类（12 行）；保留 `span`、`RecordedSpan`、`RecordedCapture`。

这组不需要迁移；改完跑模块编译和 `npm run test:layout --prefix dev/checks` 即可。

### P1：需要同时改测试/探针/清单

1. 旧 GitHub 工具链（约 286 行产品代码 + 42 行测试）：
   - 把 `LinuxDesktopUiProbe.kt:95` 改用 `PublicRepositoryTool`，或删掉这段旧工具探针；
   - 删 `GitHubToolTest.kt`；
   - 删 `MaintainedCardLibrary.kt`，并确认 `ProgramCards.kt` 里 `MaintainedCards`/`MaintainedCard` 没有其他活使用者后一起删；
   - 删 `runtime/api/resources/prompts/catalog/tool/github/*` 并重新生成 `catalog.json`；
   - 删 `plugin/tool/github/build.gradle.kts:16` 的 jsoup 依赖（`GitHubTool.kt:70,91` 是唯一使用者）。
2. `SelectedPersonalCards`（9 行）与 `FrozenCardsTest.kt:36`：先确认超级代理是否还需要这个公开入口，再决定“删类 + 改测试”或“保留”。
3. `RunLedgerDatabase` + `RunLedger` 接口：先确认旧账本是否还会被恢复/回放；若不会，删类、接口、`RunLedgerStorageContract`、`TestAgentLedger` 辅助和文档 `docs/data/storage.md:61` 的表述。
4. `WindowsRunGrants`：先确认产品是否还应调用它；当前只有 `WindowsPermissionSaveContract.kt` 在调用。若确认不需要，删对象并改测试。

### P2：等用户试用结论

- `archive/`：删除或移到独立仓库都不会影响构建，但它保存的是历史验收和原型，建议由用户决定何时移出。
- `SkillPlugin` / `SkinPlugin` 两个接口：当前没有实现类，但它们是插件种类词表的一部分（`PluginHost.kt:76-77`），属于契约面，不建议当死代码删。
- `PromptVersion` / `GptRealtimeSession.ToolCall` 等只是命名歧义，不是死代码；改名属于低优先清理。

### 不要动

- `META-INF/services` 登记的 24 个生产类，以及 `DesktopPreviewModelKeys`、`DesktopPreviewProfile`、`Zhihu` 历史 MCP 入口：它们由 ServiceLoader、清单或全限定类名脚本装载。
- `:platform:windows`、`:platform:wsl`、`:platform:relay-supervisor`、`:plugin:harness:superagent:panel`：不是根的直接 `project(...)` 依赖，但由根任务或 SPI 装载。
- `services/account`、`plugin/skin`、`tests/**/*.mjs`、`dev/checks/**`：不是死模块或测试资产。
- `RunLedgerDatabase`、`SelectedPersonalCards`、`WindowsRunGrants` 在确认产品行为前不要按“零引用”删除。

## 验证

- 写报告前已运行 `npm run test:layout --prefix dev/checks`，42 个检查全部通过。
- 写报告后再运行同一命令，确认报告位置和仓库约定没有破坏门禁。
- 按任务要求没有运行 Gradle 门禁，没有跑发布/安装，没有删除产品或测试代码。
