# SuperAgent 工作区工具适配

Worker 要查看论文、保存分析文件或修改获准卡片时，原生会话把实际工具调用交给本工作区的 `SuperAgentWorkspaceTools`。适配器复用现有文件读取、隔离 Bash、卡片事务和授权校验；它不创建旧工单，也不读取旧任务账本、节点、epoch 或审批状态。

Windows Worker 和子代理调查公开 GitHub 项目时，可以用 `github_repository` 查询仓库和读取有来源的资料。工具沿用 worker 角色、工作区授权、网页搜索开关和 GitHub 插件开关，调用受当前会话取消信号约束。工作区禁用 Shell 后仍可使用获准的研究、阅读与报告工具。工单启动时的 Git 凭据校验使用独立原生进程。

## 调用边界

```mermaid
stateDiagram-v2
  state "收到模型调用" as Requested
  state "授权有效" as Authorized
  state "已有实际回执" as Returned
  state "已拒绝" as Refused
  [*] --> Requested
  Requested --> Authorized: ST01 校验当前权限
  Requested --> Refused: ST02 参数或授权无效
  Authorized --> Returned: ST03 执行并回读
  Authorized --> Refused: ST04 执行失败或已取消
  Returned --> [*]
  Refused --> [*]
```

工具声明来自当前允许的目录。调用前再次核对取消信号、当前 Assignment 授权及工作区绑定；卡片写入还在个人库事务提交前复核。ST02 必须没有文件或卡片变化；ST03 以实际文件/卡片正文、摘要和工具回执为据；Shell 的 ST04 必须等已有进程退出后返回。

### 工具批次准备

```mermaid
stateDiagram-v2
  state "批次已通过协议校验" as Validated
  state "只余本层处理的 submit_reply" as ReplyOnly
  state "下游调用已准备" as Downstream
  state "答复已提交" as Submitted
  state "取消、会话失效或授权变化已拒绝" as Refused
  state "下游调用已执行" as Done
  [*] --> Validated
  Validated --> ReplyOnly: TP01 过滤 submit_reply 后为空，不生成下游工具清单
  Validated --> Downstream: TP02 剩余调用按原序一次交给下游
  ReplyOnly --> Submitted: TP03 本层授权有效并提交答复
  ReplyOnly --> Refused: TP04 取消、会话失效或授权变化
  Downstream --> Done: TP05 逐项执行并保留工具生命周期
  Submitted --> [*]
  Refused --> [*]
  Done --> [*]
```

TP01–TP02 核对空列表不调用下游准备、混合批次只透传剩余调用一次且顺序不变；TP03 在提交前仍检查当前会话与答复授权；TP04 覆盖取消或会话/授权失效时拒绝提交；TP05 由真实工具执行核对协议校验、调用 ID 和结果生命周期。

## 回执工具按任务来源声明

执行者默认保留 `orchestrator_report` 等编排工具；`orchestrator_ack` 只在任务来源真的带回复通道时出现在工具声明里。桌面对话来的任务来源触发器没有 `channel`，这个工具永远不可能成功，所以不声明也不接受硬调用，不返回假成功；带通道的来源照旧提供并发出真实确认。判断读取任务来源触发器的 `channel` 事实，固定引擎不改。

```mermaid
stateDiagram-v2
  state "任务来源已落盘" as Source
  state "声明回执工具" as Offered
  state "不声明回执工具" as Hidden
  [*] --> Source
  Source --> Offered: AK01 来源触发器带回复通道
  Source --> Hidden: AK02 来源触发器没有回复通道
  Offered --> [*]
  Hidden --> [*]
```

| 边 | 能区分结果的证据 |
| --- | --- |
| AK01 | 来源触发器 `channel != null`：声明含 `orchestrator_ack`，调用成功返回 outbox 状态 |
| AK02 | 来源触发器 `channel == null`：声明不含 `orchestrator_ack`，硬调用被拒；没有新增声明机制 |

## 复用的生产组件

