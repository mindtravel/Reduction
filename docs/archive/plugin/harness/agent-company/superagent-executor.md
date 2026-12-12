# SuperAgent 工作区执行器

一个 Ticket 被接受后，执行器先准备它自己的目录，建立持久 worker 会话，把原请求交进去。用户补充内容沿 Input 送达同一个会话；换派工或重试时，先停止旧后台工作，再让新 Assignment 接手。这里逐项移植固定公开原型 `executor/dsh.ts`，不加入新的 Ticket 状态。

## 启动和投递

```mermaid
%%{init: {"state": {"nodeSpacing": 100, "rankSpacing": 140}}}%%
stateDiagram-v2
  direction LR
  state "派工等待" as Pending
  state "准备和确认" as Preparing
  state "会话已经接收" as Running
  state "等待重试" as Deferred
  state "报告失败" as Failed
  state "过期操作结束" as Obsolete
  [*] --> Pending
  Pending --> Preparing: XE01 取得启动槽
  Preparing --> Running: XE02 确认接收
  Preparing --> Obsolete: XE03 派工已被替换
  Preparing --> Failed: XE04 准备失败
  Preparing --> Deferred: XE05 暂缓或暂时故障
  Deferred --> Preparing: XE06 重试启动
  Running --> Running: XE07 交付补充
  Running --> Obsolete: XE08 丢弃旧回调
  Failed --> [*]
  Obsolete --> [*]
```

XE02 只有会话确认后才调用 `assignmentStarted`；XE07 分别记录 `inputsDelivered` 和会话历史提交后的 `inputsRead`。等待异步目录、来源链接和会话创建后，都重新读取当前工单与派工。过期启动不投递，过期失败不覆盖新派工。

## 停止和空闲

```mermaid
%%{init: {"state": {"nodeSpacing": 100, "rankSpacing": 140}}}%%
stateDiagram-v2
  direction LR
  state "运行中" as Working
  state "观察后台工作" as Background
  state "等待旧资源退出" as Stopping
  state "本轮结束" as Idle
  [*] --> Working
  Working --> Background: XS01 会话空闲
  Working --> Stopping: XS02 请求停止
  Background --> Working: XS03 新轮开始
  Background --> Idle: XS04 后台安静<br/>XS05 交回用户或达到时限
  Stopping --> Idle: XS06 停止确认
  Idle --> [*]
```

后台 shell job 和子 agent 都属于原会话。正常空闲要等待它们结束；交给用户的后台作业不占 worker 槽，结束时静默写入会话，不额外唤醒 worker。上游的 30 分钟后台观察、10 秒退出等待、3 次暂时故障重试保持原值。计时参数只在隔离测试中缩短。

执行器通过必填的 `WorkerSessions`、`WorkerBackground`、`WorkspaceDirectories` 端口访问真实会话、后台资源和原生目录。没有默认成功的实现。核心命令和异步完成回到工作区同一个控制线程；耗时命令不能阻塞它。`stop` 的外部动作在事务提交后才执行，回滚不得误杀 worker。

原生同步工具取消后仍可能在回收子进程。此时即使没有独立后台 job 服务，替换派工也要等 `whenIdle` 的真实返回；`cancel` 发出信号不算退出。目录适配仅删除准备命令失败后留下的空目录，已有文件和非空产物保留。工具模块可以把 `execution.directory/shell` 映射成 `/work`，源工作区映射成 `/workspace`；这种路径映射属于工具适配，不改变 Ticket 的 execution.directory 身份。

`shutdown()` 保留上游最多观察 10 秒的语义。原生资源所有者在发起 shutdown 后另外等待 `whenStopped()`（同 `shutdownQuiescence()`）；这个 Future 不因观察超时而成功，停止失败也不会被吞掉。Runtime 应同时发起会话取消、执行器后台停止、Effects drain 和 Passes stop，避免互相等待；只有真实资源屏障完成后才能释放工作区数据库锁。当前同步工具没有独立 job/subagent 服务；将来接入服务时，还须核验其底层有界 wait 没有把“仍在运行”当成停止确认。

## 验证

测试使用真实 Engine、Store 和 Effects；只控制外部会话确认、目录命令和后台资源。读回 SQLite 核对启动失败、迟到结果、输入交付、重试和重开恢复；使用 Future 栅栏证明旧资源未退出前新派工不会投递。物理进程案例在隔离目录启动进程，核对退出事实后释放栅栏。最终平台接线仍须验证实际模型、工具和授权端口，受控测试不冒充整机任务完成。

2026-12-01 定向编译实际运行 25 项执行器测试与 3 项并发槽测试，全部通过、零跳过；运行时类来源和冻结源码摘要已核验。证据在 `D:/Reduction-review/superagent-executor-20261201/check-5`。`superagentExecutorEvidence` 属性输出 XE01–XE08 和 XS01–XS06 的真实数据库/端口观察，通用状态机套件核对所有 14 条边，并拒绝篡改后的观测。此回执不代表模型、工具或整机工作区已完成集成。
