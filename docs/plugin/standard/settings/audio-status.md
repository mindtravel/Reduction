# 手机录音与耳机

在手机「设置 → 常规 → 设备」展开「手机麦克风与耳机」。听歌时选择音乐优先，下一次录音会优先使用手机内置麦克风。这里分别显示蓝牙音频设备是否连接、媒体是否正在播放，以及 Reduction 有没有占用麦克风。只有系统能确认这次录音设备时才显示正在使用哪一种麦克风。电脑上从同一位置前往本机麦克风选择，手机状态需在手机查看。

## 设备与策略

```mermaid
stateDiagram-v2
  state "收起" as Closed
  state "已读取" as Open
  state "未连接" as Offline
  state "暂不可用" as Unknown
  state "电脑输入" as Desktop
  [*] --> Closed
  Closed --> Open: AS01 展开手机音频
  Open --> Open: AS02 切换并回读录音策略
  Open --> Offline: AS03 蓝牙断开
  Offline --> Unknown: AS04 设备读取失败
  Unknown --> Open: AS05 设备重连并刷新
  Open --> Closed: AS06 收起后停止刷新
  Closed --> Desktop: AS07 查看本机输入
  Open --> Open: AS08 拒绝保存并恢复选择
  Desktop --> [*]
```

AS01–02 比对手机提供的输入状态、策略和实际设置回执。AS03–05 检查断开及读取失败后不保留旧状态，重连后可重新读取。AS06 检查收起后停止请求。AS07 检查电脑只读取本机输入。AS08 比对保存失败后的选择和提示。

沿用设备插件的选择、持久化与释放流程。录音策略和默认输入选中即生效。耳机麦克风开关仍随常规设置保存。手机音频展开并可见时，使用现有 capabilitySettings 接口的 audioStatus 查询，在设备列表变化时重读选项。状态只读，不启动录音，不申请权限，不把本机动态状态写进个人库。
