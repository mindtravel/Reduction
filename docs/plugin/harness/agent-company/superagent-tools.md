# SuperAgent 工作区工具适配

Worker 要查看论文、保存分析文件或修改获准卡片时，原生会话把实际工具调用交给本工作区的 `SuperAgentWorkspaceTools`。适配器复用现有文件读取、隔离 Bash、卡片事务和授权校验；它不创建旧工单，也不读取 ChiefTickets、节点、epoch 或审批状态。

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
- WorkspaceBash 和 ReductionCardCli 使用现有断网 sandbox，/input 只读、/work 持久、/workspace 遵从宿主授权，Shell 内卡片请求仍走同一工具目录。取消通过现有 CancelSignal 终止并等待进程。

TaskOriginals/WorkspaceShellInputs 仅复用文件原件冻结与挂载算法；传入快照只含 sources/chatAttachments，拒绝旧工单状态字段。新执行目录由 Runtime 提供，Shell 的可写工作目录位于其 shell 子目录。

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
  [*] --> Starting
  Starting --> Running: SB01 沙箱执行脚本
  Running --> Exited: SB02 执行完成并清理
  Running --> Stopping: SB03 发出停止请求
  Stopping --> Exited: SB04 收到进程树退出凭据
  Exited --> [*]
```

| 边 | 实际证据 |
| --- | --- |
| SB01 | 脚本写入可独立读回的文件，监督进程日志记录启动。 |
| SB02 | 正常完成和超时均核对 Bash 退出码、实际命令输出、Linux 监督进程凭据和宿主退出日志。正常退出与正在执行的权限检查重叠时，核对检查自然结束且回执成功。超时后还核对没有晚到写入。 |
| SB03 | 测试读到脚本标记后取消，Shell 的宿主日志记下停止请求。 |
| SB04 | 停止回执记录 Linux 监督进程与其子进程编号。测试独立检查 Linux PID 全部退出、日志输出已读完、停止后没有晚到的写入。 |

缺少退出凭据或输出未关闭时，宿主记为退出未确认。调用方必须读到新的退出凭据，才能报告已确认。

## SuperAgent 后台 Shell

执行器用 Shell 生成一份较慢的索引时，前台最多等待 5 秒。若命令仍在运行，工具返回作业 ID，同一个沙箱进程继续生成索引。执行器可以用 `job_list` 查看自己的作业，用 `job_output` 读取结果，或用 `job_kill` 请求停止。也可以在发起命令时指定 `run_in_background`，沙箱就绪后立即返回作业 ID。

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
