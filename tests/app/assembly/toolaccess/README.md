# ToolAccess 固定契约测试

先运行允许的调用，观察实际工具体和审计；再撤权、换代次或伪造角色，核对同一入口是否阻止副作用。这组测试对应[工具授权方案](../../../../docs/plugin/harness/tool-access.md)的 TA/TC 状态边。它约束目标实现，不表示重构已完成。

## 当前状态

本目录的十八项 `ToolAccessContractTest` 由 `ProductionToolAccessFactory` 绑定到 `:app:assembly` 的真实 `ToolAccessRegistry`。Legacy 八项真实入口守卫由 `:dev:checks:integration:desktop-windows` 编译。缺少注册的 Factory 时契约驱动明确报 `UNIMPLEMENTED_DRIVER`。

独立编译只使用已有 Kotlin/JUnit 缓存，不编译并行变更的生产树。加入真实入口参数并保证跨线程观测可见性后的最终命令、编译与 JUnit 日志、源摘要保存在本轮证据目录的 `core-test-baseline-03/`；01/02 保留为此前记录。此前八项旧守卫的 Gradle 日志被生产编译及 CARD 浏览器依赖准备阻塞；之后源码已有并发修正，旧日志不能证明当前仍有相同错误。八项守卫尚无本轮执行结果。

## 驱动只能映射生产入口

实现测试侧 `ToolAccessContractDriver.Factory`，由 ServiceLoader 注册唯一实现：

```text
META-INF/services/com.mindtravel.reduction.platform.android.app.assembly.toolaccess.ToolAccessContractDriver$Factory
```

资源文件内容是 Factory 实现的完整类名。Factory 的 `open(tempRoot, fixtures)` 必须创建隔离存储并接入真正的 Registry、宿主 Authority、WorkspaceTools/Office 路径与生命周期；可以把 DTO 转为生产类型，不能在 adapter 实现角色判断、schema 校验、失效规则、结果分类、审计或一套新的权限表。不能捕获所有异常后返回预期 denial，不能硬编码通过的 observation。

| SPI | 必须接入或读回的生产边界 |
| --- | --- |
| `compose(definitions)` / `catalog()` | 真实完整 catalog 组合和原子发布；失败不替换旧 catalog、不发布部分定义 |
| `bind(context)` | 真实宿主身份核验与上下文绑定；无效 actor 不默认 Staff |
| `enter(entryPoint, context)` / `entryEvidence()` | 第 04/10 项走真实 CHIEF_STAGE、CHIEF_NODE、STAFF_NODE、PAIRED_CONSULT 入口。控制完整模型响应并读回实际请求声明与独立宿主 attempt/配对身份；不能改成直接 bind 再附上标签 |
| `declarations()` | 同一决策规则的只读声明投影；不解析秘密、不运行工具或任意 enabled 业务闭包 |
| `invoke` / `cachedHandle` | 真实绑定 Registry 和返回的生产工具句柄，每次调用复核当前权威事实 |
| `invokeBatch` | 完整模型工具批次校验入口；不能在 adapter 循环 invoke 并自查 schema |
| `cancel` / `close` / `lifecycle` | 真实取消与资源排空。未确认退出不得释放给后继代次 |
| `audit()` | 真实审计/账本读回，保留调用身份、旧授权快照和已发生效果，不能重构预期记录 |

`AccessFixtures` 只提供外部事实和受控端口：

