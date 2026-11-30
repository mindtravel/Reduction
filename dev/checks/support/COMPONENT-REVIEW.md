# 测试组件工程审查与实现交接（2026-11-30）

结论：目录归属和状态机核心已有可复用的抽象，组合验证也可成立；目前仍有两个会把错误判为成功的验证缺口，以及组件自测未完整进入 CI 的工程缺口。本次只补测试和测试入口，具体实现修复与发版由 DeepSeek 负责。

审查的是 `C:\Users\mindtravel\source\Reduction` 当前工作树，HEAD 为 `66e3190e304cff8893b5d46d8c1373b71823ff37`。开始时已有大量未提交改动，因此结果不代表该提交的干净版本。本次未修改业务实现、测试组件实现、版本或发布产物。新增失败测试未标记 skip/todo，也未改成断言现有错误行为。

## 需要修复的行为

### C01 / P1：设置夹具把“同一库”误当作“设置已经保存”

入口：[settings-fixture.cjs](desktop/settings-fixture.cjs) 的 `saveSettings`。成功回执后再次读取设置，但只检查 `settingsContext.libraryId`。同一库中的旧值、只保存部分字段、缺少请求字段都会返回 `true`。其调用者包括桌面模型配置、目录授权和配对回归，因此测试的准备条件可能从未真正成立。

复现：[settings-persistence.test.cjs](desktop/settings-persistence.test.cjs)，3 个失败反例。假宿主分别提供独立的原始快照、成功回执和实际读回，未访问个人库。请求把 `assistantName` 从 `before` 改为 `after`，并把目录 `writable` 从 `false` 改为 `true`；回执声明成功，但持久化读回仍旧或不完整。

验收：上述读回必须返回 `false` 或使用一致的明确失败契约（目前 API 和用例约定为 `false`）。真实成功仍返回 `true`，读取失败仍传播；不要把服务端生成的新修订号与请求旧修订号做机械的整对象相等比较。本次正例允许服务端修订从 `revision-1` 更新为 `revision-2`。修复时需明确可写字段、规范化和凭据脱敏的比较规则。

### C02 / P1：性能参考数据的失败状态没有统一校验

入口：[evaluator.mjs](performance/evaluator.mjs) 的 `referenceCaseFor` 和 P10 分支。P10 检查摘要、匹配条件、correctness 和单项计时，却忽略参考场景的 `status`、`observationStatus`、`measurementStatus`。普通指标参考只检查其中的 `measurementStatus`。

复现：[reference-status.test.mjs](performance/reference-status.test.mjs)，5 个失败反例。参考计时及正确性回执仍在，但提供方已标记 `failed` 或 `unsupported`，P10 仍通过，普通指标仍显示相对该参考的改善。

验收：强制参考 P10 必须拒绝失败/不支持的场景；可选参考应变成 `reference:null` 并给出原因，但不能连带否定当前有效的硬预算。建议共用一个参考场景有效性判定，避免必需参考与可选参考出现两套状态语义。保留合法参考、单位换算、工作负载匹配和重复参考拒绝的已有测试。

这些测试故意只提供相关性能场景，并断言对应指标及 P10 覆盖结果，避免用“整个不完整套件本来就失败”冒充成功捕获反例。它们是比较器测试，不是应用性能测量。

### C03 / P2：已有组件自测缺少统一 CI 入口（本次已补）

原 `model-testing` 作业只点名模型核心和文档解析等部分测试，性能 evaluator/reference 和桌面设置夹具没有通过该入口完整执行。`ui-contract-traces` 原先由 UI 交互入口导入，不能据此认为所有 support 组件都已纳入门禁。

新增 [test-components.test.mjs](../integration/test-components.test.mjs)，发现 `support` 根、`model`、`performance`、`desktop` 中就近的 `.test.mjs` / `.test.cjs` 文件。`npm run test:components --prefix dev/checks` 和 CI `model-testing` 调用同一入口；浏览器用例仍由安装了浏览器依赖的 UI 流水线负责。无需增加运行依赖。

CI 在 C01/C02 修复前应保持失败，不能通过删除入口或放宽断言解锁发布。

## 抽象与组合验证

