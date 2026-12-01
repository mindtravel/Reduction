# 工作区设置的保存与同步

用户修改一个设置块时，系统先核对该块的版本和模型、账户配置，再回到当前工作区重新读取其余设置。别人同时保存了另一个块时，两份改动都会保留；同一个块已更新时，旧保存返回冲突。完全相同的保存不产生新版本。暂停有独立版本，不会让并行编辑 executor 的版本失效。

本服务对应固定上游 `8c32a9dc5d72c033816c6a8110b37f40cf94fba4` 的 `app/settings.ts`。实际操作使用 WorkspaceRuntime 的 Store、Engine、SourceRegistry、Effects 和 NativeSessions。模型、账户、命令环境和外部 Source I/O 通过必填宿主端口执行。

## 保存与暂停

```mermaid
stateDiagram-v2
  state "收到设置操作" as Requested
  state "检查配置" as Checking
  state "保持原版本" as Unchanged
  state "设置与通知已提交" as Committed
  state "生效步骤已完成" as Applied
  state "保存后步骤失败" as ApplyFailed
  state "未保存并拒绝" as Rejected
  [*] --> Requested
  Requested --> Checking: SS01 当前调用有效
  Requested --> Rejected: SS02 参数或初始版本无效
  Checking --> Unchanged: SS03 内容未变化
  Checking --> Rejected: SS04 校验或并发拒绝<br/>SS05 事务失败回滚
  Checking --> Committed: SS06 原子提交
  Committed --> Applied: SS07 等待实际生效回执
  Committed --> ApplyFailed: SS08 保存后步骤失败
  Unchanged --> [*]
  Rejected --> [*]
  Applied --> [*]
  ApplyFailed --> [*]
```

SS01/SS04 在控制线程开始、异步检查返回和提交前重核 SettingsInvocation 的取消信号与授权；工作区本身由 runtime.command 核验。SS02/SS04 回读目标块与版本不变。SS03 比较全局和块版本均未增加。SS05 注入真实 SQLite 失败，确认设置、策略影响和 notice 全部回滚。SS06 在同一事务写设置历史与块版本、调用 policyChanged 并入队通知。SS07 等待实际 notice 效果，或按原型返回 restarting/pending 后由宿主延后重启。SS08 明确表示数据库已经提交，例如随后写命令包装失败；不能把它解释为没有保存。

`origin` 必须显式传入 panel、tool 或 sync。tool/sync 不能改变 executor 的 directory、prepare、blockedCommands，也不能改变账户字段。账户字段包含上游 GitHub repository/cli、Feishu cli，以及 SourceSetup 显式声明的本机字段。模型配置变更先调用纯配置预检，失败不写 Store。

策略摘要按原型在 Source 校验后、存储规范化前计算。Source 追加 admission 改变字段顺序时，保存记录中的 policyVersion 可能不同于从规范化当前值重新计算的摘要。固定上游对照用例保留这一行为，既有 Settings schema 不变。

## Source 同步与名称

```mermaid
%%{init: {"state": {"nodeSpacing": 100, "rankSpacing": 100}}}%%
stateDiagram-v2
  state "等待来源操作" as Ready
  state "读取外部来源" as Reading
  state "来源结果已保存" as Synced
  state "等待退避重试" as Retry
  state "重试已停止" as Stopped
  state "来源操作被拒绝" as Rejected
  [*] --> Ready
  Ready --> Reading: SY01 来源能力可用
  Ready --> Rejected: SY02 能力或配置不可用
  Reading --> Synced: SY03 同步或名称成功
  Reading --> Retry: SY04 策略同步失败
  Reading --> Rejected: SY05 名称读取失败
  Retry --> Reading: SY06 定时重试
  Retry --> Stopped: SY07 生命周期结束
  Synced --> [*]
  Rejected --> [*]
  Stopped --> [*]
```

策略同步只对已安装、已启用、setup 已配置且 policySync.ready 的 Source 开放。同步期间 policy 块被更新则拒绝旧结果。内容相同时不保存新版本；失败记录 sync:id 健康状态，并按 1 分钟、2 分钟至最多 1 小时退避，成功清除重试。生命周期结束取消定时器。

Source 的 refreshLabels 回调读取真实名称；服务在成功后保存 source-labels:id，返回按宿主 localeCompare 等价比较器排序的新键对应名称。失败保留原名称表。SY03 回读实际策略、块版本、健康记录或名称表；SY04/SY06 读取真正安排的等待时长及后续 Source 调用；SY07 核对取消后没有额外调用。

## 接线与验证

[RuntimeSettings.kt](../../../../plugin/harness/superagent/runtime/src/superagent/app/RuntimeSettings.kt) 提供同步只读 current/view/block/syncable，以及异步 save/pause/sync/refreshLabels。所有修改调用显式传入 SettingsInvocation(signal, authorize)。工具桥绑定本次 Session scope；管理与内部调用绑定 runtime 生命周期和当前工作区。Origin 不授予调用权限。

RuntimeSettingsHost 必须实现模型预检、setup 状态、账户检查、命令包装更新、延后重启和名称比较。SourceKind 末尾的 policySync、refreshLabels、setup 声明能力；没有实现的能力返回明确错误。pauseSettings 桥返回 CompletionStage，暂停完成前等待真实 notice 投递，不返回伪造的同步成功。

[服务测试](../../../../tests/plugin/harness/superagent/runtime/test/superagent/SuperAgentSettingsServiceTest.kt) 使用真实 SQLite、Engine、SourceRegistry、Effects 和 NativeSessions，外部模型与 Source 端口为明确夹具。验证同块/跨块并发、无变化保存、提交前撤权、原子策略影响、暂停与通知、保存后失败、同步退避和名称持久化。
