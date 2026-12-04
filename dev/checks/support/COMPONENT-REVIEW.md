# 测试组件工程审查与实现交接（2026-11-30）

测试目录的归属规则清楚，状态机核心与文档、轨迹适配器也能复用。工程规范的主要缺口在输入、结果和工作量约束：非法测量状态、合法大样本和非 JSON 工具参数仍有可复现的误判。建议把规则落实到类型、统一解析和可执行门禁。

本报告合并两轮对 Reduction 工作树的审查。首轮基线为 66e3190e304cff8893b5d46d8c1373b71823ff37 加当时未提交改动，第二轮基线为 86c347fde3af8944600ad47fe914d4f30fb113e2 加测试改动。第一轮 C01、C02 已修复，C03 的统一组件入口已接入 CI。第二轮运行中 EC01、EC02、EC03 共触发 11 项新增测试失败。测试和套件建议由 Codex 交付，实现和发布由 DeepSeek 负责。

## 工程规范与测试组件评估

| 维度 | 已有基础 | 仍需加强 |
| --- | --- | --- |
| 抽象 | `defineMachine` 负责图算法，Markdown reader 负责定位，adapter 负责驱动；模块 owner 与 support 分开 | 一份数据的有效性仍有多套判定；Map/Any 和布尔值组合容许非法数据进入核心 |
| 组合 | 状态图与独立观察可组合；服务合同通过薄 Driver 调真实 `ProductionServiceBindings` | 共享 setup/cleanup、故障注入、报告、能力前提尚未统一成最小可组合套件 |
| 严谨性 | 负对照、重启读回、真实回执、撤权、同包摘要已有回归；状态机小图穷举通过 | 新测发现当前测量状态漏验、合法大样本失效、工具非 JSON 参数被隐式转换 |
| 效率 | 已有操作数、字节数、队列峰值预算；数据测试限制 256 MiB | 审计写密集路径使用 CopyOnWriteArrayList；有界轨迹仅限制深度；部分接口返回完整快照 |
| 可操作性 | Node、JUnit、Python 各自成熟；已有 `test:components`、UI pipeline、release gate | 环境错误、行为失败、未实现适配器的统一分类和选择入口仍需明确 |

### 状态机与轨迹组合验证

- `defineMachine` 不依赖业务模块；Markdown 适配器负责状态/边读取及源码行定位，观察轨迹负责连接真实结果。这一职责划分成立。
- 新增独立有界路径枚举，与全部 **512 个三状态有向图** 比较：包含环、自环、不可达节点、死锁、最短见证和路径唯一性。没有复用被测图遍历算法生成期望值。
- 覆盖集合可组合不同初态重置场景；逐个删除覆盖或污染观察值时，比较器指出对应场景和步骤。正确拒绝非法事件不能代替合法边覆盖。
- 文档适配器与历史敏感轨迹枚举联合验证：同一参考状态下，重试后的提交丢失仍能被发现。只覆盖最短边见证不能证明所有历史相关行为正确；有资源、回调、重试状态的 UI 仍需有界序列或专门回归。
- 增加 CRLF/插入说明后的稳定边定位，以及未闭合 fence、重复图/标题、改变边含义、终态向外迁移的拒绝用例。

## 第二轮复现的缺陷

### EC01 / P1：当前测量和参考测量的状态语义仍不一致

位置：[evaluator.mjs](performance/evaluator.mjs) 的 `checkCase` 与 `referenceStatusReason`。

参考已经按字段是否存在严格检查；当前场景仍用 `if (c.status)` 和 `if (c.observationStatus)`。实际 JSON 中的 `false`、`null`、`0`、空字符串会被当成字段未提供；`measurementStatus:'failed'` 或 `'unsupported'` 也未参与当前场景判定。

新增 [measurement-validity.test.mjs](performance/measurement-validity.test.mjs)：8 个假值状态反例和 1 个当前/参考语义一致性用例失败，合法状态正例通过。断言的是相关 P5 facet，不借用其他缺失场景导致的总失败。

修复合同：共享一个解析后的 `MeasurementState`，当前和参考消费同一判定。可选字段“缺失”与“显式非法值”分开；失败场景即使还带合法 samples，也不能成为成功证据。对 `schema` 中的状态定义、运行时解析和文档运行同一组正反例；JSON Schema 是线格式约束，不代替跨字段语义检查。

