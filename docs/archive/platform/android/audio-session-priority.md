# Android 音频占用与录音恢复

手机正在监听唤醒词时接到电话，Reduction 应让出冲突的音频资源；通话结束后，只有仍开启的监听才可以重新检查并恢复。用户已经取消录音、松开按键或关闭监听时，电话结束、耳机重新连接和迟到的系统回调都不能再打开那次录音。播放音乐引起的焦点或蓝牙路由变化也按实际受影响的资源处理。

本页是待实现的目标规范。恢复规则暂按“原意图仍有效时自动重检”设计：系统无法提供足够观察时，显示暂停原因并允许用户重试，不承诺所有 Android 版本和设备都能无操作恢复。正常按键录音仍是“松开发送”；抢占本身不等于松手、发送或新的录音请求。

## 为什么需要协调层

当前恢复来源不止一个：[主页面回到前台](../../../../platform/android/src/ui/activity/MainActivity.kt)会在唤醒检测为 deaf 时重启监听；[WakeWordService](../../../../platform/android/src/voice/wake/WakeWordService.kt) 会因恢复命令、服务重建和路由变化启动检测；[VoiceRuntime](../../../../platform/android/src/voice/VoiceRuntime.kt) 在会话退出后恢复唤醒监听。[按键录音](../../../../platform/android/src/voice/PushToTalkSession.kt)失败只结束当前 take，没有“电话结束后重启 PTT”的专门分支。

还有一种情况没有创建新录音：[PcmCapture](../../../../platform/android/src/audio/PcmCapture.kt) 保持读取同一个 AudioRecord，系统在争用期间给它静音，之后恢复输入。[DeafWatch](../../../../platform/android/src/voice/wake/DeafWatch.kt) 目前只报告零帧变化。这些代码入口说明存在多个恢复路径；本次手机上具体走了哪一条，还需要录音代次、AudioRecord 身份、路由和启动事件定位。

增加 Android 音频会话协调器，集中决定 Reduction 的资源申请、让出和恢复。系统仍决定不同应用的录音优先级；协调器只约束本应用的意图和资源，不提升权限、不控制其他应用。

```mermaid
flowchart TB
  Intent[用户操作与仍有效的监听意图] --> Policy[音频会话策略]
  Facts[录音配置 播放焦点 路由 前后台事实] --> Policy
  Policy ==> Coordinator[Android 音频会话协调器]
  Coordinator ==> Input[麦克风与共享预热采集]
  Coordinator --> Output[朗读与提示音]
  Coordinator --> Route[耳机通信路由]
  Input --> Facts
  Output --> Facts
  Route --> Facts
```

## 平台事实与产品规则

