# 经 Orca 的编程助手当执行者

你用什么编程助手都可以接到 Reduction：只要它能在 [Orca](https://github.com/stablyai/orca) 里运行并已登录，执行者的模型选择里就会出现「经 Orca 的 Codex」这样的选项，选中即用。设置里不多一个下拉框，也不多一个要填的字段；用哪个模型由 Orca 和助手自己决定。

插件在 `plugin/model/orca`，经 PluginHost 清单注册为 `SubscriptionModelPlugin`。通用层和宿主只看契约，不出现 Orca 标识；`verifyPluginBoundaries` 的 BM15 会拒绝这类引用（按单词匹配，`orchestratorCalls` 之类不算）。

## 和 Codex 订阅插件的区别

Codex 订阅插件是「模型」：Codex 只做推理，每个工具调用都交回 Reduction，由宿主按工单权限执行。经 Orca 的助手是「整单委托」：助手用自己的工具在工单的文件夹里直接改文件，Reduction 只把任务交给它、看它的进度、取它的最后一条回复。为此契约只加了两处，都有默认值，现有插件不受影响：

- `SubscriptionModelPlugin.runsWholeTask`：程序自己完成整轮工作，不调用宿主工具。这类选项只给执行者；助手（调度者）必须调用工具回复，看不到它，保存时也会被拒绝。图片摘要、上下文摘要这类宿主内部调用也不会发给它。
- `open(model, capabilities, directory)`：打开会话时带上工单的文件夹。
- `ModelSession.runsWholeTask`：打开的会话带着同一个标记，宿主据此替执行者汇报（见下文「结果怎样交回」）。

宿主原来只认一个订阅插件，现在用 `LocalModelCatalogs` 同时容纳多个，按提供方标识区分。

## 前提

- Windows 上装了 Orca 桌面版，并在后台运行。插件每次调用前在标准安装位置（`%LOCALAPPDATA%\Programs\orca\resources\bin\orca.exe`）找命令行；可以用 `REDUCTION_ORCA_EXE` 指定别的位置（给 `orca.cmd` 时改用同目录的 `orca.exe`，避免 cmd.exe 二次解析参数）。
- 在 Orca 里登录要用的助手。插件只读 `orca account list` 里「有没有登录」，不读账号名或邮箱，也不碰任何凭据文件。
- Git 在 Windows 的 PATH 里。Orca 若在装 Git 之前就已启动，要重启 Orca 才能看到。

## 工作区落点：原地

工单在哪个文件夹干活，助手就在哪个文件夹干活：取工单的主工作区（Shell 启动的那个；工单没指定工作区时是它自己的执行目录）。第一次用时把这个文件夹登记进 Orca（有 `.git` 的按 `git`，否则按 `folder`；已登记的直接复用），再在它的主工作区上 `orca agent launch --surface chat`，不新建 worktree 或分支。工单的工作区是只读授权时直接拒绝，不让助手写进用户没允许写的地方。

## 运行

1. 发出任务：首轮把工单消息（不含 Reduction 的系统提示和工具说明）交给助手；同一工单的后续消息用 `orca agent send` 发到同一个对话。
2. 等结果：Reduction 在执行者自己的线程里每 2 秒 `orca agent read` 一次。助手的每条消息、每个工具步骤（开始、完成、失败）记为诊断事件 `model.delegate_progress`；启动、登记工作区、重试分别记 `model.delegate_started`、`model.delegate_workspace`、`model.delegate_retry`。
3. 取结果：对话状态变为 `done` 时，本轮最后一条助手消息就是执行者这一轮的回复。状态是 `blocked`/`waiting` 时不算结果：这一轮以失败结束，原因写明「停下来等人处理」并附上助手最后说的话。
4. 超时：沿用 Codex 插件的语义，连续 120 秒看不到任何变化才判失败；工具步骤仍在运行时不计入静默。
5. 启动结果未知（`*_operation_unknown`）：先用 `orca agent list` 找本次新出现的同一助手会话，找到就接着用；找不到才用 `--retry-launch <operationId>` 重放一次原命令。不会发出第二个任务。
6. 取消：Orca 1.4.313 的命令行没有停止对话的命令。取消工单时插件停止轮询，并用 `orca agent send --now` 让正在进行的一轮立即结束、不再改文件；这是尽力而为，对话本身留在 Orca 里。

## 结果怎样交回

普通执行者靠调用 `orchestrator_report` 结束工单；整单委托的程序调不了 Reduction 的工具。以前它的回复只被记成「执行者结束了这一轮但没有报告」（`waiting`），工单停在进行中，调度者也收不到可以收尾的结果。

现在执行器（`WorkspaceExecutor`）对 `runsWholeTask` 的会话代为汇报，对所有这类插件通用，不认具体插件：

- 这一轮正常结束且有回复：按 `ready` 汇报，回复就是结果摘要。工单以 `completed` 结束（有前置工单时按原规则），结果转给调度者，由它回复用户。
- 这一轮失败（Orca 报错、无进展超时、等人处理等）：沿用执行者失败的原路径，按 `failed` 汇报并附原因，转给调度者；从桌面对话直接交办的工单先自动重试一次，再失败就以 `failed` 结束；其他工单按 Core 的规则由调度者决定重试或结束。失败之后不会再被改记成 `waiting`。
- 这一轮结束了却没有给出结果：按 `failed` 汇报，原因是「程序结束了这一轮但没有结果」。
- 取消：工单被停止时不再汇报。

代为汇报不核对交付物声明（整单委托的程序不声明交付物）。

## 不受沙箱约束

经 Orca 启动的助手在 Reduction 的沙箱之外运行：它能读写工单文件夹以外的地方、运行任意命令，权限由 Orca 和助手自己的设置决定。用户选择这个执行者即接受这一点。Reduction 自己的执行者、删除边界和其他工单的权限不因此改变。

## 故障表现

| 情况 | 用户看到 |
| --- | --- |
| 没装 Orca | 选项不出现；Agent 设置无此项 |
| Orca 没运行 | 选项不出现；已选中的执行者提示「Orca 没有运行。请打开 Orca 后再试」，工单不启动助手 |
| 助手都没登录 | 选项不出现；原因「Orca 里没有已登录的编程助手」 |
| 工作区只读 | 工单失败：「这个工单的工作区是只读的」 |
| 助手做完 | 工单以完成结束，助手的最后一条回复作为结果交给调度者和用户 |
| 助手 120 秒无进展 | 工单失败，提示到 Orca 里查看 |
| 助手停下来等人处理 | 工单失败，原因「停下来等人处理」并附助手最后说的话 |
| Orca 返回错误 | 工单失败，附 Orca 的错误说明（不含凭据） |

## 验证

`./gradlew :plugin:model:orca:test` 用假的命令行（`test/fixtures/orca_cli.py`）覆盖：列出已登录的助手、原地登记并启动、结果提取、工具步骤进度、结果未知时先核实再按操作编号重试、后续消息发到同一对话、取消、Orca 未运行、助手未登录、静默超时、等人处理与无回复时的失败、会话带 `runsWholeTask` 标记，以及 Windows 参数转义。测试不连接真实 Orca。

结果交回由 `:dev:checks:integration:superagent-runtime:test`（`SuperAgentExecutorTest`、`SuperAgentNativeSessionsTest` 的 wholeTask 用例）和 `:app:desktop-superagent-host:test`（`BetaDispatchIntegrationTest` 的 wholeTask 用例：整单程序的回复结束工单并到达对话；失败按 `failed` 汇报并带原因、不会变成 `waiting`）覆盖。

**未验证**：真实 Orca 上的整轮执行、取消时 `--now` 的实际效果、含引号和换行的长提示经 `orca.exe` 传递，以及 `folder` 类工作区的选择器格式。
