# A1 · standard 插件直接编译依赖治理计划

工作目录：`/home/mindtravel/reduction-tasks/90-plugin-contracts`
性质：只读分析 + 设计。本文只新增 `PLAN.md`，未改生产代码。本文未执行 Gradle 构建；第 4 节的命令是实施后的验收命令。

## 0. 结论摘要

A1 涉及四条 production Gradle 边，实际是两类需求：

1. `standard:chat` 需要卡片库的四项能力：当前库作用域、按查询判断可读、读正文、保存图片附件，以及每回合新的 `search_cards` / `read_card` 工具。这是真实的运行时行为，应从 concrete `CardRepository` 收敛为 `runtime/loading` 的卡片访问端口，由装配层注入实现。
2. `standard:chat`、`standard:cards`、`standard:cards:tools` 都需要提示词数据。`plugin/skill` 确实是“提示词与技能数据”包（`docs/overview/plugin-architecture.md:43`），但当前 standard 直接依赖它的全局对象 `PromptPack` / `PromptSources` 和可变 resolver（`plugin/skill/src/common/PromptPack.kt:42-46`，`plugin/skill/src/jvm/PromptSources.kt:26-27,48-61`），这已经是实现耦合，不只是读数据。建议把只读入口收敛到 `runtime/api` 的 `PromptCatalog` / `PromptCardSources` 契约；`skill` 只作为数据提供方在装配层绑定。

目标状态：

- `standard:chat` 不再依赖 `standard:cards` 和 `skill`，只依赖 `runtime/*`、`data`、`logging` 和自身子模块。
- `standard:cards`、`standard:cards:tools` 不再依赖 `skill`。
- 顺带移除 `standard:settings` 的未使用 `api(skill)`（`plugin/standard/settings/build.gradle.kts:18`，源码无引用）。
- 边界门禁补上“standard 不得依赖其他插件”的规则，防止回退。

不改提示词正文、README、上游原型和发版脚本。

## 1. 逐依赖证据与使用清单

### 1.1 `standard:chat` → `standard:cards`（`api`）

声明证据：`plugin/standard/chat/build.gradle.kts:20` `api(project(":plugin:standard:cards"))`

源码中只有一处文件使用：

| 使用点 | 实际类型/函数 | 证据 |
| :-- | :-- | :-- |
| `Conversation` 构造参数 | `CardRepository` | `plugin/standard/chat/src/conversation/Conversation.kt:14`、`:40` |
| 回合开始时捕获卡库作用域 | `CardRepository.cardWriteScope(): String` | `Conversation.kt:281` |
| 工具执行前后再次核对作用域 | `CardRepository.cardWriteScope(): String` | `Conversation.kt:284` |
| 构造直接读卡工具 | `com.mindtravel.reduction.plugin.standard.cards.reading.CardReadTools` 构造器 | `Conversation.kt:282` |
| 把工具交给 ChatController | `CardReadTools.tools(): List<ChatTool>` | `Conversation.kt:295`；消费者 `ChatController.kt:169-171`、`:233-234` |
| 助手点名读卡 | `CardRepository.read(name: String): String?` | `Conversation.kt:293` |
| 判断某引用可读 | `CardRepository.findCards(query: String): List<CardRepository.Info>`，只取 `isNotEmpty()` | `Conversation.kt:294` |
| 保存随消息发来的图片 | `CardRepository.saveMedia(bytes: ByteArray, extension: String): String?` | `Conversation.kt:477` |

被使用的具体成员实现位置：`plugin/standard/cards/src/CardRepository.kt:187`（`read`）、`:238`（`cardWriteScope`）、`:533`（`saveMedia`）、`:112`（`findCards`）；`CardReadTools` 位置 `plugin/standard/cards/src/reading/CardReadTools.kt:19-24,38`。

结论：这是行为依赖，不能只把 Gradle 的 `api` 改成 `implementation` 了事；需要端口。

### 1.2 `standard:chat` → `skill`（`api`）

声明证据：`plugin/standard/chat/build.gradle.kts:22` `api(project(":plugin:skill"))`

| 使用点 | 实际类型/函数 | 证据 |
| :-- | :-- | :-- |
| 系统提示装配 | `PromptPack.assistant(supplement: PromptResource?, canDelegate: Boolean): List<PromptResource>` | `plugin/standard/chat/src/prompt/SystemPrompt.kt:16` |
| 系统提示渲染 | `PromptPack.render(parts, separator, body): String` | `SystemPrompt.kt:17` |
| 构造补充提示资源 | `PromptResource.text(id, source)` | `SystemPrompt.kt:14` |
| 公共返回值类型 | `SystemPrompt.Assembly.sources: List<PromptResource>` | `SystemPrompt.kt:8` |
| 读取 `PromptResource` 字段 | `.id`、`.body` | `SystemPrompt.kt:18`、`:21` |
| 诊断记录提示词来源 | `.id`、`.sha256`、`.source` | `Conversation.kt:313-316` |
| 主管咨询提示 | `PromptPack.resource("workflow/consult").body` | `plugin/standard/chat/src/conversation/ChatController.kt:250` |

