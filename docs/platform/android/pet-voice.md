# 桌宠说话与截屏

桌宠缩在屏幕右边。把它往左拽出来只是拉出来，不弹任何菜单；同一次触摸里手不松开、停住达到长按时间，就开始录音。拽出来后松手，桌宠留在外面，过一会儿自己缩回去，什么都不触发。

```text
桌宠缩在屏幕右边
   │ 拽出来（只是把它拉出来，不弹任何菜单）
   ▼
 按住 ─▶ 开始录音
   ├─ 直接松手 ─▶ 发送
   ├─ 上滑松手 ─▶ 取消
   ├─ 横滑松手 ─▶ 连同截屏一起发
   └─ 下滑松手 ─▶ 把刚说的话整理成文字，放进剪贴板
 轻点 ─▶ 打字
 双击 ─▶ 打开卡片（保持现状）
```

按住期间桌宠旁显示当前位置对应的去向：发送、取消、附图、整理，每个方向一个标识和一个词。斜向滑动按位移较大的那个轴判定；两个轴一样大时按纵向判定。附图在识别结束后请求系统授权，截取的是授权结束时可见的屏幕；没识别到文字时照样截屏，只发图片。

桌宠从屏幕边被拽出来的那一刻轻震一下；收到录音已开始的通知时再震一下，比拽出稍明显。取消、发送或切换去向提示不再额外震动。