- WorkspaceTools 保留初始授权与当前授权的交集，避免运行中扩大权限。WorkspaceCardPolicy 控制卡名、卡片动作、原件路径及工作区绑定。
- ManagedCardOperations 与 CardTool 执行真实卡库事务；正式提示词继续只读。生命周期动作的 operationId 从原生会话 executionId 派生，输入由宿主绑定，模型不能指定。
- WorkspaceReadTool 与 WorkspaceSourcePages 提供目录、文本和 PDF 读取，路径仍经过现有校验。
- WorkspaceBash 和 ReductionCardCli 使用可联网的工单沙箱。SuperAgent 的任务直接挂载获准的真实文件夹，只读附件目录只包含冻结的选定材料及随消息附件，真实路径由 `DSH_SUPERAGENT_INPUT` 给出。同一任务的每条命令共用这个稳定目录（结果里的 `input.path` 也指向它），不再按执行编号生成下一条就读不到的私有输入路径；旧 job 私有目录和未授权来源仍不可读，卡片导入（`card.media`）可消费这个已授权材料路径。宿主核对挂载授权并屏蔽应用自己的路径，草稿目录持久保存产物。Shell 内卡片请求仍走同一工具目录，取消后等待进程退出。

TaskOriginals/WorkspaceShellInputs 复用文件原件冻结与挂载算法。传入快照只含 sources 和 chatAttachments，旧工单状态字段会被拒绝。Runtime 提供工单执行目录，Shell 用真实路径挂载同一个目录。

