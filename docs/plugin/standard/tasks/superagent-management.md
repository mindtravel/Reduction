# 工作区管理

当前正在按固定上游重做，尚未完成原生管理等价验收。[固定上游对应表](../../../archive/plugin/standard/tasks/superagent-management-upstream-map.md)保留第一版审阅发现。下方草稿状态机按上游 draftReducer 定义；冲突是编辑状态中的提示，用户可以直接再次保存。

在工作区任务页选择「管理」，可以调整这个工作区的评估、执行、来源和提示词。每个设置块单独保存；暂停不覆盖执行设置。选择模型时展示本机宿主提供的目录，保存后等待宿主校验与读回。界面分别显示「已保存」「等待传入会话」和实际会话绑定的提示词版本。

页面按固定上游的设置块分组。评估包含主动处理模式、超时和模型；执行包含模型、并发数、目录、准备命令和禁用命令；规则与来源使用有标签的字段、规则列表和来源声明的表单。目录和命令只通过管理入口提交。未安装的来源明确标记，未知字段类型保留已有值并说明不能在此编辑。

提示词分为团队段落、内置段落与技能。可以编辑草稿、恢复默认段落、把历史版本载入草稿，并预览主会话或执行器将读到的完整文本。预览不会保存，也不会让当前会话切换版本。内置默认文本变化时保留原覆盖文本与基线，只有用户选择采用新默认或确认保留自己的文本才更新相应基线。

## 读取工作区

```mermaid
stateDiagram-v2
  state "读取中" as Loading
  state "已读当前工作区" as Ready
  state "读取失败" as Failed
  state "工作区身份失效" as Detached
  [*] --> Loading
  Loading --> Ready: MG01 读到当前身份快照
  Loading --> Failed: MG02 读取失败
  Failed --> Ready: MG03 重试读取
  Ready --> Ready: MG04 刷新只读取
  Ready --> Detached: MG05 身份变化
  Detached --> [*]
```

请求与回复都包含 workspaceId 和 workspaceBinding。离开页面、切换个人库或工作区授权变化后，旧请求不能更新新页面。草稿按工作区绑定隔离保存于本次浏览器会话中。

## 设置草稿

```mermaid
stateDiagram-v2
  state "与已保存值一致" as Clean
  state "有未保存修改" as Editing
  state "提交中" as Saving
  state "等待版本读回" as AwaitingRevision
  state "身份失效并保留原草稿" as Detached
  [*] --> Clean
  Clean --> Editing: MD01 编辑字段
  Editing --> Saving: MD02 提交块版本
  Saving --> AwaitingRevision: MD03 收到保存版本
  Saving --> Editing: MD04 保存失败保留输入
  Saving --> Editing: MD05 冲突后读取并合并
  Editing --> Saving: MD06 冲突提示后再次提交
  Editing --> Clean: MD07 放弃冲突草稿
  Editing --> Clean: MD08 放弃修改
  Saving --> Detached: MD09 拒绝旧身份回执
  Editing --> Editing: MD10 合并不相交修改
  Editing --> Editing: MD11 同字段冲突提示
  AwaitingRevision --> Clean: MD12 读回达到保存版本
  AwaitingRevision --> AwaitingRevision: MD13 旧读回继续等待
  Detached --> [*]
```

草稿保留原版本、原值和当前输入。刷新时按原值、本地修改、最新值进行三路合并；对象按字段合并，有 id 或 chatId 的列表按稳定身份合并。冲突保留本地输入并列出冲突字段，保存按钮仍可用。收到保存版本后保留本次提交值，等待同一工作区的读回版本不小于回执，再显示当前已保存值。读取失败时保留已提交内容，不能推导会话已采用。

## 提示词预览

```mermaid
stateDiagram-v2
  state "尚无当前草稿预览" as Idle
  state "正在生成预览" as Loading
  state "预览与草稿一致" as Ready
  [*] --> Idle
  Idle --> Loading: MP01 自动请求草稿预览
  Loading --> Ready: MP02 对应草稿回复
  Loading --> Idle: MP03 离开后丢弃旧回复
  Ready --> Idle: MP04 编辑使预览失效
  Loading --> Idle: MP05 预览失败
```

## 接口与验证

管理模块通过宿主 management 操作访问原生 adapter；客户端不提供 origin。adapter 将管理写入交给现有 RuntimeSettings 和 RuntimePrompts，以 panel 来源执行。核心规则与源权限仍由这些服务处理，界面不自行判定策略或伪造本机目录、模型可用性和会话版本。

管理页使用原生对话框作为独立视图，头部放工作区名称与分组导航，只有内容区滚动。关闭后返回任务页并恢复原入口；不存在多层 sticky 遮挡。暂停沿用上游的确认后提交，仍是独立 pause 操作。读取按上游串行轮询：普通间隔 5 秒，页面隐藏时延长 6 倍；保存要求重启时改为 1 秒观察读取中断与恢复，30 秒后结束快速观察。这里的恢复只证明宿主重新可读，实际提示词版本仍看会话记录。

浏览器回归加载完整应用，经桌面 fetch 与手机桥接边界提供宿主数据；开发阶段的模拟数据与最终原生快照分别标注。覆盖 390 / 1440 宽度、独立块修订、保存失败、同字段冲突、不相交合并、迟到回复、工作区切换、目录缺失、预览过期和实际绑定状态。表单沿用共享纯色背景、实线边框与贴边键盘焦点，原生下拉框不能用自制弹层冒充。