下滑松手后的整理和电脑端智能输入法的整理是同一件事：同一段整理提示词、同一个模型调用入口，遵循 [输入法定稿交付](../../plugin/standard/voice/doubao-realtime.md#输入法定稿交付) 的 IM01–IM04：先显示「整理中…」，整理成功就把整理后的文字放进剪贴板并在桌宠旁显示文字和「已复制」；整理失败或结果空白就把识别原文放进剪贴板并说明用的是原文。识别本身失败时不动剪贴板，只提示失败原因。这一去向不发给主会话，不产生对话消息。整理期间再次按住会开始新一轮，上一轮迟到的整理结果不再写入剪贴板或提示。

## 长按录音

```mermaid
stateDiagram-v2
    state "空闲" as idle
    state "请求录音" as starting
    state "按住说话" as speaking
    state "语音识别" as recognizing
    state "等待截屏授权" as capture
    state "整理中" as tidying
    [*] --> idle
    idle --> starting: PV01 按住
    starting --> idle: PV02 过早松手或启动失败
    starting --> speaking: PV03 收到录音开始
    speaking --> idle: PV04 上滑松手或触摸中断
    speaking --> recognizing: PV05 松手记录去向
    recognizing --> idle: PV06 发送纯语音，或发送/整理时识别失败
    recognizing --> capture: PV07 已选择附图，识别到文字或没有
    recognizing --> tidying: PV15 已选择整理且识别成功
    tidying --> idle: PV16 整理成功
    tidying --> idle: PV17 整理失败或空白
    tidying --> starting: PV18 整理中再次按住，开始新一轮
    starting --> starting: PV19 忽略上一轮迟到的整理结果
    capture --> idle: PV09 收到首帧后提交一次
    capture --> idle: PV10 授权取消、服务启动失败或无有效画面
    speaking --> speaking: PV11 忽略其他会话的通知
    recognizing --> recognizing: PV12 忽略迟到的录音开始或旧转写
    capture --> capture: PV13 忽略旧截屏回调
    speaking --> idle: PV14 录音中断或达到内存上限
```

只有该轮松手后才能接收同一 ID 的转写。麦克风释放不决定发送，取消只作用于该轮 ID。观察录音开始事件、同一会话的转写结果和最终保存的消息。取消时不能提交文本或图片。授权丢失时不降级为单独发送。重复回调和上一轮的结果不允许发给下一轮。

实时字幕每秒只从同一份录音缓冲读取末尾 15 秒，不改变完整录音。松手结束一轮时，完整 WAV 只编码一次，并复用于诊断记录和最终识别；手动录音同样复用同一次编码，设备实际释放回执和松手回调立即返回，诊断音频的哈希与落盘在后台完成后才进入识别。

例如，上一轮的授权拒绝晚于下一轮录音开始时，新录音继续。当前轮在录音开始前松手，直接取消；如果松手后又收到同一轮的开始通知，仍等待识别，不再打开麦克风。录音服务只限制启动等待时间。录音内容按单段 64 MiB PCM 限制，超过时停止并提示，不会自动发送。整理中再次按住时，新录音独立进行，上一轮的整理结果到达后直接忽略。

截屏授权和图片必须属于同一个请求。拒绝授权、无法启动前台服务、画面超时均恢复桌宠并清除待附图文字。旧请求迟到的授权、画面或销毁通知不能消费新请求。提交前先收回令牌，即使提交被拒绝也不重复提交。

## 耳机发起对话

例如用户正在用别的应用听歌，手机在口袋里锁着屏，想问 Reduction 一句话。单击耳机只会暂停音乐：安卓把播放键交给最近出过声的应用。长按耳机或按语音助手键时，系统发出的是“唤起助理”一类的意图，交给用户选定的默认助理，与谁最近出过声无关。

Reduction 在 `MainActivity` 上声明 `ASSIST`、`VOICE_COMMAND` 和 `VOICE_SEARCH_HANDS_FREE`。`ASSIST` 让它出现在系统“默认数字助理”的候选里，不需要实现 `VoiceInteractionService`。三种意图都由 `AssistantEntry` 认出，再交给 `VoiceRuntime.onHeadsetGesture()`，与耳机单击是同一个事件，录音、提示音、录音策略和结束方式都不变。系统在锁屏或熄屏时启动它，界面沿用锁屏显示。

```mermaid
stateDiagram-v2
  state "待命" as Idle
  state "单击归其他应用" as Elsewhere
  state "系统启动 Reduction" as Launched
  state "准备耳机麦克风" as Preparing
  [*] --> Idle
  Idle --> Preparing: HS01 Reduction 最近出过声时单击耳机
  Idle --> Elsewhere: HS02 其他应用最近出过声时单击耳机
  Elsewhere --> [*]
  Idle --> Launched: HS03 长按耳机、语音助手键、长按电源键或主页键，且 Reduction 是默认助理或意图的处理者
  Launched --> Preparing: HS04 认出助理意图，按耳机单击处理
  Launched --> Idle: HS05 不是发起对话的意图，不开麦克风
  Preparing --> [*]
```

HS03 由系统决定意图交给谁。默认助理由用户在“设置 → 应用 → 默认应用 → 数字助理”自己选；设置页“手机麦克风与耳机”里的“设为默认助理”按钮只打开系统页面。部分手机（例如荣耀）自带语音助手以更高优先级接收耳机的 `VOICE_COMMAND`，这时耳机长按是否转给默认助理取决于系统，需要真机确认；长按电源键唤起默认助理不受影响。HS04、HS05 由 `AssistantEntryTest` 核对：三种意图产生的状态和效果与耳机单击完全相同，其他意图不开始录音。

## 录音优先级

在手机插件页选择录音策略。默认音乐优先，音乐播放时用手机录音，耳机手势也遵守。手机麦克风优先始终用内置输入。耳机麦克风优先尝试耳机，连接失败沿用原有回退。策略只保存在这台手机。原来耳机手势可能直接打开通话模式，偏离 MP01。

```mermaid
stateDiagram-v2
  state "收到请求" as Request
  state "保护音乐或指定手机" as Phone
  state "允许耳机且连接成功" as Headset
  state "耳机不可用" as Fallback
  [*] --> Request
  Request --> Phone: MP01 保护音乐或指定手机
  Phone --> [*]
  Request --> Headset: MP02 允许耳机且连接成功
  Headset --> [*]
  Request --> Fallback: MP03 耳机不可用
  Fallback --> [*]
```

验收依据为核对路由选择、模拟设备的打开次数与释放情况。真机还需在播放音乐时检查实际输入和听感。

## 手动录音与后台唤醒

你点麦克风时，先让后台唤醒交出设备。即使耳机正在听歌，也能用手机录音。录音真正关闭后，才按当时的播放状态恢复唤醒。没在运行的唤醒服务不会因此启动。

缺陷 MI01。后台唤醒持有输入时，按住说话直接申请了另一份输入，返回“无法启动录音”。旧录音失败或切换设备后，迟到的设备回执还可能命中新录音的同一编号。

```mermaid
stateDiagram-v2
  state "唤醒占用麦克风" as Wake
  state "手动录音" as Manual
  state "等待设备关闭" as Closing
  state "可再次录音" as Ready
  [*] --> Wake
  Wake --> Manual: MI01 让出后手动录音
  Manual --> Manual: MI02 旧设备回执到达
  Manual --> Closing: MI03 停止或取消
  Closing --> Closing: MI04 释放前第二次申请
  Closing --> Ready: MI05 确认硬件释放
  Ready --> Ready: MI06 启动失败后再次申请
```

读取输入协调器里的实际持有人、录音帧许可和硬件释放回执。MI04 拒绝抢占，不排队复活已拒绝的请求。MI06 关闭失败的那次申请，不允许跳过录音权限检查。音乐播放期间不启用耳机通话模式。蓝牙音质由真机验收，模拟状态不证明耳机音质。

### 在隔离模拟器验证

MI01 的前置步骤也要在 Android 上运行。保存唤醒选项曾调用桌面 JSON 库才有的 `similar`，导致 Android 在保存时抛出 `NoSuchMethodError`。设置与插件回执现在使用同一套规范化比较。

在全新、已授权麦克风的调试模拟器上使用 `./gradlew :platform:android:assembleDebug :platform:android:assembleDebugAndroidTest -PmanualInputSmoke=true`，安装两个调试 APK。运行 `adb shell am instrument -w com.mindtravel.deepseekassistant.debug.test/com.mindtravel.reduction.platform.android.ManualInputInstrumentation`。测试切换唤醒设置并回读，单独录音一次，再用真实音频输入模拟后台监听，连续三次交给手动录音并取回，确认最后没有活跃录音。通过回执包含 `settingsRoundTrip=true`、`manual=true`、`handovers=3` 和 `released=true`。不启动关键词模型，不发送音频。