固定上游先计算 Ticket 的 `Execution.directory`。目录首次使用时，在父目录运行可选的 `executor.prepare`，随后在目标目录创建 Worker 会话。已有目录用于重试和恢复。创建 Git worktree 属于准备命令配置。Reduction 使用同样的 Ticket 目录与准备顺序，并在宿主沙箱中额外挂载已授权项目和消息原件。[上游执行器](https://github.com/deepseek-ai/dsh-superagent-prototype/blob/8c32a9dc5d72c033816c6a8110b37f40cf94fba4/src/executor/dsh.ts#L247-L261) · [Worker 启动](https://github.com/deepseek-ai/dsh-superagent-prototype/blob/8c32a9dc5d72c033816c6a8110b37f40cf94fba4/src/executor/dsh.ts#L432-L441)

## 工作区 Git 准备

启动工单时，Harness 检查已授权工作区根目录的 `.git`，识别普通仓库和 Git worktree 的指针文件。工作区可写且根目录没有 Git 时，Harness 在原目录初始化空仓库。只读工作区的根目录不写入。工单目录若未由准备命令设为 Git 仓库，Harness 在该目录初始化空仓库。初始化不暂存或提交文件。工作区文件列表隐藏 `.git`，普通 Shell 的项目挂载屏蔽其内容。

```mermaid
stateDiagram-v2
  state "工单目录准备完成" as Prepared
  state "工作区 Git 已处理" as Bound
  state "工单 Git 已核验" as Ready
  state "工单准备失败" as Failed
  [*] --> Prepared
  Prepared --> Bound: WG01 识别已有工作区仓库
  Prepared --> Bound: WG02 初始化获准写入的工作区
  Prepared --> Bound: WG03 只读工作区无须写入
  Prepared --> Failed: WG04 授权或 Git 元数据无效
  Bound --> Ready: WG05 核验准备命令留下的工单仓库
  Bound --> Ready: WG06 初始化独立工单仓库并核验
  Bound --> Failed: WG07 工单仓库核验失败
  Ready --> [*]
  Failed --> [*]
```

验收通过实际 Git 元数据、文件是否写入、命令退出回执和 Worker 的工单产物区分各分支。

## 回执和持久化

适配器实现 HarnessTools，输入包括实际 ToolCall、executionId、requestId。原生会话先保存调用意图，再调用工具；适配器将 ToolExecution、实际卡片快照以及返回的图片字节交给必需的 outcome 回调，随后才返回同一份 HarnessToolResult。回调失败向会话传播，不能把未保存的副作用确认成成功。缺回执的副作用不自动重做，由原生会话负责恢复策略。

卡片交付快照使用现有 FrozenCards 保存完整正文和原件，不与旧 ticket JSON 混存。记录包含卡 ID、标题、正文摘要和 packageRevision。工具完成只表明工具结果，不自动把 Ticket 标为 ready 或向用户发消息。

模型侧沿用本机工具名 `read`、`shell`、`card`。宿主为工作区注册后台作业和子 Agent 工具，调用前核对会话、派工和授权。

## 验证

用隔离目录和真实 SQLite 卡库执行读取、创建、替换、移动与重放，读取实际保存结果；校验撤权、只读目录、路径越界、正式提示词写入与已取消调用不会产生副作用。Shell 用原生 sandbox 执行实际脚本并检查输出文件和取消后的进程状态。工具结果 sink 由测试显式记录，既不伪造工具输出，也不替代 NativeSessions 的持久日志。

## Shell 进程退出

同一个 Shell 脚本可以启动多个进程。例如脚本向工作目录写入开始标记，再等待子进程。收到停止请求时，宿主关闭控制通道，Linux 监督进程清理沙箱子进程并发回退出凭据。宿主收到凭据、读完输出且启动器退出后，才确认这次运行的进程树已退出。WSL 启动器的 Windows PID 和沙箱进程的 Linux PID 各自记录。

```mermaid
stateDiagram-v2
  state "等待沙箱启动" as Starting
  state "沙箱已运行" as Running
  state "正在停止" as Stopping
  state "进程树已退出" as Exited
  state "工作进程未创建" as NotStarted
  state "进程状态未确认" as Unknown
  [*] --> Starting
  Starting --> Running: SB01 沙箱执行脚本
  Running --> Exited: SB02 执行完成并清理
  Running --> Stopping: SB03 发出停止请求
  Stopping --> Exited: SB04 收到进程树退出凭据
  Starting --> NotStarted: SB05 助手以保留退出码 125 退出并写结构化准备失败
  Starting --> Unknown: SB06 助手异常退出，无法确认是否启动过
  Running --> Unknown: SB07 助手退出码不是它给出的命令退出码
  Exited --> [*]
  NotStarted --> [*]
  Unknown --> [*]
```

| 边 | 实际证据 |
| --- | --- |
| SB01 | 脚本写入可独立读回的文件；命令的输出从助手的管道读到。 |
| SB02 | 正常完成：助手的退出码等于命令的退出码，输出与命令实际输出一致。显式时限超时：宿主按时钟判定并结束助手，回执标明超时，之后没有晚到的写入。 |
| SB03 | 测试读到脚本写出的启动标记后取消；宿主结束助手。 |
| SB04 | 助手退出即代表进程树已退出（作业对象 / cgroup 保证）。测试独立检查命令记下的进程不再存活、输出已读完、停止后没有晚到的写入。 |
| SB05 | 输入路径未通过检查。助手以保留退出码 125 退出，stderr 末行是 `{"stage":"prepare",…}`；宿主判“未启动”，没有命令进程。 |
| SB06 | 助手异常退出而没有结构化准备失败行时，宿主不能确认是否创建过命令进程（CX12）。 |
| SB07 | 助手退出码不是它给出的命令退出码时，宿主记录“效果未知”（CX12），不冒充成功。 |

这些边由 `dev/checks/platform/windows/HostCommandContract.java` 的 `success`、`nonzero`、`timeout`、`cancel`、`prepare` 用例在 Windows 与 Linux 上从宿主真实代码路径核对；状态机本身见[命令执行](../command-execution.md)。

缺少退出凭据或输出未关闭时，宿主记为退出未确认。调用方必须读到新的退出凭据，才能报告已确认。

## SuperAgent 后台 Shell

执行器用 Shell 生成一份较慢的索引时，前台按模型给的 `timeoutSeconds` 等待，省略时使用默认 35 秒。若命令仍在运行，工具返回作业 ID，同一个沙箱进程继续生成索引。执行器可以用 `job_list` 查看自己的作业，用 `job_output` 读取结果，或用 `job_kill` 请求停止。也可以在发起命令时指定 `run_in_background`，直接取得作业 ID。前台预算包含排队、授权复核和输入准备。预算耗尽时仍在准备的作业继续使用同一个 ID，状态为 running，阶段为 preparing。这个阶段不能证明进程已经启动。只有原生监督进程实际创建后才进入 started。准备期间撤权、取消或真实启动失败均可回读，不能重派同一命令。

2026-12-13 的反例中，两张工单并行，第二个作业约 15 秒后被固定计时器取消，未见启动记录。预期走 SJ10，原实现误报 SJ02。

模型在 Shell 结果里看到 `defaultTimeoutSeconds`（35 秒）。命令本身没有运行时限；`timeoutSeconds` 只决定前台等待多久，不设上限：模型要等多久就等多久，同一个沙箱进程超过前台等待就转为后台作业继续运行。各角色共用同一个默认值。

```mermaid
stateDiagram-v2
  state "等待启动" as Starting
  state "前台运行" as Foreground
  state "后台运行" as Background
  state "正在停止" as Stopping
  state "作业已结束" as Ended
  state "启动失败" as Refused
  [*] --> Starting
  Starting --> Foreground: SJ01 沙箱已启动
  Starting --> Refused: SJ02 启动失败
  Foreground --> Ended: SJ03 前台读回结果
  Foreground --> Background: SJ04 同一进程转入后台
  Background --> Ended: SJ05 回读结果并通知原会话
  Background --> Stopping: SJ06 请求停止
  Stopping --> Ended: SJ07 核验进程树退出
  Background --> Background: SJ08 拒绝其他会话访问
  Stopping --> Stopping: SJ09 退出尚未确认
  state "后台准备" as Preparing
  Starting --> Preparing: SJ10 等待预算耗尽或要求后台
  Preparing --> Background: SJ11 监督进程已创建
  Preparing --> Stopping: SJ12 准备期间取消
  Preparing --> Ended: SJ13 准备失败并保留原因
  Ended --> [*]
  Refused --> [*]
```

| 边 | 实际证据 |
| --- | --- |
| SJ01–SJ03 | 沙箱启动和退出日志、文件与工具返回内容。在前台已确认失败时直接返回原始错误。 |
| SJ04 | 模型调用回执中的 ID、真实启动 PID、前台等待时间和后台仍在运行的证据。 |
| SJ05 | 同一 ID 的退出回执、实际输出，以及工作区会话保存的完成消息。主动等待取走结果时不会再唤醒会话。 |
| SJ06–SJ07 | 停止请求与进程树退出回执按顺序出现。停止后的作业结果可查，没有晚到写入。 |
| SJ08 | 另一个会话用同一 ID 调用读取或停止，实际工具返回拒绝，原作业仍可读取。 |
| SJ09 | 缺少可信退出回执时，作业保持在停止中，工作区关闭也不能报成功。 |
| SJ10–SJ13 | 挡住准备阶段，回读 preparing 和原 ID。放行后核对同一作业只执行一次。取消时不写结果，启动失败时保留错误码。 |

作业归发起它的会话和派工。前台转后台时，卡片调用仍使用发起时的授权范围，宿主继续复核授权和派工。后台作业在需要时占用 Worker 槽位，既有 Executor 负责空闲和交接；任务结束或用户停止时照旧清理。工作区关闭时，宿主确认它拥有的 Shell 进程已退出后才释放运行时。

## Worker 调度子 Agent

例如团队工作区收到一项整理调研资料的任务，Worker 可以让两个子 Agent 分别提取方法和核对数字。每个子 Agent 在独立会话中处理委托，通过同一工作区的原生工具读取资料。各自的结论回到委托它的会话，Worker 据此汇总并向原始对话交付。

```mermaid
stateDiagram-v2
  state "收到委托调用" as Requested
  state "子会话运行" as Running
  state "正在收尾" as Finishing
  state "子会话已释放" as Released
  state "委托已拒绝" as Refused
  [*] --> Requested
  Requested --> Running: SA01 创建会话和保存委托
  Requested --> Refused: SA02 拒绝越权委托
  Running --> Running: SA03 向归属子会话补充消息
  Running --> Finishing: SA04 模型返回或收到停止
  Finishing --> Released: SA05 确认资源释放
  Finishing --> Finishing: SA06 资源退出未确认
  Released --> [*]
  Refused --> [*]
```

SA01 用独立 Session ID、工作区和派工、持久委托与首个模型请求核对。SA02 用当前授权和工具声明、存储中没有新会话核对。SA03 要核对接收会话历史与发送调用 ID。SA04–SA06 要核对模型与 Shell 的真实结束，确认后把结果给原委托会话。不再归原派工的结果不唤醒 Worker。

子 Agent 的 Shell 与其他会话使用同一个默认等待。子会话释放前停止自己拥有的后台 Shell 作业。
