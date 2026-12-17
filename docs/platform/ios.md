# iPhone 和 iPad

## Siri 语音入口

对 Siri 说「问一下 Reduction」，等它问「Reduction 在听，你想让我做什么？」再说「帮我记一条待办，明天下午交报告」。Siri 把听写文字交给手机上已有的助手，按系统的语音反馈设置显示或读出简短答复。打开 Reduction 可以看到原话和完整回复。说「打开 Reduction」仍然由系统打开应用。

如果只看到了应用首页，先等到明确的追问再说内容。Siri 根据整句话选择动作，提到应用名不能保证触发。可以在 iPhone 上固定这句口令。

1. 安装并打开 Apple 的「快捷指令」，在「所有快捷指令」里检查是否已有「问一下 Reduction」。
2. 如未创建，轻点加号，在操作里搜索 Reduction，选择它提供的「问一下 Reduction」。留空「消息」参数，保留这一个操作即可。
3. 将指令命名为「问一下 Reduction」并保存。返回主屏幕，说「嘿 Siri，问一下 Reduction」。

快捷指令已提供消息时直接提交，未提供时由对话动作请求输入。取消追问不会新增对话或待办。

「查看 Reduction 今天的计划」直接读取手机上的计划，报出今天和已过期的未完成事项，不调用模型。两条后台指令都要求本机通过身份验证。锁屏时按系统提示解锁。

```mermaid
stateDiagram-v2
    state "等待指令" as Ready
    state "正在追问" as Prompting
    state "应用首页" as Opened
    state "本轮问题已保存" as Asking
    state "已返回答复" as Replied
    state "本轮停止" as Stopped
    [*] --> Ready
    Ready --> Replied: SIR1 读取本机计划
    Ready --> Stopped: SIR2 拒绝空消息
    Ready --> Asking: SIR3 按接收日期保存问题
    Asking --> Replied: SIR4 保存完整答复并返回语音摘要
    Asking --> Stopped: SIR5 取消正在进行的请求
    Ready --> Stopped: SIR6 拒绝并发请求
    Ready --> Prompting: SIR7 从系统口令进入后台追问
    Prompting --> Replied: SIR8 接收下一句话并返回答复
    Ready --> Opened: SIR9 按打开口令进入应用
    Opened --> [*]
    Replied --> [*]
    Stopped --> [*]
```

SIR1 对照「计划」的分组和完成状态，查询前后记录保持不变。SIR2 和 SIR6 不写入问题。SIR3、SIR4 重新打开资料文件核对消息编号、原文、接收日期与快捷指令返回值。SIR5 核对未保存虚构回复、未继续请求工具，并能接受下一次提问。用 `node dev/checks/platform/ios/siri.mjs 测试日志路径` 核对 Xcode 测试记录，联网用例在已配置助手的测试设备上使用隔离资料目录。

口述问题沿用应用内的 DeepSeek 设置、对话上下文和日期映射。Siri 可以查询资料、新建待办和卡片。修改、删除已有资料和派发电脑任务需要进入应用。Siri 负责听写和朗读，Reduction 不重复录音或播放。网络中断时已写入的内容仍会保留，重新进入应用后按原有机制同步。

在 iOS 27 及以上，Xcode 的 SiriEntryTests 通过 App Intents Testing 调用系统已注册的动作，在后台新建一条待办，用计划指令读回，再回到对话核对原话。调试版的写入测试使用独立缓存目录，不改动个人库或通知日程。

SIR7 至 SIR9 在已启用中文 Siri 并设置上述个人口令的真机上运行。XCUISiriService 将识别后的文字交给 Siri 选择动作。SIR7 检查对话动作进入追问时应用仍在后台。SIR8 继续提交日期问题，检查返回答复时应用仍在后台，回到对话后能看到原话。SIR9 以「打开 Reduction」核对应用进入前台。调试通知不携带问答内容。真人唤醒、听写与声音需单独核实。

## 输入框与键盘

轻点麦克风打开输入框时，顶部导航留在屏幕内，输入框停在键盘上方。收起键盘后，页面恢复原来的高度。键盘未出现或输入框被遮住时，测试会记录窗口、网页和输入框的实际坐标。

KEY1 还要检查键盘下方的原生背景。手写信笺和白色主题使用浅色键盘，黑色主题使用深色键盘。载入或切换皮肤后，原生窗口和网页下方的颜色取自当前输入栏的背景。通过 WebKit 实际载入三个皮肤，核对控制器、网页、滚动视图的底色和界面风格。

```mermaid
stateDiagram-v2
    state "键盘收起" as Rest
    state "键盘和输入框可见" as Typing
    [*] --> Rest
    Rest --> Typing: KEY1 聚焦输入框
    Typing --> Rest: KEY2 收起键盘
```

打开「卡片」后，手机从自己的资料目录读取卡片。旧版的卡片首次打开时获得固定编号，重命名后仍可用原编号打开。编辑期间如果卡片已在别处改过，本次保存会保留草稿，并告知版本冲突。

## 手机卡片保存

```mermaid
stateDiagram-v2
    state "没有卡片" as Empty
    state "可编辑" as Live
    state "已在回收站" as Trash
    [*] --> Empty
    Empty --> Live: IOS1 创建卡片
    Live --> Live: IOS2 保存当前版本
    Live --> Live: IOS3 拒绝旧版本
    Live --> Live: IOS4 重发已保存的请求
    Live --> Trash: IOS5 移入回收站
    Trash --> Live: IOS6 恢复原卡片
    Live --> Live: IOS7 重命名
    Live --> Live: IOS8 拒绝其他资料库的写入
```

每次操作把卡片、回收站和请求回执一起原子写入应用目录。写入失败时保留原文件，界面不确认成功。核对每一步的回执和重新打开资料目录后的实际状态。恢复时核对卡片编号、正文和用途。

## 电脑连接

在电脑面板保存 SSH 地址并连接，在已验证的 SSH 通道中建立个人库配对。手机向已配对的电脑交换卡片、附件、待办和聊天记录。模型配置由设备单独管理。任务页使用同一配对的工作区授权。

```mermaid
stateDiagram-v2
    state "等待连接" as Waiting
    state "已核对个人库" as Paired
    state "已同步" as Synced
    [*] --> Waiting
    Waiting --> Paired: LIB1 验证配对回执
    Paired --> Synced: LIB2 提交并读回资料
    Synced --> Synced: LIB3 再次交换
    Synced --> Synced: LIB4 拒绝不同的个人库
```

手机按版本计算上次成功交换的摘要。传输期间如有本机修改，保留本机内容，下次重试。所有原件校验完成后才更新目录和确认序号。连接、配对或传输失败时不替换本地记录。
