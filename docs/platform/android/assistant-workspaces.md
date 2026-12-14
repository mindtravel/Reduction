# 手机 Assistant 的工作区工具协议

> 现状（superagent-beta）：电脑端默认 harness 不再向手机提供工作区工具，「目录与调用」一节的 FP01–FP09 目前没有实现，也没有检查；「通知确认」FN01–FN05 和任务权限 PT01–PT10 仍在检查。重新接回的设计见 [Super-agent beta：手机接入](../../plugin/harness/superagent-beta.md#手机接入现状与重新设计)。

手机把用户消息保存在个人库后，向已配对电脑取得这一话轮的工作区工具目录。模型可以选择工作区、搜索已有记录，或跟随此前返回的结果引用。发送请求前，手机通过原有同步队列提交整条原用户消息和附件。电脑从自己的已提交记录核验原文及身份，再交给 SuperAgent。重复发送同一消息仍是同一个 Trigger。

配对两端的握手、版本不匹配提示和形状摘要见 [手机与电脑的工作区工具协议](../../app/desktop-host/phone-workspace-protocol.md)。外层继续使用 workspace-control-v1、已认证的 sealed 交换、主机指纹、配对身份与授权代次。内层固定为 superagent-assistant-v2，旧单个 delegate_task 声明和 goal/order/parent/reportPage 参数不再进入此通道。模型转发和配对 API 保持各自原协议。

FP06 可把只读结果引用交给其创建执行器。手机按目录声明校验引用字段，密封请求携带完整引用，电脑按当前授权读取结果。提交工具仍只选择工作区。[结果引用状态](../../plugin/harness/agent-company/superagent-assistant-tools.md#结果引用状态)

## 手机查看电脑任务模型

在手机设置里展开助手或执行者，可以看到配对电脑用什么模型派工、执行，以及它能收发哪些内容。手机聊天的当前选择仍由[模型解析](../../plugin/standard/settings/model-resolution.md)决定。电脑用订阅执行任务不等于手机普通聊天可以使用该订阅。切断连接、撤销授权或换电脑后，手机不再显示之前的角色。

```mermaid
stateDiagram-v2
  state "没有电脑角色信息" as Empty
  state "读到已授权的电脑角色" as Known
  [*] --> Empty
  Empty --> Known: PM01 授权目录返回电脑角色
  Known --> Known: PM02 通知回执更新角色
  Known --> Empty: PM03 连接代次变化
  Known --> Empty: PM04 电脑撤销授权
  Known --> Empty: PM05 更换配对身份
```

两项事实共用已有的密封目录与通知。仅 `apiModels` 中匹配的角色可用于手机的 API 转发。`taskRoles` 只读，限助手和执行者的模型标识、配置是否可用、版本及收发能力，字段过滤、脱敏、能力交集和缓存键由 `runtime/model` 的 `TaskModelRoles` 定义一处；桌面端和手机端都调用它。禁止转发密钥、账号、工具列表、目录和工作区绑定。缺少角色时清空旧显示。手机端只保留一个事件通知（`reduction-phone-workspace-access-changed`）刷新模型显示；打开设置只读当前配对和连接代次下的内存快照，不产生额外网络请求。

PM01–05 在隔离库核对密封回执后的手机快照和真实请求次数。电脑端单独核对未授权目录、授权、字段过滤及撤权。切换任务模型不得改变手机的本地或转发选择。

## 目录与调用

```mermaid
stateDiagram-v2
  state "已捕获原消息" as Captured
  state "已取得绑定目录" as Catalog
  state "原消息已同步" as Synced
  state "执行已声明工具" as Executing
  state "实际回执已返回" as Returned
  state "调用已拒绝" as Rejected
  [*] --> Captured
  Captured --> Catalog: FP01 新协议与身份有效
  Captured --> Rejected: FP02 旧协议或错误身份
  Catalog --> Synced: FP03 原消息同步并读回
  Catalog --> Rejected: FP04 同步失败或原消息改变
  Synced --> Executing: FP05 复核绑定后发送
  Catalog --> Executing: FP06 只读查询
  Synced --> Rejected: FP07 配对或授权改变
  Executing --> Returned: FP08 实际工具回执
  Executing --> Rejected: FP09 宿主拒绝
  Returned --> [*]
  Rejected --> [*]
```

catalog 和 call 都带 workspaceProtocol。目录的 workspaceTools 是完整工具声明数组，scope 绑定授权代次、传输话轮、工作区授权、声明及 origin。origin 包含 libraryId、固定 assistant-main 会话、原 messageId、at 和附件身份，来自聊天宿主，不是模型参数。无 origin 的连接检查仍能读取模型与扩展工具目录，但没有工作区提交能力。

send_request 只有 project 和可选 attachments（每项 name 与 text，1 到 8 份）；read_result 只有 project 和可选 query。attachments 是随请求交给目标工作区的材料，不是原消息附件，两端都按同一形状校验。查询不提交原消息、不制造占位消息。发送前后重新核验连接、配对和目录 scope，随后电脑真实宿主核验 user 作者、时间、正文及原件。同步取消或授权改变时不发送调用。结果只保留实际 stored/duplicate/filtered 或查询回执，不把接收改写成任务已接受、正在运行或完成。

第一次配对同步可能把本机库身份采用为电脑库身份。仅当捕获的 origin 属于当前真实本机库时，才允许先同步；宿主前后读取同一 PersonalMessage，确认 role、正文、at 和附件完全未变，返回从当前库重新构造的 canonical origin。手机复核实际库身份、peer 和授权代次后重新取目录。不能仅改请求里的 libraryId。

电脑不持有配对锁等待 runtime Future。PhoneWorkspaceTurn.authorization.withCurrent 在实际控制线程的读取或原消息提交边界内保持授权，并在返回数据前再次核验。工厂仅构造真实 AssistantToolsBinding，不执行任务。

## 工作区查询与控制

手机查看任务，或对已选任务取消、重试、继续时，电脑先冻结当前个人库和工作区授权。耗时查询、排队和等待执行回执在配对锁外完成。取消、重试与继续必须经过 taskControl 的真实 Engine 操作；没有这个绑定就拒绝，不能回落到旧 taskView。

~~~mermaid
stateDiagram-v2
  direction LR
  state "收到已配对请求" as Requested
  state "等待实际工作区操作" as Waiting
  state "实际变更已提交" as Committed
  state "回执已返回手机" as Returned
  state "拒绝并保留真实状态" as Rejected
  [*] --> Requested
  Requested --> Waiting: PT01 查询进入宿主<br/>PT02 控制进入宿主
  Requested --> Rejected: PT03 操作或绑定无效
  Waiting --> Returned: PT04 查询回执仍属当前授权
  Waiting --> Committed: PT05 当前授权内提交实际变更
  Waiting --> Rejected: PT06 提交前授权改变<br/>PT08 查询期间授权改变<br/>PT10 Engine 拒绝控制
  Committed --> Returned: PT07 控制回执仍属当前授权
  Committed --> Rejected: PT09 提交后回执授权改变
  Returned --> [*]
  Rejected --> [*]
~~~

授权同时绑定配对代次、个人库和完整工作区目录版本。控制还要匹配请求里的 project 与 scope，宿主在真正的控制线程内用 authorization.withCurrent 包住 Engine 的 stopTicket 或 retryTicket。等待期间撤权、重新授权、换库、卸载或改挂工作区，均不能控制另一工作区；已发生的提交保留，迟到回执不能伪装成未提交或继续暴露旧内容。手机另核对本地连接代次、库和配对，重连后丢弃旧请求的返回。

PT05 从独立 SQLite 连接读回 Ticket 的 human/stopped 或 Assignment 数量增加；PT06 比较两个工作区的完整 Ticket 快照不变；PT08/PT09 核对真实 sealed 回复没有旧结果，同时记录当时是否已提交。测试用闩锁控制实际宿主队列，并要求撤权操作在释放闩锁前返回。retry/resume 继续遵守 Engine 的可重试条件，人工停止的 Ticket 不会被恢复。register-question 的配对 scope 映射和 answer 的宿主校验仍沿用原入口。

## 通知确认

```mermaid
stateDiagram-v2
  state "收到待确认通知" as Pending
  state "取得持久化回执" as Receipt
  state "继续保留待确认" as Kept
  state "宿主已确认" as Acknowledged
  [*] --> Pending
  Pending --> Receipt: FN01 已保存内容读回<br/>FN02 已清空截止读回
  Pending --> Kept: FN03 忙碌或缺少回执
  Receipt --> Acknowledged: FN04 当前配对确认成功
  Receipt --> Kept: FN05 配对改变或确认失败
  Acknowledged --> [*]
  Kept --> [*]
```

新通知使用 event.protocol=superagent-conversation-v1。接收前核对当前 libraryId 和 conversationId；accept 返回成功后，还必须通过宿主回读真实保存结果。ACK 的 receipt 严格为 `{outcome:'saved', displayed:非空字符串}`，或 `{outcome:'cleared', clearedAt:正整数}`。服务器另核对冻结事件和清空截止时间。拿不到真实回执时保留 pending，不确认新消息。

旧 id-only ACK 只可交给宿主记录弱事实，不能视为已保存，也不能让新 Source 发送完成。新交付的 saved/cleared 及晚到 ACK 的终态由 ConversationDelivery 桥决定。模型不能填写通知回执。

## 接线与验证

生产入口为 [PhoneAssistantEndpoint](../../../app/desktop-host/src/pairing/PhoneAssistantEndpoint.kt)、[PhoneWorkspaceControl](../../../platform/android/src/sync/PhoneWorkspaceControl.kt) 和 [PhoneAssistantTool](../../../platform/android/src/sync/PhoneAssistantTool.kt)。同步仍使用 PhoneSync 的同一队列和取消机制；synchronizeOriginal 回调必须比较原消息的真实前后读回并返回新的宿主引用。

测试使用真实工具注册、加密交换、个人库同步和 Engine/SQLite 回执。覆盖旧目录拒绝、文本与原件同步、首次采用库身份、同步中的消息/peer/授权变化、元数据注入拒绝、非 user 与错误库拒绝、重复消息幂等、只读无提交，以及 typed 通知 ACK。既有配对、模型流与丢失回执重试用例继续保留。
