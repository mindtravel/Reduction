# 目录结构审阅与改进顺序

查任务列表的显示逻辑时，开发者应能从任务插件找到权威源码；修改电脑端配对时，应能直接找到配对入口。本次检查以这类查找和修改为起点，区分目录归属问题、维护风险与可保留的设计选择。

2026-11-29 的审阅确认顶层职责目录已经清楚。本次落实 F01–F03：任务 UI 源码回归插件，Windows 宿主与 Company JVM 在各自模块内按职责归组。F04–F06 继续保留为后续建议，验证结果见文末。

## 迁移前核对的现状

以下记录来自实施前的审阅，不代替本轮修改后的回归结果。

- 生产构建有 28 个模块、130 条项目依赖；424 个非生成 Kotlin/Java 源文件各有唯一归属。未发现依赖环、生产模块依赖测试工程或跨 owner 混编。另有 2 个合法生成源码。
- 上一轮已修复类型归属漏检：边界报告从真实 Gradle 源集取得 owner，未知项目类型及伪造的模块身份会被拒绝。实施前的文件与该轮验收输入一致。
- 上一轮完整 `verifyRelease` 通过：942 项 JVM 测试，0 失败、0 错误、3 项条件跳过。此前文档审阅开始时核对了 2,002 个既有输入与该轮验收一致，因此当时复用了工程门禁证据。本次源码归组另跑回归。跳过项需要已安装 APK／发布材料或真实模型图片输入，不能据此声称这些外部场景已验证。
- 本轮目录审阅没有发现新的实证运行缺陷。下面的平铺、职责混杂和导航问题是维护风险；文件数量是定位依据，不能单凭“大文件”判定架构错误。

现行边界见[架构规范](architecture.md)和[模型与 Harness 边界](../plugin/model/model-harness-boundary.md)。原迁移约定及验收要求仍保留在[目录与模块迁移目标](structure-migration.md)。

## 改善优先级

### F01 · 优先：任务 UI 的权威源码回到任务插件

权威 TypeScript 现在位于 [activity-entries.ts](../../plugin/standard/tasks/ui/activity/activity-entries.ts)，与 [发行 JS](../../plugin/standard/tasks/ui/activity/activity-entries.js) 同属任务插件。行为测试与类型测试位于 [activity 测试目录](../../dev/checks/plugin/standard/tasks/activity/)；编译配置、依赖和检查入口留在 `dev/build/activity-view/`。

[check.mjs](../../dev/build/activity-view/check.mjs) 继续编译到临时目录、使用 `--noEmit` 检查类型，并逐字节比较发行 JS。源 TS 和真实装配后的 JS 各运行同一组行为测试。包内 URL `js/features/agents/activity-entries.js` 与导出接口保持。显式 `npm run build` 才更新发行 JS，日常检查不回写生产源码。

### F02 · 优先：Windows 宿主按职责归组

Windows 生产源码按 `host/`、`http/`、`capture/`、`pairing/`、`transport/` 归组，原有 `integrations/` 与 `replay/` 保持归属。对应测试仍在 `platform/windows/test` 下，按同类职责及跨模块合同分组。

[Main.kt](../../platform/windows/src/Main.kt) 保留启动和装配入口，包括 `main` 与 `prepareDesktopSockets`。桌面对象装配、Shell、SSE 事件流、语音输出及 HTTP 路由、资源和桥接分发分别由职责文件承担。[桥接分发](../../platform/windows/src/http/DesktopBridge.kt) 仍接受同一组原生方法，检查器继续逐项核对方法名和参数类型。

`:platform:windows`、Kotlin 包名及 `MainKt` 启动身份保持；资源 URL、权限、取消和回调所有者继续由既有行为契约约束。目录归组不增加 Gradle 模块，也不把原生 `native/` 文件机械重排。

### F03 · 其次：Company JVM 按编排职责归组

