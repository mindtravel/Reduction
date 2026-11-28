# 找一张流程图来审

从你熟悉的操作开始。假如用户先点保存，接着断线，最后又点重试，就沿图走这三步。看每一步的结果是否合理、有没有漏掉一种可能。你审定这些走法，测试套件负责检查程序实际怎么走。

| 想审什么 | 打开哪张图 |
| --- | --- |
| 卡片怎么编辑、保存、找回和导出 | [CARD 总图和 14 张子图](card-lifecycle.md) |
| 翻过几条历史消息，按 ↓ 回到底部，应该看到哪份草稿 | [聊天输入框状态图](../plugin/standard/chat/chat-composer.md#接口状态图) |
| 助手什么时候才算读到了卡片，读取被拒后该怎么走 | [Assistant 工具轮次状态图](../plugin/harness/harness-loop-contract.md#assistant-工具轮次状态机) |
| 一个工单什么时候可以暂停、继续或交付 | [工作区工单状态图](agent-workflow.md#工作区工单状态图) |
| 一份任务从对话交给工作区，结果怎样回到用户手里 | [交接流程图](../plugin/harness/harness-loop-contract.md#三层交接检查点) |
| 手机从扫码到配对、同步，分别在哪一步算成功 | [账户与设备连接图](../services/account/account-computer.md) · [扫码说明](device-pairing.md) |

## 哪些图已经接到测试

聊天输入框、Assistant 工具轮次和工作区工单已有测试直接读取带编号的箭头。测试在浏览器中操作输入框、查看模型实际收到的请求，或读取工单记录，再把结果与图对照。[状态机测试说明](../../dev/checks/support/model/README.md)

CARD 目前已验证附件与导出路径，以及桌面 ZIP 的导出过程。14 张子图还在审阅中。[CARD 审阅页](card-lifecycle.md)

[架构总图](interaction-states-simple.html) · [各模块负责什么](architecture.md) · [返回文档首页](../README.md)