`PromptResource` / `PromptKind` 定义：`plugin/skill/src/common/PromptPack.kt:3,8-34`；`PromptPack` 定义：同文件 `:40-68`。

结论：`PromptResource` 已经出现在 `SystemPrompt.Assembly` 的公共形状里；仅改 import 不够，类型本身要进入契约模块。

### 1.3 `standard:cards` → `skill`（`implementation`）

声明证据：`plugin/standard/cards/build.gradle.kts:17` `implementation(project(":plugin:skill"))`

| 使用点 | 实际类型/函数 | 证据 |
| :-- | :-- | :-- |
| 把卡片读取器绑定为提示词来源 | `PromptSources.bindCards(reader: (PromptResource) -> String?)` | `plugin/standard/cards/src/WorkflowPromptCards.kt:10`；实现 `plugin/skill/src/jvm/PromptSources.kt:48-51` |
| 过滤已退役默认值 | `PromptSources.isRetiredDefault(resource: PromptResource, text: String): Boolean` | `WorkflowPromptCards.kt:17`、`:20`；实现 `PromptSources.kt:20-24` |
| 按资源种类生成卡片名 | `PromptKind.WORKFLOW/SKILL/TEXT` | `WorkflowPromptCards.kt:12-14` |
| 按种类规范化/裁剪 | `resource.kind` | `WorkflowPromptCards.kt:22`、`:29` |
| 读取资源标识和配置路径 | `resource.id`、`resource.configPath` | `WorkflowPromptCards.kt:12-14`、`:29` |
| 卡片冲突复核提示 | `PromptPack.resource("workflow/card-conflict").body` | `plugin/standard/cards/src/model/CardConflictReview.kt:11` |

结论：两个需求混在一起。`WorkflowPromptCards` 需要“提示词覆盖源”契约；`CardConflictReview` 只需要“按 id 取提示词”契约。

### 1.4 `standard:cards:tools` → `skill`（`implementation`）

声明证据：`plugin/standard/cards/tools/build.gradle.kts:17` `implementation(project(":plugin:skill"))`

| 使用点 | 实际类型/函数 | 证据 |
| :-- | :-- | :-- |
| 工作区卡片工具声明附加提示 | `PromptPack.resource("workflow/personal-card").body` | `plugin/standard/cards/tools/src/CardTool.kt:49` |
| 该声明被谁使用 | `CardTool.workspaceDeclaration()` | `CardTool.kt:45`、`:48`；`plugin/standard/cards/tools/src/workspace/ManagedCardOperations.kt:105`；测试 `plugin/standard/cards/tools/test/CardDeclarationAuthorizationTest.kt:40` |

结论：只需一个 `PromptCatalog` 注入，无其他 skill 类型。

### 1.5 同类残留（不在简报四条内，但会被门禁触及）

- `plugin/standard/settings/build.gradle.kts:18` `api(project(":plugin:skill"))`，但 `plugin/standard/settings` 源码没有任何 `plugin.skill` / `PromptPack` / `PromptSources` 引用（本次 grep 结果为空）。建议同批删除。
- `plugin/standard/cards/tools/build.gradle.kts:24` `testImplementation(project(":plugin:tool:workspace"))` 是测试边的跨插件依赖。若收紧 production 门禁，应只约束 production 配置，或在测试配置上显式豁免。

## 2. 契约设计

### 2.1 卡片访问契约：`runtime/loading`

新增 `runtime/loading/src/tool/ConversationCardAccess.kt`：

```kotlin
package com.mindtravel.reduction.runtime.loading.tool

/** 一次对话回合需要的卡片能力；由 standard:cards 实现，装配层注入。 */
interface ConversationCardAccess {
    /** 当前卡库作用域的稳定令牌；变化即表示卡库已切换。 */
    fun cardWriteScope(): String

    /** 某个引用在当前授权下是否可读。 */
    fun mayRead(reference: String): Boolean

    /** 按名称或 ID 读取卡片全文；不存在时返回 null。 */
    fun read(name: String): String?

    /** 保存图片附件并返回卡片媒体 ID；失败返回 null。 */
    fun saveMedia(bytes: ByteArray, extension: String): String?

    /** 绑定当前授权回调的新读卡工具。 */
    fun readTools(checkAccess: () -> Unit): List<ChatTool>
}
```