Company JVM 的 57 个平铺源文件归入 `chief/`、`workspace/`、`cards/`、`staff/`、`host/` 和现有 `integrations/`。原有 7 个 `integrations` 文件保留；64 个生产 Kotlin 文件的内容、包名及文件名均保持。六个外部服务适配只是在同一模块内归组，尚未实施 F04 的插件提取。

[ChiefOffice](../../plugin/harness/agent-company/jvm/src/chief/ChiefOffice.kt) 归主管，[WorkspaceTools](../../plugin/harness/agent-company/jvm/src/workspace/WorkspaceTools.kt) 归工作区，[CardCommit](../../plugin/harness/agent-company/jvm/src/cards/CardCommit.kt) 归卡片提交，[CompanyPlatform](../../plugin/harness/agent-company/jvm/src/host/CompanyPlatform.kt) 归宿主端口。

模块仍为 `:plugin:harness:agent-company:jvm`，共享 Company 核心边界不变。该 JVM 子模块此前没有本地测试目录，跨模块测试继续在原所有者运行；没有为目录整齐复制工具循环、注册表或扩大 `internal` 可见性。

### F04 · 边界明确后再做：外部服务适配逐步移入工具插件

Company JVM 中还包含 GitHub 和 `integrations/` 下的外部服务适配，与 `plugin/tool` 的职责有交叉。建议先整理组内依赖，再决定哪些能力可以独立成工具插件。

这不是直接搬文件即可完成的调整。[GitHubWrites](../../plugin/harness/agent-company/jvm/src/integrations/GitHubWrites.kt) 依赖卡片、公开导出回调和写入审批；[ManagedCardOperations](../../plugin/harness/agent-company/jvm/src/cards/ManagedCardOperations.kt) 还直接调用 `GitHubFeedbackCard`。需要先明确宿主端口、可见性、授权和回调所有者，再迁移服务适配。Company 保留编排职责，工具插件承接外部服务能力。

提取后必须从真实注册目录核对工具声明、参数校验、审批与执行回执，验证取消、撤权、失败与重试。不能通过放宽 `internal`、增加反向依赖或删除原反例来换取编译通过。

### F05 · 小步整理：历史夹具与验收材料明确身份

[legacy_routes.py](../../dev/release/legacy_routes.py) 是历史 sidecar 策略解释器，当前仅由 [test_legacy_routes.py](../../dev/release/test_legacy_routes.py) 引用。可以把这组历史实现与测试归到 `dev/fixtures/release/legacy-routes/`，同时更新测试聚合与归档输入。

[source_layout.py](../../dev/release/source_layout.py) 则仍被发布生产入口用于解释当前源码和旧封存包的布局，属于活跃兼容能力，应该保留。不能把文件名包含 `legacy` 或支持旧版本当成删除依据。

`dev/verification` 的历史材料继续保留原路径。本轮新增[历史验收索引](../../dev/verification/README.md)，记录入口、来源和引用链。文件存在不等于验证通过；未重新计算摘要时不补造“已核对”结论。APK、源码 tar、签名与回滚材料不在本轮清理范围。

### F06 · 持续修缮：文档入口与实现状态分开

本轮补齐运行机制到模型边界的直接入口，以及共享模型设置、模型同步、聊天恢复和传输状态的[流程索引](README.md)。提示词版本目录保留原 URL，并标注为历史样例。

后续可把提示词绑定等细化计划归到 `docs/plugin/skill/`，让架构总览集中说明当前职责和依赖。迁移正文时保留原章节锚点及转向说明，不让旧链接突然失效。

仍需改善的内容包括模型边界英文页缺少类型化传输与 MT01–MT06，以及重点译文的整页核对。本轮没有冒充已完成翻译：文档首页（`docs/README.md`）仍标为 `stale`，开发指南和模型边界为 `unreviewed`，架构页为 `missing`。这些是最近一次已完成文档构建的记录，不是永久保证；更新后以[翻译状态](../dev/documentation-languages.md)为准。

## 当前目录与后续建议

下面展开 F01–F03 的目标目录与尚未实施的 F05；主入口和 Gradle 模块身份保持不变。

