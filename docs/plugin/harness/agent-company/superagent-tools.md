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

## 复用的生产组件

- WorkspaceTools 保留初始授权与当前授权的交集，避免运行中扩大权限。WorkspaceCardPolicy 控制卡名、卡片动作、原件路径及工作区绑定。
- ManagedCardOperations 与 CardTool 执行真实卡库事务；正式提示词继续只读。生命周期动作的 operationId 从原生会话 executionId 派生，输入由宿主绑定，模型不能指定。
- WorkspaceReadTool 与 WorkspaceSourcePages 提供目录、文本和 PDF 读取，路径仍经过现有校验。
- WorkspaceBash 和 ReductionCardCli 使用现有断网 sandbox。SuperAgent 的整目录任务直接挂载获准的 `/workspace`，`/input` 只包含冻结的选定材料及随消息附件。选中材料的任务仍从 `/input` 读取冻结版本。宿主核对挂载授权并屏蔽私有路径，`/work` 持久保存产物。Shell 内卡片请求仍走同一工具目录，取消后等待进程退出。

TaskOriginals/WorkspaceShellInputs 复用文件原件冻结与挂载算法。传入快照只含 sources 和 chatAttachments，旧工单状态字段会被拒绝。Runtime 提供工单执行目录，同一个目录在 Shell 内挂载为 `/work`。

固定上游先计算 Ticket 的 `Execution.directory`。目录首次使用时，在父目录运行可选的 `executor.prepare`，随后在目标目录创建 Worker 会话。已有目录用于重试和恢复。创建 Git worktree 属于准备命令配置。Reduction 使用同样的 Ticket 目录与准备顺序，并在宿主沙箱中额外挂载已授权项目和消息原件。[上游执行器](https://github.com/deepseek-ai/dsh-superagent-prototype/blob/8c32a9dc5d72c033816c6a8110b37f40cf94fba4/src/executor/dsh.ts#L247-L261) · [Worker 启动](https://github.com/deepseek-ai/dsh-superagent-prototype/blob/8c32a9dc5d72c033816c6a8110b37f40cf94fba4/src/executor/dsh.ts#L432-L441)

## 工作区 Git 准备

启动工单时，Harness 检查已授权工作区根目录的 `.git`，识别普通仓库和 Git worktree 的指针文件。工作区可写且根目录没有 Git 时，Harness 在原目录初始化空仓库。只读工作区的根目录不写入。工单目录若未由准备命令设为 Git 仓库，Harness 在该目录初始化空仓库。初始化不暂存或提交文件。工作区文件列表隐藏 `.git`，普通 Shell 的项目挂载屏蔽其内容。

没有 Git 时，工单不因目录校验而无法启动。应用自有数据目录下的执行目录直接开始工作，不初始化也不校验仓库；Worker Shell 不提供 `git`，PATH 和系统 Git 路径都指向一个只输出“Git 未安装”的拒绝程序，任何调用 Git 的受限命令都得到这一条普通工具错误。已授权目录的既有仓库在未安装 Git 时不会运行 Git 校验；依赖 Git 的准备命令明确失败，Worker 的 Git 调用也被拒绝，因此本机 Git 凭据不会被读取，工单的其余工作仍可继续。安装 Git 后回到上面的状态机，行为与原来一致。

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
  Starting --> NotStarted: SB05 监督器确认未创建工作进程
  Starting --> Unknown: SB06 启动阶段缺少凭据
  Running --> Unknown: SB07 启动后缺少退出凭据
  Exited --> [*]
  NotStarted --> [*]
  Unknown --> [*]
```

| 边 | 实际证据 |
| --- | --- |
| SB01 | 脚本写入可独立读回的文件，监督进程日志记录启动。 |
| SB02 | 正常完成和超时均核对 Bash 退出码、实际命令输出、Linux 监督进程凭据和宿主退出日志。正常退出与正在执行的权限检查重叠时，核对检查自然结束且回执成功。超时后还核对没有晚到写入。 |
| SB03 | 测试读到脚本标记后取消，Shell 的宿主日志记下停止请求。 |
| SB04 | 停止回执记录 Linux 监督进程与其子进程编号。测试独立检查 Linux PID 全部退出、日志输出已读完、停止后没有晚到的写入。 |
| SB05 | 输入路径未通过检查。宿主收到本次令牌对应的 NOT_STARTED 帧，独立记录确认监督器尚未调用启动工作进程的 Popen。 |
| SB06 | 同一失败、同一退出码 125，丢失 NOT_STARTED 帧后，宿主不能确认是否创建过工作进程。 |
| SB07 | 工作目录中出现执行标记，宿主也收到 READY。测试观察者保留真实 EXIT 帧但不向宿主转发，宿主必须记录退出未确认。 |

缺少退出凭据或输出未关闭时，宿主记为退出未确认。调用方必须读到新的退出凭据，才能报告已确认。

## SuperAgent 后台 Shell

执行器用 Shell 生成一份较慢的索引时，前台最多等待 5 秒。若命令仍在运行，工具返回作业 ID，同一个沙箱进程继续生成索引。执行器可以用 `job_list` 查看自己的作业，用 `job_output` 读取结果，或用 `job_kill` 请求停止。也可以在发起命令时指定 `run_in_background`，沙箱就绪后立即返回作业 ID。

模型在 Shell 结果里看到的 `maximumTimeoutSeconds` 就是宿主实际接受的 `timeoutSeconds` 上限：Orchestrator 和 Worker 为 30 秒，子 Agent 为 60 秒。省略时默认按前台等待时长（30 秒上限的会话为 5 秒，子 Agent 为 60 秒）。这个上限不是命令最多能跑多久：同一个沙箱进程超过前台等待就转为后台作业，仍可按沙箱自己的运行上限继续执行。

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
  Ended --> [*]
  Refused --> [*]
```

| 边 | 实际证据 |
| --- | --- |
| SJ01–SJ03 | 沙箱启动和退出日志、文件与工具返回内容。启动失败没有后台 ID。 |
| SJ04 | 模型调用回执中的 ID、真实启动 PID、前台等待时间和后台仍在运行的证据。 |
| SJ05 | 同一 ID 的退出回执、实际输出，以及工作区会话保存的完成消息。主动等待取走结果时不会再唤醒会话。 |
| SJ06–SJ07 | 停止请求与进程树退出回执按顺序出现。停止后的作业结果可查，没有晚到写入。 |
| SJ08 | 另一个会话用同一 ID 调用读取或停止，实际工具返回拒绝，原作业仍可读取。 |
| SJ09 | 缺少可信退出回执时，作业保持在停止中，工作区关闭也不能报成功。 |

作业归发起它的会话和派工。前台转后台时，卡片调用仍使用发起时的授权范围，宿主继续复核授权和派工。后台作业在需要时占用 Worker 槽位，既有 Executor 负责空闲、交接和 30 分钟后的清理规则。工作区关闭时，宿主确认它拥有的 Shell 进程已退出后才释放运行时。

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

子 Agent 的 Shell 沿用上游 standard 会话的 60 秒前台等待。子会话释放前停止自己拥有的后台 Shell 作业。