放置理由：

- `ChatTool` 本身在 `runtime/loading/src/tool`，`runtime/loading` 已经有卡片端口 `WorkspaceCardLibrary`、`WorkspaceCardCatalog`、`CardSnapshot`（`runtime/loading/src/tool/WorkspaceCardLibrary.kt:9`、`WorkspaceCardCatalog.kt:9,16,24`、`CardSnapshot.kt:11`）。
- `standard:chat` 已依赖 `runtime:loading`（`plugin/standard/chat/build.gradle.kts:19`），`standard:cards` 也已依赖 `runtime:loading`（`plugin/standard/cards/build.gradle.kts:20`），`standard:cards:tools` 也已依赖（`plugin/standard/cards/tools/build.gradle.kts:19`）。不新增模块边。
- 端口只暴露 `ChatTool`，不暴露 `CardRepository.Info`、`CardComponents` 等 cards 实现类型；`Conversation.kt:294` 的 `findCards(...).isNotEmpty()` 变为 `mayRead(reference)`。

实现方式（推荐让仓库直接实现，减少测试构造点改动）：

```kotlin
class CardRepository(...) :
    ArticleCards,
    CardExportSource,
    com.mindtravel.reduction.runtime.loading.tool.WorkspaceCardLibrary,
    com.mindtravel.reduction.runtime.loading.tool.ConversationCardAccess {

    override fun mayRead(reference: String): Boolean = findCards(reference).isNotEmpty()

    override fun readTools(checkAccess: () -> Unit): List<ChatTool> =
        com.mindtravel.reduction.plugin.standard.cards.reading.CardReadTools(
            { this }, checkAccess = checkAccess
        ).tools()
}
```

`cardWriteScope()`（`CardRepository.kt:238`）、`read()`（`:187`，已同时满足 `ArticleCards.read`）、`saveMedia()`（`:533`）已有同签名实现，不需要改名。

### 2.2 提示词契约：`runtime/api/src/prompt/PromptCatalog.kt`

新增 `runtime/api/src/prompt/PromptCatalog.kt`，把 `PromptKind` / `PromptResource` 从 `plugin/skill` 移入（不是复制），并定义两个只读接口：

```kotlin
package com.mindtravel.reduction.runtime.api.prompt

enum class PromptKind { TEXT, WORKFLOW, SKILL }

/** 内容不可变；摘要与解释随源文本一起移动。 */
data class PromptResource(
    val id: String,
    val kind: PromptKind,
    val description: String,
    val sha256: String,
    val source: String,
    val configPath: String? = null
) {
    val isSkill: Boolean get() = kind == PromptKind.SKILL
    val body: String get() = when (kind) {
        PromptKind.TEXT -> source
        PromptKind.WORKFLOW -> source.trim()
        PromptKind.SKILL -> skillParts(source).second
    }
    val reference: String get() = "$id@$sha256"

    fun withSource(text: String): PromptResource = if (text == source) this else copy(
        source = text,
        sha256 = digest(text),
        description = if (isSkill) skillParts(text).first ?: description else description
    )

    companion object {
        fun text(id: String, source: String) =
            PromptResource(id, PromptKind.TEXT, "", digest(source), source)

        private fun digest(source: String): String =
            java.security.MessageDigest.getInstance("SHA-256")
                .digest(source.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }

        private val skillHeader = Regex("""\A---\r?\n([\s\S]*?)\r?\n---\r?\n""")
        private fun skillParts(source: String): Pair<String?, String> {
            val header = skillHeader.find(source) ?: return null to source
            val description = header.groupValues[1].lineSequence()
                .firstOrNull { it.startsWith("description:") }?.substringAfter(':')?.trim()
                ?.takeIf(String::isNotBlank)
            return description to source.substring(header.range.last + 1).trimStart()
        }
    }
}

/** standard 只读的提示词目录。 */
interface PromptCatalog {
    fun resource(id: String): PromptResource
    fun assistant(supplement: PromptResource?, canDelegate: Boolean): List<PromptResource>
    fun render(
        parts: List<PromptResource>,
        separator: String = "\n\n",
        body: (PromptResource) -> String = {
            if (it.isSkill) "【${it.id}】\n${it.body}" else it.body
        }
    ): String
}

/** 提示词覆盖源：卡片和已安装配置把正文供给 PromptCatalog。 */
interface PromptCardSources {
    fun bindCards(reader: (PromptResource) -> String?)
    fun isRetiredDefault(resource: PromptResource, text: String): Boolean
}
```

