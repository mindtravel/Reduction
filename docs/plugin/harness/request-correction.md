# 中途改口和撤回由主会话判断

你刚说「帮我整理卡片」，紧接着又说「算了别弄了」。第一句还在处理，第二句也已经保存。主会话在下一个工具调用返回时就能同时看到这两句，由模型自己决定要派新任务、补充、停止还是忽略。软件不再用关键词或正则判断哪句话是撤回。

已经决定但还没启动的任务留在队列里。主会话能看到它的标题、状态和来源消息，用 `orchestrator_route` 的 `stop` 结束它，执行者不会收到它。你问「还有多久」这样的普通追问，主会话可以选择不理会，原来的任务照常进行。

## 第二句怎么碰到模型

第二句走的是固定会话已有的 `steer` 投递：第一轮还在处理时，它写进主会话当前这一轮的下一步（`nextStep`）；下一次模型请求之前，它和此前已经看到的工具结果一起并入历史。没有新的排队协议，也没有宿主侧的文字识别。每条用户消息仍然只是自己的 trigger，只带自己的线程，不会直接送进任何任务。

```mermaid
stateDiagram-v2
  state "主会话空闲" as Idle
  state "主会话处理中" as Busy
  state "下一步已收到第二句" as QueuedNext
  state "模型看到两句" as Seen
  state "排队任务已停止" as Stopped
  state "原任务继续" as Running
  [*] --> Idle
  Idle --> Busy: MJ01 第一句开始主会话这一轮
  Busy --> QueuedNext: MJ02 第一轮未结束时收到第二句
  QueuedNext --> Seen: MJ03 下一工具边界模型看到两句
  Seen --> Stopped: MJ04 模型停止排队未启动的任务
  Seen --> Running: MJ05 模型不理会第二句，原任务照常
  Stopped --> [*]
  Running --> [*]
```

| 边 | 成功去向 | 能区分结果的证据 |
| --- | --- | --- |
| MJ01 | 第一句进入主会话，模型请求正在进行 | 聊天入口已保存用户消息；主会话 `running` 为真，模型请求已进入脚本 |
| MJ02 | 第二句保存为独立 trigger，并写入主会话会话收件箱的下一步 | 个人库多一条用户消息；引擎库多一条同编号 trigger；`nextStep` 里出现第二句的消息卡片 |
| MJ03 | 下一个工具边界后的模型请求同时包含两句；主会话在 `open_tickets` 里看到未启动任务的来源消息 | 该次模型请求的全部用户消息；`open_tickets` 的 `ticket_id`、`state`、`source_trigger_id`、`source_message` |
| MJ04 | 模型选择 `stop` 后，未启动任务以 `human` 结束且没有执行者启动 | 工单 `ended.by=human`、`outcome=stopped`；没有该任务的执行者会话或 worker 请求 |
| MJ05 | 模型选择 `ignore` 第二句（如「还有多久」），原任务不被停止、继续执行 | 工单数和 `ended` 不变；原任务已有 worker 请求；助手答复保存到原对话 |

`"说岔了，忽略"` 和 `"算了别弄了"` 两组观测走同一条 MJ01→MJ02→MJ03 路径，分别到达 Stopped；模型选择忽略时到达 Running。模型请求都同时含两句，`open_tickets` 都显示来源消息，模型 `stop` 后排队任务都没有启动。旧实现按文字决定撤回的 `withdrawsPrevious`、`conversation-withdrawn` 键和 `requireCurrentRequest` 已删除。

## 停止已决定但还没启动的任务

主会话这一轮看到 `open_tickets` 里状态为 `working/queued` 的工单时，用当前消息的 `trigger_id` 和该工单的 `ticket_id` 调用 `orchestrator_route` 的 `stop`。引擎把工单和待启动的执行尝试一起结束；启动队列稍后读回工单发现已结束，不再创建执行者会话。已经开始的外部操作仍沿用原来的停止流程，不能回滚。

## 待用户定稿

主提示词目前没有单独说明「一轮中途到达的新消息」，建议在第 11 行「Worker reports, follow_up notices, new candidates ... arrive by themselves as messages」附近补一句，供用户定稿；正式提示词文件未改。

中文建议：

> 你正在处理一轮时，新消息也可能出现在你的输入里；做决定前重新看 open_tickets，它列出进行中的任务及每个任务的来源消息。

English（上游风格）：

> A new person's message may arrive in your input while you are working a turn. Re-read open_tickets before deciding; it lists open tickets and the message each one came from.
