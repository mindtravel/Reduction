# 目录与模块迁移目标

开发者查找卡片读取工具时，应能直接打开 `plugin/standard/cards/src/tools/CardReadTools.kt`。目录说明能力归属，源码根后的子目录说明业务职责。Android、Windows 和 Apple 的入口分别归入 `platform`。外设扩展使用 `plugin/peripheral`。

用户在 2026 年 11 月 28 日确认先更新迁移文档，再重构生产代码，并明确将现有测试作为固定验收基准。迁移涉及生产源码、构建配置、资源装配、启动与封存入口，以及文档中的源码链接。

标准插件使用目标目录 `plugin/standard`，集中包含内置的 `ui`、`chat`、`cards`、`tasks`、`voice`、`settings` 六个子模块。本文描述迁移目标；主树当前实现的位置以实际源码为准。

## 目标目录

```text
Reduction/
├─ platform/
│  ├─ android/
│  ├─ windows/
│  └─ apple/
├─ runtime/
│  ├─ api/
│  ├─ assembly/
│  ├─ loading/
│  ├─ lifecycle/
│  ├─ permissions/
│  └─ privacy/
├─ data/
│  ├─ storage/
│  ├─ files/
│  ├─ migrations/
│  └─ sync/
├─ logging/
│  ├─ diagnostics/
│  └─ audit/
├─ plugin/
│  ├─ standard/
│  │  ├─ ui/
│  │  ├─ chat/
│  │  ├─ cards/
│  │  ├─ tasks/
│  │  ├─ voice/
│  │  └─ settings/
│  ├─ model/
│  ├─ harness/
│  │  ├─ agent-company/
│  │  └─ opencode/
│  ├─ tool/
│  ├─ peripheral/
│  ├─ skill/
│  └─ skin/
├─ services/
│  └─ account/
├─ dev/
│  ├─ build/
│  ├─ checks/
│  ├─ fixtures/
│  ├─ release/
│  ├─ maintenance/
│  ├─ docs-site/
│  └─ verification/
└─ docs/
```

各目录按实际实现建立。当前 Apple 检出包含预留说明及空源码目录，迁移记录这一状态。后续 Apple 实现接入同一平台边界。

## 职责与依赖

| 位置 | 职责 | 边界 |
| --- | --- | --- |
| `platform` | 系统入口、窗口、系统音频、平台服务及运行适配 | 平台装配通过模块公开接口调用能力 |
| `runtime` | 通用接口、装配、生命周期、授权和隐私规则 | 授权在实际操作时由宿主执行 |
| `runtime/assembly` | 已实际建立的生产兼容装配模块，连接会话、模型路由和工具生命周期 | 依赖下层接口、通用循环和具体实现；纯 API、Loop 与模型会话模块不反向依赖它 |
| `data` | 事务存储、文件原件、版本、迁移与同步一致性 | 用户资料使用已配置的数据目录 |
| `logging` | 诊断记录、审计与关联证据 | 覆盖启动、插件调用、持久化和失败过程 |
| `plugin/standard` | 六个内置标准插件：共用界面、聊天、卡片、任务、语音和设置 | 每个子模块集中维护实现、页面、资源和公开接口 |
| `plugin/model` | 模型及语音引擎的具体接入 | 使用通用推理与取消协议 |
| `plugin/harness` | 具体执行和编排实现 | Company 与 OpenCode 各自装配，共用执行协议 |
| `plugin/tool` | 外部工具与服务接入 | 声明能力及所需授权 |
| `plugin/peripheral` | 笔、眼动等外设接入 | 使用平台提供的设备接口 |
| `services` | 独立运行、部署的服务端程序 | 当前账号服务包含登录、设备授权及同步代理 |
| `dev` | 构建、测试、发布、维护和文档站工具 | 模块测试与跨模块验收各有明确入口 |

共用界面外壳和组件归 `plugin/standard/ui`。卡片、聊天等页面归所属标准插件的 `ui` 目录。标准插件通过公开入口参与页面装配。默认提示词和技能资源跟随其使用者或技能包归档。

生产模块之间采用单向依赖。通用协议在依赖图的下层，具体实现依赖协议。`runtime/assembly` 是当前兼容装配的生产归属，`dev/checks/integration/application` 是测试工程；宿主的生产依赖指向装配模块与实际使用的标准插件。Company 和 OpenCode 的构建及运行装配分别验证。迁移中通过接口提取消除循环依赖，公开类型和持久化标识按现有调用契约验证。

## 源码布局

```text
plugin/standard/cards/
├─ src/
│  ├─ CardRepository.kt
│  └─ tools/CardReadTools.kt
├─ ui/
├─ resources/
└─ build.gradle.kts
```

生产 Kotlin 源码使用 `src`，随包资源使用 `resources`。物理目录省略公共包前缀，业务子目录通常为一至两层。多目标代码按实际源集增加平台分区。既有类型的完整名称承担测试与调用方的接口契约，目录迁移首先通过源码根配置完成。

有编译代码的生产模块采用与目录一致的构建名称。资源型插件通过资源装配入口登记。生产源码的唯一位置、所属编译模块和封存来源均进入迁移清单。

## 测试基准

本轮开始时记录现有测试文件、夹具、断言辅助代码和测试资源的路径及 SHA-256。用户进一步确认允许纯路径适配，测试逻辑固定。模块内 JVM、Android、浏览器和 Go 测试，以及 `dev/checks` 和发布工具的测试，纳入同一清单。

生产构建登记测试源码目录。测试中写死的源码、产物位置和复制目录清单可按迁移映射机械更新，逐项记录旧位置、新位置及实际字节摘要。测试场景、输入、断言和验收标准作为固定基准比较。历史封存夹具继续验证原包格式，生产读取器按原包记录的布局解释。

各项验收保留原有成功与失败判据。迁移后的运行记录关联到实际 JAR 或安装包摘要。

## 迁移状态

```mermaid
stateDiagram-v2
    state "目标已记录" as Specified
    state "源码与测试基线已固定" as Captured
    state "生产目录与归属已迁移" as Moved
    state "构建与封存已完成" as Built
    state "现有测试已通过" as Verified
    state "迁移已交付" as Delivered
    [*] --> Specified
    Specified --> Captured: SM01 记录源码和固定测试摘要
    Captured --> Moved: SM02 按唯一归属迁移生产文件
    Moved --> Built: SM03 构建并核对资源与封存清单
    Built --> Verified: SM04 原测试验收新产物
    Verified --> Delivered: SM05 核对原测试摘要与运行证据
    Moved --> Moved: SM06 修正生产引用或模块依赖
    Built --> Moved: SM07 根据失败回执修正生产实现
    Delivered --> [*]
```

| 操作 | 可观察证据 |
| --- | --- |
| SM01 | 基线清单包含迁移输入、固定测试路径和字节摘要 |
| SM02 | 每个生产文件只有一个目标位置，移动前后内容及必要变更可追溯 |
| SM03 | 编译成功，资源读取、源码归档和包内来源核对通过 |
| SM04 | 原有测试在新代码或新产物上执行，失败能定位到生产入口 |
| SM05 | 测试差异仅包含已记录的路径适配，场景与断言核对通过，验收与实际产物摘要关联 |
| SM06 | 引用或依赖修正后，生产文件归属与编译输入重新核对 |
| SM07 | 失败证据保留，生产修正后重新执行受影响的原有测试 |

迁移完成时记录实际目录、构建入口、测试结果和平台验证范围。