### EC02 / P2：合法样本量受 JavaScript 参数栈上限影响

位置：同一 evaluator 的 `metric`、`comparison`、`attachReference`，存在 `Math.max(...values)` / `Math.min(...values)`。

20 万个恒定为 1 ms 的合法 P5 样本被判为 `invalid`，原因是 `Maximum call stack size exceeded`。这不是测得产品超预算，而是比较器处理不了输入。本轮大样本用例失败；无墙钟阈值，不依赖机器快慢。

修复合同：极值和计数用线性聚合，避免把样本展开为函数参数；精确分位数与需要原始样本的规则保留。若引入输入容量限制，须预先明确上限、错误类别及边界测试，不能把内部 RangeError 包装为产品性能退化。不要因这次失败提高性能预算。

### EC03 / P1：非 JSON 对象经过 toString 后变成有效工具参数

位置：[ToolAccessRegistry.kt](../../../app/assembly/src/tools/ToolAccessRegistry.kt) 的 `deepCopy`：未知对象走 `else -> value.toString()`。

新增 `ToolAccessCoreRegressionTest.tc02NonJsonObjectsCannotBecomeValidArgumentsByStringification`。先执行合法字符串正例，再给同一 `query:string` 参数传入自定义对象。当前返回没有 `INVALID_ARGUMENTS` 原因，违反 [TC02 参数拒绝约定](../../../docs/plugin/harness/tool-access.md)。这是模块 API 的输入约束缺口；不能据此宣称外部模型已经能直接构造任意 JVM 对象。

修复合同：在边界拒绝不属于支持 JSON 值域的对象，不通过 `toString()`、字符串化 map key 或反射猜测业务输入。拒绝结果必须为 `NOT_STARTED`、零新增副作用，并保留拒绝审计。保留已有“合法参数深拷贝后不受调用者修改影响”的正例。

## 已修复的发现与回归

### C01 / P1：设置夹具已核对实际写入字段

旧版 saveSettings 收到成功回执后只核对个人库 ID。首轮 3 个反例分别复现同库旧值、只写部分字段及缺字段仍返回成功。修复后，夹具递归核对请求字段，允许宿主生成新的修订号。缺字段、旧值或部分写入返回 false，读回异常继续向上传递。比较规则需要遵循可写字段、规范化及凭据脱敏约定。 [设置夹具](desktop/settings-fixture.cjs) · [保存读回测试](desktop/settings-persistence.test.cjs)

### C02 / P1：性能参考已统一场景状态校验

首轮 5 个反例复现了失败或不支持的参考测量仍参与比较。修复后的必需参考 P10 会拒绝此类测量，可选参考显示 reference:null 及原因，当前硬预算独立判定。慢参考正例使用 status=measured，验证合法的慢基线仍可比较。第二轮 EC01 涉及当前测量入口。 [性能比较器](performance/evaluator.mjs) · [参考状态测试](performance/reference-status.test.mjs)

### C03 / P2：组件自测已接入 CI

原 model-testing 作业只运行部分组件自测。统一入口发现 support 根目录及 model、performance、desktop 中的 .test.mjs 和 .test.cjs。npm 命令和 CI 共用入口，浏览器用例由安装浏览器依赖的 UI 流水线负责。 [组件入口](../integration/test-components.test.mjs) · [CI 工作流](../../../.github/workflows/verify-release.yml)

## 工程规范与数据结构建议

优先把能自动核验的规则落实为类型、解析约束和测试。EC01 至 EC03 有失败证据。其余各项是设计建议及对应的验收条件。