形状说明：

- 只把 standard 实际用到的函数放进契约：`resource`（`ChatController.kt:250`、`CardConflictReview.kt:11`、`CardTool.kt:49`）、`assistant`/`render`（`SystemPrompt.kt:16-17`）、`bindCards`/`isRetiredDefault`（`WorkflowPromptCards.kt:10,17,20`）。
- `PromptPack` 保留现有扩展能力（`definitions`、`skills`、`skill`、`compose`、`backgroundHandoff`、`archive`），实现 `PromptCatalog` 即可；调用方只看到契约。
- `PromptSources` 保留 `configure` / `clear`（装配层调用，`app/desktop-host/src/host/Desktop.kt:126`、`platform/android/src/app/AppCore.kt:98`），实现 `PromptCardSources`。

`plugin/skill` 的实现方式：

```kotlin
object PromptPack : PromptCatalog {
    override fun resource(id: String): PromptResource = /* 现有实现 */
    override fun assistant(...) = /* 现有实现 */
    override fun render(...) = /* 现有实现 */
}

object PromptSources : PromptCardSources {
    override fun bindCards(reader: (PromptResource) -> String?) { /* 现有实现 */ }
    override fun isRetiredDefault(resource: PromptResource, text: String): Boolean { /* 现有实现 */ }
}
```

构建约束与推荐：

- `plugin/skill` 目前是 Kotlin Multiplatform，但只有 `jvm()` 一个 target（`plugin/skill/build.gradle.kts:1,7,10,14`）。`PromptResource` 要移到 JVM-only 的 `runtime/api`，`commonMain` 不能直接依赖 JVM 模块。推荐把 `plugin/skill` 改为 `kotlin("jvm")` + `java-library`，把 `src/common` 和 `src/jvm` 都加入 main source set。它本来只编译 JVM，这一步是构建形态简化，不是行为改变。
- 若必须保留 KMP：备选方案是在 `runtime/loading` 定义契约 DTO，在 `skill` 的 `jvmMain` 做 `PromptResource -> PromptDto` 适配。代价是多一层转换和类型重复，因此不推荐。
- 生成文件 `dev/build/prompts/build-prompt-pack.mjs:84` 目前把 `PackagedPrompts.kt` 生成到 `package com.mindtravel.reduction.plugin.skill`。类型移走后，生成器需要加两行 import（或把生成包也改到 `runtime.api.prompt`，但不推荐把用户数据放进 runtime）。

### 2.3 `skill` 作为数据包的第一原则表述

`skill` 的定位有合理性：

- 文档把 skill 定义为“提示词与技能数据”（`docs/overview/plugin-architecture.md:43`）。
- `plugin/skill` 没有 `Plugin` 实现、没有 `META-INF/services` 注册；`SkillPlugin` 只有接口（`runtime/loading/src/plugin/Plugin.kt:90-92`），目录下只有提示词、`SKILL.md`、`PromptPack`/`PromptSources`/`WorkerSkillCatalog`。
- 它的数据在构建期打包，运行时没有宿主生命周期。

但“直接依赖合理”只对“读不可变数据”成立，不对“调用全局可变实现”成立：

- `PromptPack` 持有全局可变 `sourceResolver`（`plugin/skill/src/common/PromptPack.kt:42-46`）。
- `PromptSources` 持有全局 `configured` / `cardText` 并在 `install()` 中写回 `PromptPack`（`plugin/skill/src/jvm/PromptSources.kt:26-27,48-61`）。
- `SystemPrompt.Assembly` 还公开暴露 `PromptResource`（`plugin/skill/src/common/PromptPack.kt:8`；`SystemPrompt.kt:8`）。

第一原则表述（采用契约方案后）：

> 提示词文本是构建期数据，不是插件的运行时能力。standard 只依赖 `runtime/api` 的只读 `PromptCatalog` / `PromptCardSources` 契约；`plugin/skill` 作为数据提供方由装配层注入。依赖方向是 standard → runtime 契约，不是 standard → skill 实现。

如果最终决定保留直接依赖，则必须同时满足以下条件，才算符合第一原则：

1. 把 `plugin/skill` 明确移出“可安装插件”轴，作为数据包（例如 `runtime/prompt-data` 或 `data/prompt`），不再叫 `plugin/skill`。
2. 移除或封装 `PromptPack.useSourceResolver` / `PromptSources` 的全局可变状态，使 standard 只读不可变目录。
3. 在边界检查中把该数据包列为 standard 允许依赖的数据层，并禁止它反向依赖插件。

只做第 1 条而不做第 2 条，仍然是把另一个插件的全局实现编译进来，不能称为“只依赖数据”。

