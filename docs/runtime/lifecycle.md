# 生命周期

运行机制用同一条生命周期连接插件发现、任务执行、数据提交和资源释放。每个对象都有明确初态、事件、成功与失败去向，以及能区分这些结果的实际证据。

## 插件生命周期

```mermaid
stateDiagram-v2
  direction LR
  state "已发现" as Discovered
  state "已解析" as Resolved
  state "已启用" as Enabled
  state "运行中" as Running
  state "已停用" as Disabled
  state "失败" as Failed
  [*] --> Discovered
  Discovered --> Resolved: 声明有效
  Discovered --> Failed: 声明无效或缺失
  Resolved --> Enabled: 当前设备允许
  Enabled --> Running: 装配完成
  Running --> Disabled: 停用或撤权
  Enabled --> Disabled: 停用
  Disabled --> Enabled: 重新启用
```

- 发现阶段只读取声明，不执行插件代码。
- 解析时核对 ID、版本、能力和依赖；缺失能力显示不可用原因。
- 启用时检查当前设备授权和资源；停用或撤权立即拒绝新调用。
- 运行中的资源退出后才算停用完成；关闭失败保留状态并报告。

## 任务生命周期

任务按“请求、工单、尝试、回执”组织。请求保存原消息和附件；工单是持续身份；尝试是一次派工；回执记录实际结果。

```mermaid
stateDiagram-v2
  direction TB
  state "已保存，待接单" as Saved
  state "已接单" as Accepted
  state "执行中" as Running
  state "等待用户" as Waiting
  state "已交付" as Delivered
  state "已停止" as Stopped
  state "失败" as Failed
  [*] --> Saved
  Saved --> Accepted: 核对通过
  Saved --> Failed: 阻断或配置冲突
  Accepted --> Running: 登记尝试
  Running --> Waiting: 需要决定或授权
  Waiting --> Running: 用户处理
  Running --> Delivered: 结果与回执提交
  Running --> Stopped: 用户停止或撤权
  Running --> Failed: 执行失败
  Failed --> Running: 按原请求重试
```

- 接单前检查提示词、正文、模型、执行器和授权；失败保留阻断回执，不进入规划。
- 接单后保存本次快照：提示词正文及摘要、模型与工具声明版本、交付要求。
- 运行中改配置不影响当前尝试；新尝试登记新配置。
- 停止先写事实，再中止网络和进程；退出未确认时保持阻断。
- 完成以交付回执为准，不以工具开始事件或模型总结为准。

## 数据提交

- 个人库事务提交成功后才对外可见；读取失败或缺少原件时整次回滚。
- 卡片写入、同步合并和交付回执各自有稳定操作身份；重发复用原身份。
- 设置保存将新快照、当前指针和块修订一起提交；失败全部回滚。
- 诊断记录与业务提交分开；业务成功、通知已确认或文件可读不能单独证明整条追踪完整。

## 提示词与设置绑定

- 定义、版本和绑定分开；正文用摘要标识，用户选择由独立绑定持久化。
- 执行尝试保存本次实际采用的提示词和工具声明，恢复时沿用原快照。
- 缺少正式选择或正文未同步时，任务停在待选择或待同步，不用本机默认悄悄替代。
- 提示词或设置变更影响运行中任务时，先按规则暂停或登记新尝试。

## 资源释放

- 会话、HTTP、子进程、后台作业和目录锁分别记录 owner。
- 关闭顺序：停止新工作 → 等待副作用和传输 → 等待子进程退出 → 关闭数据库 → 释放目录锁。
- 关闭失败保留未确认资源，再次停止只重试未完成部分。
- 重启后从已提交记录恢复，重新核对授权；不重复采用已处理输入。
