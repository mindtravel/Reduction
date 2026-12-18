# Assistant 的工作区工具

用户发出一条消息后，Assistant 可以把这项工作写成完整的 brief 交给工作区、在工作区搜索工单，或用上次返回的引用继续读结果。比如工单报告分两页，工作区权限在翻页前发生变化，新话轮仍可凭原引用读取同一份报告。宿主须重新核验当前授权。工作区看到的请求正文是发送方写的 brief，不是用户的原话；已保存的用户消息只决定身份（哪一话轮、结果送到哪里、是否重复），作者、附件及稳定消息身份仍由聊天宿主绑定。电脑与手机使用同一组工具声明。

## 平台接线

工具名、参数集合和必填项只在 [WorkspaceAssistantProtocol.kt](../../../../runtime/api/src/workflow/WorkspaceAssistantProtocol.kt) 定义一份，电脑与配对手机按同一份校验，协议名是 `superagent-assistant-v2`；形状变了就要同时改协议名和 `SHAPE_DIGEST`（见[手机工作区协议](../../../app/desktop-host/phone-workspace-protocol.md)）。[ConversationToolProtocol.kt](../../../../runtime/loading/src/tool/ConversationToolProtocol.kt) 列出对话里稳定存在的工具，[AssistantToolsBinding](../../../../runtime/loading/src/tool/AssistantToolsBinding.kt) 把本轮工具交给聊天层。

- `send_request(project, brief, attachments?)`：`brief` 是发送方用自己的话写的完整请求，少于 20 字、或不足 80 字却只指向对话（「就按刚才说的」）都在调用宿主前被拒绝。`attachments` 每项是 `{name, text}` 或 `{name, ref}`（用户附件或卡文里 `media:<id>` 的 id），宿主按本轮授权读出原件、核对摘要后随请求冻结。
- `read_result(project, query?, reference?)`：`query` 搜索、`reference` 读指定结果，两者只能传一种；引用携带 `harnessId`、`workspaceId`、`workspaceIdentity` 和执行器生成的 `resource`，由原执行器处理。

提交经 [AssistantIngress](../../../../plugin/harness/superagent/runtime/src/host/assistant/AssistantIngress.kt) 在工作区控制线程内重新读取原消息并持有授权直至接收；`stored`、`duplicate`、`filtered` 只是接收结果，不表示已派工或完成。两个工具在执行期间都重新核验当前授权和工作区 binding，工具目录快照本身不授予后续访问权限。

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

这组测试不代替 Desktop、Phone 的配对认证、同步、通知和语音实际入口验收。
