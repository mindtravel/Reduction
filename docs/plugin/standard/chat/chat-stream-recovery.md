# 对话流重连与恢复

页面断开期间，上一条回复可能已经结束，下一条回复也可能已经开始。再次连接时，页面先读取宿主当前的对话展示快照，再接收新事件。界面恢复正在思考、调用工具或输出正文的真实状态；已经结束的回复不会继续显示忙碌光标。恢复只改变展示，不重新提交问题、执行工具、播放音频或触发审批。

## 恢复状态

```mermaid
stateDiagram-v2
    state "等待宿主快照" as Detached
    state "显示已完成历史" as Idle
    state "显示当前回复" as Active
    [*] --> Detached
    Detached --> Idle: CR01 连接时没有进行中回复<br/>CR08 重连时后台已经结束
    Detached --> Active: CR02 首次连接遇到进行中回复<br/>CR07 重连时恢复当前回复
    Idle --> Active: CR03 收到新回复开始
    Active --> Active: CR04 按序接收正文和工具状态<br/>CR10 忽略完成前的历史刷新窗口
    Active --> Idle: CR05 回复结束失败或取消
    Active --> Detached: CR06 断流或订阅队列已满
    Detached --> Detached: CR09 历史读取失败后重试
```

| 边 | 实际观察点 |
| --- | --- |
| CR01、CR08 | 快照 `active=null`，真实历史包含已保存回复，页面移除旧忙碌状态。 |
| CR02、CR07 | 当前运行 ID、原始用户消息 ID、原文和工具回执与宿主事件累积一致；丢失 A 完成及 B 开始后仍恢复 B。新宿主使用新 epoch。 |
| CR03、CR04 | 同一 epoch 的 Native 序号递增；原空格、换行、缩进及工具结果逐字保留。 |
| CR05 | 只有匹配当前运行 ID 的结束事件可以清除当前回复；旧运行的迟到事件不能终止新运行。 |
| CR06 | 每连接有界队列独立。慢或断开的连接被关闭，模型生产线程不执行网络写入。 |
| CR09 | 历史读取失败返回 HTTP 503，连接自动重试；不发送伪造空历史，不修改任务和已显示内容。 |
| CR10 | 活跃回复的历史基线截到对应用户消息并冻结；保存正文发生在 Done 之前时，快照中只显示一份进行中回复。 |

## 快照协议

每次成功 `/events` 订阅的第一条数据为下列对象，JSON 属性保持固定命名：

```json
{
  "signal": "chatSnapshot",
  "epoch": "宿主本次展示流的 UUID",
  "sequence": 12,
  "history": [],
  "active": {
    "id": "运行 ID",
    "originMessageId": "history 中对应用户消息的 ID",
    "content": "当前回复的原文",
    "phase": "text",
    "status": "回复中…",
    "tools": [{
      "name": "工具名称", "summary": "调用摘要", "argumentsJson": "{}",
      "state": "done", "durationMs": 10, "result": "实际回执原文"
    }]
  },
  "speaking": false,
  "playingId": null
}
```

`history` 使用现有 `loadHistory` 条目结构。助手回复记录可带 `cards: [{title, href}]`，来自该回复保存的同一字段：任务结果的核对成品和本轮读卡工具回执按卡片稳定 ID 去重，不从回复正文里提取，对话页与桌宠气泡共用。`speaking` 和 `playingId` 都是从宿主 `SpeechController.playingId` 实时取出的投影；每条事件也携带同一投影，页面不另存朗读状态。`active` 没有进行中回复时为 `null`；`phase` 只取 `thinking`、`tools`、`text`，工具 `state` 只取 `running`、`done`、`failed`。只有工具完成时才提供 `durationMs`、`result`。同名工具按第一个尚未完成的调用匹配，工具开始时清除之前的序言正文，沿用当前界面语义。`speaking` 独立反映语音状态，快照不包含音频数据。

普通 Native 事件仍为 `{fn,args}`，新增 `epoch` 与 `sequence`；`onReplyBegin`、`onAgentReplyBegin` 起始帧还可携带可选顶层 `originMessageId`，不改变 `args`。若空闲快照已经包含排队用户消息，后续开始帧必须按这个 ID 复用该用户行，不能重复追加。快照序号是同一把状态锁下的采样截止点，此后事件序号严格增加。序号为 JavaScript 安全整数，epoch 每次宿主展示流创建时改变。音频、审批、gaze 等辅助 `signal` 不属于 Native 序号空间，也不进入恢复快照。

`ReplyBegin` 和 `AgentReplyBegin` Kotlin 对象新增可选 `originMessageId` 元数据；原 wire 名称、参数顺序和参数个数保持不变。真实 Conversation 开始时传入 `input.id`。仅兼容旧测试或独立事件生产者时元数据可以缺席，快照使用空字符串，此时页面不得按名字或正文猜测关联。

## 原子订阅与读取边界

恢复页面沿用最近 100 条对话的展示窗口，活动回复仍按原始用户消息 ID 定位。这个窗口不限制后台执行轮数，也不修改历史存储。旧工具回执显示“已完成”或“失败”，保留真实耗时与结果，不把重连时刻当作原完成时刻；新到达的实时回执仍按原有方式显示时间。

PageLink 先在状态锁外读取历史，再在同一把锁内核对回复边界版本、生成快照、放入订阅队列并登记订阅者。读取期间若发生开始或结束，重读历史；正文分片不会造成重读饥饿。历史读取失败仅拒绝这次订阅，异常不返回模型生产线程。

活跃回复第一次需要快照时，以 `originMessageId` 找到原始用户消息，只保留至该消息的已保存历史，作为该运行的基线。后续 `HistoryChanged` 不引入完成前已经落盘的正文。结束、失败或取消后丢弃活跃基线，下次订阅读取真实终态历史。读取与注册之间的 Native 事件只能出现在快照之前的状态中，或在队列中排在快照之后。

HTTP 连接线程负责排空自己的队列。生产者只进行有界非阻塞入队；队列满时关闭该订阅，使客户端重新获取快照。既不丢弃部分事件后假装连续，也不让一个慢页面阻塞后台任务。

## 回归

宿主 JVM 契约覆盖离线 A 结束后 B 开始、离线终态、初始活跃连接、历史保存窗口、原子排队与 epoch、慢连接和断流、历史读取异常、wire 参数兼容，以及音频和审批不重放。浏览器回归读取同一协议验证 UI 恢复；这些测试使用隔离历史和合成事件，不操作用户真实任务。