| 优先级与对象 | 约束或数据结构 | 避免的错误 | 可执行验收 |
| --- | --- | --- | --- |
| P1，性能测量（EC01） | 单一状态解析器；`Observed(samples,evidence)` 与 `Missing/Unsupported/Failed(reason)` 分支 | 三个状态字段矛盾、truthy 判断放过坏数据、失败数据参与改善比较 | 同一数据分别作为 current/reference，枚举缺失、假值、未知值、成功、失败；必需与可选参考有明确差别 |
| P1，工具参数（EC03） | 在 API 边界把 `Map<String,Any?>` 解析为受限 JSON 值域；深度、总字节、元素数有界 | 未知对象字符串化、非字符串 key 合并、循环/过深结构、校验后修改 | 无副作用拒绝；合法嵌套结构与 caller mutation 正例；限额内外各一个边界 |
| P1，绑定/回执 | `Bound(session)` / `Rejected(reason)`；副作用结果按 `NotStarted/Unknown/Committed(receipt)` 显式分支 | `session=null, reason=null`，成功缺回执，未知副作用被自动重试 | 构造器/解析器拒绝非法组合；成功回执丢失、已提交后撤权保持真实 effect |
| P1，执行身份 | 沿用已有 `LibraryId/CardId/BlobHash`，把 attempt/call/revision 等关键裸字符串也按职责区分；宿主签发上下文 | 显示名称当 ID、callId 跨尝试冲突、调用者自报角色、A→B→A 配置复用旧授权 | 错库、错尝试、旧代次、ABA、缓存句柄撤权；每个拒绝后同环境合法正例仍可用 |
| P1，重试 | 操作身份与内容摘要、执行尝试分开；同一逻辑操作重试复用 identity，持久化 effect/receipt | 请求重发产生第二份写入，UNKNOWN 被当 NOT_STARTED，返回成功但未持久化 | 同 ID 丢回执、重启、并发重试；核对真实调用次数、重开后的记录和原回执 |
| P1，事务 | 继续唯一事务入口、rollbackOnly、失效事务对象；状态和 outbox/receipt 原子提交 | 捕获子错误后提交半笔事务，先通知后持久化，引用了缺失原件 | 每个写点故障注入；事务前后快照、通知次数、重开结果；不能仅看异常 |
| P1，权限与副作用 | 一个规范 Manifest 派生声明/执行/权限视图；校验与最终认领分离且代次复核 | 手机/桌面各写一份规则，展示过工具即永久授权，schema 校验后绕过调用边界 | 现有 TC01–TC04/TA 系列；最终认领前撤权、credential resolve 期间取消、整批校验后才执行 |
| P2，状态机 | 单个明确状态替代 `cancelled/closing/released` 任意组合；转换函数携带证据 | `CLOSED` 但资源未退出，通知取消被当作进程停止，任务阶段文案变更影响状态 | 每条边与非法事件；实际进程/资源退出证明；超时保持未确认，不启动后继 |
| P2，审计集合 | `ToolAccessRegistry.auditRows/evidence` 的 CopyOnWriteArrayList 改为适合追加的受控集合/日志；确保证据保留策略 | n 次追加累计复制 O(n²) 个引用；长寿命 registry 无界增长 | 预先确定 n/10n 场景、分配/写入计数与峰值内存；日志条数、顺序和原回执不可丢失 |
| P2，聚合与遍历（EC02） | 迭代极值、分块/流式数据读取；只在需要精确分位数时保留排序样本 | 参数栈溢出、UI 为目录读取正文/附件、全历史反复编码 | 大样本恒等/排列不变；目录查询数与读字节数；堆限制；当前 P7/P8 操作计数继续保留 |
| P2，冻结与所有权 | API 边界明确 borrowed vs snapshot；需要跨异步/线程保存的数据复制或不可变封装 | `val List/Map` 被误认为深不可变；校验后内容被外部引用改写 | 修改原输入与返回值后，执行参数、快照摘要、权限结论保持原值；参考 Blob 的输入/输出复制设计 |
| P2，组合与同步 | 只声明业务真正成立的代数律，避免错误地要求所有合并交换律 | “主端优先”与对称合并矛盾，重复交换不断长出冲突副本 | 无冲突独立编辑交换律；同快照幂等；同冲突重放稳定；删改不丢正文；本轮增加前三类 |
| P2，测试边界 | setup、驱动、观察、期望四者分开；adapter 只能映射真实端口，不能重做授权/回执逻辑 | mock 自己计算“已保存”、expected 与 actual 来自同一算法、任何报错都算负例命中 | 正例 + 注入单一缺陷 + 精确失败类别/边编号；校验实际请求/存储/进程证据 |
| P2，成本预算 | 时延与工作量一起验收，数据维度预声明，counter 必须有 stimulus/positive control | 增加 debounce 隐藏工作、少量输入掩盖 O(n²)、没有探针的零计数 | n/10n/大输入；query/encode/bytes/queue/fsync 计数；冻结基线不得随失败重建 |
| P2，构建与发布 | 保留 sourceVersion、artifact hash、run/attempt 绑定；输入闭包包括测试/样例/生成器/配置 | 用旧报告证明新代码、缓存漏输入、源码检查通过却发了另一包 | 修改单个输入必须使对应缓存失效；跨 run/source/ZIP 回执拒绝；沿用 CI receipt 测试 |
| P3，命名与错误 | 稳定 wire ID 与展示文案分开；公开错误码和内部 cause 分层，密钥只存引用 | 翻译改变持久状态，异常原文泄露凭据，所有失败都变成 permission/network | round-trip 编解码；未知版本拒绝；canary 不出现在声明/日志/异常/模型输入 |

