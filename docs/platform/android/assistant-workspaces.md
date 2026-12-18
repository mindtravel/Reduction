# 手机与电脑任务

手机和电脑是同一个对话：手机把你说的话存进个人库并同步，电脑上的 Super-agent 回答，回答随个人库同步回手机，没念过的念一次。电脑连不上时手机用本机模型作为大旁支回答，连上后并回主线。手机不取工具目录、不调电脑工具、不借电脑模型。见 [Super-agent beta：手机接入](../../plugin/harness/superagent-beta.md#手机接入一个对话已实现)。

本页只讲手机经配对通道看电脑任务的部分：连接检查带回的任务角色，以及任务页的查询和控制。外层继续使用 workspace-control-v1、已认证的 sealed 交换、主机指纹、配对身份与授权代次。

## 手机查看电脑任务模型

在手机设置里展开助手或执行者，可以看到配对电脑用什么模型派工、执行，以及它能收发哪些内容。手机聊天的当前选择仍由[模型解析](../../plugin/standard/settings/model-resolution.md)决定。电脑用订阅执行任务不等于手机普通聊天可以使用该订阅。切断连接、撤销授权或换电脑后，手机不再显示之前的角色。

```mermaid
stateDiagram-v2
  state "没有电脑角色信息" as Empty
  state "读到已授权的电脑角色" as Known
  [*] --> Empty
  Empty --> Known: PM01 授权目录返回电脑角色
  Known --> Known: PM02 下一次连接检查更新角色
  Known --> Empty: PM03 连接代次变化
  Known --> Empty: PM04 电脑撤销授权
  Known --> Empty: PM05 更换配对身份
```

任务角色随连接检查（`check` 操作）的密封回执返回。`taskRoles` 只读，限助手和执行者的模型标识、配置是否可用、版本及收发能力，字段过滤、脱敏、能力交集和缓存键由 `runtime/model` 的 `TaskModelRoles` 定义一处；桌面端和手机端都调用它。禁止转发密钥、账号、工具列表、目录和工作区绑定。缺少角色时清空旧显示。手机端只保留一个事件通知（`reduction-phone-workspace-access-changed`）刷新模型显示；打开设置只读当前配对和连接代次下的内存快照，不产生额外网络请求。

PM01–05 由 `platform/android/test/sync/PhoneTaskModelsTest.kt` 在隔离库核对密封回执后的手机快照。电脑端单独核对未授权目录、授权、字段过滤及撤权。切换任务模型不得改变手机的本地或转发选择。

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

PT05 从独立 SQLite 连接读回 Ticket 的 human/stopped 或 Assignment 数量增加；PT06 比较两个工作区的完整 Ticket 快照不变；PT08/PT09 核对真实 sealed 回复没有旧结果，同时记录当时是否已提交。测试用闩锁控制实际宿主队列，并要求撤权操作在释放闩锁前返回。retry/resume 继续遵守 Engine 的可重试条件，人工停止的 Ticket 不会被恢复。answer 的宿主校验仍沿用原入口。

## 接线与验证

生产入口为 [PhoneAssistantEndpoint](../../../app/desktop-host/src/pairing/PhoneAssistantEndpoint.kt)（`check`、`task` 两种操作）和 [PhoneWorkspaceControl](../../../platform/android/src/sync/PhoneWorkspaceControl.kt)。对话本身不经过这里。