本仓支持 API 26 起，当前 targetSdk 与 compileSdk 为 35。AudioFocus 管理播放竞争，不授予麦克风独占权；音乐播放本身也不证明麦克风被占用。Android 10 起，录音可以保持运行却收到系统静音，通话输入优先级由系统决定。[输入共享规则](https://developer.android.com/media/platform/sharing-audio-input#q-behavior) · [通话场景](https://developer.android.com/media/platform/sharing-audio-input#voice_call_ordinary_app)

| 情况 | Reduction 的处理 | 不能据此推断 |
| --- | --- | --- |
| 自身录音收到 policy silenced、有效路由丢失或读取故障 | 阻止对应代次继续向唤醒、VAD、ASR 或 Realtime 输送帧，结束并释放冲突采集，保留可恢复意图 | 全零 PCM 一定是通话；start 成功或 read 为正就一定有可用输入 |
| 外部通话占用相关输入或通信路由 | 让出相关资源，停止争抢或反复设置 SCO/mode | 可以通过更高 AudioFocus 或 VOICE_COMMUNICATION 抢过系统通话 |
| 播放焦点丢失、延迟或申请失败 | 对对应输出 owner 暂停或停止；未实际获准不得开始播放 | 输出焦点变化必然意味着麦克风已丢失或恢复 |
| 音乐导致实际耳机路由冲突 | 使受影响采集进入等待，保留原因；解除后重新核验所选路由 | isMusicActive 能区分外部音乐与本机 TTS |
| 用户取消、松手、关闭监听或销毁会话 | 撤销该意图与代次，释放其资源；迟到事件不得恢复 | 系统后续 GAIN 或设备连接可以创建新用户意图 |

自身朗读使用 USAGE_MEDIA，耳机控制会设置 MODE_IN_COMMUNICATION；不能让这两个全局观察把应用自己判成外部竞争者。输入、输出和通信路由分别记 owner 与实际状态，不用一个全局 busy 布尔量代替。

内部优先关系是：系统约束优先；当前明确的录音请求优先于被动唤醒；同级有效录音保持原 owner，第二个入口收到明确结果。输入与输出不全互斥：已有录音提示音、戴耳机朗读时的唤醒打断仍按明确兼容关系运行。共享预热流可以向获准消费者分发，不能据此创建多个相互竞争的底层 AudioRecord。未来 Realtime 的双向音频使用相同协调入口，不在本次顺带实现 Android Realtime。

## 资源租约状态机

下图描述一个资源租约；协调器可以同时持有相容的输入和输出租约。每个请求有 owner、requestId 和 generation，资源回执另带实际 handle 身份。暂停原因是按来源及代次登记的集合，不能清除一个原因就覆盖其他原因。

```mermaid
stateDiagram-v2
  state "没有活动意图" as Idle
  state "核验并申请资源" as Checking
  state "资源使用中" as Active
  state "正在释放资源" as Releasing
  state "意图有效但等待条件" as Waiting
  state "意图已结束" as Ended
  state "释放未确认" as Unreleased
  [*] --> Idle
  Idle --> Checking: AP01 接受当前用户意图
  Checking --> Active: AP02 当前代次实际取得资源
  Checking --> Waiting: AP03 申请被拒或输入仍受限
  Checking --> Releasing: AP19 申请失败或抢占后清理部分资源
  Active --> Releasing: AP04 观察到相关资源被抢占
  Releasing --> Waiting: AP05 释放确认且意图仍有效
  Waiting --> Checking: AP06 有效解除事件触发受控重检
  Waiting --> Waiting: AP07 其他阻塞或未知条件仍存在
  Active --> Releasing: AP08 用户取消或关闭
  Releasing --> Ended: AP09 释放确认且意图已撤销
  Waiting --> Ended: AP10 等待期间取消或松手
  Checking --> Checking: AP11 忽略过期恢复回调
  Releasing --> Unreleased: AP12 超时或无法证明释放
  Checking --> Releasing: AP13 申请期间意图被撤销
  Active --> Releasing: AP14 正常结束当前录音或播放
  Checking --> Waiting: AP15 前后台或权限条件不允许
  Waiting --> Checking: AP16 用户明确重试并通过预检
  Unreleased --> Ended: AP17 旧资源终于释放且撤销旧意图
  Ended --> Checking: AP18 接受新的独立请求
```

AP02 需要本次申请的真实回执，不能由“准备录音”或调用 start 前的 UI 通知代替。AP03 只用于没有持有资源的拒绝；已产生部分资源时必须先走 AP19，再按 AP12/AP05 的释放规则处理，不能将仍活动的资源藏在 Waiting。AP13 中迟到的成功回调只关闭它自己的 handle，不能关闭新的 owner，也不能交付旧 PCM。

AP11 以新申请等待回执时收到旧回调为例；过期事件在所有阶段都无权改变当前代次。在 Waiting 中收到旧恢复回调时仍保持 AP07 的等待条件，不把它当成 AP06 的有效解除。

AP06 是重新检查和一次受控申请，不是宣布麦克风已经可用。必须同时满足当前意图有效、旧资源释放确认、没有仍生效的已知阻塞、当前启动合法、所选设备仍符合请求；取得新资源后再验证配置和路由。一次失败回到等待，不由自己的失败或释放回调触发无限重开。重复解除事件幂等；没有独立解除观察时，由 AP16 的用户重试触发检查。

旧 recorder 释放后，它的 silenced 事实保留在历史中，对当前资源可用性记为 Unknown，不能永久当作永不解除的活动 blocker，也不能伪造解除事件。仍被独立事实确认的通话、权限或路由阻塞继续禁止申请；若只剩未知的旧事实，用户明确重试通过权限、前台、路由与旧资源释放预检后，可以做一次新代次探测。探测仍受限则释放并等待，不自行循环。

释放 AudioRecord 后，其 active configuration 为 null，不能等待旧实例保证送来的 unsilenced 回调。GAIN、MODE_NORMAL、音乐停止和回到前台只是可能的重检触发，不能直接开麦。API 26–28 没有 isClientSilenced，依据启动/读取错误、路由和生命周期作保守判断，原因不足标为未知。[配置回调](https://developer.android.com/media/platform/sharing-audio-input#configuration-changes) · [AudioRecord](https://developer.android.com/reference/android/media/AudioRecord#getActiveRecordingConfiguration())

target 35 的播放焦点请求需要顶部应用或前台服务；麦克风前台服务还受 while-in-use 权限与后台启动规则约束。服务重建、BOOT_COMPLETED 或已有 RECORD_AUDIO 授权不能自动证明新启动合法。失败应变成可见等待状态，不反复启动服务。[Android 15 焦点规则](https://developer.android.com/about/versions/15/behavior-changes-15#audio-focus) · [麦克风后台限制](https://developer.android.com/develop/background-work/services/fgs/restrictions-bg-start#wiu-restrictions)

## 恢复时保留的用户行为

- 唤醒监听恢复后只回到监听，不创建语音消息或发起模型请求；关闭 wakeWordEnabled 后，sticky 重建和旧 ResumeWake 都不能开麦。
- 当前按键录音遇到抢占时结束该 take 并显示中断；随后松手不得提交被中断或缺失的内容，也不得重新创建 take。下一次明确按下开始新录音。正常未中断的“松开发送”保持。
- 免提正在采集的一轮中断后，不把重开后的音频冒充原轮次；保留会话状态并提示重新说这一轮。若未来要跨中断续同一 take，必须先实现分段归属、提交和取消契约，当前 WavRecorder 的 reset/start 不能代替。
- 朗读已取消或所属回复结束后，不重放旧队列。仍有效的输出能否续播由原输出 owner 的真实队列和播放位置决定，不凭 focus GAIN 重新合成整段。
- 麦克风显式选择与既有 [M01–M08 路由规则](microphone-routing.md) 保持；指定设备断开不能静默换成手机麦克风。

## 模块与接入位置

| 位置 | 职责和必须接入的路径 |
| --- | --- |
| platform/android/src/audio/AudioSessionPolicy.kt | 新增纯策略，处理意图、资源类别、阻塞集合、代次和动作；不调用 Android、不自行读取时钟或启动线程 |
| platform/android/src/audio/AndroidAudioSessionCoordinator.kt | 新增协调器，串行接收事实与申请，执行动作并返回实际资源回执；AppCore 持有一个实例 |
| PcmCapture / AndroidDeviceProviders | 所有内建、外接和注册提供方经过同一申请边界；API29+ 在 start 前注册自身录音回调，过滤 session/generation，记录 silenced、路由、失败和实际释放 |
| WarmHeadsetInput / HeadsetMicController | 管理底层预热采集和通信路由租约；暂停 detector 或 detach 消费者不算底层释放。迟到 route 回调不能在核对代次前打开硬件 |
| WakeWordService / VoiceRuntime / PushToTalkSession / overlay 录音入口 | 提交或撤销明确意图；前台恢复、sticky 重建、权限回调和 ResumeWake 都走协调器，不绕过 gate |
| PcmPlayer / AudioQueue / 提示音 | 核对焦点申请结果，按 owner 处理丢失与队列释放；保留相容的采集与提示音，拒绝旧 token 重新播放 |
| runtime/api/src/audio | 优先沿用 PcmInput 的释放观察；确需增加输入状态契约时用类型化、可选且语义明确的宿主事实，同时保留 Windows 实现兼容 |

不新增电话状态、通话记录、辅助功能或录音特权权限。API31 mode listener 只提供公共模式提示，不能声称识别了所有电话或 VoIP 应用。

## 验收与交付

纯策略测试放 platform/android/test/hardware/audio，宿主接入测试与已有 VoiceMachine、PushToTalkDiagnostics、WakeMicrophone 测试就近。状态图适配器使用 [通用测试套件](../../../../dev/checks/support/model/README.md)，读取本页的完整 AP01–AP19；图解析通过不等于设备行为通过。

| 场景 | 必须检查的实际结果 |
| --- | --- |
| 唤醒监听被抢占，条件解除 | 原意图保留；实际旧采集退出；一次新代次申请；恢复只监听，模型请求数为零 |
| 通话、路由、权限多个阻塞重叠 | 逐个清除后仍有阻塞就不申请；解除顺序不同结果一致 |
| 等待中取消或关闭，之后收到 GAIN、路由和权限成功 | 没有新录音、没有旧音频交付；旧 handle 的迟到成功只清理自身 |
| PTT 正常松手与被抢占后松手 | 正常路径仍只提交一次；中断路径不提交、不续成新 take；新按下得到新身份 |
| 预热耳机采集、多个共享消费者 | 不止检查 detector 停止；读底层 worker、AudioRecord 及 route 释放事实，未释放不得换 owner |
| 本机提示音/TTS 与外部播放 | 不因自身 USAGE_MEDIA 或通信模式自锁；输出焦点失败不播放；相容提示音不误停录音 |
| API26–28、29+、target35 后台拒绝 | 版本分支合法；零 PCM 不伪造通话原因；静音/错误事实被保留；非法后台恢复等待而不循环启动 |
| 指定麦克风拔出、服务重建、资源关闭超时 | 保留既有路由限制；撤销意图不复活；释放未确认保持 AP12 而非伪报结束 |

测试必须包含可延迟的真实适配器回调和资源 port，断言打开次数、关闭确认、帧投递、队列播放及提交次数，不能仅比较状态名称。记录 requestId/generation、事件来源、实际输入设备、申请/释放结果和 AP 边；默认不额外采集原始音频或第三方应用身份。

设备验收覆盖音乐播放/停止、蜂窝或 VoIP 抢占、蓝牙切换与应用前后台，按操作与系统观察分别标注；未执行的真实通话场景明确留为未验证。单元测试不能证明 OEM 音频行为。实现方需同步 Gradle/检查入口、文档冻结清单及来源摘要；交付时给出修改范围、正常路径与上述反例回执，再进行设备验收。
