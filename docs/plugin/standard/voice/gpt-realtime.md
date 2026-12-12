# GPT Realtime 语音接入需求

> 本页的 Realtime 指 OpenAI 的“整通电话”：远端模型直接听、想、答，入口是对话顶部的语音模型选择器。语音设置里的「实时语音」是另一条独立链路（豆包实时听写 + 逐句朗读，助手仍是本机的对话模型），两条各用各的地址和凭据，互不切换，详见 [豆包实时语音](doubao-realtime.md)。

在 Windows 的语音设置中明确开启 Realtime 后，用户仍通过现有入口按住说话或开始录音，再松开或点击结束提交；GPT Realtime 直接听取音频并生成语音回答。用户取消录音时不提交，打断回答时立即停播。需要读卡或操作工作区时，工具继续由 Reduction 当前授权的工具流程执行，结果回到同一个 Realtime 会话。

Windows 实验入口位于对话顶部的语音模型选择器。默认「普通语音」沿用 ASR、当前对话模型和 TTS。选择「GPT Realtime」会打开双向语音会话，连接成功后长按原麦克风按钮说话，松手提交。按住开始下一轮可以打断当前播放。切回普通语音后，下一次录音使用常规链路。

Windows 在服务设置中保存实时语音端点与独立 OpenAI 凭据后，在语音模型菜单选择 GPT Realtime。当前适配器使用 gpt-realtime。更新或清除连接配置后，需要重新选择会话。Android 继续使用普通 ASR 和 TTS。

顶部选项由 `RealtimeVoiceCatalog` 提供。每个 `RealtimeVoiceBinding` 用提供方和模型两个字段标识，并创建实现 `RealtimeVoiceSession` 的会话。采集租约、提交、取消和 UI 只操作这组公共接口。OpenAI 的 WebSocket 事件与鉴权由其适配器处理。接入 Google 等服务时注册自己的适配器，按该服务的音频格式、会话恢复和打断规则做协议测试。现有自动化观测来自本地测试，公网鉴权、真实麦克风与实际听感需要使用者在目标机器验证。

工具和凭据同时遵守[统一工具授权](../../../archive/plugin/harness/tool-access.md)与[独立服务配置](../../../archive/plugin/model/service-capabilities.md)。Realtime 使用独立服务绑定，不借用模型、搜索、ASR 或 TTS 的密钥。宿主从音频 turn 和当前授权签发 ToolAccessContext；远端 function call 的 role、workspace 或旧 call ID 不能替代该身份。普通 Registry、完整 response 校验、上下文失效及实际副作用回执必须一同接通，不能仅把 provider 回调接到裸工具函数后宣称授权完成。

## 模块责任与实施范围

```mermaid
flowchart TB
  User[现有录音与结束入口] --> Host[Windows 采集所有者]
  Host --> Voice[语音会话控制器]
  Voice <--> Provider[GPT Realtime provider]
  Provider --> Output[现有播放所有者与实际播放时钟]
  Provider --> Calls[完整响应中的工具调用]
  Calls --> Harness[现有 Harness 校验与授权工具]
  Harness --> Provider
  Voice --> History[同源对话提交与持久化回执]
```

下面“建议归属”表示实现责任，未出现的文件和接口尚待实现；不能据此宣称已有生产入口。