## 3. 目标 Gradle 状态

| 文件 | 当前 | 目标 | 说明 |
| :-- | :-- | :-- | :-- |
| `plugin/standard/chat/build.gradle.kts:20` | `api(project(":plugin:standard:cards"))` | 删除 | 改用 `ConversationCardAccess` |
| `plugin/standard/chat/build.gradle.kts:22` | `api(project(":plugin:skill"))` | 删除 | 改用 `PromptCatalog` |
| `plugin/standard/cards/build.gradle.kts:17` | `implementation(project(":plugin:skill"))` | 删除 | 改用 `PromptCatalog` + `PromptCardSources` |
| `plugin/standard/cards/tools/build.gradle.kts:17` | `implementation(project(":plugin:skill"))` | 删除 | `CardTool` 注入 `PromptCatalog` |
| `plugin/standard/settings/build.gradle.kts:18` | `api(project(":plugin:skill"))` | 删除 | 源码无使用，属同批清理 |
| `plugin/standard/cards/build.gradle.kts:21-22` | 依赖 `cards:privacy`、`cards:format` | 保留 | 同一 standard family 子模块，符合第一原则 |
| `plugin/standard/cards/tools/build.gradle.kts:16` | `api(project(":plugin:standard:cards"))` | 保留 | 同一 standard family 父模块 |

`chat` 去掉 `api(cards)` 是否会破坏下游：下游已显式声明 cards，见 `app/desktop-host/build.gradle.kts:35`、`app/desktop-superagent-host/build.gradle.kts:35`、`platform/android/build.gradle.kts:222`、`dev/checks/integration/delivery-benchmarks/build.gradle.kts:58`。因此不会依赖 chat 的传递导出。

## 4. 分步实施顺序

每一步都保持可编译；先加契约和实现，再切换调用方，最后删 Gradle 边。标注“机械”表示只改类型、签名、装配和 import，不改变运行语义；“行为”表示会改变门禁或可观察结果。

### 步骤 0 · 基线

命令：

```bash
. dev/build/env.sh
./gradlew :plugin:skill:test :plugin:standard:chat:test :plugin:standard:cards:tools:test --console=plain
./gradlew :verifyPluginBoundaries --console=plain
```

证据：模块测试入口按 `docs/dev/delegated-agents.md:36-45`；边界入口在 `build.gradle.kts:241-251`。
风险：首次 Gradle 很慢；超时不等于失败，看到 `BUILD FAILED` 才算失败（`docs/dev/delegated-agents.md:45`）。

### 步骤 1 · 新增卡片访问契约（机械）

- 新增 `runtime/loading/src/tool/ConversationCardAccess.kt`，内容见 2.1。
- 不改任何调用方。

验收：

```bash
./gradlew :runtime:loading:compileKotlin --console=plain
```

风险：无运行时风险；只需确认包名与 `ChatTool` 同属 `runtime.loading.tool`。

### 步骤 2 · `CardRepository` 实现契约（机械）

- 给 `CardRepository` 增加 `ConversationCardAccess` 父接口。
- 增加 `mayRead` 和 `readTools`；现有 `cardWriteScope`、`read`、`saveMedia` 直接复用。
- 证据：`plugin/standard/cards/src/CardRepository.kt:187,238,533`、`CardReadTools.kt:19-24,38`。

验收：

```bash
./gradlew :plugin:standard:cards:compileKotlin --console=plain
```

风险：`read` 同时来自 `ArticleCards`（`runtime/loading/src/article/ArticleRendering.kt:16`）和 `ConversationCardAccess`，签名相同应可合并；若编译器报冲突，保留单一 override。`readTools` 每回合新建工具的行为与当前 `Conversation.kt:282,295` 一致。

### 步骤 3 · `Conversation` 改用卡片端口并删除 chat→cards（机械）

- `Conversation` 的参数 `cards: CardRepository` 改为 `cards: ConversationCardAccess`（`Conversation.kt:40`）。
- `cards.findCards(reference).isNotEmpty()` 改为 `cards.mayRead(reference)`（`Conversation.kt:294`）。
- 删除 `import com.mindtravel.reduction.plugin.standard.cards.CardRepository`（`Conversation.kt:14`）。
- 删除 `plugin/standard/chat/build.gradle.kts:20`。

验收：

```bash
./gradlew :plugin:standard:chat:test --console=plain
./gradlew :dev:checks:integration:application:test \
  --tests 'feature.chat.ui.ConversationHistoryTest' \
  --tests 'feature.chat.ui.ConversationSubmissionDiagnosticsTest' --console=plain
```