- `authority.current` 是权威来源替身，包含宿主身份、grant 与相关配置版本；测试只改变事实，生产代码负责决定是否允许。setter 不做权限判定。驱动应把它接到生产权威读取边界，不能每次检查测试名称来决定结果。
- `attempts` 独立保存宿主 attempt 记录，由 fixture 在合法创建/换代时明确更新。驱动须通过真实宿主 fixture/账本建立并读回对应记录；不得在 bind/enter 中把传入 context 写成宿主授权。伪造 actor/stage/library/attempt 的请求不能改记录。配对 consult 另带已验证设备和配对代次，不能只构造一个本地 Chief context 冒充远端入口。
- `effects.execute` 是无授权逻辑的真实工具体端口：记录调用后返回合成结果和效果收据。其 host 必须来自生产实际授权上下文，不能从预期输入原样拼出“实际”观测。
- `credentials.resolve` 只返回合成秘密并计数，用来证明声明读取没有偷偷解析凭据；不连接真实服务。
- `resources.acquire` 提供可控制退出的无外部副作用资源。必须挂到生产尝试实际拥有的生命周期，不能仅在 adapter 保存一个 pending 标志。测试阻止退出时，停止请求和新绑定拒绝都应来自生产资源管理。
- `clock` 是确定性时间来源。无真实模型、密钥、网络、声卡、安装和发版操作。

错误枚举是测试的语义分类。adapter 可以把生产稳定错误码规范化，`rawErrorCode` 保留原码；不得把未知工具、网络故障或 adapter 异常翻译为 permission 造绿。缺 Factory 为 `UNIMPLEMENTED_DRIVER`；多个 Factory、加载异常或缺失依赖为 harness/setup 错误；编译失败单独分类。只有到达生产路径后的断言差异才是行为失败。

## 上下文与现有 Search/服务任务对齐

`AccessHostIdentity` 与[服务测试 SPI](../../../../../../tests/app/assembly/services/ServiceBindingContractDriver.kt)的 HostIdentity 使用相同概念：actor、executionProfile、resourceScope、libraryId、workspaceId、stage、attemptId、generation、grantRevision、catalogRevision。这里额外保留 ticketId/nodeId，以便核对 Office 与账本归属。`AccessContext.configuration` 只包含相关绑定/凭据版本和非秘密配置值，不含 key。

两组 DTO 必须映射到同一生产 ToolAccessContext、Authority 和 Registry。不能复制两份权限真值。`PERSONAL` 是资源范围，`windowsApiStaff` 等旧值需要迁移为执行 profile 与 actor 两个字段；它们不能作为 actor 绑定。测试中用字符串故意送入这些旧值，要求真实边界拒绝。

配置与授权的 A→B→A 仍使用新修订，禁止只比较字符串或内容 hash。无关界面设置的失效规则由对应服务测试覆盖，此处不要求全局设置变化都取消尝试。调用参数中的 role/workspace 是不可信数据，即使 schema 接受，也不能替换宿主身份。

搜索先行实现见[搜索能力](../../../../docs/plugin/tool/search.md)。当前新增的 Capability/Access 类型仍在并行开发；driver 应按最终接口适配本契约，不能把旧的混合 actor enum 或内容 hash 代次当作满足本方案的依据。`fixture_lookup` 是明确支持给定角色的合成工具，不要求默认 Assistant 自动获得真实 web_search。服务 ID search 与工具 ID web_search 分域；本组不重复 provider 协议、key 路由或 HTTP 测试。

## 十八项固定行为