审计集合的 O(n²) 是依据 CopyOnWrite 的逐次复制机制做出的静态成本分析，不是本轮测得的时延回归。状态/集合风险也不等于已发生业务错误；优先用可观察合同限定行为后再实现。

不要过度抽象：已经正确的 `PersonalStore` 事务入口、`Blob` 防御性复制、类型化个人库 ID、`ModelToolLimits`、冻结预算和真实服务 Driver 应继续复用。不要新建与现有 Registry/Store 长期并存的第二套框架；不要为每个 primitive 都新增包装类型。先覆盖跨模块、跨线程、持久化和授权边界。

特别注意：`FAILED + COMMITTED` 可能是“写入已发生，但随后取消或撤权，不再向模型暴露结果”的合法事实。不能简单加 `status==failed => effect!=committed` 检查。类型设计要分离副作用事实与结果可见性，例如 `Committed(receipt, Visible(value)|Withheld(reason))`；`Unknown(operationRef)` 必须保留核对入口。

## 更易用的测试套件方案

目标是新场景只声明输入、动作、观察和不变量；资源创建、失败定位、证据、故障注入及重放不再复制粘贴。建议放在现有 `support`，各业务测试仍在 owner 目录。先扩展一个真实场景验证易用性，再推广，避免一次造出新的测试语言。

```mermaid
flowchart LR
  Case[owner 的合同与场景数据] ==> Runner[薄运行器与生命周期]
  Runner ==> Driver[真实入口 Driver]
  Driver ==> Sut[生产模块]
  Sut ==> Observe[独立观察与原始证据]
  Observe ==> Oracle[状态图 不变量 工作量预算]
  Oracle ==> Report[结果与可重放记录]
  Fault[可控故障端口] -.-> Driver
```

### 1. ResourceScope：资源随测试登记和清理

临时库、HTTP server、browser/context、线程/子进程在创建成功后立即登记，按依赖逆序关闭；setup 中途失败也清理已创建资源。主断言失败和清理失败都保留，不能一个覆盖另一个。关闭有 deadline 并检查实际退出；隔离目录必须明确，默认不能回退到个人库。

时钟分为逻辑时钟与真实测量时钟：超时/重试用可推进的 clock，时延回归用 monotonic 真实时钟。并发交错用 latch/barrier/注入点，避免 `sleep(100)` 猜测执行顺序。本轮取消信号测试已采用 latch 和工作线程异常回传。

### 2. Driver：跨平台同一份合同，适配器保持薄

沿用 [ServiceBindingContractDriver](../../../app/assembly/test/services/ServiceBindingContractDriver.kt) 模式，而不是让 Kotlin 测试全部迁到 Node。合同数据可共享，JUnit、Node、Python 各自保留成熟执行器；adapter 只负责 `open / act / observe / close` 的类型映射。

Driver 不得根据预期状态合成实际回执；不自行授权、选 provider、重试或清洗失败。现有 `FixtureServiceBindingContractDriver` 虽名为 Fixture，实际映射至生产 `ProductionServiceBindings`；不能只看名字就判定是假实现。

### 3. Scenario：数据可组合，边界可追踪

每个场景声明 `id、owner、contract(document+section+edge)、fixtures、actions、requiredEvidence、requirements、budgets`。同一组保存合同组合 `成功 / 拒绝 / commit 后丢回执 / 重启 / 旧 revision / 换库`；adapter 不复制断言。不要无差别做所有维度笛卡尔积：明确关键成对维度，权限/副作用等安全边界全覆盖，其余有界生成并保存 seed。