| 责任 | 当前生产入口 | 建议归属与要求 |
| --- | --- | --- |
| 语音会话与模式选择 | [SpeechController](../../../../plugin/standard/voice/src/SpeechController.kt)、[ReplyStreamer](../../../../plugin/standard/voice/src/ReplyStreamer.kt)、[AudioGateway](../../../../runtime/api/src/audio/AudioGateway.kt) | `plugin/standard/voice` 拥有 Realtime provider/session 的生命周期、手动轮次、播放和转写关联；保留旧 ASR/TTS 模式。现有整 WAV/整段 TTS API 不冒充双向流式接口。 |
| 共享类型边界 | [MicrophoneCapture](../../../../runtime/api/src/audio/MicrophoneCapture.kt)、[SpeechOutput](../../../../runtime/api/src/audio/SpeechOutput.kt)、[ModelSession](../../../../runtime/api/src/model/ModelSession.kt) | `runtime/api` 只放宿主无关的音频格式、会话身份、帧、事件和端口契约；协议 JSON、平台类与凭据存储不泄漏到上层。具体签名由契约测试冻结。 |
| OpenAI 协议适配 | [现有模型适配模块](../../../../plugin/model/support/build.gradle.kts)、[ModelTransport](../../../../runtime/api/src/model/ModelTransport.kt) | `plugin/model/support` 负责 GA WebSocket 编解码、连接 epoch、response/item/call 关联与错误映射；由语音模块装配。持续连接不硬塞进现有一次请求、一次最终返回的 `ModelTransport`。 |
| Windows 采集 | [CaptureCoordinator](../../../../plugin/device/desktop-capture/src/CaptureCoordinator.kt)、[ProcessCaptureRecording](../../../../plugin/device/desktop-capture/src/ProcessCaptureRecording.kt)、[WindowsPcm](../../../../platform/windows/src/WindowsPcm.kt) | `platform/desktop-common/src/capture` 在现有 owner/epoch/租约和设备互斥下提供持续帧；保留父进程管道断开即退出、取消不提交及资源退出证明。不能另开一个不受协调器管理的麦克风。 |
| Windows 输出 | [SystemAudio](../../../../plugin/device/desktop-capture/src/SystemAudio.kt)、[PageSpeech](../../../../app/desktop-host/src/capture/PageSpeech.kt) | 复用播放 token 与取消语义，补足原生实际已播放帧回执。现在 `SystemAudio` 的时长估算不能用于精确截断。 |
| 工具与工作区授权 | [Desktop](../../../../app/desktop-host/src/host/Desktop.kt) 的 `capabilities/assistantToolBinding`、[AssistantToolBinding](../../../../app/desktop-host/src/host/tools/AssistantToolBinding.kt)、[ChatSession](../../../../runtime/chat/src/ChatSession.kt)、[ModelLoop](../../../../runtime/lifecycle/src/loop/ModelLoop.kt) | 复用同源能力快照、工具声明、工作区守卫、逐次授权、参数校验、取消、调用身份和回执。provider 不得到工具执行器；不另建一套工具列表或直接调用 shell。 |
| 对话记账与展示 | [Conversation](../../../../plugin/standard/chat/src/conversation/Conversation.kt)、[ChatController](../../../../plugin/standard/chat/src/conversation/ChatController.kt) | 提取同源的语音 turn 入口，沿用 generation、提交去重和保存失败语义。`submitVoice` 会启动普通 Assistant，不能当作仅保存 Realtime 转写的入口。 |
| 设置与凭据 | [AppSettings](../../../../runtime/config/src/AppSettings.kt)、[LibrarySettings](../../../../plugin/standard/settings/src/LibrarySettings.kt)、[SettingsEdit](../../../../plugin/standard/settings/src/SettingsEdit.kt) | 独立 Realtime provider 配置和本机加密 key；模式切换、并发编辑、配置校验与日志脱敏一起验收。不得借用 DeepSeek 语音 key、CLI 登录或配对宿主凭据。 |
| Android 兼容 | [AppCore](../../../../platform/android/src/app/AppCore.kt)、[PcmCapture](../../../../platform/android/src/audio/PcmCapture.kt)、[AudioQueue](../../../../platform/android/src/audio/AudioQueue.kt) | 现有 16 kHz 输入与 24 kHz 输出边界保持兼容；本轮不增加 Android Realtime UI 或生产接线。 |

共享 typed ports 至少表达：当前会话与连接 epoch、输入 turn 与明确 commit/cancel、带采样率和序号的 PCM 帧、response/item/content 身份、实际播放帧、完整工具请求和带 call ID 的结果、持久化提交回执、实际关闭结果。网络重试、关闭和迟到回调都必须能从这些类型区分。公开身份不得含 key；凭据只在宿主绑定 provider 时读取。端口契约与测试入口在本页末尾对齐，不能为了编译测试而加入返回固定成功值的生产桩。

