# 找一张流程图来审

从你熟悉的操作开始。假如用户先点保存，接着断线，最后又点重试，就沿图走这三步。看每一步的结果是否合理、有没有漏掉一种可能。你审定这些走法，测试套件负责检查程序实际怎么走。

| 想审什么 | 打开哪张图 |
| --- | --- |
| 卡片怎么编辑、保存、找回和导出 | [CARD 总图和 14 张子图](card-lifecycle.md) |
| 翻过几条历史消息，按 ↓ 回到底部，应该看到哪份草稿 | [聊天输入框状态图](../plugin/standard/chat/chat-composer.md#接口状态图) |
| 打开待答、切题、引用卡片或提交失败时，草稿和问题应该怎样保留 | [待答浮层状态图](../plugin/standard/tasks/question-inbox.md#待答面板状态机) |
| 助手什么时候才算读到了卡片，读取被拒后该怎么走 | [Assistant 工具轮次状态图](../plugin/harness/harness-loop-contract.md#assistant-工具轮次状态机) |
| 一个工单什么时候可以暂停、继续或交付 | [工作区工单状态图](agent-workflow.md#工作区工单状态图) |
| 一份任务从对话交给工作区，结果怎样回到用户手里 | [交接流程图](../plugin/harness/harness-loop-contract.md#三层交接检查点) |
| 手机从扫码到配对、同步，分别在哪一步算成功 | [账户与设备连接图](../services/account/account-computer.md) · [扫码说明](device-pairing.md) |
| 在一台设备修改角色模型、遇到版本冲突或选择候选时，配置怎样保存 | [编辑与保存](../plugin/standard/settings/shared-model-settings.md#编辑与保存) · [冲突选择](../plugin/standard/settings/shared-model-settings.md#明确选择冲突配置) · [保存与同步](../plugin/standard/settings/shared-model-settings.md#保存与同步的状态) |
| 模型配置同步遇到断线、重试或同角色冲突时，哪份配置保留下来 | [模型配置同步状态图](../data/sync/model-settings.md#同步状态) |
| 聊天流断开、重新订阅或刷新历史后，当前回复怎样恢复 | [聊天流恢复状态图](../plugin/standard/chat/chat-stream-recovery.md#恢复状态) |
| 模型调用需要工具、纠正或取消时，谁校验结果、持有和关闭会话 | [模型调用状态图](../plugin/model/model-harness-boundary.md#模型调用状态机) · [会话与续接](../plugin/model/model-harness-boundary.md#会话与续接) |
| HTTP 或命令传输完成、失败、取消时，响应与底层资源怎样交回 | [模型传输状态图](../plugin/model/model-harness-boundary.md#模型传输状态机) |

## 哪些图已经接到测试

聊天输入框、Assistant 工具轮次和工作区工单已有测试直接读取带编号的箭头。测试在浏览器中操作输入框、查看模型实际收到的请求，或读取工单记录，再把结果与图对照。[状态机测试说明](../../../dev/checks/support/model/README.md)

CARD 目前已验证附件与导出路径，以及桌面 ZIP 的导出过程。14 张子图还在审阅中。[CARD 审阅页](card-lifecycle.md)

[架构总图](interaction-states-simple.html) · [各模块负责什么](architecture.md) · [目录结构评估](structure-review.md) · [返回文档首页](../README.md)
