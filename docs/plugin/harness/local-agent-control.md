# 让本机的编程助手接单

你说「让 Claude Code 给当前项目补测试」，Reduction 创建一张工单，把工作目录、目标和验收要求交给本机 Claude Code。你再说「接着桌上 Antigravity 那一条改」，先要看清你指的窗口、项目和会话。如果目标不唯一，就列出候选让你选。找不到原会话时停住，不能悄悄另开一次任务。

## 两种操作，同一张工单

```mermaid
flowchart LR
  A[语音交办] ==> B[当前工作区的工单]
  B ==> C[指定执行者]
  C ==> D[开始新任务]
  C -. 接续已有工作 .-> E[核对项目和会话]
  E -. 不确定 .-> F[请你选择]
  E --> G[继续原会话]
  D ==> H[验收实际结果]
  G --> H
  H ==> I[摘要和卡片]
  classDef done fill:#214a40,color:#fff
  class I done
```

1. **谁派工**。继续使用现有工作区、工单和验收流程。本机编程助手参与执行。首版只给它当前任务，不递归派发 Reduction 工单。
2. **在哪里做**。一个插件提供一个工具组，工具组只暴露实际支持的操作。查可用性、开始、继续、查看进度和停止共用同一任务身份。没有「继续」能力就不显示。列表区分 Windows 与 WSL，同名工具不混用登录状态和目录。
3. **怎么知道做完**。同一会话同一时间只写入一次。发出请求后先记外部会话和运行编号。断线先查原任务，状态未知不重复提交。停止需要原工具确认。完成需要核对原工作目录、变更和测试结果，屏幕上出现一行“完成”不能通过验收。
4. **遇到授权**。原工具的权限提示返回用户，按该次操作确认。拒绝、过期、项目被切换时停止。保留原应用的凭据和权限设置，日志不写提示正文、屏幕内容或令牌。

## 五种入口怎么接