建议接口草案（尚未实现，不作为现有运行命令）：

```ts
type Scenario = {
  id: string;
  owner: string;
  contract: {document: string; section: string; edge: string};
  requirements: string[];
  actions: readonly Action[];
  faults: readonly FaultPoint[];
  requiredEvidence: readonly EvidenceKind[];
  budget: {maxSteps: number; maxCases: number; deadlineMs: number};
};

interface Driver {
  act(action: Action): Promise<void>;
  observe(): Promise<Observation>; // 从 SUT/请求/存储读取，不能接收期望值
  close(): Promise<ExitEvidence>;
}
```

### 4. Oracle：模型覆盖、代数律、负对照和预算组合

复用 `readDocumentedMachine/defineMachine`，不要另写状态转换表。`coverage()` 的最短见证覆盖边，但不证明所有历史相关路径正确；继续使用 `compareTraces` 或特定交错场景。轨迹枚举除 maxDepth 外再有 maxCases/maxSteps/deadline，超限返回不完整而不是成功。二分/缩减失败轨迹必须保持动作前提及故障时机，保存原轨迹，不凭随机重跑“修复”红灯。

可复用的合同族：保存→读回→重开、重复命令幂等、失败原子性、独立编辑交换律、参数/声明防御性复制、权限收窄单调性、取消/资源释放、分块恢复、精确预算边界。每族都提供合法正例和能命中特定缺陷的反例。不存在统一的“所有业务都交换/幂等”的假设。

### 5. Report：一个结果模型，分别描述行为和执行条件

用 `Passed | AssertionFailed | HarnessError | UnimplementedDriver | UnsupportedEnvironment | Incomplete` 等明确类别，避免布尔 `ok` 同时表示产品正确、环境可用和证据完整。必需场景只有 Passed 才满足门禁；可选矩阵项是否允许不支持应在运行前声明，报告保留缺失覆盖，不自动扩大豁免。

证据包含 suite/schema 版本、源内容摘要、候选产物摘要（适用时）、环境、seed、事件序列、首个偏离边、expected/actual、原始观察引用和预算。值很大时保留单独原始文件及摘要，不在错误消息里截断后再拿截断值比较。负对照要命中指定规则，不接受“浏览器没启动所以测试失败”。

## 运行入口与实施顺序

目前可直接运行的快速入口：

```sh
# 纯组件，不需要真实账号、设备或生产库
npm run test:components --prefix dev/checks
# Windows 当前没有 npm 时：
node --test dev/checks/integration/test-components.test.mjs
node --test dev/checks/support/performance/measurement-validity.test.mjs
node --test dev/checks/support/desktop/settings-persistence.test.cjs dev/checks/support/performance/reference-status.test.mjs

node --test dev/checks/support/repository.test.mjs
node --test dev/checks/integration/module-boundaries.test.mjs dev/checks/integration/module-layout.test.mjs dev/checks/integration/module-report-coverage.test.mjs

# WSL/JDK 环境遵循仓库配置，不能直接使用机器默认 Java 25
source dev/build/env.sh
bash gradlew :app:assembly:test --tests com.mindtravel.reduction.app.assembly.toolaccess.ToolAccessCoreRegressionTest
bash gradlew :data:test --tests com.mindtravel.reduction.data.personal.PersonalMergeLawsTest
bash gradlew :runtime:api:test --tests com.mindtravel.reduction.runtime.api.CancelSignalTest
```

建议新增的薄选择入口支持 owner、layer、scenario、seed/replay 和 evidence-directory：它只解析元数据并调用上述原生任务，不复制执行器。层级为 pure → module → integration → packaged/device；改动选择必须沿构建依赖闭包包含调用方和 support 消费者，不能简单按文件目录匹配。路径无法归属时扩大范围并说明，不静默漏跑。完整发布仍必须运行既有 `verifyRelease` 与同包验收。

