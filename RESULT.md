状态: 完成

## 改动文件

新增模块与文件:
- app/desktop-superagent-host/build.gradle.kts
- app/desktop-superagent-host/resources/prompts/worker-deliverables.md（从 desktop-host 迁入）
- runtime/api/src/audio/SpeechEngine.kt（SpeechEngine / SilentSpeechEngine / Cue）

从 app/desktop-host 迁入 app/desktop-superagent-host（保留包名）:
- src/host/DesktopSuperAgent.kt
- src/host/DesktopRuntime.kt
- src/host/DesktopTaskHarness.kt
- src/host/DesktopSuperAgentProvider.kt
- src/host/WorkspaceDatabases.kt
- src/host/DesktopPersonalWorkspace.kt
- src/host/DesktopWorkspaceRegistry.kt
- src/host/DesktopStartup.kt
- src/host/WorkspaceBusinessTools.kt
- src/host/InstalledPlugins.kt
- src/host/WorkspaceChatAttachments.kt
- src/host/SuperAgentTools.kt
- src/superagent/DesktopSuperAgentWorkspaceHost.kt
- src/superagent/ConversationDeliveryDesktop.kt
- src/superagent/WorkspaceAccessPolicy.kt
- src/superagent/WorkspaceConversationSource.kt
- src/superagent/WorkspaceToolBindings.kt
- src/work/DesktopWorkspaceRepository.kt
- src/work/DesktopWorkspaceProviders.kt
- src/work/DesktopWorkspaceToolFactory.kt
- src/work/WorkspaceBusinessResources.kt
- test/WorkspaceStartupTest.kt

修改:
- app/desktop-host/build.gradle.kts（implementation new module + compile friend-path）
- plugin/standard/chat/build.gradle.kts（移除对 plugin:standard:voice 的依赖）
- plugin/standard/chat/src/conversation/ChatController.kt（改用 runtime:api 的 SpeechEngine/Cue）
- plugin/standard/voice/src/SpeechController.kt（实现 SpeechEngine）
- plugin/standard/voice/src/SpokenCues.kt（Cue 改为 runtime:api 类型的 typealias）
- dev/checks/integration/delivery-benchmarks/build.gradle.kts（依赖并 friend 新模块，移除 voice）
- dev/checks/integration/delivery-benchmarks/runner/BenchmarkChain.kt（空语音实现、最小 CompanyToolPlugins、同步 workspace delivery 回调名）
- dev/checks/integration/module-boundaries.mjs（新模块白名单）
- dev/checks/integration/module-layout.test.mjs（迁入文件路径）
- dev/checks/integration/agent-tool-independence.mjs（新模块 superagent 子目录仍作为宿主适配层）
- dev/release/source_archive.py（APP_MODULE_DIRS 增加新模块）
- dev/checks/integration/{desktop-superagent,desktop-windows,desktop-wsl}/build.gradle.kts
- dev/checks/integration/desktop-windows/windows-native.gradle.kts

## 验收命令与结果

### 1. 编译 / 宿主测试

```bash
. dev/build/env.sh && ./gradlew :app:desktop-superagent-host:compileKotlin :app:desktop-host:compileKotlin :app:desktop-host:test :dev:checks:integration:delivery-benchmarks:compileKotlin
```

结果：BUILD SUCCESSFUL（末尾 30 行）

