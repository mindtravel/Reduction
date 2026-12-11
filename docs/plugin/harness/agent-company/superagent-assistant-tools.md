# Assistant 的工作区工具

用户发出一条消息后，Assistant 可以把这项工作写成完整的 brief 交给工作区、在工作区搜索工单，或用上次返回的引用继续读结果。比如工单报告分两页，工作区权限在翻页前发生变化，新话轮仍可凭原引用读取同一份报告。宿主须重新核验当前授权。工作区看到的请求正文是发送方写的 brief，不是用户的原话；已保存的用户消息只决定身份（哪一话轮、结果送到哪里、是否重复），作者、附件及稳定消息身份仍由聊天宿主绑定。电脑与手机使用同一组工具声明。

## 调用状态

每次调用从已绑定的当前话轮开始。下面是工具适配边界，不增加核心 Ticket 状态。

```mermaid
stateDiagram-v2
  state "已绑定话轮" as Bound
  state "宿主提交" as Submitting
  state "宿主查询" as Reading
  state "已存入" as Stored
  state "已存在" as Duplicate
  state "已过滤" as Filtered
  state "已读取实际结果" as Read
  state "调用已拒绝" as Rejected
  [*] --> Bound
  Bound --> Submitting: AT01 提交参数有效
  Bound --> Reading: AT02 查询参数有效
  Bound --> Rejected: AT03 参数或工作区无效
  Submitting --> Stored: AT04 stored 回执
  Submitting --> Duplicate: AT05 duplicate 回执
  Submitting --> Filtered: AT06 filtered 回执
  Submitting --> Rejected: AT07 宿主拒绝或回执身份不符
  Reading --> Read: AT08 实际快照返回
  Reading --> Rejected: AT09 宿主拒绝查询
  Stored --> [*]
  Duplicate --> [*]
  Filtered --> [*]
  Read --> [*]
  Rejected --> [*]
```

AT01/AT02 的证据是宿主收到的确切参数。AT01 的提交必须带一份完整的 brief；AT03 还包括缺少 brief、brief 太短、或只写「就按刚才说的」这类指向对话的短语，这些都在调用宿主之前被拒绝并说明原因。AT03 的证据是错误与宿主调用次数不变。AT04–AT06 同时检查模型工具结果和真实 Engine/SQLite 中的 Trigger、Disposition；接收回执不表示已经接受、派工或完成，工作区存储的请求正文是那份 brief 而不是用户原话。AT07 包括当前授权失效、原消息不再可用、错误的工作区绑定或另一条消息的回执，不能返回成功。AT08 回读真实存储的查询快照且提交计数不变。AT09 确认当前授权拒绝后没有结果泄露。

## 平台接线

[AssistantTools.kt](../../../../plugin/harness/superagent/runtime/src/host/assistant/AssistantTools.kt) 提供两个 `ChatTool` 和 `AssistantToolsBinding`。构造时必须传入 `AssistantMessageRef`、当前允许的 `AssistantWorkspaceChoice` 列表及 `AssistantToolsHost`。

- `send_request(project, brief, attachments?)` 选择工作区并把这项工作写清楚。`brief` 必填，是发送方用自己的话写出的完整请求：要做什么、对话中定下的每一条、涉及哪张卡或哪个文件、用户排除了什么；工作区看不到这段对话，所以不能只写「刚才说的」「如上」。`brief` 少于 20 字，或不足 80 字却只指向对话，都会被拒绝。桌面可省略项目，由宿主使用有提交权限的 `personal`。配对手机由模型传入 `personal` 或用户指定的项目。`attachments` 每一项是 `{name, text}`（发送方写的正文），或 `{name, ref}`（发送方已经收到的附件 id：用户附件清单里的 `id`，或 `read_card` 卡文里的 `media:<id>`）。宿主按本轮授权读出原件并核对摘要，随请求冻结给目标工作区读取。原消息身份与附件由宿主核对，`AssistantIngressReceipt` 记录接收事实；进入工作区的请求正文就是 `brief`。只有实际登记通知后才等待结果交付。工作区自己派活时也使用同一个工具，只是可选项目不含它自己，附件仍写 `text` 或自己工作区里的 `path`。
- `read_result(project, query?, reference?)` 查询实际运行、决定、报告或出站回执。搜索用 `query`，指定结果用 `reference`，两者只能传一种。引用携带 `harnessId`、`workspaceId`、`workspaceIdentity` 和执行器生成的 `resource`。查询以当前工作区为入口，引用由原执行器处理。

宿主两个方法都必须在执行期间核验当前授权和工作区 binding。提交方法通过 [AssistantIngress](superagent-assistant.md) 在工作区控制线程内重新读取原消息并持有授权保护直至接收提交；查询方法在相同工作区权限边界内读取实际存储。工具目录快照本身不授予后续访问权限。

模型 JSON 输出使用 `protocol: superagent-assistant-v2`。`send_request` 的参数是 `project`、`brief` 和可选的 `attachments`。提交回执包含 `project`、`received`、`triggerId`、`thread` 和可读取原件的 `requestReference`。工单查询返回 `resultReference`，分页返回带同一内容版本的 `nextReference`。查询输出 `project` 和 `result`。`stored`、`duplicate`、`filtered` 是接收结果，`awaitingNotification` 来自宿主实际登记。

## 结果引用状态

```mermaid
stateDiagram-v2
  state "已保存结果引用" as Referenced
  state "原报告已读回" as Read
  state "查询被拒绝" as Refused
  [*] --> Referenced
  Referenced --> Read: AR01 读回原执行器结果
  Referenced --> Refused: AR02 拒绝过期调用授权
  Referenced --> Refused: AR03 拒绝其他工作区身份
  Referenced --> Refused: AR04 原执行器不可用
  Read --> [*]
  Refused --> [*]
```

AR01 读取运行库的结果正文和分页版本，核对授权轮换和重开后的结果。AR02 使用旧话轮查询并观察拒绝。AR03 改写稳定工作区身份，AR04 改写执行器标识。验证使用新话轮中的有效授权，避免把参数不符误判成设备撤权。执行器选择切换由宿主路由测试单独验证。

当前个人库只有一个合并的 Assistant 主对话，因此来源会话使用 `assistant-main`，原库身份单独参与 key。聊天宿主在读取已保存用户消息的同一事务取得原库身份；本机诊断会话和临时传输 turn 都不能代替它。保留现有聊天消息与原件，不需要迁移历史正文。

## 验证范围

[运行时测试](../../../../dev/checks/integration/superagent-runtime/test/SuperAgentWorkspaceRuntimeTest.kt) 使用实际工具声明、实际 AssistantIngress/Engine 和 SQLite Store。外部平台的持久消息读取、授权及通知登记使用明确替身。测试包括完整 brief 保存、缺少或过短 brief 的拒绝、只指向对话的短语拒绝、跨端重放、过滤、真实查询、撤权、旧字段与身份注入拒绝、非 UUID 查询及错误宿主回执；轨迹由真实工具调用和存储回读生成。

这组测试不代替 Desktop、Phone 的配对认证、同步、通知和语音实际入口验收。平台必须把同一 binding 直接交给聊天层与手机代理，不能再经过旧 `DelegateTaskTool` 或旧 `AssistantTools` 的工单包装。