| 次序 | DeepSeek 交付 | 通过条件 |
| --- | --- | --- |
| 1 | 修 EC01/EC02/EC03 | 新失败测试转绿，旧组件/工具负例继续通过，无预算放宽或跳过 |
| 2 | ResourceScope + Report 最小实现 | setup 中途失败、断言失败、清理失败都保留证据；无进程泄漏；环境不足不算通过 |
| 3 | 用保存合同试点 Scenario/Driver | 一个场景集合驱动至少两个真实入口；代码映射薄，回执/持久化可独立读回 |
| 4 | 测试选择与 replay | owner 选择包含依赖闭包；相同 seed 和故障交错可重现；缺适配器明确失败 |
| 5 | 数据结构与性能治理 | 先冻结不变量/预算，再重构；审计不能丢证据，快照不能暴露可变引用 |
| 6 | 发布 | 使用待发包的摘要与实际运行证据，不能拿本审查报告替代门禁 |

不建议用测试文件数量、行覆盖率或大篇规范作为完成标准。验收应看：故障能否被精确检出、跨入口合同是否一致、失败能否复现、资源能否退出、实际工作量是否受限，以及编译/解析边界是否让非法状态难以表达。

## 执行证据

### 第二轮

- 新增 Node 测量合同 11 项：合法状态正例通过，9 项状态负例及 1 项大样本测试失败。当前组件套件共 **128 项，118 通过、10 失败**。同一次运行中，首轮 117 项全部通过。
- 工具核心回归 **11 项，10 通过、1 失败**：新 TC02 非 JSON 对象反例失败，原有 10 项通过。
- 个人库合并代数律 **3 项全部通过**，覆盖独立编辑的 9 个输入组合、3 组冲突重复核对及 tombstone 幂等；取消信号 **6 项全部通过**，其中本轮新增 2 项，含 32 轮注册/取消竞争及失败、重入回调组合。竞争测试是有界实测，不宣称穷尽全部线程调度。
- 本轮合计新增 **17 项测试：6 通过、11 失败**。失败分别对应 EC01（9）、EC02（1）、EC03（1），没有将已知失败改成 skip/todo。
- 发布回执绑定单测 **15 项全部通过**，测试目录归属检查通过。这证明所测回执验证逻辑，不代表本轮创建或验收了任何发布包。
- 首次直接用默认 Java 25 启动 Gradle 在配置阶段失败；改用仓库 `dev/build/env.sh` 指定 Java 17 后才进入上述行为测试。环境失败没有计入行为负例。

第二轮日志目录为 `C:\Users\mindtravel\.local\share\reduction\quality-reviews\engineering-constraints-20261130`，包含组件、工具核心、合并、取消及发布回执的执行证据。

### 首轮与修复复验

首轮新增 22 项测试，14 项通过，8 项复现 C01/C02。修复后复验 117 项组件测试全部通过，其中设置和参考状态定向复验 13 项通过。

| 范围 | 环境 | 首轮结果 |
| --- | --- | --- |
| 统一组件套件 | WSL Ubuntu，Node 26.7.0 | 117 项，109 通过，8 项为 C01/C02 |
| 统一组件套件 | Windows，Node 24.22.3 | 117 项，103 通过，8 项为 C01/C02，6 项为建立符号链接时的 EPERM |
| 模块边界、目录、Gradle 报告覆盖 | WSL Ubuntu | 73 项全部通过 |
| 同组模块检查 | Windows | 72 项通过，1 项读取含 WSL 绝对路径的报告时报 ENOENT。用报告的原环境复验通过 |
| 测试目录归属检查 | Windows | 通过，12 个 owner |
| 隔离浏览器 CARD 夹具 | Windows Edge | 2 项通过 |

Windows 符号链接用例在夹具准备阶段退出。WSL 成功执行了这 6 项用例。Windows PowerShell 当时使用 Node 直接运行，WSL 使用 npm。CI 指定 Node 22，两轮本机结果使用上表列出的版本。首轮检查生成资源的 manifest 时，未发现清单外残留文件。

首轮日志目录为 `C:\Users\mindtravel\.local\share\reduction\quality-reviews\engineering-test-components-20261130`，包含 `components-linux.log`、`components-windows.log`、`module-boundaries-linux.log` 和 `module-boundaries.log`。

两轮结论覆盖所列测试与工作树。完整 `verifyRelease`、Android 实机流程和同一候选包验收仍由发布流程执行。
