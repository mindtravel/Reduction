# 独立 SuperAgent Core 对照

生产模块为 [superagent-core](../../../../../plugin/harness/superagent/core/build.gradle.kts)，包名保持 com.mindtravel.reduction.plugin.harness.superagent.core。只编译固定上游 Core 的领域模型、端口、算法和内存仓储，不依赖 agent-company、应用运行层、模型或平台模块。

## 正式编译边界

~~~text
./gradlew :plugin:harness:superagent:core:check
~~~

check 运行原有内存重放 20 项、领域/编码 3 项和 Core 边界 13 项；重放仍为固定的 20 场景、160 步骤。verifyCoreBoundary 在真实 classes 任务后读取生产 compileClasspath，拒绝应用项目依赖、非标准库/JSON 依赖、跨模块生产源码和生产 friend 参数。回执位于 module 的 build/reports/core-boundary.json。构建或迁移本身不构成通过，结果以实际 JUnit 和该回执为准。

[ReplayContract](../../../../../tests/plugin/harness/superagent/core/fixtures/superagent/SuperAgentCoreReplayContract.kt)、[KotlinReplaySession](../../../../../tests/plugin/harness/superagent/core/fixtures/superagent/KotlinReplaySession.kt)及 [golden](../../../../../tests/plugin/harness/superagent/core/fixtures/resources/superagent/upstream-conformance.json)只进入 test-fixtures 制品。SQL/application 测试通过 testFixtures(project(...)) 使用同一驱动和语料；没有把它们编入 Core 生产 JAR，也没有复制 golden。

SQLite 重放由 SuperAgent runtime 的 SuperAgentPersistentConformanceTest 执行。两个重放入口都核对每个场景的步骤数。验证该消费边界可单独运行：

~~~text
./gradlew :plugin:harness:superagent:runtime:test --tests '*SuperAgentPersistentConformanceTest'
~~~

## 固定上游 oracle

运行 Node 24，SUPERAGENT_REFERENCE_ROOT 指向仓库外固定提交 8c32a9dc5d72c033816c6a8110b37f40cf94fba4 的原始源码。reference-lock.json 覆盖全部 15 个上游 Core 文件；缺失或变更立即拒绝，先核 SHA256 再加载。

~~~text
node --experimental-transform-types --test tests/plugin/harness/superagent/core/reference-conformance.test.mjs
~~~

默认只对照既有 golden；只有明确设置 SUPERAGENT_UPDATE_GOLDEN=1 才能重建语料。本次模块隔离不改变算法或 golden。SUPERAGENT_REPORT_DIR 可指定新的证据目录。

应用运行层、SQLite 综合验证及历史记录继续留在 [原测试交接](../../../../../dev/checks/plugin/harness/superagent/README.md)。其中 verify-kotlin-core.ps1 也分别编译 Core 与应用/测试，记录两个实际类来源；Android 独立 SQLite 脚本只复用新测试路径，不能代替正式生产模块的编译边界验证。