| 用户指令 | 优先验证的入口 | 必须单独验收的事 |
| --- | --- | --- |
| 让 Codex CLI 修改项目 | [Codex App Server](https://developers.openai.com/codex/app-server/) 的本地管道 | 当前运行环境可见的线程、事件、批准、取消和恢复 |
| 继续 Codex 桌面上的任务 | 先用同一用户、同一项目核对线程身份。没有证据时只允许选择具体窗口 | CLI 可列出一个同名会话不能证明桌面同步，也不应重复运行同一线程 |
| 继续 Antigravity 桌面会话 | [官方 ACP 限制](https://antigravity.google/docs/ide/extensions/acp/)说明 CLI 无法加载桌面历史。评估 [Cua Driver](https://github.com/trycua/cua) 读取控件并定位选定窗口 | 每次发送前再核对窗口和项目。切窗、控件不可读或输入框有草稿时停止，保留草稿 |
| 给 Claude Code CLI 派任务 | 优先试 [Claude Agent ACP](https://github.com/agentclientprotocol/claude-agent-acp)，与 [acpx](https://github.com/openclaw/acpx) 组合验证 | 实测授权、流式反馈、取消和断线重连。不能只看进程退出码 |
| 让 dsh 做一件事 | 当前 WSL 安装的 DeepSeek Harness 提供 `dsh --profile headless` | 首先验证单次任务和返回结果。内置 DSH 会话与系统安装的 dsh 分别标注，不能假定能互相续接 |

## 从工单选择命令行助手

你说「用 Codex 检查工单里的代码」。电脑只在事先选定的项目里提供本机助手，工单只能选助手和描述任务。电脑在该工单自己的草稿目录里检查登录，再把任务交给同一个程序。助手的回答只供验收，测试和差异仍需工单核实。你可以停掉工单，已有目录和正式卡库不会被当作助手的写入目录。

```mermaid
stateDiagram-v2
  state "核对工单" as Bound
  state "不提供本机工具" as Hidden
  state "已提供给执行者" as Listed
  state "拒绝本次执行" as Denied
  state "已在工单内检查" as Checked
  state "等待核对产物" as Review
  state "执行未完成" as Failed
  [*] --> Bound
  Bound --> Hidden: LT01 没有匹配授权
  Bound --> Listed: LT02 工单获得本机工具
  Listed --> Denied: LT03 拒绝越界参数或撤权
  Listed --> Checked: LT04 运行环境检查通过
  Listed --> Denied: LT05 账号或环境检查未通过
  Checked --> Review: LT06 工具返回待验收结果
  Checked --> Failed: LT07 工具没有交付
  Hidden --> [*]
  Denied --> [*]
  Review --> [*]
  Failed --> [*]
```

LT01–03 查实际工具列表、保留句柄及启动次数。仅限有当前派工的一级执行者，同时要求工作区允许 Shell 和本机助手，拒绝旧工单的通配授权。LT04–05 查沙箱收到的参数、工作目录和退出证据。Codex 与订阅模型共用同一个 App Server `account/read` 检查，只接受结构化 `account.type=chatgpt`，不再匹配命令输出文本；Claude Code 读取命令的 JSON 结果，dsh 只核对 headless 入口能否启动，账号由该程序执行时自行核对。检查失败不传任务。LT06–07 查返回状态，复用 LA01–09 的进程监督。工单按原工具调用编号保存回执，不自动重发结果未知的调用。

本机默认关闭。给启动桌面程序的进程指定 `REDUCTION_LOCAL_AGENT_PROJECT` 为单个项目名，再指定 `REDUCTION_CODEX_EXE`、`REDUCTION_CLAUDE_EXE` 或 `REDUCTION_DSH_EXE` 中需要的可信程序绝对路径。项目名与订阅模型共用这一处解析。只指定订阅模型不会开启工单工具。允许这个项目里的工单将任务送给所选程序和它配置的服务。两个平台都整盘可读（Linux 根只读），外部程序的扩展和服务也要可信。不要传私密资料。普通工单和本机助手都能联网，写入范围沿用工单原授权。Windows 和 Linux 各用本机安装的程序。能找到程序与已登录分开核对，未登录时不冒充可接单。Codex 的程序查找、命令参数和账号检查由 `plugin/model/codex` 插件提供，工作区工具只按插件接口调用；Claude Code 与 dsh 两项保持原样。

## 实现边界

沿用 [SuperAgent 交付流程](superagent-delivery.md) 和 `WorkerSessions` 的已有职责。把本机执行结果转换成现有的进度、提问、交付和停止回执。显示工具组、登录和连接状态复用插件设置。仅当无法通过现有接口访问选定桌面会话时，才启用受限的窗口操作。桌面控件变化不能触发按固定坐标盲点。

优先在临时仓库里做同一题。复现一个失败测试，修改实现，重跑测试并交回差异。再做拒绝写入、运行中断线、重启后恢复、同时打开两个同名项目和用户切换窗口等反例。比较实际完成率、误投次数、交互等待、后台进程残留和依赖数量，再决定保留哪些开源适配器。

## 本机命令行单次派工

你在手机上指定一个助手，工单先核对它的登录账号和已经授权的独立工作目录。文件只能在这次授权范围内修改。你可以在启动后停止它。只有进程树确实退出才能显示已停止。正常退出后还要由工单核对差异和测试，再决定是否交付。合并和发版仍然要你确认。

```mermaid
stateDiagram-v2
  state "核对本次授权" as Ready
  state "拒绝启动" as Refused
  state "已启动监督进程" as Running
  state "等待验收" as Review
  state "命令失败" as Failed
  state "已停止" as Stopped
  state "退出未确认" as Unknown
  [*] --> Ready
  Ready --> Refused: LA01 账号或目录不符
  Ready --> Running: LA02 收到监督进程编号
  Running --> Review: LA03 正常退出并返回结果
  Running --> Failed: LA04 非零退出
  Running --> Stopped: LA05 取消后确认退出
  Running --> Unknown: LA06 未确认进程树退出
  Running --> Failed: LA07 运行时授权被撤销
  Running --> Failed: LA08 超时并确认退出
  Running --> Unknown: LA09 启动即取消且无退出回执
  Refused --> [*]
  Review --> [*]
  Failed --> [*]
  Stopped --> [*]
  Unknown --> [*]
```

工单提供所选 CLI 的可信绝对路径、用户账号就绪检查、独立目录和实时授权。模型只提供任务文字，不能提交命令、目录、环境变量或权限参数。沿用工作区进程监督和取消信号，仅挂载获准的工单目录，不挂载卡片通道。外部 CLI 使用原有登录和权限策略。工具不在沙箱内、缺少网络或需要重新登录时保持失败，不尝试宿主直跑。Windows 原沙箱可能允许读取更多目录，涉及私密资料时调用方必须先核对读取边界。CLI 任务作为单个进程参数可被本机进程列表看到，不应包含秘密。

LA01 核对没有启动进程，LA02–04 比较实际工作目录、参数、输出和退出码，LA05–09 核对监督回执及进程是否存活。首次复现 LA05 时，启动回调内立刻取消，期望已停止，实际只有进程编号。监督器尚未提交命令就结束，无法提供完整退出回执。单列 LA09 保持结果未知，避免自动重发。运行 `bash gradlew :plugin:tool:workspace:test --tests '*LocalAgentRunnerTest'` 后执行 `node dev/checks/plugin/tool/workspace/local-agent.mjs`。隔离测试使用本地进程夹具，不消耗模型额度。状态图回执由 `node dev/checks/plugin/tool/workspace/local-agent.mjs` 和 `local-agent-tool.mjs` 核对。该模块只负责单次执行，恢复和防重由工单持有，桌面接管与 Codex 订阅模型接入单独验收。
