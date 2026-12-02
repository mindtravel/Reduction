# SuperAgent 上游测试移植审查

用户看到一次成功派工，不能据此判断失败重试、后台等待、时间顺序和工具说明也与上游一致。这里记录已定位的差异、正式回归和会让它报警的反例；测试数量不作为全量移植率。

固定上游提交为 `8c32a9dc5d72c033816c6a8110b37f40cf94fba4`。本次审查盘点了 59 份 spec，并作重点抽查；20 场景／160 步 Core 重放和 1,096 组 Policy 参考结果只证明各自语料覆盖的范围。

## 首批生产差异

下面三项先在未修实现上运行正式 JUnit，全部得到断言失败；失败日志和 XML 归档于本机 `D:/Reduction-review/superagent-port-audit-fixes-20261201/red-1`。实现随后修正，原回归断言保持不变。修后 Core、Executor、OrchestrationTools、Policy 与 SQLite 重放整类回归 115/115 通过，日志和 XML 位于同目录 green-1；固定上游参考另行重跑 22/22 通过。下面列出的其余审查项仍未完成。

| 行为与上游依据 | 正式回归入口 | 会使回归失败的行为 | 常规执行入口 |
| --- | --- | --- | --- |
| HTTP 状态优先于错误文本；本机 NetworkException 表达网络失败。[runtime-concurrency](https://github.com/deepseek-ai/dsh-superagent-prototype/blob/8c32a9dc5d72c033816c6a8110b37f40cf94fba4/tests/runtime-concurrency.spec.ts#L791) | [SuperAgentExecutorTest](../../../../tests/plugin/harness/superagent/runtime/test/superagent/SuperAgentExecutorTest.kt)：realModelTransportExceptionsUseStatusAndTimeoutCauseBeforeMessageText | 恢复只识别未被实际模型使用的异常接口，会把普通正文的 503/429 判为永久失败；让关键词盖过状态会错重试 401/400；只读英文文本会漏掉中文网络超时 | :plugin:harness:superagent:runtime:test；:verifyRelease 已包含该 JUnit |
| Engine 接收后保存统一时间格式，再更新线程最新时间。[model.isoTime](https://github.com/deepseek-ai/dsh-superagent-prototype/blob/8c32a9dc5d72c033816c6a8110b37f40cf94fba4/src/core/model.ts#L17) | [SuperAgentCoreEdgesTest](../../../../tests/plugin/harness/superagent/core/test/superagent/SuperAgentCoreEdgesTest.kt)：threadLastAtTracksTheNewestInstantAcrossCompactOffsets | 恢复紧凑时区原串，会让 12:30+0800 排在实际更晚的 05:00Z 后面；测试读回两条真实 Trigger 和 Thread.lastAt | :plugin:harness:superagent:core:check；:verifyRelease 已包含该 JUnit |
| 模型可见的路由字段说明包含约束。[tools.spec](https://github.com/deepseek-ai/dsh-superagent-prototype/blob/8c32a9dc5d72c033816c6a8110b37f40cf94fba4/tests/tools.spec.ts#L211) | [SuperAgentOrchestrationToolsTest](../../../../tests/plugin/harness/superagent/runtime/test/superagent/SuperAgentOrchestrationToolsTest.kt)：registeredRouteFieldsExplainEveryPinnedLimitToTheModel | 删除五个字段的任一必需说明即失败；测试检查实际注册的 ToolSpec JSON，不只调用超限拒绝逻辑 | :plugin:harness:superagent:runtime:test；:verifyRelease 已包含该 JUnit |

## 设置中的空白处理

固定上游的设置解析保留 U+001C 至 U+001F，账号名两端的这些字符会影响成员匹配和策略版本。[策略回归](../../../../tests/plugin/harness/superagent/runtime/test/superagent/SuperAgentPolicyTest.kt)以固定上游的实际摘要和准入结果为期望，同时覆盖应移除的空白字符。

## 已确认仍需补齐的检查

| 项目 | 当前证据与后续要求 |
| --- | --- |
| 后台默认超时 | `defaultBackgroundLimitKillsJobsAtThirtyMinutesAndLeavesChildrenRunning` 推进实际执行器安排的计时器。第 29 分钟仍占并发名额，第 30 分钟停止作业、发送通知并保留子会话。常规 runtime JUnit 执行该测试。隔离 classpath 只将 30 改为 60 分钟后，精确报出到期作业未停止。真实桌面后台服务仍需独立验收。 |
| 重放语料完整性 | 内存和 SQLite 共用的重放入口逐场景核对上游步骤数。隔离副本保留场景名并清空步骤时，两套 JUnit 都报出首个缺步骤的场景。保留步骤只改错期望字段时，两套仍报出字段路径。 |
| 关联工单准入 | 当前 gate 语料未覆盖线程没有订阅、调用方另传关联工单。须移植上游明确的工单与 context 分支。 |
| 提示词完整快照 | 构造快照不等于常规 JUnit 逐字段比较。须把完整比较接入正式测试。 |
| 当前管理入口 | 旧七动作 adapter 的测试不能证明新 panel 的 25 路入口；须验证实际请求、409、重载和保存回读。 |
| 发布任务图 | `:verifyRelease --dry-run` 已确认包含原六项专门验证，并新增覆盖真实 25 路行为的 `verifyManagementApi`。任务图只证明已调度，各项通过情况以实际回执为准。 |

后续每条移植记录都须指出固定上游用例、Kotlin 测试、真实观察入口、能检测的故意错误，以及常规门禁。尚未执行或仅有替代夹具的部分分别标明。
