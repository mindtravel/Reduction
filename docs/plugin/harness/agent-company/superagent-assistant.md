# Assistant 向工作区提交原始消息

用户在对话里要求“分析论文”，Assistant 选择已授权工作区。宿主从持久化消息中读取原文、作者、时间和附件，核验当前工作区与配对授权，再交给该工作区的 SuperAgent Source。同一条消息从电脑重试或从手机重送，仍得到同一个 Trigger。后续消息是否进入已有 Ticket，由上游 Subscription、Policy 和 Eval 决定。

助手自己也能查读卡片：问“那张卡里结论是什么”时，它用只读的 `search_cards`、`read_card` 查当前对话本来就能读的个人卡，不必转交工作区。它没有写卡工具；要改卡仍交给工作区处理。电脑上的助手有四个工具：`send_request`、`read_result`、`search_cards`、`read_card`。配对的手机经电脑转接时仍只拿到前两个；手机上的读卡以后随手机端一起开放。

## 入站状态

下图描述一次 Source 调用的宿主边界，编号供测试定位，不增加 Ticket 状态。

```mermaid
%%{init: {"state": {"nodeSpacing": 100, "rankSpacing": 100}}}%%
stateDiagram-v2
  state "等待宿主核验" as Requested
  state "可信原消息" as Verified
  state "已存入核心" as Stored
  state "已存在" as Duplicate
  state "来源已过滤" as Filtered
  state "已拒绝" as Rejected
  [*] --> Requested
  Requested --> Verified: AI01 核验通过
  Requested --> Rejected: AI02 核验失败
  Verified --> Stored: AI03 已存入
  Verified --> Duplicate: AI04 已存在
  Verified --> Filtered: AI05 已过滤
  Verified --> Rejected: AI06 身份不符<br/>AI07 事务失败
  Stored --> [*]
  Duplicate --> [*]
  Filtered --> [*]
  Rejected --> [*]
```

AI01 的依据是宿主的原消息与当前授权回读；AI02 不调用核心。AI03–AI05 原样返回 `receive` 的 stored/duplicate/filtered，并回读真实 Trigger/Disposition。AI06 包括返回了另一条消息、非用户作者或无效原件身份，必须在 receive 前拒绝。AI07 是实际核心事务异常，回读确认没有残留 Trigger/Thread；异常向调用者传播，不能把失败写成已接收。

## 生产适配接口

[AssistantIngress.kt](../../../../plugin/harness/superagent/runtime/src/host/assistant/AssistantIngress.kt)是每工作区一个的通信适配类。它接收固定 `AssistantWorkspaceRef(id, bindingId)`、可信宿主端口及该工作区的 receive 函数；运行时可传 `Passes.receive`，只需核心调用时可传 `EngineForSources`。

`submit` 只收 `AssistantMessageRef(libraryId, conversationId, messageId)`。这些引用由聊天宿主的当前话轮绑定，不能作为模型可填写的工具字段。它不接受模型改写正文、actor、human、临时 turnId、Ticket ID 或拆单数。

宿主必须实现 `AssistantIngressHost.withAuthorizedMessage`，在回调前从持久化存储重新读取完整消息，并验证：

- 引用属于当前已认证用户可用的原库与稳定会话，作者确实为用户。
- 消息原文、时间及附件清单来自同一份持久化记录；原件存在且摘要一致，手机已完成所需同步。
- 请求工作区仍绑定同一 bindingId；当前工作区、工具、卡库及配对授权允许这条路由。
- 在同步回调和 receive 提交期间，以上核验仍有效。使用宿主既有授权锁或等价事务边界；不能先检查后异步投递一个已失效的快照。

回调在所属工作区控制线程执行一次。receive 返回后可释放授权保护。新类没有默认“允许”实现，也不会把一般字符串或模型输出转换为可信作者。平台实现必须使用现有消息库、附件校验和授权机制提供事实。

## 稳定身份和结果

Source 固定为 `assistant`。Trigger ID 为 `key("assistant-trigger", libraryId, messageId)`；同一事件在不同设备上的重放使用同一 ID。Thread ID 为 `key("assistant-thread", libraryId, conversationId)`；conversationId 是持久化的来源会话身份，不能使用每次调用生成的 UUID。两个不同原库即使碰巧使用相同 messageId，也不会混成同一事件。

Trigger 的 text、actor、at 和 attachments 来自可信消息。actor 使用来源内的实际用户身份；human 固定为 true，addressed 为 direct。Channel 保存原库、会话、消息 ID 和原时间，出站适配据此回到原对话；设备输送路径变化不改变事件身份。附件元数据仅表示已验证的原件身份，不表示模型已经读取正文。

回执只表示工作区收到的新事件、重放或过滤结果，并包含 trigger/thread 引用。它不承诺已经接受、派工或执行。即使消息被持久化为 stored，后续仍可能被 Policy/Eval 忽略；accepted 和 Ticket 必须来自核心的真实决定。

## 当前验证及待接线

[入站测试](../../../../dev/checks/integration/superagent-runtime/test/SuperAgentAssistantIngressTest.kt)使用真实 Kotlin Engine 和 SQLite Store，可信宿主以隔离持久消息库与显式授权替身供给事实。验证精确原文、稳定 ID、跨端重放、原库隔离、同线程补充、Source 过滤、撤权、错误身份和附件拒绝、事务失败，以及重开后的幂等。测试不会构造第二套 Engine 规则。

设置 JVM 属性 `assistantIngressEvidence` 时，已通过的场景输出含实际仓储/回执依据的 AI01–AI07 轨迹，可交给[通用状态机套件](../../../../dev/checks/support/model/README.md)按本文核对。无属性时正常运行同样的断言。

Desktop、Phone 的真实宿主核验实现、聊天稳定会话身份、工具声明绑定、Passes 控制线程切换、出站 Channel、语音摘要及 UI 尚待接入。该类不能替代这些生产验收。旧的 delegate_task 包装已删除，助手现在只有 `send_request` 和 `read_result`，见[交付结果](../superagent-delivery.md)。
