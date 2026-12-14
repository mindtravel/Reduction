# iPhone 和 iPad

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