- `defineMachine` 不依赖业务模块；Markdown 适配器负责状态/边读取及源码行定位，观察轨迹负责连接真实结果。这一职责划分成立。
- 新增独立有界路径枚举，与全部 **512 个三状态有向图** 比较：包含环、自环、不可达节点、死锁、最短见证和路径唯一性。没有复用被测图遍历算法生成期望值。
- 覆盖集合可组合不同初态重置场景；逐个删除覆盖或污染观察值时，比较器指出对应场景和步骤。正确拒绝非法事件不能代替合法边覆盖。
- 文档适配器与历史敏感轨迹枚举联合验证：同一参考状态下，重试后的提交丢失仍能被发现。只覆盖最短边见证不能证明所有历史相关行为正确；有资源、回调、重试状态的 UI 仍需有界序列或专门回归。
- 增加 CRLF/插入说明后的稳定边定位，以及未闭合 fence、重复图/标题、改变边含义、终态向外迁移的拒绝用例。
- 新增 **22 项测试，14 通过、8 失败**。失败均为 C01/C02；没有把预期值回填进实际观察。

## 执行结果与复现

| 范围 | 环境 | 结果 |
| --- | --- | --- |
| 统一组件套件 | WSL Ubuntu，Node 26.7.0 | 117 项，109 通过，8 失败（C01/C02） |
| 统一组件套件 | Windows，Node 24.22.3 | 117 项，103 通过，14 失败（C01/C02 + 6 项 symlink 创建 EPERM） |
| 模块边界、目录、真实 Gradle 报告覆盖 | WSL Ubuntu | 73 项全部通过 |
| 同组模块检查 | Windows | 72 通过，1 项因读取 WSL 绝对路径报告而 ENOENT；在报告原环境复跑通过 |
| 测试目录实际归属 | Windows | 通过，12 个 owner；旧生成缓存被显式忽略 |
| 现有隔离浏览器 CARD 夹具测试 | Windows Edge | 首轮 2 项通过 |

Windows 的 6 项错误发生在测试创建符号链接时，尚未到达拒绝链接的断言；同组测试在 WSL 全部执行通过。未把它们改成跳过，也不据此判定产品回归。Windows PowerShell 当前没有 `npm` 命令，直接用 Node 入口；WSL 的 npm 入口已实跑。CI 指定 Node 22，本机本轮没有对 Node 22 重跑。

从仓库根运行：

```sh
npm run test:components --prefix dev/checks
# 没有 npm 但有 Node 时等价：
node --test dev/checks/integration/test-components.test.mjs

# 只复现实现交接项（预期 8 项失败）：
node --test dev/checks/support/desktop/settings-persistence.test.cjs dev/checks/support/performance/reference-status.test.mjs

node dev/checks/support/check-layout.mjs
node --test dev/checks/integration/module-boundaries.test.mjs dev/checks/integration/module-layout.test.mjs dev/checks/integration/module-report-coverage.test.mjs
```

本轮原始日志位于 `C:\Users\mindtravel\.local\share\reduction\quality-reviews\engineering-test-components-20261130`：`components-linux.log`、`components-windows.log`、`module-boundaries-linux.log`、`module-boundaries.log`。日志是当前脏工作树的执行证据，不能替代将来候选包验收。

本次没有运行完整 `verifyRelease`、Android 设备流程或发布验收，也没有签发候选包通过结论。浏览器资源混用只作代码检查：当前生成树没有发现 manifest 外残留文件，未将潜在回退路径列为已复现缺陷。

DeepSeek 修复 C01/C02 后，先让统一组件套件全部通过，再按工程约定运行受影响场景和完整发布门禁。本审查完成测试与工程检查职责，发布责任仍由实现方承担。

## 实现修复回执（2026-11-30）

C01/C02 已修复，审查结论中的失败项不再是当前状态。

- C01：`desktop/settings-fixture.cjs` 现在在成功回执后比较本次请求实际写入的字段；忽略服务端生成的 `settingsContext` 修订号，但递归核对 `assistantName`、目录 `writable` 等请求值。缺失字段、旧值、部分持久化均返回 `false`；读取失败仍向上传播。
- C02：`performance/evaluator.mjs` 统一用同一参考有效性判定检查 `status`、`observationStatus`、`measurementStatus`。P10 的冻结参考失败即拒绝；普通可选参考失效时变为 `reference:null` 并保留原因，不改变当前硬预算判定。
- 测试适配：`evaluator.test.mjs` 的慢参考用例改用 `status=measured`，以保留“慢基线仍可比较”的意图，同时不把 `failed` 当作有效测量。
- 未修改业务实现、版本、发布产物或真实库。

验证：

```sh
node --test dev/checks/integration/test-components.test.mjs
# 117 tests, 117 pass, 0 fail
node --test dev/checks/support/desktop/settings-persistence.test.cjs dev/checks/support/performance/reference-status.test.mjs
# 13 tests, 13 pass
```

该回执只覆盖 support 组件测试；完整 `verifyRelease`、真实设备/服务验收和发布审批仍按发布门禁单独执行。