```text
platform/windows/src/
├─ Main.kt                  # 启动与装配
├─ host/
├─ http/
├─ capture/
├─ pairing/
└─ transport/

plugin/harness/agent-company/jvm/src/
├─ chief/
├─ workspace/
├─ cards/
├─ staff/
├─ host/
└─ integrations/            # 先理清接口，再按服务提取

plugin/standard/tasks/ui/activity/
├─ activity-entries.ts      # 权威业务源码
└─ activity-entries.js      # 保持现有发行字节

dev/checks/plugin/standard/tasks/activity/
dev/build/activity-view/    # 保留编译、依赖与检查工具
dev/fixtures/release/legacy-routes/ # F05 后续建议，尚未迁移
dev/verification/README.md  # 本轮已新增索引，历史材料原位保留
```

## 可以保留的结构

- 根目录的 Gradle 配置、Wrapper 入口和 Android `local.properties` 有明确工具约定。`dev/build/gradle` 已集中构建逻辑与 Wrapper 文件，无需再次搬动这些入口。
- `data/{storage,files,sync}/src` 是三个逻辑分组，由同一个 `:data` 模块编译；其中 storage 与 sync 共享 `PersonalStore` 事务及 `internal` 类型，files 提供文件、文本和录音基础能力。当前没有拆成三个构建模块的证据。目录分组与构建模块应分别说明。
- `dev/checks/integration/application` 是依赖多个生产模块的跨模块测试工程，不是生产应用的副本。测试夹具和聚合职责合理。
- `dev/maintenance/start-wsl.sh` 与 `platform/windows/start.sh` 分别处理环境／服务维护和平台启动，是分层调用，不是重复入口。
- `runtime/assembly/src/model/chat` 承担网关与角色装配；真正的模型实现位于 `plugin/model/adapters`。以后可随相关改动改名为 `gateways`，属于低优先级导航优化。
- `.gradle`、`.kotlin`、`build`、依赖缓存及历史验收不因“看起来不整齐”而清空。目录是否还被运行、回滚或文档引用，需要另行核对。

## 后续实施与本轮验收

F01–F03 的移动清单保存旧路径、新路径和摘要。源码引用、检查入口及文档链接随移动更新；历史验收原稿保留，文档生成器只为明确登记的旧源码链接提供新地址。

F04 仍需先设计跨模块端口，再以独立改动提取服务。F05 的历史夹具迁移还需同步测试、CI、缓存输入与源码归档，保留旧场景和证据。

本轮 F01–F03 落地后的隔离副本已执行 `:verifyRelease :platform:windows:installDist` 并通过（`release-final-01`）：942 项 JVM 测试，0 失败、0 错误、3 项条件跳过；桌面分发包生成成功。该次运行前后核对的 2,023 个输入没有摘要或文件模式漂移。这是本轮工程门禁的实际回执，与前文记录的迁移前验收分开。真实边界报告记录了 28 个生产 owner、432 个非生成 Kotlin/Java 源文件和 2 个生成源码，BM01–BM05 检查通过。

工程门禁结束后，修正了三处 CARD 文档源码链接和本段验收说明，并修复文档深链接展开折叠区时的显示状态同步；这些文档站改动另做完整文档构建、链接与浏览器检查，结果单独留存。`MainKt` 的隔离启动冒烟也单列回执，不并入上述 JVM 数量。构建分发包不等于实际安装验收，条件跳过也不证明真实模型或真实安装场景通过。

当前可运行的基础检查：

```sh
npm run test:layout --prefix dev/checks
bash gradlew :verifyPluginBoundaries
bash gradlew :verifyActivityView
bash gradlew :verifyRelease
npm --prefix dev/docs-site test
```

浏览器和构建环境的准备见[开发说明](../dev/DEVELOPMENT.md)与[文档检查](../README.md#检查文档)。这些检查分别覆盖目录归属、实际编译边界、生成字节、整体回归和文档展示；任何一项都不能替代真实权限、持久化或跨端行为的专项证据。
