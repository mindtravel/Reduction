# 开发说明

给读代码和改代码的人：仓库结构、构建、运行和发布入口。产品介绍见根目录 `README.md`。

## 仓库结构

| 目录 | 内容 |
| --- | --- |
| `app/` | 宿主装配：桌面宿主、公共装配 |
| `runtime/` | api、chat、config、http、loading、lifecycle 等运行机制 |
| `data/` | 个人库、卡片、同步和存储 |
| `logging/` | 诊断和审计 |
| `platform/` | android、windows、wsl、desktop-common |
| `plugin/harness/` | SuperAgent 和历史执行器 |
| `plugin/model/`、`plugin/tool/`、`plugin/skill/`、`plugin/device/` | 模型、工具、技能、设备 |
| `plugin/standard/` | chat、cards、settings、tasks、voice |
| `plugin/skin/` | 皮肤资源 |
| `services/` | 账户和发布服务 |
| `dev/` | 构建、检查、发版和维护工具 |

Gradle 模块由目录下的 `build.gradle.kts` 自动注册，模块名即路径。例如 `:plugin:harness:superagent:runtime` 对应 `plugin/harness/superagent/runtime`。

## 准备环境

安装或修复仓库内工具链（`.venv`、`.tools/node`、Python 包和自指链接）：

```sh
bash dev/build/bootstrap-dev.sh
```

只核对、不安装：

```sh
bash dev/build/bootstrap-dev.sh --check
```

版本和包声明在 `dev/build/toolchain.json`，Python、Node 版本分别引用 `.python-version`、`.node-version`。命令或包缺失时检查会打印可执行的修复命令；`release.sh doctor` 使用同一份清单。

在 shell 中载入工具链：

```sh
. dev/build/env.sh
```

JDK 17、Node.js 22 或更新版本，以及构建目标平台的对应工具由检查清单一起核对。Android 构建还需要 Android SDK。桌面浏览器检查依赖已安装的 Chrome 或 Edge。

## 构建与运行

```sh
./gradlew :platform:windows:installDist          # 桌面后端分发包
./gradlew :platform:android:assembleDebug        # Android 调试包（包名同 beta，不能与 beta 并排安装）
./gradlew :crossDeviceCheck                      # 跨端测试：电脑和手机在 JVM 里配对、同步、断线恢复
```

桌面开发预览使用隔离资料目录启动后端和页面；具体入口见 [桌面宿主](../app/desktop.md)。Android 安装包位于 `platform/android/build/outputs/apk/debug/`。

网页资源由 `assembleWebAssets` 按清单装配到 `build/generated/webAssets`，各端从固定 URL 布局打包界面。不要手工复制资源到端目录。

## 模块边界

- 插件只依赖 `runtime/*`、`data`、`logging` 等契约，不直接依赖其他插件或具体端。
- 平台适配器只转换能力，不解释任务、工单或卡片规则。
- 一个职责只由一个模块决定；业务规则不能复制到宿主或界面。
- 新增或移动模块时同步构建声明、测试、资源、缓存输入和文档链接。
- 旧实现退出生产路径时，同时删除调用方、迁移测试和更新文档，不保留双读双写。

依赖方向和模块清单见 [架构规范](../overview/architecture.md) 与 [插件与组装层](../overview/plugin-architecture.md)。

## 常见改动入口

| 要改什么 | 从哪里开始 |
| --- | --- |
| 工作区、派工、交付 | [SuperAgent 工作区](../plugin/harness/superagent.md) · [交付与交接](../plugin/harness/superagent-delivery.md) |
| 模型、工具、技能 | [模型](../plugin/model.md) · [工具](../plugin/tool.md) · [技能](../plugin/skill.md) |
| 对话、卡片、设置、任务 | [对话](../plugin/standard/chat.md) · [卡片](../plugin/standard/cards.md) · [设置](../plugin/standard/settings.md) · [任务](../plugin/standard/tasks.md) |
| Android、Windows、桌面宿主 | [Android](../platform/android.md) · [Windows](../platform/windows.md) · [桌面宿主](../app/desktop.md) |
| 个人库、同步、事务 | [存储与同步](../data/storage.md) |
| 手机转接 | [转接服务](../services/account.md) |
| 皮肤和控件外观 | [皮肤](../plugin/skin.md) |

## 添加界面皮肤

1. 在 `plugin/skin/` 新增皮肤目录，包含 `skin.json` 和资源。
2. 声明 id、显示名、颜色、字体、间距和控件变量。
3. 运行皮肤构建器生成统一目录；各端使用同一份产物。
4. 在真实浏览器和真机上核对默认、悬停、焦点、禁用和错误状态。
5. 同步视觉规范、生成校验和文档链接。

## 测试与发版

测试按被测模块归档，不跨模块堆积。新增或改变有状态的交互、工具调用或工单流程时，先在文档写清状态机和可观察证据，再实现并补回归。[测试约定](testing.md)

发版统一遵循 [标准测试与发版流程](release-workflow.md)。准备和安装必须显式指定同一候选摘要；验证、封存和本机安装按各自实际回执汇报，源码未变时失败恢复沿用原候选与阶段，源码已变则放弃旧冻结检查点并按当前源码重新取得候选。

## 文档

项目文档用 Markdown，图用 Mermaid，按源码模块归档。中文是准稿；英文版本与中文结构同步，未翻译篇目由文档检查标出。修改文档后按 [文档约定](documentation.md) 检查相对链接和模块归属。

## 边界

- 不改提示词正文、根 README、上游原型或发版脚本，除非任务明确要求。
- 不新增插件之间的直接依赖；需要别的插件能力时通过契约或组装层。
- 不删除、跳过或放宽已有断言来让检查通过。
- 不读写凭据目录，不使用个人库做测试写入目标。