依赖方向必须保持为宿主/组装层向语音模块注入能力：纯 port 可位于 `runtime/api` 或语音模块自身，`plugin/standard/voice` 不反向依赖桌面宿主或 `ChatController`。一种可行的窄适配是 `RealtimeModelSession` 加 audio side port，继续让 `ModelLoop` 成为唯一工具循环；实现方也可按现有依赖采用同源抽取，但必须保留完整 response 校验、逐次授权和真实历史回执，不能只调用裸 `ToolRegistry.execute`。

## 设置和用户操作

旧模式是默认值。Realtime 模式必须显式选择，并配置独立的本机加密 API key；未配置或配置无效时，在打开麦克风和发送网络请求前明确报错。设置持久化仍走现有个人库与并发编辑回执；Realtime key 不写入可同步偏好、日志、截图、URL、源码或测试证据。现有普通助手和主管的模型配置不被改写。

开启 Realtime 只准备连接，不等于开始监听。握手完成后还要等当前 epoch 的 `session.updated` 确认手动轮次与 PCM 配置生效，才能显示就绪。用户开始录音后才取得采集 owner 并发送帧；结束操作先冻结该次录音，再且仅再发送一次 commit。取消录音不发送 commit、不创建回答。重复结束、断线重试或 UI 重送不能重复提交输入。

普通取消录音或打断回答只结束当前 turn，确认清理后回到就绪并保留同一 Realtime 连接。未提交的录音取消要清理远端输入 buffer 并释放本地 capture；已提交的输入保留其真实提交/取消事实，不能假称它被撤回，也不能因迟到确认再创建回答。

切回旧模式、关闭所属窗口、会话 owner 失效、更换 key 或使当前授权失效时，才关闭整个会话；正常结束录音时释放 capture 不等于会话 owner 失效。只有连接、采集进程、播放队列及关联工作实际退出回执到齐，才能报告已关闭；下一次打开使用新 epoch。不能因迟到的就绪、音频、转写、工具完成或旧 UI 消息重新开麦、恢复播放或保存新答复。

## 冻结的 GA 协议

