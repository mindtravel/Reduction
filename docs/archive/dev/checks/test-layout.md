# 测试目录与主目录协同演化

把一个功能从共享网页拆到 Windows 宿主时，它的脚本测试也随功能迁移。完成迁移后，开发者应能从生产目录直接推断测试的位置，并沿更新后的入口运行同一组回归。

模块已有的 `src/test`、`src/androidTest`、`commonTest` 和 `jvmTest` 保持在模块内。集中脚本位于 [dev/checks](../../../../dev/checks/README.md)，前两级镜像主目录，例如：

| 生产归属 | 集中脚本目录 | 示例 |
| --- | --- | --- |
| `plugin/standard/ui` | `dev/checks/plugin/standard/ui` | 共享网页、草稿和桥接行为 |
| `runtime` | `dev/checks/integration/application` | 应用层工具轮次、原件读取与导出事务 |
| `plugin/standard/cards/format` | `dev/checks/plugin/standard/cards/format` | CARD 隐私规则和共用解析 |
| `platform/windows` | `dev/checks/platform/windows` | 桌面宿主、封装包和原生导出 |
| `platform/android` | `dev/checks/platform/android` | 原生控制器、模拟器与设备流程 |
| `plugin/harness` | `dev/checks/plugin/harness` | Harness 进程、授权和工作目录 |
| `plugin/skill` | `dev/checks/plugin/skill` | 提示词打包与资源摘要 |
| `dev/build` | `dev/checks/dev/build` | 皮肤和文档目录等构建生成器 |

这张表用于说明归属方法，不是固定模块名单。新 owner 必须在主目录已有对应的根目录及一级模块；后续增加或搬迁模块时，同步调整测试目录。`dev/release`、`dev/maintenance`、服务和构建工具已有的就近测试继续与工具一起维护。

SuperAgent 重构的测试按确认的根目录结构迁移。独立 Core 的 Kotlin 测试、重放夹具和上游对照入口放在 `plugin/harness/superagent/core/test`，由对应的 Gradle 模块执行。根 `tests` 下的模块测试目录跟随完整 Gradle 路径，`tests/integration` 和 `tests/support` 用于跨模块流程和共享夹具。两套目录都由 `test:layout` 核验，源码归档也包含新测试位置。

## 按实际行为确定归属

运行环境只决定如何执行测试。用 Node 测试 Windows 宿主脚本，归到 `platform/windows`；用 JVM 驱动共享网页到原生复制的完整流程，可放在 `integration`。状态机文档的位置也不决定适配器归属：桌面注册工具的轨迹校验跟随桌面工具，通用图算法放在 `support/model`。

`integration` 保存跨模块流程和聚合运行入口。`support` 保存通用框架、定位仓库的辅助函数及跨模块夹具。两者是结构规则的明确例外；独立模块测试仍跟随对应 owner。

仅测试历史实现夹具的脚本归到夹具所属的 `dev/fixtures` 路径，并在入口说明它证明的是兼容行为。手工分析脚本应标明输入格式及调用前提，不能把读取旧报告当成当前生产流程已经通过。

## 同一次改动需要一起更新的内容

1. 确认主目录的新归属，再移动相应测试、模块专用夹具、视觉基准和期望样例。
2. 更新相对模块导入、生成器输入、Gradle 测试输入声明、npm 入口及 CI 命令。执行中读取的外部样例也必须列为构建输入，避免错误复用旧缓存。
3. 更新工程文档、状态机适配器及技能文件里的运行入口。历史验收记录保留原文；它们引用的是当时的版本。
4. 运行结构检查和受影响的回归；需要文档改动时同时完成文档构建、链接、章节锚点和浏览器渲染检查。

迁移只改变归属时，原来的成功、失败和拒绝场景继续保留。行为改变仍遵循[工程行为约定](../../overview/engineering-contracts.md)：先补对应状态与观察证据，再修实现和回归。

## 依赖、路径与产物

`dev/checks/package.json` 和锁文件集中管理 Node 测试依赖。模块脚本使用这一份依赖；在 CI、Windows 原生测试和冻结源码包中均从这里准备。

跨目录读取源码使用 [repositoryRoot](../../../../dev/checks/support/repository.cjs)，从脚本自身的绝对路径或 `file:` URL 向上查找同时包含 `settings.gradle.kts` 与 `dev/release/version.properties` 的源码根。旧封存源码仍兼容根目录的 `version.properties`。这个规则兼容无 `.git` 的源码快照，不依赖当前工作目录。

样例和基准图跟随 owner；生成的截图、报告和缓存放在被忽略的输出目录或任务指定证据目录。`dev/verification` 记录历史验收，目录重组不改写这些记录，也不拿历史回执替代迁移后实际运行结果。

## 结构检查

```sh
node dev/checks/support/check-layout.mjs
node --test dev/checks/support/repository.test.mjs dev/checks/support/check-layout.test.mjs
```

检查器直接读取仓库目录，核对 `dev/checks/<根>/<模块>` 是否有对应生产目录。顶层只允许镜像 owner、`integration`、`support` 和必要的根级元数据；依赖与生成输出跳过。新增一个无 owner 的顶层 `tests` 会失败，主模块被搬走而测试仍留在旧目录也会失败。检查器不维护逐文件 owner 表，具体测试范围仍由测试代码和工程契约说明。

旧目录仅剩 `node_modules`、`__pycache__` 等生成缓存时，检查器递归检查缓存之外的目录，确认没有遗留文件后，把这些缓存明确列为忽略项。它不会清理缓存；缓存外仍有源码或只有一个空的无 owner 目录时，检查继续失败。

## 单文件行数门禁

新加的前端脚本或测试一旦超过 400 行就会被 `test:layout` 拦下。`dev/checks/support/line-budget.json` 的 `scopes` 定义受管文件，`exclude` 跳过第三方、生成物和构建输出，`allowed` 为每个超限文件记录 `max`、`target` 和 `deadline`（旧的纯数字仍按 `max` 读取）：`max` 是只能下调的硬上限，文件低于它即报错，必须在同一次改动中把台账降到新行数；`target` 是 `deadline`（UTC 日期）前应达到的行数，逾期仍高于目标即报错，未逾期则用 HINT 显示剩余天数和进度。顶层 `total` 是台账 `max` 之和的总上限，调低文件时也要同步调低，避免用其他文件抵消。检查器是 `dev/checks/support/check-line-budget.mjs`，单测在 `dev/checks/support/check-line-budget.test.mjs`，由 `npm run test:layout` 在 CI 中执行。
