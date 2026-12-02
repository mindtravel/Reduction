# 主会话与工作会话的编排工具

主会话收到几条候选后，可以一次逐条接收、关联、忽略或停止。某条被拒绝，其余条目仍各自执行。工作会话只操作自己当前派工的 Ticket；报告与 PR 认领、给主会话的回传一起提交。旧派工在异步读取返回后也不能提交报告。

本模块对应固定上游 `8c32a9dc5d72c033816c6a8110b37f40cf94fba4` 的 `src/app/tools/main.ts`、`executor.ts` 和 `tool.ts`。工具通过原有 WorkspaceRuntime、Engine、Store、Assessor、Outbox 执行，不增加调度器或 Ticket 状态。

## 调用边界

```mermaid
%%{init: {"state": {"nodeSpacing": 100, "rankSpacing": 100}}}%%
stateDiagram-v2
  state "绑定实际会话" as Bound
  state "执行工具" as Running
  state "逐项路由回执" as Routed
  state "报告与回传已提交" as Reported
  state "实际资源已读回" as Read
  state "实际出站回执" as Replied
  state "命令已有回执" as Applied
  state "调用已拒绝" as Rejected
  [*] --> Bound
  Bound --> Running: OT01 会话与参数有效
  Bound --> Rejected: OT02 无权或参数无效
  Running --> Routed: OT03 独立处理各条路由
  Running --> Reported: OT04 原子提交报告
  Running --> Rejected: OT05 认领或报告失败<br/>OT07 异步返回时身份失效
  Running --> Read: OT06 返回授权资源
  Running --> Replied: OT08 返回实际出站状态
  Running --> Applied: OT09 返回命令实际结果
  Routed --> [*]
  Reported --> [*]
  Read --> [*]
  Replied --> [*]
  Applied --> [*]
  Rejected --> [*]
```

OT01/OT02 核对真实 SessionInbox 中的 SessionInfo、主会话 ID、worker session 到 Ticket 的绑定及当前 assignmentId；名称、角色和工具参数不能自授权限。OT03 回读每条决定和对应 Ticket，失败条目没有部分写入。OT04/OT05 同时回读报告、PR 认领和 relay effect；认领或报告失败时全部回滚。OT06/OT07 使用实际资源与阻塞读取后的撤权/换派工反例。OT08 读持久化 Outbox 的状态。OT09 读 Engine 或宿主服务提交回执，不能把调用开始当成完成。

## 必填宿主服务

[OrchestrationServices](../../../../plugin/harness/superagent/runtime/src/superagent/tools/OrchestrationServices.kt) 接收宿主绑定的 `OrchestrationScope`，包含实际 SessionInfo、可空 ticketId 和 assignmentId。宿主必须提供资源读取、设置保存与同步、提示词预览/保存/缓存、PR 读取与原子认领、会话授权检查、日志和精确中文分词。没有默认空实现或成功回执。

`wordCount` 必须与上游 `Intl.Segmenter('zh', {granularity:'word'})` 的 `isWordLike` 计数一致；IM/确认上限是 100 词，路由备注 30 词。不能替换成汉字数量或空格分词。设置 `value` 和提示词 `config` 从 PolicyJson 读取有序原始值，避免 JSONObject 重排改变 policyVersion。

资源服务必须遵守上游完整资源语法和分页规则，worker 只能读取自己的 Ticket、已到达的消息、关注线程和自己使用过的提示词版本。源资源、模型目录及预览属于宿主适配。配置异步保存须把当前 scope 的权限保护保持到实际提交；PR 查询返回不可变事实，`claimPull` 只在 workspace control 上的 Store 事务内运行，不做外部 I/O。

`orchestrator_report` 保留 human_action 的三种情况：省略保留当前问题，字符串提出问题，null 清除问题。普通 progress 只保存内部报告；需要人的问题、结果及明确答案按上游 reportRelay 回传主会话。`orchestrator_reply` 仍通过核心门禁判断 answer/result/attention；attention 必须匹配当前问题。

## 验证

[工具测试](../../../../tests/plugin/harness/superagent/runtime/test/superagent/SuperAgentOrchestrationToolsTest.kt) 通过真实 WorkspaceRuntime、Engine、Store、SessionInbox 和 Effects 回读事实；外部模型、资源及 PR I/O 使用显式替身。覆盖混合成功/失败的路由批次、批次重复决定、角色越权、旧派工异步回调、原子失败回滚、attention 保留/清除、实际出站状态及有序设置值。平台服务生产接线需要单独验收。