相关构造点：`app/desktop-host/src/host/Desktop.kt:423-427`、`platform/android/src/app/AppCore.kt:352-356`、`dev/checks/integration/application/test/kotlin/feature/chat/ui/ConversationHistoryTest.kt:1778`、`ConversationSubmissionDiagnosticsTest.kt:190`、`dev/checks/integration/desktop-windows/test/integration/workflow/SuperAgentDesktopEntryTest.kt:1331`、`dev/checks/integration/desktop-superagent/test/superagent/SuperAgentConversationDeliveryTest.kt:664`、`dev/checks/integration/delivery-benchmarks/runner/BenchmarkChain.kt:137`、`dev/checks/platform/windows/performance/native/NativePerformanceHarness.kt:127`。
风险：这些构造点传的都是 `CardRepository`，它已实现端口，所以测试不必改参数内容；若某测试传了子类或 mock，需要让它实现新接口。装配层仍直接持有 `CardRepository`，行为不变。

### 步骤 4 · 提示词类型与契约迁移（机械 + 构建形态调整）

- 新增 `runtime/api/src/prompt/PromptCatalog.kt`，移入 `PromptKind` / `PromptResource`，加入 `PromptCatalog` / `PromptCardSources`。
- 把 `plugin/skill` 从 `kotlin("multiplatform")` 改为 `kotlin("jvm")` + `java-library`；`src/common`、`src/jvm` 都加入 main source set（当前只有 `jvm()` target，见 `plugin/skill/build.gradle.kts:1,7,10,14`）。
- `PromptPack` 实现 `PromptCatalog`；`PromptSources` 实现 `PromptCardSources`（`plugin/skill/src/common/PromptPack.kt:40-68`、`plugin/skill/src/jvm/PromptSources.kt:9-61`）。
- 更新生成器 `dev/build/prompts/build-prompt-pack.mjs:79-85`，让 `PackagedPrompts.kt` import 新类型；保持生成数据仍在 `com.mindtravel.reduction.plugin.skill`。
- 更新 `plugin/skill/test/kotlin/harness/prompts/PromptPackTest.kt:3-5`、`WorkflowResourcesTest.kt:3` 的 import。
- 暂时保留 standard 对 skill 的 Gradle 边；只把 standard 里对 `PromptResource` / `PromptKind` 的 import 改到 `runtime.api.prompt`。这一步结束后 standard 仍调用 `PromptPack` / `PromptSources`，但类型已来自契约。

验收：

```bash
./gradlew :runtime:api:test :plugin:skill:test --console=plain
./gradlew :plugin:standard:chat:compileKotlin :plugin:standard:cards:compileKotlin \
  :plugin:standard:cards:tools:compileKotlin --console=plain
```

风险：这是本计划最大的构建风险。KMP 改 JVM 可能影响 source set、资源打包和 `archivesName = "core"`（`plugin/skill/build.gradle.kts:5`）；必须用 `:plugin:skill:test` 和 `:verifyPluginBoundaries` 验证。若必须保留 KMP，改用 2.2 的适配方案，此步骤风险转为“多一层 DTO 转换”。

### 步骤 5 · `standard:cards` 注入提示词契约（机械）

- `WorkflowPromptCards.bind(cards: CardRepository)` 改为 `bind(cards, sources: PromptCardSources)`，内部 `PromptSources.bindCards` / `isRetiredDefault` 改为 `sources.bindCards` / `sources.isRetiredDefault`（`WorkflowPromptCards.kt:9-20`）。
- `reviewCardConflict(sessions, settings, differences)` 增加 `prompts: PromptCatalog`，用 `prompts.resource("workflow/card-conflict").body`（`CardConflictReview.kt:10-11`）。
- 装配点传 `PromptSources` / `PromptPack`：`app/desktop-host/src/host/Desktop.kt:162`、`platform/android/src/app/AppCore.kt:128`、`app/desktop-host/src/http/DesktopBridge.kt:133`、`platform/android/src/app/AppCore.kt:239`。
- 删除 `plugin/standard/cards/build.gradle.kts:17`。

验收：

```bash
./gradlew :plugin:standard:cards:compileKotlin --console=plain
./gradlew :dev:checks:integration:desktop-windows:test \
  --tests '*WorkflowPromptCardContract*' --console=plain
```

测试调用点需同步：`dev/checks/integration/desktop-windows/test/integration/workflow/WorkflowPromptCardContract.kt:43,72,157,164`、`dev/checks/integration/application/test/kotlin/feature/chat/model/SystemPromptTest.kt:29,38,54,65,82,88`、`RetiredWorkflowPromptsTest.kt:37,63`。这些测试可继续传 `PromptSources`，因为它们本来就依赖 skill。
风险：`PromptSources.configure` 必须在 `bind` 之前调用（现有装配顺序 `Desktop.kt:126` 在 `:162` 之前，`AppCore.kt:98` 在 `:128` 之前）；顺序不变即可保持行为。

