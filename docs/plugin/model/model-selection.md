# 模型选择与请求切换

用户修改角色模型，或工作区保存模型覆盖项后，下一次模型请求使用新配置。已经开始的请求使用它协商时的模型。切换不会重新执行之前的工具，也不会创建另一张工单。

提供方目录、角色配置解析、可用性判断、覆盖项选择和模型资源切换统一属于 plugin/model/support。设置模块负责原有保存、加密与同步事务；目录提供预设，目录外的地址按自定义兼容服务处理；SuperAgent 只决定哪个角色应使用哪份配置。模型模块不依赖 Ticket、Engine 或工作区 Store。

ModelSelections 只用调用方提供的角色配置解析模型，绝不借用其他角色的凭据。公共目录标明只核查本机配置，不把它解释成远端已登录或模型请求已经成功。SelectingModelSession 负责请求边界与资源所有权，只有 ModelBinding 完全一致时才移交提供方的 continuation。

### 角色模型请求

```mermaid
%%{init: {"state": {"nodeSpacing": 100, "rankSpacing": 140}}}%%
stateDiagram-v2
  direction LR
  state "已打开角色模型" as Ready
  state "清理未确认" as Failed
  state "模型已关闭" as Closed
  [*] --> Ready
  Ready --> Ready: MR01 当前请求<br/>MR02 下一请求切换<br/>MR03 拒绝新配置
  Ready --> Failed: MR05 旧模型清理失败
  Failed --> Failed: MR07 新实例清理仍失败
  Failed --> Closed: MR06 完成清理
  Ready --> Closed: MR04 关闭
  Closed --> [*]
```

MR01/MR02 读取实际 ModelLoop 的请求、工具执行次数和模型关闭结果；MR03 验证新配置失败时没有请求发给旧模型。MR05/MR06 检查未投入使用的替代模型也要关闭。MR07 使用两个真实存活的资源线程验证：只关闭其中一个不能报告全部释放，必须保留另一实例直到清理确认。

对应测试位于 [SelectingModelSessionTest](../../../runtime/lifecycle/test/model/SelectingModelSessionTest.kt)，状态验证使用 [verify-model-selection.mjs](../../../dev/checks/plugin/model/verify-model-selection.mjs)，由 runtime/lifecycle 的 check 执行。设置预览和配对路由继续遵循[模型配置与发送路径](../standard/settings/model-resolution.md)，使用同一 ModelProfileResolver。

日志复用 logging/diagnostics 的请求、工具和资源证据；会话历史与采集复用现有会话及日志模块。模型选择不建立另一份会话记录或统计数据库。