```text
> Task :plugin:standard:cards:checkCardWriteContract
Card-write receipt contract verified
> Task :plugin:standard:cards:checkKotlinGradlePluginConfigurationErrors SKIPPED
> Task :assembleWebAssets UP-TO-DATE
> Task :plugin:standard:ui:processResources UP-TO-DATE
> Task :plugin:standard:ui:classes UP-TO-DATE
> Task :plugin:standard:ui:jar UP-TO-DATE
> Task :plugin:standard:cards:compileKotlin UP-TO-DATE
> Task :plugin:standard:cards:compileJava NO-SOURCE
> Task :plugin:standard:cards:processResources NO-SOURCE
> Task :plugin:standard:cards:classes UP-TO-DATE
> Task :plugin:standard:cards:jar UP-TO-DATE
> Task :plugin:standard:cards:tools:compileKotlin UP-TO-DATE
> Task :plugin:standard:cards:tools:compileJava NO-SOURCE
> Task :plugin:standard:cards:tools:classes UP-TO-DATE
> Task :plugin:standard:cards:tools:jar UP-TO-DATE
> Task :plugin:standard:chat:compileKotlin UP-TO-DATE
> Task :plugin:standard:chat:compileJava NO-SOURCE
> Task :plugin:standard:chat:classes UP-TO-DATE
> Task :plugin:standard:chat:jar UP-TO-DATE
> Task :app:desktop-superagent-host:compileKotlin UP-TO-DATE
> Task :app:desktop-superagent-host:compileJava NO-SOURCE
> Task :app:desktop-superagent-host:classes UP-TO-DATE
> Task :app:desktop-superagent-host:jar UP-TO-DATE
> Task :app:desktop-host:compileKotlin UP-TO-DATE
> Task :app:desktop-host:compileJava NO-SOURCE
> Task :app:desktop-host:classes UP-TO-DATE
> Task :app:desktop-host:jar UP-TO-DATE
> Task :dev:checks:integration:delivery-benchmarks:compileKotlin UP-TO-DATE
> Task :app:desktop-host:compileTestKotlin UP-TO-DATE
> Task :app:desktop-host:compileTestJava NO-SOURCE
> Task :app:desktop-host:testClasses UP-TO-DATE
> Task :app:desktop-host:test UP-TO-DATE
BUILD SUCCESSFUL in 2s
144 actionable tasks: 1 executed, 143 up-to-date
```

### 2. 基准最小 classpath

```bash
. dev/build/env.sh && ./gradlew :dev:checks:integration:delivery-benchmarks:dependencies --configuration runtimeClasspath 2>/dev/null | grep -E "desktop-capture|standard:voice|standard:tasks|harness:opencode|model:chatgpt" || echo "minimal classpath ok"
```

结果:

```text
minimal classpath ok
```

### 3. deepseek-flash 真实交付基准

命令:

```bash
REDUCTION_TEST_DEEPSEEK_AUTH_FILE=/home/mindtravel/.local/share/opencode/auth.json ./gradlew :dev:checks:integration:delivery-benchmarks:runDeliveryBenchmark -Pcases=01-orca-research --console=plain
```

结果：基准实际跑完（工单 completed、卡片已产出），但未回到原对话，进程因 delivered=false 以 1 退出。

verdict.md 第一行:

```text
# 01-orca-research — 交付：否
```

质量行:

```text
- 质量：自动检查（仅作提示，需人工确认）：交付 1 段、共 11746 字符；请求关键词命中 2/4（workflow、orca）。
```

证据目录: `dev/local/delivery-benchmarks/runs/20261203T084304Z-6f3d84d9/01-orca-research`

### 4. 额外校验

```bash
./gradlew :dev:checks:integration:desktop-superagent:compileTestKotlin :dev:checks:integration:desktop-wsl:compileTestKotlin
./gradlew :dev:checks:integration:desktop-windows:compileTestKotlin
```

结果：均 BUILD SUCCESSFUL。

```bash
node --test dev/checks/integration/module-boundaries.test.mjs dev/checks/integration/module-layout.test.mjs dev/checks/integration/agent-tool-independence.test.mjs
```

结果：106 项中 105 通过；唯一失败为仓库现有符号链接 `platform/android/libs/sherpa-onnx-arm64.aar` 触发 BM09，与本次移动无关。

## 未做 / 越界

- 没有搬 ToolPlugins：它被 desktop-host 的非 SuperAgent 路径使用，并依赖 device:desktopcapture，不满足新模块限制。基准改用本地最小 CompanyToolPlugins，只保留新模块需要的接口。
- 为让基准 classpath 真正不含 voice，按简报要求把聊天的语音调用改为 runtime:api 的 SpeechEngine 契约，语音插件保留实现；产品行为不变。
- 同步修正了基准里仍使用旧 `onChiefDelivery*` 名称、导致该模块无法编译的问题（改成 `onWorkspaceDelivery*`）。

## 疑点

- 真实基准工单终态为 completed，卡片交付成功，但结果没有回到对话；未交付发生在 `SuperAgentConversationDelivery`/Outbox 之后，非本次模块拆分导致。见证据目录内 `verdict.md` 与 `trace.jsonl`。
- `npm run test:layout --prefix dev/checks` 的 layout 检查通过（16 owners），但同一命令后半段的 check-products 仍报既有 `plugin/harness/legacy` 缺失；未改。
- 完整 `verifyPluginBoundaries` 在当前 worktree 被既有符号链接 `platform/android/libs/sherpa-onnx-arm64.aar` 阻断；新模块声明边用 `forbiddenDependencyEdges` 单独核对为 0 条。