### 步骤 6 · `standard:cards:tools` 注入提示词契约（机械）

- `CardTool` 构造器增加 `prompts: PromptCatalog`（`CardTool.kt:38`）。
- `workspaceDeclaration()` 改为 `workspaceDeclaration(prompts: PromptCatalog)`，用 `prompts.resource("workflow/personal-card").body`（`CardTool.kt:45,48-49`）。
- `ManagedCardOperations` 需要拿到同一 `prompts`，用于 `register` 中的声明（`ManagedCardOperations.kt:102-105`）；`WorkspaceCardTools`（`WorkspaceCardTools.kt:29`）和 `DesktopWorkspaceProviders`（`app/desktop-superagent-host/src/work/DesktopWorkspaceProviders.kt:51`）传 `PromptPack`。
- 删除 `plugin/standard/cards/tools/build.gradle.kts:17`。

验收：

```bash
./gradlew :plugin:standard:cards:tools:test --console=plain
```

测试构造点：`plugin/standard/cards/tools/test/CardDeclarationAuthorizationTest.kt:40`、`dev/checks/integration/desktop-windows/test/integration/workflow/WorkflowPromptCardContract.kt:52`、`WorkspacePermissionsContract.kt:131`、`dev/checks/integration/desktop-windows/test/integration/cards/CardComponentOperationsContract.kt:454`、`PdfReadPageContract.kt:84`、`dev/checks/integration/desktop-windows/test/integrations/GitHubFeedbackCardContract.kt:65`。测试若不想引入 skill，可传一个只实现 `resource()` 的 fake；若要验证真实提示词，则给测试模块加 `testImplementation(project(":plugin:skill"))`，这是测试边，不是 production。
风险：`workspaceDeclaration` 是 `companion object` 的静态函数，必须在构造/注册时就拿到 `prompts`；不能等实例化后再补，否则包装工具的 `spec` 会缺失 personal-card 说明。

### 步骤 7 · `standard:chat` 注入提示词契约并删除 chat→skill（机械）

- `SystemPrompt.build` / `assemble` 增加首参 `prompts: PromptCatalog`，用 `prompts.assistant` / `prompts.render`（`SystemPrompt.kt:9-23`）。
- `Conversation` 构造器增加 `prompts: PromptCatalog`，调用 `SystemPrompt.assemble(prompts, ...)`（`Conversation.kt:306`）。
- `ChatController.kt:250` 的 consult 提示改为由调用方传入：给 `ChatController.send` 增加 `consultPrompt: () -> String = { "" }`，`Conversation` 传 `{ prompts.resource("workflow/consult").body }`。这样 `ChatController` 不需要注入整个 catalog，减少构造点改动。
- 删除 `plugin/standard/chat/build.gradle.kts:22`。

验收：

```bash
./gradlew :plugin:standard:chat:test --console=plain
./gradlew :dev:checks:integration:application:test \
  --tests 'feature.chat.model.SystemPromptTest' \
  --tests 'feature.chat.data.RetiredWorkflowPromptsTest' --console=plain
```

测试调用点：`SystemPromptTest.kt:30,51,80,100,104,120,123,137,158,178,186,196`、`RetiredWorkflowPromptsTest.kt`；`Conversation` 构造点见步骤 3。测试可传 `PromptPack`。
风险：`SystemPrompt` 是公共对象，签名变化会影响测试和任何直接调用；编译错误会暴露遗漏。行为由 `SystemPromptTest` 和 `RetiredWorkflowPromptsTest` 守护（默认值、自定义覆盖、退役默认过滤）。

### 步骤 8 · 删除 `standard:settings` 的未使用依赖（机械）

- 删除 `plugin/standard/settings/build.gradle.kts:18`。
- 证据：源码 grep 无 `plugin.skill` / `PromptPack` / `PromptSources` 引用。

验收：

```bash
./gradlew :plugin:standard:settings:compileKotlin --console=plain
```

风险：无；若编译失败说明之前存在未发现的传递类型引用，需先补契约。

### 步骤 9 · 收紧边界门禁（行为改动，只改检查）

当前 `dev/checks/integration/module-boundaries.mjs` 对 standard 只禁止 harness/app：

```js
if (from.startsWith(':plugin:standard:')) return /^:(?:plugin:harness|app):/.test(to);
```

建议改为：