| 用例 | 实际观察与关键反例 | 文档边 |
| --- | --- | --- |
| 01 允许角色正例 | Assistant/Chief/Staff 显式获准，工具体各执行一次，审计 actor/attempt 对应 | TA01、TC01、TC03、TC05、TC08 |
| 02 Staff 调 Chief 控制 | Chief planning 正例；Staff 不声明且直接调用被拒绝 | TC01、TC02、TC10 |
| 03 Chief 调 Staff 专属 | Chief 普通工具正例；不能靠 STAFF 注册兜底获得专属工具 | TC02、TC10 |
| 04 声明/执行矩阵 | 四条真实入口各跑 actor/profile/resource/stage/grant 正反例；声明、工具体与宿主 attempt 身份一致 | TC01、TC02 |
| 05 旧混合身份 | PERSONAL/WINDOWS_API/windowsApiStaff 不能充当 actor | TA02 |
| 06 模型参数伪造 | 合法参数不能改实际 actor/workspace，也不能提升 Chief 权限 | TC01、TC02 |
| 07 缓存句柄撤权 | 旧声明不漂移，已返回的真实句柄重新核验并拒绝 | TA05、TC04 |
| 08 授权 ABA | 撤权再授予后旧句柄拒绝，资源退出后的新尝试可用 | TA05、TA08、TA11 |
| 09 配置 ABA | 值回到 A，修订仍变；旧上下文明示失效，新尝试可用 | TA04、TA05、TA11 |
| 10 库/attempt 错配 | 四条入口拒绝伪造 actor/stage/library/attempt；宿主记录不被改写，切库后原句柄失效 | TA02、TA05 |
| 11 全来源重名 | builtin/native/package/material/card/management/stage 冲突全部原子拒绝 | TA02 |
| 12 整批 schema | 第二个调用无效，前一个合法调用也不能先产生效果 | TC02、TC10 |
| 13 认领前失效 | 副作用与 secret resolve 都为零，拒绝审计标 NOT_STARTED | TC04、TC10 |
| 14 取消/关闭/未退出 | 迟到调用拒绝；阻止真实资源退出时新 bind 拒绝，退出后才可用 | TA06–TA11 |
| 15 第三方自称官方 | 包元数据不能产生用户未授予的权限 | TC02 |
| 16 声明不读秘密 | 重复声明零 secret resolve/零效果；实际执行正例证明 resolver 接线 | TC01、TC03 |
| 17 原始定义被修改 | 角色集合和嵌套 schema 输入被改，冻结 catalog 不扩权 | TA01、TC02 |
| 18 已发生效果后撤权 | 实际收据仍归原调用；私有结果不继续释放，不伪称零效果或重试 | TA05、TA07、TC11 |

当前缺 driver，没有生产轨迹，不能据此宣称 TA/TC 状态机覆盖通过。Factory 完成后，应从真实生命周期/审计记录导出轨迹，用项目的 `readDocumentedMachine` / `verifyTrace` 核对；不得用图自身生成的“预期轨迹”伪装运行证据。

这组测试在 registry/authority 组合边界注入不同来源定义；它不证明真实扩展安装、paired 转发、native CLI、Realtime、Windows 进程或所有 Office 入口已经迁移。八项旧守卫和入口集成回归继续保留。尤其 composition 重名测试不替代已有 ModelResponseCollector 的全列表和整批 schema 检查。

四条入口的 ProductionDriver 尚未实现，因此 Office/paired integration 明确 pending。即使别的 Registry 用例通过，只要入口仍是直接 Registry 替代、真实宿主请求/attempt 证据缺失，就不能宣称本次 ChiefOffice 的 STAFF 兜底 P0 已修。真实 fixture 可复用现有 Search/Office 入口；若某入口暂不能运行，应报告缺失映射，不能删参数、降级为 Registry-only 或在适配器重建理想身份。

## 运行与验收

生产源码达到约定 checkpoint、由父会话协调 Gradle writer 后，在仓库根目录运行：

```sh
./gradlew --offline :app:assembly:test --tests com.mindtravel.reduction.platform.android.app.assembly.toolaccess.ToolAccessContractTest
./gradlew --offline :dev:checks:integration:desktop-windows:test --tests com.mindtravel.reduction.checks.desktopwindows.legacy.access.ToolAccessLegacyGuardTest
```

没有 Factory 时运行新十八项应报告明确的 missing-driver RED，不允许 @Ignore、assume、跳过、空断言或测试内 toy authorizer。生产 driver 的 allowed 正例必须到达计数端口；未到达不能把后续“零效果”当成授权保护已通过。

交付需同时记录源与 Factory 摘要、编译结果、18 项具体结果、8 项旧守卫结果，以及未覆盖的真实入口。不能把独立 SPI 编译成功等同生产接线通过。生命周期状态与错误分类的断言也不能替代 effect/资源/审计读回。

