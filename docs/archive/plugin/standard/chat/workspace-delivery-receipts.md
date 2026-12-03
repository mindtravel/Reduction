# 工作区结果的聊天回执

工作区的结果保存到原对话后，设备再确认送达。断网重试和应用重开读取同一份已提交记录，不重复插入或播报。用户已清空原对话时，设备保存清空回执，让发送端停止重投；收到消息或看到内存中的文字都不能单独证明保存成功。

## 设备回执状态

```mermaid
stateDiagram-v2
    direction LR
    state "尚无持久回执" as Pending
    state "正文与身份已提交" as Saved
    state "清空决定已提交" as Cleared
    [*] --> Pending
    Pending --> Saved: HR01 保存正文与身份
    Pending --> Pending: HR02 保存未确认
    Saved --> Saved: HR03 重开或重复回读<br/>HR04 拒绝错身份
    Saved --> Cleared: HR05 清空结果
    Pending --> Cleared: HR06 确认清空决定
    Cleared --> Cleared: HR07 回读清空回执
```

`HistoryRepository.workspaceDeliveryReceipt` 在个人库事务内回读设备本地结果、历史头和身份回执。保存回执绑定当前库、原消息 ID 与时间、主投递设备和实际接收设备，并核对已提交的显示正文。返回值只有 `{outcome:"saved",displayed:...}`、`{outcome:"cleared",clearedAt:...}` 或尚无证据的 `null`。调用者传入预期库身份，库已切换时拒绝确认。

正文、历史头和保存身份在同一个事务提交。旧记录没有身份回执时保留原样，不能凭新请求补造过去的保存证明。已匹配保存身份、随后被用户清空的结果，可以从原身份和已提交的清空截止时间直接读出清空证明，读取不修改对话。尚未保存的迟到投递先提交单独的清空回执，再返回确认。普通历史裁剪不等于用户清空。日志是旁路观察，关闭日志不会影响送达证明。

`Conversation` 只在保存成功后通知语音回调，重复投递和镜像不重复播报。新协议携带库身份，保存和清空提交点都重新核对。发送端排队、撤回和迟到确认由[工作区发送队列](../../harness/agent-company/superagent-runtime.md)负责；设备回执不创建工单状态。

验证使用真实 SQLite、独立重开的仓库及实际 `Conversation` 入口，并核对保存失败后无正文或身份残留。状态边观察由聊天模块测试产出，通用状态机校验同时检查缺失与篡改回执反例。
