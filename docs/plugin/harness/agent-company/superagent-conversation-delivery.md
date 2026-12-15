# SuperAgent 原对话交付

> 现状（superagent-beta）：下文的手机补收桥 `SuperAgentConversationDelivery` 已随旧的两层链路删除，「传输状态证据」和「Core 回填证据」两节的 CD、CC 编号目前没有实现，也没有检查。结果现在只写进桌面对话；手机通过个人库同步看到它，不会单独播报。重新接回的设计见 [Super-agent beta：手机接入](../superagent-beta.md#手机接入现状与重新设计)。

你在手机上交代一件事，然后把手机放下。工作区做完后要把结果发回对话：桌面端先存下这条回复，这次发送就算完成，工作区接着处理后面的请求。手机下次连上时再拿到自己那一份，并且只有它播报一次。

```mermaid
flowchart LR
  R["工作区回复"] ==> D["桌面存下"] ==> S["发送完成<br/>工作区继续"]
  D -.-> P["手机连上后补收并播报"]
```

回复不等手机。Beta 1.0.163 里它等发起设备确认，手机离线期间负责人会话停在这次回复上，后面的请求全部评估超时。

`SuperAgentConversationDelivery` 是 Assistant Source 的本机交付桥。它把经宿主核验的原消息路由、不可变的 Source 消息、设备要约与回执，以及待回填的 Core 发送事实写入应用会话库 `native-runtime/session-log.sqlite3`。同一文件里的 `session_event` 是只追加的事实日志，交付表是它的投影；固定版本引擎的 `orchestrator.sqlite` 和 `sessions.sqlite` 只是可重建缓存。它不读取旧任务账本，也不保存另一套 Ticket 或 Assignment 状态。

## 身份与授权

每个桥绑定 workspace、binding、library 三个身份。宿主通过 `registerOriginal` 登记实际保存的用户消息、会话、时间和发起设备；这些字段不能来自模型参数。重试可以有新的 transport turn，但不能把同一原消息改投另一个设备或时间。

外层 deliveryId 是版本前缀、workspace、binding、library 和原始 Core message.id 的 SHA-256，固定 64 个十六进制字符，兼容手机 ACK 的身份长度检查。Core message.id 保留为单独字段。同一身份换正文、Channel 或原消息路由会被拒绝。

所有查询、投递和 ACK 都核对当前库、工作区绑定及设备授权。尚未确认的要约，还须在 `withCurrentOutbound` 中原子核对实际 Core 消息未被撤回。该检查与 Hub 提交之间不能释放 Core 检查条件。已经确认的事实不会因 Core 的短暂缺行而被抹掉，镜像仍须通过当前授权和清空检查。

## 完整报告

用户要求把完整报告一次发回桌面对话时，编排者用一次 `orchestrator_reply` 提交 `purpose=result` 和工单 ID。宿主默认展示已就绪的原报告，口播使用独立的短说明。用户明确要求简报时可传 `full_report=false` 并提供不超过 100 词的短说明。超过 IM 词数的文本按对应版本的完整报告处理。Core 核验结果已就绪并保存短回执。桌面对话桥保存指向具体 Assignment 的 `WorkspaceResultRef` 和报告正文的 SHA-256。

展示前，宿主复核当前工作区、卡库、来源对话和设备授权，按引用读取同一版本的报告。正文摘要变化或权限撤销会阻止写入。如果进程在写入后重启，同一交付 ID 的历史回读用于确认已保存的消息。其他来源的 IM 字数约束仍由各自的通道执行。

## 哪一条事实已经完成

| 事实 | 证明 | 不代表什么 |
| --- | --- | --- |
| Source 消息已排队 | 独立 SQLite 已提交消息；send 的 Future 尚未完成 | 不代表已回到对话 |
| 通知要约已产生 | pending 已为当前接收端登记要约 | 不代表网络已到达或历史已保存 |
| 设备 saved | 实际 Conversation 提交后，从 HistoryRepository 回读匹配的身份与 displayed 文本 | 不代表扬声器已经播完 |
| 设备 cleared | 已提交的清空界限覆盖冻结的原消息时间 | 不代表结果需要重新显示 |
| Source sent | 发起设备或桌面有强 saved 事实，或同一发送已在过去得到该事实 | 不代表发起的手机已经收到，也不代表该行在后来清空后仍可见 |
| Core 确认已回填 | 原始 OutboundMessage 的匹配终态已在 Core 提交并核对 | 不改变 Ticket，也不重新运行任务 |

send 返回待确认的 CompletionStage，不等待线程或伪造成功。发起设备或桌面的强 saved 回执使它返回 sent，先到的一个算数；gone 只来自发起设备的清空。发起的手机在这之后仍会收到自己那份，照常保存并播报一次。旧的 id-only ACK 只记弱 legacy acceptance，不产生 historySaved、Core 回填或 Source 完成。

## 对话、镜像与清空

桌面接点 `ConversationDeliveryDesktop(conversation, history)` 实际调用交付确认接口，随后调用 `workspaceDeliveryReceipt`。单独的 Boolean 返回值不足以确认保存；缺少身份绑定或读回失败时继续等待。

新事件带 `protocol=superagent-conversation-v1`，以及 libraryId、conversationId、originMessageId、originAt、targetSource、recipientSource 和作用域字段。事件保留 Core 的 kind 和正文，不推导旧 Ticket 终态或伪造 reportHref。

原设备新增一条持久回复后，既有 Conversation 的交付回调只触发一次。镜像标记为 mirrored，静音且不重复总结。手机发起的消息可先静音镜像到桌面；桌面发起的消息须先由桌面确认，才向手机提供镜像，使用实际保存的 displayed 文本。

`chief-result-*` 与其回执是设备本地元数据。个人库快照只同步原消息等共享数据，不能替代这条显式镜像路径。已保存的桌面结果在镜像前还会重新读取清空事实，避免从 Hub 的历史副本复活已清空的内容。已知的设备清空界限也会阻止同一旧原消息的后续结果重新出现。

## 任务结果摘要与播报

用户用文字或语音交付任务后，主会话通过 `orchestrator_reply` 发回结果。默认的桌面结果在同一条对话记录中保存完整报告正文和独立的口播摘要。Assistant 根据已保存的用户原话和报告正文生成摘要。摘要服务不可用时，使用报告中的短摘录口播。助手已经自己说明交付的受理回执只记送达、不再进入对话；普通答复、待用户处理的消息和未受理的回执按原文交付。

```mermaid
stateDiagram-v2
  state "Core 回复已排队" as Queued
  state "摘要已准备" as Prepared
  state "原文已准备" as Original
  state "原设备已保存" as Saved
  state "播报已提交" as Spoken
  [*] --> Queued
  Queued --> Prepared: CX01 生成任务结果摘要
  Queued --> Original: CX02 使用原始回复
  Prepared --> Saved: CX03 回读原设备历史
  Original --> Saved: CX04 回读原始回复
  Saved --> Spoken: CX05 首次按设置播报
  Saved --> Saved: CX06 镜像或重送保持静音
  Spoken --> Spoken: CX07 重送不重复播报
```

CX01 从实际模型请求核对用户原话和完整报告。CX02 核对普通答复与摘要失败后的原文保留。CX03–CX04 从设备历史分别回读报告正文和口播字段。CX05–CX07 用交付 ID 核对合成输入、PCM 输出和重送、镜像后的调用计数。摘要请求在交付授权锁外执行，设备保存前沿用工作区、设备和清空时间校验。CX05 遇到正在说话、录音或语音对话时先记待播，结束后再补播，见下一节。

## 任务结果播报时机

用户戴着耳机等后台任务的结果，结果写入对话时可能正在听另一段回复、正在按住说话或正在语音对话。以前这时播报被跳过，之后不再出声。现在结果先记为待播，等正在进行的说话、录音或语音对话结束后补播一次；正忙期间到达的多条结果按到达顺序合成一段，只播一次。待播期间用户取消任务或清空历史，就不再播。普通聊天回复不走这条路径，只在任务结果上生效。

```mermaid
stateDiagram-v2
  state "空闲" as Idle
  state "正忙" as Busy
  state "待播" as Pending
  state "已取消或清空历史" as Dropped
  [*] --> Idle
  Idle --> Busy: CX12 开始播报、录音或空闲结果立即播出
  Busy --> Idle: CX13 播报或录音结束，没有待播
  Busy --> Pending: CX08 结果到达时正忙，记为待播
  Pending --> Pending: CX11 后续结果按到达顺序并入待播
  Pending --> Busy: CX09 空闲后补播一次
  Pending --> Dropped: CX10 待播期间取消任务或清空历史，不播
  Dropped --> [*]
```

| 编号 | 实际证据 |
| --- | --- |
| CX12 | 空闲时任务结果到达，立即合成并开始一次播放；普通播报或开始录音进入正忙，期间没有任务结果被合成 |
| CX13 | 当前播报结束或录音释放后没有待播，回到空闲；播放器完成回调和宿主活动释放都实际观察 |
| CX08 | 正在播放或录音时任务结果到达，当前播放器尚未结束前没有新的合成和播放 |
| CX09 | 挡住播报的播放、录音或语音对话结束后，待播文本恰好合成并播放一次，随后回到空闲 |
| CX10 | 待播期间调用取消（停止播报或中断对话）或清空历史后，待播文本不再合成和播放；反例核对播放次数为零 |
| CX11 | 正忙期间连续到达两条结果，按到达顺序合成在同一段待播文本里，只开始一次播放 |

验证入口在 `plugin/standard/voice/test/TaskResultSpeechTest.kt`，通过 `dev/checks/plugin/standard/voice/task-result-speech.mjs` 读取本图核对所有边；`plugin/standard/chat/test/history/PointerContextTest.kt` 核对清空历史会丢弃待播。

## 撤回、停止与确认重放

Core 在要约产生前撤回消息，桥停止投递并取消本次等待，不造 sent 或 gone。消息已经产生要约后，实际晚 ACK 仍可确认已发生的保存；活跃的原 Outbox continuation 会重新落下永久发送回执。

runtime lifetime 结束只中止本次等待，磁盘上的消息、要约和设备事实仍保留。若旧 continuation 已结束，宿主必须通过 `confirmed(message, result)` 回填真实 Core receipt；使用原始 OutboundMessage，不能从 displayed 文本重造消息。Hub 先提交强事实，退出 Hub 事务和授权锁后才完成 Future、调用 confirmed。

confirmed 成功提交且核对 Core 后，桥才标记 applied。失败仍待回填；Core 已提交但 Hub 标记失败，也可重复执行。runtime.ready 使用 `reconcileConfirmations(after, limit)` 重放。页大小有界，游标按强确认入库顺序生成，旧消息的晚 ACK 不会落到已经经过的消息游标之前。宿主在停止和在途入口结束后显式 close 桥；取消等待不删除任何事实。

## 关闭与资源释放

关闭先拒绝新调用，再逐步注销生命周期回调、取消本次等待并关闭 SQLite。拒绝新调用不等于资源清理完成。并发 close 等待同一次清理的实际结果；其中一个阶段失败，其他阶段仍要执行，并把附加错误保留在 suppressed 中。失败后再次 close 只重试尚未成功的阶段。只有全部清理成功，重复 close 才可直接返回。

## 关闭状态证据

```mermaid
stateDiagram-v2
  state "接受调用" as Open
  state "拒新调用并清理" as Closing
  state "清理失败待重试" as Retryable
  state "清理完成" as Closed
  [*] --> Open
  Open --> Closing: CL01 开始关闭
  Closing --> Closing: CL02 并发等待
  Closing --> Retryable: CL03 数据库关闭失败<br/>CL04 注销失败仍清理
  Retryable --> Closed: CL05 重试剩余阶段
  Closing --> Closed: CL06 实际清理完成
  Closed --> Closed: CL07 重复关闭
```

关闭回归使用真实 JdbcSqliteDatabase 与磁盘文件，只在边界注入一次异常。测试在失败后读取 schema，并观察原始 JDBC Connection 的 isClosed；成功后旧连接拒绝 SQL，新连接仍能读到原 schema。并发测试用门闩挡住实际关闭，核对其他 close 不会提前返回；失败的并发调用共享该次失败，后续调用可以重试。注销前失败和已注销后抛错分别验证，取消 Future、数据库关闭和各阶段重试都从实际观察取证。

[回复中继回归](../../../../app/desktop-superagent-host/test/BetaConversationRelayTest.kt)把观察写入 conversationDeliveryEvidence 指定目录，读取三张状态图并核对 21 条边；把提前返回篡改成关闭成功或删除注销失败路径，都必须定位到对应边并拒绝。

## 传输状态证据

这是消息传输的观察状态，不是新增任务状态。

```mermaid
%%{init: {"state": {"rankSpacing": 25}}}%%
stateDiagram-v2
  direction LR
  state "发送请求" as Requested
  state "消息已排队" as Pending
  state "已产生要约" as Offered
  state "运行已结束" as Stopped
  state "已确认" as Confirmed
  state "桌面已存，发送完成" as Saved
  state "拒绝" as Rejected
  [*] --> Requested
  Requested --> Pending: CD01 核验排队
  Requested --> Rejected: CD02 身份拒绝
  Pending --> Offered: CD03 提供要约
  Pending --> Rejected: CD06 发出前撤回
  Offered --> Offered: CD07 在途撤回
  Offered --> Confirmed: CD05 主端回执
  Offered --> Saved: CD04 桌面先存
  Saved --> Confirmed: CD11 发起端补收
  Offered --> Stopped: CD08 运行停止
  Stopped --> Offered: CD09 重开要约
  Requested --> Confirmed: CD10 复用旧回执
  Confirmed --> [*]
  Rejected --> [*]
```

「桌面已存，发送完成」时 Source 已经得到 sent，工作区不再等待；它与「已确认」的差别只是发起的手机还没拿到自己那份。

真实测试分别观察未完成的 Source Future、Core receipt、Hub 要约、设备实际历史、保存后的回调次数，以及子进程强制退出后的磁盘事实。镜像测试实际传递 PersonalSnapshot，确认结果不会自行同步，再走显式通知并回读设备历史。语音证据仅证明既有回调在发起设备一次、另一台设备零次；物理播放由语音链路另行验收。

## Core 回填证据

```mermaid
stateDiagram-v2
  direction LR
  state "强事实待回填" as Pending
  state "Core 回执已核对" as Applied
  [*] --> Pending
  Pending --> Applied: CC01 Core 提交<br/>CC04 重开回填
  Pending --> Pending: CC02 Core 失败<br/>CC03 标记失败
  Applied --> [*]
```

回填测试包含真实 Core Outbox 的撤回与晚 ACK、旧运行期结束后重新打开数据库、强制退出独立 JVM、Core 不可用，以及在 Core 提交后用 SQLite 触发器拒绝 Hub applied 更新。独立连接读取 Hub 已提交事实，防止在未提交事务内提前确认。状态校验还必须拒绝篡改观察与缺失边。

## 工单摘要中的卡片入口

执行者交回一张卡后，用户在回复下面直接点卡名打开它，不用先展开全文。多张卡按交付顺序列出。下方卡片链接由软件按回复记录的 `cards` 字段画出：任务结果取该任务核对过的成品卡片，其他回复取本轮读卡工具回执里的卡片，两者按稳定 ID 去重；正文里的链接不再是来源。同一张卡只出现一次。口播仍读原口播稿。

```mermaid
stateDiagram-v2
    state "已核实报告" as Report
    state "摘要含入口" as Linked
    state "仅显示原答复" as Plain
    state "已打开原卡" as Open
    [*] --> Report
    Report --> Linked: LK01 本轮读到已核实卡片
    Report --> Plain: LK02 无可用卡片
    Linked --> Linked: LK03 重载对话
    Linked --> Open: LK04 点击卡名
    Linked --> Linked: LK05 卡片已删除
    Plain --> [*]
    Open --> [*]
```

- LK01 原先主会话改写摘要后只剩卡名或路径。宿主把唯一的卡片 ID 绑定到报告和投递消息，在本轮输出时按实际读取的消息取回核对过的成品卡片，与这一轮读卡工具回执合并去重，写入回复记录；对话页和桌宠读同一份。
- LK02 没有交付卡、授权失效或目标不可用时，不从文本推断地址。普通聊天和后续答复不继承上一次交付。不能唯一核实的同名交付物请执行者重新确认。
- LK03–LK05 刷新后仍按 ID 打开原卡。改名后显示当前内容，已删除时提示无法定位，不能跳到同名新卡。
