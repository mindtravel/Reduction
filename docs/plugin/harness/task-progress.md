# 收到消息后，任务做到哪一步了

说「帮我检查代码」后，原话会先出现在对话里。只有宿主确认保存，原消息下方才显示「已收到」。开始回复或使用工具后，这个提示自动让位。保存失败时仍可修改草稿。没有任务时不显示「任务执行中」。

打开任务页或问「卡在哪了」，看到的是同一次工具操作、最近时间和结果。比如「任务执行中 · 运行命令 · 等待结果」或「处理卡片 · 参数不符」。命令返回只说明这一步有了结果，不代表工作交付。停止后不显示旧进度。重新打开应用也不会把上次未返回的操作当成正在运行。

## 接收与进度

```mermaid
stateDiagram-v2
  state "本地输入" as Local
  state "收到" as Accepted
  state "已开始回应" as Responding
  state "工具处理中" as Started
  state "最近一步失败（命令未成功 / 无法读取输入目录）" as Failed
  state "最近一步返回" as Returned
  state "没有当前步骤" as Clear
  [*] --> Local
  Local --> Accepted: TP01 宿主确认保存
  Local --> Local: TP02 保存被拒
  Accepted --> Responding: TP03 原消息开始回应
  Responding --> Started: TP04 工具开始
  Started --> Failed: TP05 收到错误
  Failed --> Returned: TP06 重试返回
  Returned --> Clear: TP07 工单结束
  Started --> Clear: TP08 旧会话已退出
  Clear --> [*]
```

TP01–03 回读隔离对话及屏幕，核对保存前无确认、确认不新增消息。TP04–06 比较当前会话的工具回执、页面和主助手收到的步骤。TP07–08 核对结束和重启后没有旧步骤。任务是「任务执行中」时，最近一步失败不把任务判成终局：运行命令失败显示「上一步命令未成功」，输入目录准备失败（结构化 `input_unreadable`）显示「上一步命令无法读取输入目录」，下一次调用开始或最终交付时更新；只有同一轮连续同类实际重试才累加次数。时间是该步骤实际开始或返回的时间。只投影有限的动作和错误类别，不展示工具参数、输出、目录或模型原话。重复次数只统计同一轮连续同类失败。

回归命令为 `node dev/checks/plugin/standard/ui/task-progress.mjs` 和 `./gradlew :app:desktop-superagent-host:test --tests '*TaskProgressTest'`。