```js
if (from.startsWith(':plugin:standard:')) {
  const family = from.split(':').slice(0, 3).join(':');
  return !runtime && to !== ':data' && !to.startsWith(':logging:') &&
    to !== family && !to.startsWith(family + ':');
}
```

- 允许：`runtime/*`、`:data`、`:logging/*`、同一 standard family（如 `:plugin:standard:cards` → `:plugin:standard:cards:privacy`/`:format`，`:plugin:standard:cards:tools` → `:plugin:standard:cards`）。
- 禁止：`:plugin:skill`、跨 standard（如 `:plugin:standard:chat` → `:plugin:standard:cards`）、harness、app。
- 注意 `dev/checks/integration/module-boundaries.test.mjs` 会把 `testImplementation` 也纳入 `declaredProjects`；`plugin/standard/cards/tools/build.gradle.kts:24` 的 `testImplementation(:plugin:tool:workspace)` 会触发新规则。实施时二选一：
  1. 只对 production 配置应用新规则（跳过名字含 `test` 的 configuration）；
  2. 保留测试边，在检查中显式允许 `testImplementation` 的跨插件依赖。
  推荐 1，因为第一原则约束的是生产依赖。

新增测试到 `dev/checks/integration/module-boundaries.test.mjs`：

- `:plugin:standard:chat` 拒绝 `:plugin:standard:cards` 和 `:plugin:skill`。
- `:plugin:standard:cards` 拒绝 `:plugin:skill`，允许 `:plugin:standard:cards:privacy` / `:format`。
- `:plugin:standard:cards:tools` 允许 `:plugin:standard:cards`，拒绝 `:plugin:skill`。
- `:plugin:standard:chat` 允许 `:runtime:api` / `:runtime:loading`。

验收：

```bash
./gradlew :verifyPluginBoundaries --console=plain
npm run test:layout --prefix dev/checks
```

风险：这是门禁行为改变，可能暴露其他未在四条清单中的 standard→plugin 边。暴露后应修依赖或记录豁免，不能放宽断言（`AGENTS.md` 的工程行为约定与 `docs/dev/delegated-agents.md:31`）。

### 步骤 10 · 全量验收与文档同步

命令：

```bash
. dev/build/env.sh
./gradlew :verifyRelease --console=plain
npm run test:layout --prefix dev/checks
```

风险：`verifyRelease` 很重，且包含条件跳过；不能把“构建通过”写成“真实模型/真实安装已验证”。发版与验收口径按 `AGENTS.md:11-13` 和 `docs/dev/release-workflow.md`。
文档：实施后更新 `docs/overview/plugin-architecture.md` 的依赖表或新增一小节，说明 `PromptCatalog` / `PromptCardSources` / `ConversationCardAccess` 三个契约以及 skill 作为数据提供方的注入方式；按 `AGENTS.md:25-31` 写白话说明、短图和实现约定。

## 5. 实施顺序总览

| 顺序 | 内容 | 类型 | 主要风险 |
| :-- | :-- | :-- | :-- |
| 0 | 基线与边界回执 | 机械 | 构建慢，超时不等于失败 |
| 1 | 新增 `ConversationCardAccess` | 机械 | 无 |
| 2 | `CardRepository` 实现端口 | 机械 | `read` 多接口同签名 |
| 3 | `Conversation` 用端口，删 chat→cards | 机械 | 测试构造点；仓库已实现端口，风险低 |
| 4 | 提示词类型移入 runtime/api，skill 实现契约 | 机械 + 构建 | KMP 改 JVM、生成器 import |
| 5 | cards 注入提示词契约，删 cards→skill | 机械 | 绑定顺序、测试传参 |
| 6 | cards:tools 注入提示词契约，删 tools→skill | 机械 | 静态声明需在注册前拿到 catalog |
| 7 | chat 注入提示词契约，删 chat→skill | 机械 | SystemPrompt/ChatController 签名与多测试调用 |
| 8 | 删除 settings 未使用 skill 依赖 | 机械 | 无 |
| 9 | 收紧 standard 边界门禁 | 行为（检查） | 测试配置边、遗漏跨插件边 |
| 10 | 全量验收与文档 | 验证/文档 | 构建长、条件跳过不能冒充真实验收 |

## 6. 未做与边界

- 本文没有修改任何生产代码、提示词、README、上游原型或发版脚本。
- 本文没有运行 Gradle、Node 测试或真实模型请求；第 4 节命令留待实施时执行并按实际输出汇报。
- 没有把 `standard:cards:tools` 的 `testImplementation(:plugin:tool:workspace)` 列为生产缺陷；它只是收紧门禁时必须处理的测试边。