OpenAI 适配器按所选模型构造 `wss://api.openai.com/v1/realtime?model=…`，使用 `Authorization: Bearer ...`。协议测试固定使用 `gpt-realtime-2.1`；实验宿主也可通过上述模型配置选用它。更换模型时新建会话。[GPT Realtime](https://developers.openai.com/api/docs/models/gpt-realtime) · [GPT Realtime 2.1](https://developers.openai.com/api/docs/models/gpt-realtime-2.1) · [WebSocket 接入](https://developers.openai.com/api/docs/guides/voice-websockets?api=realtime)

应用发送的关键配置如下；工具声明由当前授权快照提供，示例中的空数组只表示配置形状，不是最终工具列表。正式提示词沿用用户定稿流程，不在实现时改写现有正式卡片。

```json
{
  "type": "session.update",
  "session": {
    "type": "realtime",
    "output_modalities": ["audio"],
    "audio": {
      "input": {
        "format": {"type": "audio/pcm", "rate": 24000},
        "turn_detection": null
      },
      "output": {
        "format": {"type": "audio/pcm", "rate": 24000},
        "voice": "marin"
      }
    },
    "tools": [],
    "tool_choice": "auto"
  }
}
```

输入通过 `input_audio_buffer.append` 连续发送 raw PCM 的 base64；结束时 `input_audio_buffer.commit`，收到本次输入提交确认后再 `response.create`。commit 自身不创建回答。首版关闭自动 turn detection，不把服务默认 VAD 当成本地用户提交。输出使用 `response.output_audio.delta/done` 和 `response.output_audio_transcript.delta/done`，按 response ID、item ID、content index 关联。`output_modalities` 不同时填写 audio 与 text。参见 [客户端事件](https://developers.openai.com/api/reference/resources/realtime/client-events)、[服务端事件](https://developers.openai.com/api/reference/resources/realtime/server-events)、[实时对话](https://developers.openai.com/api/docs/guides/realtime-conversations)。

输入转写是可选的展示/记账信息，可能晚于回答；它不是 Realtime 理解音频所必需的输入，也不得再次喂给普通 Assistant。若转写未开启、缺失或迟到，历史应保留真实的音频 turn 身份与明确的转写状态，不能伪造用户原话。迟到转写只能补充其原 turn，不新建回答。工具调用所属 origin 应使用音频提交身份，不能等待可选 ASR 才建立授权来源。

## 流式音频和打断

线上格式是 **24 kHz、单声道、有符号 16 bit little-endian PCM，无 WAV 头**。现有采集输出 16 kHz，适配器必须有状态地重采样到 24 kHz：跨分块保存相位与必要样本，分块结果应与同一输入整段处理一致，不重复、不丢样本。不能只改采样率声明，也不能逐块独立重采样。原始录音归档继续按真实格式保存。

发送和播放均使用有界队列。首帧要在用户结束录音前发出，首段回复音频要在整段回答完成前开始交给播放器；用本地假服务的阻塞点与设备回执证明这两个条件。不得把整段音频缓存到结束后才发送或播放，并将其称为 streaming。

打断时先立即停播并清理本地待播音频，再对仍活跃的 response 发送 `response.cancel`。基于该 item **实际已播放帧**计算 `audio_end_ms`，发送 `conversation.item.truncate`，字段为 `item_id`、`content_index`、`audio_end_ms`。接收帧数、写入播放器字节数、队列长度、墙钟估算都不能替代实际播放位置。WebSocket 不使用 WebRTC/SIP 专用的 `output_audio_buffer.clear`。没有活跃 response 时的 cancel 错误可按相关身份处理，不能误取消新回答。[中断与截断协议](https://developers.openai.com/api/docs/guides/realtime-conversations)

实际播放位置可在立即停止使 token 失效前取一致快照，也可由原子停止回执返回；不能要求 token 已失效后才读取而丢失位置。获取位置不能拖延停播。未知位置进入 RT39 并关闭会话，不能只记一条日志后继续旧上下文。

当前原生 Windows 播放进程没有向宿主报告实际播放帧，**补足这一回执是首版接线要求，不是可跳过的优化**。普通打断在确认本地停止和对应 item 的 truncate 回执后回到就绪，保留 socket 和已截断的会话上下文。若不能确认播放位置、停止或远端截断，应结束旧会话并明确报告恢复范围，不能发送猜测的 truncate 时间或假称连续上下文已修复。尚无可截断音频 item 时须按真实事实记录，不伪造 item。`response.done`、`output_audio.done`、队列写入完成和实际播完分别记录。

## 工具执行和历史保存

Realtime 直接负责这次回答。工具请求必须等待完整参数、完整 item 和成功完成的 response，再经现有声明/JSON schema/call ID 校验及当前授权检查执行。`response.function_call_arguments.done` 也可能出现在取消或不完整响应中，单独看到它绝不能执行工具。未知工具、重复 call ID、参数残缺、跨 epoch 调用、已撤销的工作区或插件权限均无副作用。

执行仍沿用 `HarnessTools`、`ModelResponseCollector`、`ModelLoop` 与宿主能力装配的同源逻辑，保留 model call ID、执行 ID、request ID、origin、工作区 scope、诊断和持久化回执。provider 不持有工具执行权限。实现可以做窄适配或抽取共享 port，但不能复制一套较弱的授权分支，也不能省略每次执行前的取消和撤权检查。

工具输出通过 `conversation.item.create` 创建 `type: "function_call_output"`，携带原 `call_id` 和字符串 `output`，然后 `response.create` 让同一 Realtime 会话继续。执行结果不回送普通 Assistant，不把同一结果再次派发。失败结果、等待主管通知和已经产生但无法确认的副作用分别保留事实；重连不盲目重放工具执行。

对话历史复用现有提交去重、generation、清空与保存失败逻辑。需从现有实现提取可接受外部语音 turn 的窄入口；不要调用会启动普通模型的 `Conversation.submitVoice` 来“仅保存转写”。用户输入、模型转写、已完成文本、被打断文本、音频身份和工具回执分别可追溯。最终回答未保存成功时不能显示“完成”；转写或响应重送不能生成第二条用户输入或第二个回复。

输出接入现有播放所有权与 UI 生命周期，但不再调用普通 `ReplyStreamer`/`TtsSynthesizer` 生成相同回答。验收必须给普通 Assistant 推理入口和普通 TTS 入口装计数探针，证明 Realtime 对话期间二者调用数都是零；原模式的原有流程仍可正常工作。

## 实时语音会话状态机

这是契约测试读取的 canonical 图，编号与中文动作标题固定。一次图轨迹是一个显式开启的会话；普通取消或打断回到就绪，完整关闭才回到旧模式。图中的“失败”不是资源已释放，须继续经过关闭回执。正常路径逐项观察实际发送、持久化或设备回执；图解析成功不等于行为覆盖通过。

完整图包含成功路径和全部反例，展开后可横向滚动；日常操作按下表阅读。取消当前轮次保留连接，关闭会话才退出 Realtime。

| 常见操作 | 经过的状态 | 终点 |
| --- | --- | --- |
| 开启后说一句话 | 就绪 → 采集 → 提交 → 回答 → 等待播完 | 返回就绪，可继续下一句。 |
| 需要工具 | 回答 → 完整工具请求 → 授权执行 → 同一会话继续回答 | 保存后等待实际播完。 |
| 取消未提交录音 | 采集 → 取消当前输入 → 清理确认 | 返回就绪，未 commit，连接保留。 |
| 打断正在说的回答 | 回答或余音 → 停止当前回答 → 本地停止与远端截断确认 | 返回就绪，已听到的上下文保留。 |
| 关闭、切旧模式或无法安全恢复 | 当前状态 → 关闭资源 → 退出回执 | 回到旧模式，下一次须显式开启。 |

<details>
<summary>展开完整 RT01–RT42 验收图（可横向滚动）</summary>

```mermaid
%%{init: {"layout":"dagre","state":{"nodeSpacing":100,"rankSpacing":100,"useMaxWidth":false}}}%%
stateDiagram-v2
  direction TB
  state "旧模式或已关闭" as Off
  state "正在连接并配置" as Connecting
  state "已就绪且未监听" as Ready
  state "正在采集与上传" as Capturing
  state "等待输入提交确认" as Committing
  state "正在生成或播放回答" as Responding
  state "等待授权工具执行" as ToolReady
  state "回答已保存等待播完" as Draining
  state "正在取消当前输入" as Cancelling
  state "正在停止当前回答" as Interrupting
  state "正在关闭资源" as Stopping
  state "失败待清理" as Failed
  [*] --> Off
  Off --> Connecting: RT01 开启并通过配置校验<br/>RT23 释放后显式重新开启
  Off --> Off: RT02 配置无效拒绝开启<br/>RT31 关闭后事件不复活
  Connecting --> Ready: RT03 配置回显确认
  Ready --> Capturing: RT05 用户开始录音
  Capturing --> Capturing: RT06 上传当前采集帧
  Capturing --> Committing: RT07 用户结束并提交
  Committing --> Responding: RT08 输入提交确认后请求回答
  Responding --> Responding: RT09 接收当前回答音频与转写<br/>RT32 旧回答事件被隔离
  Responding --> ToolReady: RT10 完整回答给出待执行工具
  ToolReady --> Responding: RT11 授权执行并回送工具结果
  Responding --> Draining: RT13 完整回答已保存并等待播完
  Draining --> Ready: RT14 实际播放完成
  Connecting --> Failed: RT04 连接鉴权或配置失败
  Ready --> Failed: RT24 空闲连接或设备失败
  Capturing --> Failed: RT25 采集中设备或传输失败
  Committing --> Failed: RT26 提交失败或超时
  Responding --> Failed: RT27 响应协议或保存失败
  ToolReady --> Failed: RT12 工具无效或授权已撤销<br/>RT33 工具执行结果无法确认
  Draining --> Failed: RT28 播放失败
  Capturing --> Cancelling: RT15 用户取消录音<br/>RT42 无音频结束不提交
  Committing --> Cancelling: RT16 用户取消已提交输入
  Responding --> Interrupting: RT17 用户打断回答
  ToolReady --> Interrupting: RT18 用户取消工具阶段
  Draining --> Interrupting: RT19 用户停止余音
  Cancelling --> Ready: RT34 当前输入取消已确认
  Interrupting --> Ready: RT35 当前回答停止与截断已确认
  Cancelling --> Stopping: RT36 取消输入中关闭会话
  Interrupting --> Stopping: RT37 停止回答中关闭会话
  Cancelling --> Failed: RT38 输入取消无法确认
  Interrupting --> Failed: RT39 播放位置或截断无法确认
  Cancelling --> Cancelling: RT40 迟到输入事件被隔离
  Interrupting --> Interrupting: RT41 迟到回答事件被隔离
  Connecting --> Stopping: RT20 连接中关闭
  Ready --> Stopping: RT21 关闭或切回旧模式
  Failed --> Stopping: RT29 失败后关闭资源
  Stopping --> Stopping: RT30 迟到事件保持关闭
  Stopping --> Off: RT22 资源释放已确认
```

</details>

| 编号 | 必须读取的结果或反例 |
| --- | --- |
| RT01–RT04 | 缺 key 不开麦、不发网络请求；握手本身不算就绪；只有同 epoch 的配置回显确认；鉴权、超时、错误格式可定位。 |
| RT05–RT06 | 有效 owner 才取得麦克风；选择断开的设备不静默换设备；结束前已发送首帧；帧身份、顺序与有状态重采样可读回。 |
| RT07–RT08 | 明确结束只 commit 一次；未确认提交前不创建回答；重复点击与重送不重复 create；短音频被服务拒绝时走 RT26。 |
| RT09、RT32 | 当前 response/item 的音频逐段输出；迟到的旧 response 音频和转写不播放、不提交、不改新 turn。 |
| RT10–RT12、RT33 | 完整成功响应才执行；半截 arguments.done、未声明工具、重复 ID、撤权都零执行；执行结果不确定时不伪报回滚或自动重试。 |
| RT13–RT14 | 最终内容保存成功与音频实际播完分别有回执；仅收到 done 或写完队列不能过 RT14。 |
| RT15–RT16 | 录音 cancel 没有 commit；提交后取消不会把迟到响应当新回复；原始录音和提交去重事实保留。 |
| RT17–RT19 | 本地停播、cancel、实际已播放位置和 truncate 相关联；工具取消不宣称已撤销外部副作用；旧音频不能恢复。 |
| RT20–RT23 | 连接中关闭与切回旧模式均等待资源真正退出；退出后显式新开使用新 epoch，旧模式仍可用。 |
| RT24–RT29 | 网络、设备、协议、保存和播放失败有独立原因；任何失败都进入资源清理，不把错误回调当资源释放证明。 |
| RT30–RT31 | 关闭中的迟到事件不改变状态；已关闭后不因回调复活、开麦、执行工具或追加回复。 |
| RT34–RT35 | 当前输入 clear/取消事实与本地 capture 释放相符；回答停止及对应 truncate 已确认；回 Ready 保留同一 socket，下一 turn 不重连。已提交输入不伪报删除；没有音频 item 时明确记录截断不适用的事实。 |
| RT36–RT39 | 取消期间显式关闭/切模式转全会话清理；无法确认输入取消、播放位置或截断时明确失败并关闭，不伪造恢复。 |
| RT40–RT41 | 正在结束的 turn/response 的迟到帧、转写和工具结果不恢复生成、播放或再提交；该隔离不误伤后续新 turn。 |
| RT42 | 没有采集到音频时点击结束，释放 capture 并清理输入 buffer，不 commit、不推理；确认后按 RT34 返回就绪。 |

测试使用 [readDocumentedMachine](../../../../dev/checks/support/model/documented-machine.mjs)，`section` 为 `实时语音会话状态机`，`labels` 为测试固定的编号与中文标题 map。观察轨迹来自实际被测对象、假 WebSocket 收发记录、设备替身和存储读回；不得从图自动生成一份“已覆盖”的成功轨迹。至少改错一次观测值、删掉一次必需回执，确认验证器指出相应 RT 编号。[状态机测试约定](../../../../dev/checks/support/model/README.md)

## 验收分层与当前结果

| 层次 | 要证明的内容 | 当前交接状态 |
| --- | --- | --- |
| 官方协议与合成样例 | 核对 GA 字段、24 kHz PCM 和事件关系；样例不是真实 API 会话 | 已收集官方来源及合成事件；不证明已连接服务。 |
| 契约测试 | 本地 fake WebSocket、可控时钟、采集/播放替身、隔离个人库执行生产接口；关键反例能失败 | 测试由本轮单独交付；缺生产实现时预期 RED，不能跳过后写通过。 |
| Windows 接线 | 真实 UI 到当前宿主入口，复用 capture owner、设置和工具授权；普通 Assistant/TTS 均零调用 | 待 DeepSeek 实现并生成实际回执。 |
| Windows 真实 smoke | 用户真实录音、付费服务实际返回、设备实际播放、人工确认听到回答，以及打断/切回旧模式 | 未执行；没有这份回执不能称“已接通”。 |

证据保存在任务交接目录 `D:/Reduction-review/gpt-realtime-handoff-20261130`，WSL 对应 `/mnt/d/Reduction-review/gpt-realtime-handoff-20261130`。`api-research/protocol-fixtures.json` 是合成协议样例，`sources.json`、官方原文和摘要用于追溯；其中的解析与 PCM 长度检查不等于生产验收。后续回执须注明源码哈希、测试命令、退出码、实际观察边和未覆盖项，禁止混用不同源码版本。

真实 smoke 在隔离资料库中进行，不写入 key 或完整授权头。至少记录：Windows 入口与源码摘要、所选麦克风、实际采集/播放格式、首帧发送与首音频播放事实、一次普通回答、一次授权工具调用及回送、一次被拒绝工具调用、中断后的播放位置与 truncate、用户听到声音的确认、切回旧模式后的进程/连接退出。没有人工听到声音的确认时只能写“收到/排队/设备回执”，不能写“用户已听到”。

## 给实现方的顺序与交付要求

1. 先读取本页、[工程行为约定](../../../overview/engineering-contracts.md)和契约测试，保持测试当前 RED 的真实原因；确认接口缺失而不是依赖或环境错误。
2. 实现共享 typed ports、GA 编解码与可注入连接层，再接有界 PCM 流、16→24 kHz 有状态转换、取消和 epoch 隔离。不得在测试目录放一套能通过但不被产品调用的实现。
3. 将完整工具请求接到现有 Harness 和当前 workspace/plugin 守卫；提取同源 turn/历史 port，确保没有第二次普通模型推理或 TTS。
4. 补 Windows 持续采集帧和实际播放时钟，再接设置、现有录音/结束/取消入口；模式切换等待所有旧资源释放。新增或移动文件同步实际构建输入、源码归档和测试归属。
5. 本地 fake WebSocket 与设备替身测试通过后，再做 Windows UI 接线和真实 smoke；分别交回报告，明确未完成项。生产实现须让原有语音回归继续通过。

不得删除反例、放宽断言、把必需测试改为 skip、以 fixture 自证代替生产接口、替换图中含义来消除失败。发现测试或需求确有矛盾，应先指出文档编号、第一条偏离的边、预期与实际证据，再共同修订。

## 测试入口与端口附录

本轮测试冻结的计划入口为包 `com.mindtravel.reduction.feature.voice.realtime` 中的 `GptRealtimeSession`。下面是待实现的契约，不表示生产类已存在；完整嵌套类型以[测试交接 README](../../../../plugin/standard/voice/test/realtime/README.md)为准。

```kotlin
GptRealtimeSession(
    config: Config,
    microphone: PcmInput,
    output: SpeechOutput,
    playbackClock: PlaybackClock,
    transport: TransportFactory,
    host: Host,
    diagnostics: DiagnosticSink,
    scope: CoroutineScope
)

connect()
beginTurn(turnId: String): Boolean
finishTurn(turnId: String)
cancelTurn(turnId: String)
interrupt()
close()
val isReady: Boolean
```

| 计划 port | 固定责任 |
| --- | --- |
| `TransportFactory.open(ConnectRequest, Listener): Connection` | 仅网络边界收发 JSON；`Listener.onOpen/onText/onFailure/onClosed` 归属本次连接；`Connection.sendText/close` 可由本地 fake WebSocket 驱动。 |
| `PlaybackClock.playedFrames(token: Long): Long?` | 返回 24 kHz 单声道时间线的实际已播放帧；未知返回 null，不伪造时间。 |
| `Host.executeAuthorized(ToolCall): ToolResult` | suspend port，由 assembly/宿主注入当前授权的执行流程；`ToolCall.arguments` 是解析后的 `Map<String, Any?>`，`ToolResult.output` 同样为 map，不把 wire JSON 扩散到业务层。 |
| `Host.onTurnFact(fact: TurnFact): Boolean` | suspend port，注入同源输入/回复/播放记账与回执适配；true 代表实际保存回执，false 进入 RT27 失败清理，不得在此再启动普通 Assistant。 |
| `DiagnosticSink.record(Diagnostic)` | 记录不含凭据的状态、身份和失败原因；事实回执与估算分开。 |
| `Config` | 独立 `apiKey/model/voice/instructions/tools`；不从普通 Assistant 或 CLI 登录推导凭据，任何字符串展示和异常均须脱敏。 |

`ToolCall` 保留 `callId/name/arguments/responseId/turnId`；`ToolResult` 使用 `SUCCESS/DENIED/FAILED` 与结构化输出，不能把拒绝包装为成功。`TurnFact` 区分 `INPUT_COMMITTED`、`RESPONSE_COMPLETED`、`RESPONSE_CANCELLED`、`RESPONSE_FAILED`、`PLAYBACK_HEARD`、`TOOL_DENIED`、`SESSION_FAILED`；保存成功、已播放与取消不是同一种事实。

新增契约代码是 [GptRealtimeSessionContractTest](../../../../plugin/standard/voice/test/realtime/GptRealtimeSessionContractTest.kt)，直接编译引用计划生产类，不使用反射、跳过或仅实现于测试目录的通过桩。在仓库根目录运行已有 Gradle 任务：

```powershell
.\gradlew.bat :plugin:standard:voice:test --tests "com.mindtravel.reduction.plugin.standard.voice.realtime.GptRealtimeSessionContractTest"
```

Linux/WSL 使用相同参数的 `./gradlew`。生产类尚未实现时，预期在 `compileTestKotlin` 因该类型缺失而 RED；环境、依赖下载或无效命令失败不能冒充这个 RED。执行结果和完整嵌套类型以本轮测试交接清单为准。

协议资产检查入口为 [realtime-assets.test.mjs](../../../../dev/checks/plugin/standard/voice/realtime-assets.test.mjs)，运行 `node --test dev/checks/plugin/standard/voice/realtime-assets.test.mjs`。它检查合成事件、图结构和负对照；即使 GREEN，也不代表生产会话或全部 RT 行为已通过。

其余已存在的基础任务包括 `:plugin:model:support:test`、`:runtime:lifecycle:test`、`:dev:checks:integration:application:test` 和 `:platform:windows:runLedgerStorageContract`；它们本身不代表新增 Realtime 或 Windows 真实验收。本页不虚构尚未注册的任务。

现有可复用夹具：[CaptureSessionContract](../../../../dev/checks/integration/desktop-windows/test/capture/CaptureSessionContract.kt)、[PageSpeechDiagnosticContract](../../../../dev/checks/integration/desktop-windows/test/capture/PageSpeechDiagnosticContract.kt)、[SpeechDiagnosticsTest](../../../../dev/checks/integration/application/test/kotlin/feature/voice/SpeechDiagnosticsTest.kt)、[ModelLoopTest](../../../../runtime/lifecycle/test/loop/ModelLoopTest.kt)。测试归属遵循[测试目录约定](../../../archive/dev/checks/test-layout.md)，新增模块内测试就近，跨工具/历史/语音旅程放 `dev/checks/integration/application`。
