# 经 Orca 的编程助手当执行者

你用什么编程助手都可以接到 Reduction：只要它能在 [Orca](https://github.com/stablyai/orca) 里以对话方式运行，执行者的模型选择里就会出现「经 Orca 的 Codex」「经 Orca 的 DeepSeek Harness · DeepSeek-V4-Pro (DeepSeek Account)」这样的选项，选中即用。同一份选项也是工单的执行者：设置里的执行者是全局默认，文件夹可以设自己的默认执行者，用户点名时工单用点名的那个，工单一旦定了执行者就不再变（见 [superagent-beta.md](superagent-beta.md#谁来做执行者是工单的属性)）。只写助手名的选项让 Orca 和助手自己定模型，带模型的选项指定 Orca 列出的那个模型；工单和文件夹记的执行者编号是 `orca/<选项>`，比如 `orca/codex`、`orca/dsh:<模型编号>`。

插件在 `plugin/model/orca`，经 PluginHost 清单注册为 `SubscriptionModelPlugin`。通用层和宿主只看契约，不出现 Orca 标识；`verifyPluginBoundaries` 的 BM15 会拒绝这类引用（按单词匹配，`orchestratorCalls` 之类不算）。

## 和 Codex 订阅插件的区别

Codex 订阅插件是「模型」：Codex 只做推理，每个工具调用都交回 Reduction，由宿主按工单权限执行。经 Orca 的助手是「整单委托」：助手用自己的工具在工单的文件夹里直接改文件，Reduction 只把任务交给它、看它的进度、取它的最后一条回复。为此契约只加了两处，都有默认值，现有插件不受影响：

- `SubscriptionModelPlugin.runsWholeTask`：程序自己完成整轮工作，不调用宿主工具。这类选项只给执行者；助手（调度者）必须调用工具回复，看不到它，保存时也会被拒绝。图片摘要、上下文摘要这类宿主内部调用也不会发给它。
- `open(model, capabilities, directory)`：打开会话时带上工单的文件夹。
- `open(model, capabilities, directory, effort)`：再带上 `validate` 接受过的推理档位。默认实现丢掉档位、调用上一个方法，不收档位的插件不用改。宿主把角色设置里的 `reasoningEffort` 放进本机模型的配置（`LocalModelCatalog.profile`），档位一变就重开会话。
- `ModelSession.runsWholeTask`：打开的会话带着同一个标记，宿主据此替执行者汇报（见下文「结果怎样交回」）。

宿主原来只认一个订阅插件，现在用 `LocalModelCatalogs` 同时容纳多个，按提供方标识区分。

## 前提

- Windows 上装了 Orca 桌面版，并在后台运行。插件每次调用前在标准安装位置（`%LOCALAPPDATA%\Programs\orca\resources\bin\orca.exe`）找命令行；可以用 `REDUCTION_ORCA_EXE` 指定别的位置（给 `orca.cmd` 时改用同目录的 `orca.exe`，避免 cmd.exe 二次解析参数）。
- 助手能登录模型服务。插件只读 `orca account list` 里「有没有登录」，不读账号名或邮箱，也不碰任何凭据文件：
  - 列表里有这个助手、且 Orca 检查过它自己的登录（有 `systemDefault` 或 `systemDefaultNeedsSignIn`）：已登录（`hasAuth`、`activeAccountId`、`accounts` 有一个成立）才出现。Codex、Claude Code 属于这一类。
  - 列表里没有这个助手，或只有 Orca 自己的可选账号（只有空的 `accounts` 和 `activeAccountId`）：视为助手自己管登录，直接出现。没登录时由对话失败报出来（见「故障表现」）。DeepSeek Harness、OpenCode 属于这一类。
- DeepSeek Harness（`dsh`）：装好 Windows 版 DeepSeek Harness 即可，Orca 在它的安装目录里找命令行。模型和推理档位只在对话方式（chat）下生效，插件总是用对话方式启动。
- OpenCode（`opencode`）：Orca 对话方式只认 Windows 上 `%USERPROFILE%\.opencode\bin` 里的 `opencode.exe`；WSL 里的 OpenCode 只能以终端方式启动，拿不到会话编号和状态，接不上。装法见官方脚本 `https://opencode.ai/install`：它只下载 npm 上的 `@opencode/cli-windows-x64`、放进上述目录并写一个 `opencode2.cmd`；在 Git Bash 里加 `--no-modify-path` 运行就不改任何 shell 配置。OpenCode 自带免费模型，不登录也能用；要用自己的模型服务，在 Windows 上运行 `opencode auth login` 登录。安装同时带来 `opencode2` 这个助手编号，它不接受 `--model`，只出现不带模型的选项。
- Git 在 Windows 的 PATH 里。Orca 若在装 Git 之前就已启动，要重启 Orca 才能看到。

## 模型和推理档位

发现模型时，插件对每个可用的助手调用一次 `orca agent models --agent <id>`（在 Windows 上运行；从 WSL 的目录调用时 Orca 会拒绝列出，那时只给不带模型的选项），结果按 Orca 程序和助手缓存 10 分钟，所有工作区共用；列不出来（助手不支持、Orca 超时）的记 1 分钟，期间只给不带模型的选项，不反复去问。

选项的编号就是保存在设置里的 `model`：

- `dsh`：只有助手名，和旧版保存的值一样，启动时不传 `--model`，用 Orca 和助手的默认模型。已保存的设置不用迁移。
- `dsh:<模型编号>`：冒号后面原样是 Orca 列出的模型编号（DeepSeek Harness 的编号形如 `["deepseek-account","deepseek-v4-pro"]`），启动时传 `--model <模型编号>`。标签是「经 Orca 的 助手名 · 模型名」，Orca 标为默认的模型后面加「（默认）」。

推理档位用角色设置里的 `reasoningEffort`，保存时（`validate`）只接受 Orca 为这个模型列出的档位（DeepSeek Harness 是 off/low/high/max；Codex 是 low/medium/high/xhigh/max）；OpenCode 的免费模型多数不列档位（Orca 用过某个模型后可能补上），没列的设了就会被拒绝。选了档位时启动带 `--effort`；Orca 要求 `--effort` 必须和 `--model` 一起给，所以只写助手名又设了档位时，插件补上 Orca 标为默认的模型。设置页目前没有档位控件，档位要通过设置接口写入。

## 工作区落点：原地

工单在哪个文件夹干活，助手就在哪个文件夹干活：取工单的主工作区（Shell 启动的那个；工单没指定工作区时是它自己的执行目录）。第一次用时把这个文件夹登记进 Orca（有 `.git` 的按 `git`，否则按 `folder`；已登记的直接复用），再在它的主工作区上 `orca agent launch --surface chat`，不新建 worktree 或分支。工单的工作区是只读授权时直接拒绝，不让助手写进用户没允许写的地方。

## 运行

1. 发出任务：首轮把工单消息（不含 Reduction 的系统提示和工具说明）交给助手；同一工单的后续消息用 `orca agent send` 发到同一个对话。
   - 交接：新开的对话（用户给工单换了人，或之前的对话因失败、重启而关闭）首轮把工单里之前的助手回复也带上，标成 `[Earlier reply]`，开头一句提示助手先看工作区里已有的改动。只带最近 4 条、每条最多 1500 字，更早的只写一句省略了几条；空回复（只有工具调用的那种）不带。同一个对话的后续消息不再带，它自己有记录。这个格式在通用层 `runtime/model` 的 `TaskHandover`，自己保存对话、不读工单历史的程序都用它。
2. 等结果：Reduction 在执行者自己的线程里每 2 秒 `orca agent read` 一次。助手的每条消息、每个工具步骤（开始、完成、失败）记为诊断事件 `model.delegate_progress`；启动、登记工作区、重试分别记 `model.delegate_started`、`model.delegate_workspace`、`model.delegate_retry`。
3. 取结果：对话状态变为 `done` 时，本轮最后一条助手消息就是执行者这一轮的回复。状态是 `blocked`/`waiting` 时不算结果：这一轮以失败结束，原因写明「停下来等人处理」并附上助手最后说的话。
4. 超时：沿用 Codex 插件的语义，连续 120 秒看不到任何变化才判失败；工具步骤仍在运行时不计入静默。
5. 启动结果未知（`*_operation_unknown`）：先用 `orca agent list` 找本次新出现的同一助手会话，找到就接着用；找不到才用 `--retry-launch <operationId>` 重放一次原命令。不会发出第二个任务。
6. 取消：Orca 1.4.313 的命令行没有停止对话的命令（终端助手可以 `terminal close`，对话没有对应命令）。取消工单时插件停止轮询，并用 `orca agent send --now` 让正在进行的一轮立即结束、不再改文件；这是尽力而为，对话本身留在 Orca 里。

## 结果怎样交回

普通执行者靠调用 `orchestrator_report` 结束工单；整单委托的程序调不了 Reduction 的工具。以前它的回复只被记成「执行者结束了这一轮但没有报告」（`waiting`），工单停在进行中，调度者也收不到可以收尾的结果。

现在执行器（`WorkspaceExecutor`）对 `runsWholeTask` 的会话代为汇报，对所有这类插件通用，不认具体插件：

- 这一轮正常结束且有回复：按 `ready` 汇报，回复就是结果摘要。工单以 `completed` 结束（有前置工单时按原规则），结果转给调度者，由它回复用户。
- 这一轮失败（Orca 报错、无进展超时、等人处理等）：沿用执行者失败的原路径，按 `failed` 汇报并附原因，转给调度者；从桌面对话直接交办的工单先自动重试一次，再失败就以 `failed` 结束；其他工单按 Core 的规则由调度者决定重试或结束。失败之后不会再被改记成 `waiting`。
- 这一轮结束了却没有给出结果：按 `failed` 汇报，原因是「程序结束了这一轮但没有结果」。
- 取消：工单被停止时不再汇报。

代为汇报不核对交付物声明（整单委托的程序不声明交付物）。

## 电脑上的所有会话

任务栏只看会话，不操作会话。Orca 是会话的唯一记录：Reduction 不存会话表，也不把会话内容抄进个人库或诊断，每次都向 Orca 现查。要让工单的会话停下、补一句话或换人，都在工单上做（停止、追加、换人，见 [superagent-beta.md](superagent-beta.md#谁来做执行者是工单的属性)）。

```
任务栏（全部任务）── AgentSessionDirectory ─┬─ OrcaSessions ─ orca agent list/read
                     （编号 = 程序/会话）    └─ 其他实现 SubscriptionModelPlugin.sessions 的程序
工单 ── model-continuation（只存 Orca 会话编号）─ sessionOf ─→ 这个会话并进工单显示
```

- 契约：`SubscriptionModelPlugin.sessions` 返回 `AgentSessions`，只有列出、读、`sessionOf` 三个方法，没有任何写操作。`runtime/model` 的 `AgentSessionDirectory` 把所有程序的会话合成一份列表，编号写成 `<提供方>/<程序里的编号>`，读按前缀交给对应程序；通用层不认识 Orca。
- 列出的会话都能读：已向 Orca 报到的对话和终端助手。还没报到的终端助手没有会话编号，读不了，不列出。
- 工单只记 Orca 会话编号：`OrcaSession` 把会话编号作为模型续接信息（`exportContinuation`），执行器本来就按工单保存续接信息。Reduction 重启后同一工单接着用同一个对话，只发上次回复之后的新消息；对话在 Orca 里已被关掉时改为新开对话并交接。
- 任务栏：桌面「任务」栏的全部任务视图里，属于工单的会话并进工单本身：工单上显示执行者、会话状态和最近一句输出，可以「查看会话」读最近内容。用户自己在 Orca 里开的会话列在「其他编程助手会话」下，只显示状态和最近输出，可以查看，不能发消息、停止或转交。手机暂不显示（`taskView` 对手机只允许 list/read）。
- 没有「在 Orca 里打开」：Orca 1.4.313 的命令行和链接都不能定位到某个对话。`terminal switch` 只认终端标签，`worktree activate` 不能打开 Reduction 登记的 `folder` 类工作区，`orca open` 只打开窗口。
- 主会话没有会话工具：它只读和派单。
- 看不到的会话：Orca 只列出它自己窗格里的助手。在 Windows 终端、VS Code 等 Orca 之外直接运行的 codex/dsh/opencode 不在列表里；Orca 的「会话历史搜索」（`orca search`，默认关闭，只能在 Orca 设置里打开）能搜到它们的记录，本插件暂不接入。WSL 里以终端方式启动的 OpenCode 没有会话编号，不列出。

## 不受沙箱约束

经 Orca 启动的助手在 Reduction 的沙箱之外运行：它能读写工单文件夹以外的地方、运行任意命令，权限由 Orca 和助手自己的设置决定。用户选择这个执行者即接受这一点。Reduction 自己的执行者、删除边界和其他工单的权限不因此改变。

## 故障表现

| 情况 | 用户看到 |
| --- | --- |
| 没装 Orca | 选项不出现；Agent 设置无此项 |
| Orca 没运行 | 选项不出现；已选中的执行者提示「Orca 没有运行。请打开 Orca 后再试」，工单不启动助手 |
| 助手都没登录 | 选项不出现；原因「Orca 里没有已登录的编程助手」 |
| 自己管登录的助手（DeepSeek Harness、OpenCode）没登录 | 选项照常出现；工单失败，附 Orca 或助手的错误说明 |
| 保存了 Orca 没列出的档位或模型 | 保存被拒绝，提示可选的档位或请刷新后重选 |
| 工作区只读 | 工单失败：「这个工单的工作区是只读的」 |
| 助手做完 | 工单以完成结束，助手的最后一条回复作为结果交给调度者和用户 |
| 助手 120 秒无进展 | 工单失败，提示到 Orca 里查看 |
| 助手停下来等人处理 | 工单失败，原因「停下来等人处理」并附助手最后说的话 |
| Orca 返回错误 | 工单失败，附 Orca 的错误说明（不含凭据） |

## 验证

`./gradlew :plugin:model:orca:test` 用假的命令行（`test/fixtures/orca_cli.py`）覆盖（`OrcaSessionsTest` 另覆盖：列出用户自己开的对话和终端（未报到的不列）、只读不写（不发消息、不启动，契约里没有写方法）、目录按提供方编号与读的路由、Orca 未运行时报不可用、续接信息只存会话编号并在重启后接着用同一对话、对话已关闭时改为交接）：列出可用的助手（有键已登录、有键未登录、没有键、只有 Orca 可选账号）、按模型列出选项和缓存、模型和档位的校验与启动参数、新对话首轮的交接与后续消息不重复、原地登记并启动、结果提取、工具步骤进度、结果未知时先核实再按操作编号重试、后续消息发到同一对话、取消、Orca 未运行、助手未登录、静默超时、等人处理与无回复时的失败、会话带 `runsWholeTask` 标记，以及 Windows 参数转义。测试不连接真实 Orca。

结果交回由 `:dev:checks:integration:superagent-runtime:test`（`SuperAgentExecutorTest`、`SuperAgentNativeSessionsTest` 的 wholeTask 用例）和 `:app:desktop-superagent-host:test`（`BetaDispatchIntegrationTest` 的 wholeTask 用例：整单程序的回复结束工单并到达对话；失败按 `failed` 汇报并带原因、不会变成 `waiting`）覆盖。

`:runtime:model:test` 的 `LocalModelCatalogEffortTest` 覆盖档位随配置传到 `open`，以及不收档位的插件照旧打开。

真机核对（Orca 1.4.313）：DeepSeek Harness 和 Windows 版 OpenCode 2.6.4 的 `agent models` 字段（`models[].id/label/isDefault/efforts[].value`）与插件解析一致；两者都能 `--surface chat` 启动并完成一个小任务，`agent read` 的状态变为 `done`。

**未验证**：真实 Orca 上经 Reduction 的整轮执行、取消时 `--now` 的实际效果、含引号和换行的长提示经 `orca.exe` 传递，以及 `folder` 类工作区的选择器格式。
