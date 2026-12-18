# 实时语音：一条独立链路，一个开关换掉听、说和智能输入法

你在桌面设置里选「实时语音」，并按住的仍是原来那个按钮或 Ctrl+空格。区别是：

- **听**：按下就开始把麦克风一小段一小段送给豆包，暂定文字随说随出；松手就得到最终文字，没有「识别中」之后的「整理中」，也不经过对话模型。
- **说**：助手的回答一边生成一边送进豆包，声音边到边播；你让它停，它就停，之后到的声音不再播。
- **智能输入法（Ctrl+Shift+空格）**：按住看实时原文，松手等最后一句定稿，沿用普通输入法的 DeepSeek 整理。只交付一次。失败或没有返回有效文字就交付原文，不发到对话里。

切回「语音与朗读」，听写使用整段录音 ASR，朗读使用整句 TTS。两种输入法在拿到定稿后共用一次整理，使用相同的助手模型设置和听写提示词。实时听写不再上传整段音频。Ctrl+空格仍然直接发起对话。

```mermaid
flowchart LR
  subgraph B["语音与朗读（原有，保持不变）"]
    B1["按下录音（整段 WAV）"] ==> B2["AudioGateway：DeepSeek ASR"] ==> B4["对话或朗读"]
    B4 ==> B5["分句 → TTS 合成 → 缓存 → 播放"]
  end
  subgraph R["实时语音（新）"]
    R1["按下：麦克风 20 ms 一段送出"] ==> R2["豆包实时听写：partial / completed"] ==> R3["松手：定稿拼接"]
    R4["回答文字逐句送入"] ==> R5["speech_text_buffer.commit"] ==> R6["音频块边到边播"]
  end
  R3 ==>|输入法| T["整理一次，交付文字"]
  B2 ==>|输入法| T
  S["设置 voice-service.v1"] -. 选「语音与朗读」 .-> B
  S -. 选「实时语音」 .-> R
```

## 从哪里接

实时链路**不经过** `AudioGateway`。上一轮把豆包塞进 `BoundAudioGateway` 的整段式实现在本轮删除：`BoundAudioGateway` 只服务原来的 ASR/TTS，`DoubaoRealtimeAudio` 里“整段 WAV 进、一次返回”的用法也删除，只保留协议编解码并改成流式会话（`DoubaoRealtime`）。

复用了现有流式语音通道里与“远端模型作答”无关的部分：

- 麦克风采集与 20 ms 分段：`ProcessCaptureRecording` 仍从原生进程读 640 字节（16 kHz、单声道、PCM16LE），`CaptureFrameInput` 把字节还原成采样点。实时听写直接消费同一份帧，不再造第二套采集。
- `/capture/v2/*` 的 owner 租约、Begin/PrepareSend/CommitSend/Discard 回执，页面和桌宠都用同一套。新增的只是 `CaptureCoordinator` 在开关选实时时把 Chat/Dictation 路由到 `StreamingCapture`，而不是 `openHost()`。
- `SpeechOutput`（原生扬声器或页面播放）、`SentenceSplitter`、`SpeechTextExtractor`、`SpeechController` 的 onTtsStart/onTtsDone/onTtsStop 事件都复用。

不能复用的：`GptRealtimeSession` 的 `response.create`、工具调用、`conversation.item.truncate`、远端作答和 `RealtimeSpeaker` 的截断时钟；那条 OpenAI「整通电话」仍保留为独立选项（`#voiceModelPicker`、`/capture/v2/realtime/*`），与本开关无关。

## 设置

`voice-service.v1` 仍是唯一的设置值，只有 `IntegrationConfig.voiceService()` 读它，只有 `/chief/voice-service-settings` 写它。界面不自己判断服务商。

**上一轮真实应用没有落盘的原因**：设置页有两个保存按钮——语音服务块自己的「保存语音服务」和页面顶部的「保存」。页面保存只读共享的语音 Key 和音色，不读 `#voiceServiceSelect` / `#doubaoApiKey`；用户点页面保存，语音服务块的值从未发出。夹具检查直接点的是「保存语音服务」并替换了路由，所以一直绿。本轮把语音服务并入页面唯一的保存动作，删除单独按钮；浏览器检查改为点页面保存并等待「语音服务已保存」，这条检查在并入失败时会超时。

### 语音服务选择

```mermaid
stateDiagram-v2
  direction LR
  state "语音与朗读" as Separate
  state "实时语音" as Realtime
  [*] --> Separate
  Separate --> Realtime: VS01 页面保存选择实时语音
  Realtime --> Separate: VS02 页面保存选择语音与朗读
```

| 边 | 能区分结果的证据 |
| --- | --- |
| VS01 | 保存回执 revision+1；`integrations.json` 出现 `voice-service.v1` 且密钥是密封值；下一次听、说、Ctrl+空格 都只连豆包地址，原 ASR/TTS 地址零请求。 |
| VS02 | 下一次三样都不连豆包地址；原 ASR/TTS 地址恢复；豆包密钥仍密封保存，切回来仍可用。 |

## 实时链路状态机

这条链路一次只服务一次按键。缺密钥、连不上、超时都直接提示，不悄悄切回整段录音。图中「失败」只是状态，连接和采集资源的关闭仍要实际完成。

听与说用同一种收尾形状：每次「听一段」也只能完成一次（完成 / 被取消 / 失败 / 连接关闭），只有读线程能完成它；`cancel()` 只发 `session.close` 表达意图，不清暂定文字、不打断读线程，之后到达的 partial 不再显示。`finish()` 和 `cancel()` 都不轮询标志。

听写的 partial 回调给的是**两部分**：已经定稿的句子（前缀）和当前这一句的整段暂定文字。页面在最底下麦克风那一行的单行字幕里分别显示这两部分：已定稿前缀用正常文字色，只在句子定稿时增长；当前句用皮肤的次要文字色（`--muted`），每来一条新的 partial 就整句替换，不追加、不重画前缀。文字太长时从左侧滚出，始终露出最新的字。这样用户按住说话时，字就在视线所在的输入区连续出现。暂定文字不写进输入框的草稿，因此录音前已经打好的草稿不会被覆盖。对话页由宿主直接推送暂定文字；桌宠不开定时器去问，按住期间挂起一条 `GET /pet?after=<lineId>`，宿主出现新行立即返回；没有新行约 25 秒返回，松手、退出或连接丢失即中止这条请求。宿主仍是 `/pet` 状态的唯一主人，桌宠不缓存第二份。松手后最终文字直接作为一条用户消息发出，暂定显示清空，不出现「识别中」「整理中」。取消或失败清空暂定显示；失败另提示原因，草稿保持不动。

```mermaid
stateDiagram-v2
  direction LR
  state "未开始" as Idle
  state "连接中" as Connecting
  state "已就绪" as Ready
  state "在听（有暂定文字）" as Listening
  state "松手定稿中" as Finalizing
  state "已交出最终文字" as Done
  state "取消中" as Cancelling
  state "失败" as Failed
  [*] --> Idle
  Idle --> Connecting: RTV01 按下且密钥存在
  Idle --> Failed: RTV13 缺密钥或密钥无效
  Connecting --> Ready: RTV02 收到 session.created
  Ready --> Listening: RTV03 送出第一段麦克风音频
  Listening --> Listening: RTV04 收到 partial（替换当前句暂定文字）
  Listening --> Listening: RTV05 收到 completed（追加定稿，清空暂定）
  Listening --> Listening: RTV17 暂定文字单独显示，不覆盖输入框草稿
  Listening --> Finalizing: RTV06 松手，发 session.close
  Finalizing --> Done: RTV07 收到尾句 completed 与 session.closed
  Listening --> Cancelling: RTV08 取消录音
  Finalizing --> Cancelling: RTV16 取消已提交的录音
  Cancelling --> Idle: RTV09 连接关闭，未交出任何文字
  Connecting --> Failed: RTV10 鉴权或网络失败、连接超时
  Listening --> Failed: RTV12 中途断线（已显示的暂定文字作废）
  Finalizing --> Failed: RTV11 定稿超时或服务端 error
  Failed --> Idle: RTV14 连接关闭并提示原因
  Done --> Idle: RTV15 交付后回到未开始
```

| 边 | 能区分结果的证据 |
| --- | --- |
| RTV01 | `CaptureCoordinator` 把 Chat/Dictation 交给 `StreamingCapture`；原 `openHost()` 与 `AudioGateway.transcribe` 调用数为 0；日志无密钥。 |
| RTV02 | 夹具收到一次 `session.create`，请求头带 `X-Api-Key`；`type=transcription`、`model=seed-asr-realtime-2.0`、`turn_detection.type=server_vad`；返回 `session.created`。 |
| RTV03 | 夹具按顺序收到与麦克风字节一致的 `input_audio_buffer.append`，每包 20 ms 左右；首段在松手前已发出。 |
| RTV04 | 夹具的 `partial_transcript` 是当前句的整段暂定文字。适配器把回调扩成（已定稿前缀，当前暂定句）两项；页面只替换当前句，不追加，前缀的字节点身份不变。桌宠按住时用挂起的 `GET /pet?after=<lineId>` 取同一条暂定行，宿主有新行才返回。实测同一句前面的字会被改写（见验证记录）。 |
| RTV05 | `completed.transcript` 追加进定稿列表；页面把该句并入定稿前缀，当前暂定句清空，下一句重新暂定。 |
| RTV06 | 夹具收到一次 `session.close`；不再上传音频。松手后最终文字作为一条用户消息直接发出，暂定显示清空，输入框里原有的草稿不受影响；桌宠中止挂起的 `/pet?after` 请求。 |
| RTV07 | 最终文字等于所有 `completed.transcript` 按顺序拼接，尾句由 `session.close` 强制定稿。对话直接提交。输入法进入下方的定稿交付流程。 |
| RTV08 | 夹具收到一次 `session.close`；不产生 `completed` 交付；之后到的 partial 不再显示，已显示的暂定文字清空。 |
| RTV16 | 已在定稿中取消：同样发 `session.close`，未交出的尾句作废，暂定显示清空。 |
| RTV09 | 对话/剪贴板没有新文字；连接和读线程都已结束；输入框只剩录音前的草稿。 |
| RTV10 | 401/403 或握手失败：提示 HTTP 状态与原因；没有回落 ASR；日志和异常里都没有密钥。 |
| RTV11 | 定稿阶段超时或 `error`/`session.failed`：提示失败，不交出不完整文字；暂定显示清空。 |
| RTV12 | 中途断线：已显示的暂定文字作废，不提交半句；提示“连接已断开”；输入框草稿保持不动。 |
| RTV13 | 密钥为空：按下即失败并提示配置豆包密钥；不建立 WebSocket，也不走 ASR。 |
| RTV14 | 连接关闭；下一次按键重新开一条连接，不复用失败会话。 |
| RTV17 | 录音开始前输入框里已有草稿：暂定文字显示在最底下那一行，不写进草稿；松手发送、取消或失败后草稿仍是录音前的内容。 |

**提前建好的连接（备用连接）**：上一次听写成功后，宿主提前建好下一条听写连接，20 秒内的下一次按键直接用它。备用连接空闲时没人读它，服务端在这期间发来的 `error`、`session.failed`、`session.closed`（或连接已断）会留在未读队列里；取用前先查这个队列，有这类事件就丢弃并新开连接，不让这次按键继承一个已经结束的会话。仓库里没有服务端空闲上限的实测或文档，20 秒保持不变。

**诊断**：流式听写和整段识别一样，每次松手都写 `capture.transcription`（`status` 为 ok/empty/failed），失败再写 `capture.transcription.failed`。实时链路不存文字，只记 `textLength`；另记 `stage`（open 连接未就绪 / stream 发送音频时断开 / finish 松手定稿时失败）、脱敏后的错误文字 `message`、是否用了备用连接 `spare` 及其年龄 `spareAgeMs`、备用连接被丢弃的原因 `spareDiscarded`。

**流式识别失败的兜底**：连接未就绪、说话中途断开或松手定稿失败（无论是否用了备用连接），都不当场提示，录音照常继续到松手；松手后宿主用一条新连接把已落盘的整段录音（`capture.wav` 的 PCM）重新识别一次，用户不用重说。仍失败才按原样提示，诊断里 `retried=true`、`stage=retry`，首次失败记在 `firstFailure`。没识别到文字（含静音）、已取消、或没有落盘录音时不重试；重识别的连接失败不再重试。只补后半段需要服务端给出带音频时间的定稿分句，本协议的 `completed` 只有 `item_id` 和 `transcript`，仓库里也没有 `speech_stopped` 时间字段的实测，所以一律整段重识别。

**中途断线时已出的文字怎么办**：作废。只有收到 `session.closed` 的定稿才进入对话或剪贴板；暂定文字只是显示，断了就清掉并提示，不会把半句当最终结果。

## 说的链路

回答文字按 `SentenceSplitter` 的句/短句切开，**顺序**送入豆包的 `speech_text_buffer.commit`：前一句收到 `response.done` 再送下一句。实测同一条连接里并发送多句会互相打架（后送的文字没有声音），顺序送则音频连续。每个 `response.output_audio.delta` 解出来就交给现有 `SpeechOutput` 播放，不等整段。

**一句只由一个结果收尾。** 每次 `say()` 建立一个只能完成一次的结果（完成 / 被打断 / 失败 / 连接关闭）；只有读 WebSocket 的线程能完成它，连接断开和读线程退出也完成它。`say()` 只等这个结果，不看标志、不轮询。`interrupt()`/`cancel()` 只表达意图：发 `response.cancel`，之后到达的音频由读线程丢弃；它们不清队列、不打断读线程，也不自己宣布结束。

打断：`SpeechController.stop()` → `ReplyStreamer.stop()` 取消工作协程（`say()` 的等待立刻抛出取消），再由 `DoubaoSpeech.stop()` 发 `response.cancel` 并关闭连接；之后到达的音频块被丢弃，不进入播放。服务端在打断后回 `response.canceled` 时 `say()` 返回 false；什么都不回时，读线程按期限（连接超时）结束并报出原因，不会挂住。现有口播分句、Playback token、onTtsStart/Done/Stop 都复用；不需要的是整句合成缓存（实时链路不做缓存）和「合成完再播」的等待。

## 说的链路状态机

```mermaid
stateDiagram-v2
  direction LR
  state "没有在说的句子" as Idle
  state "在说（等事件）" as Speaking
  state "已表达打断" as Cancelling
  state "说完" as Done
  state "被打断" as Interrupted
  state "失败" as Failed
  [*] --> Idle
  Idle --> Speaking: SPK01 送入一句
  Speaking --> Speaking: SPK02 收到音频块
  Speaking --> Cancelling: SPK03 打断或播放拒绝
  Speaking --> Done: SPK04 收到 response.done
  Cancelling --> Interrupted: SPK05 收到 response.canceled
  Cancelling --> Interrupted: SPK06 取消后收到 response.done
  Cancelling --> Interrupted: SPK07 取消后连接关闭
  Speaking --> Failed: SPK08 服务端 error
  Speaking --> Failed: SPK09 连接关闭或读线程到期
  Cancelling --> Failed: SPK10 取消后读线程到期
  Done --> Idle: SPK11 说完后回到未开始
  Interrupted --> Idle: SPK12 被打断后回到未开始
  Failed --> Idle: SPK13 失败后重建连接
```

| 边 | 能区分结果的证据 |
| --- | --- |
| SPK01 | 夹具收到一次 `speech_text_buffer.commit`，文本是该句；同一条连接上等前一句结束再送下一句。 |
| SPK02 | 每个 `response.output_audio.delta` 在未表达打断时交给播放；顺序与到达一致。 |
| SPK03 | 夹具收到一次 `response.cancel`；此后到达的音频块不进播放。 |
| SPK04 | `say()` 返回 true；本句只完成一次。 |
| SPK05 | 打断后服务端回 `response.canceled`：`say()` 返回 false，迟到音频不播。 |
| SPK06 | 打断意图已发，服务端仍回 `response.done`：`say()` 返回 false（音频已按取消丢弃）。 |
| SPK07 | 打断的同时连接断开：`say()` 返回 false，读线程退出。 |
| SPK08 | 服务端 `error`/`response.failed`：`say()` 抛错并带原因，密钥被抹掉。 |
| SPK09 | 未取消时连接关闭，或读线程到期：`say()` 抛错并带原因。 |
| SPK10 | 取消后服务端什么都不回：读线程到期，`say()` 抛错并报原因，不挂住。 |
| SPK11 | 下一句用同一连接建立新的结果；上一句迟到的事件不会再进来。 |
| SPK12 | 被取消后连接可以继续用于下一句；读线程和结果都已收尾。 |
| SPK13 | 失败后下一次朗读重建连接，不复用失败会话。 |

## 第 0 步：真实接口验证记录（2026-12-12，官方 Key）

密钥运行时从任务指定的文件读取，未打印、未写入仓库。音频用官方示例 `eng_ddc_itn.wav`（14.35 s，实为中文）和一节由豆包朗读生成、含口语词的 12.24 s 片段；以 16 kHz、20 ms 一包按实时节奏上传。请求头 `X-Api-Key`，地址 `wss://openspeech.bytedance.com/api/v3/speech-to-text/realtime`，模型 `seed-asr-realtime-2.0`。

| 项 | 实测 |
| --- | --- |
| 中间结果事件 | `conversation.item.input_audio_transcription.partial`，字段 `partial_transcript`（不是 `transcript`）。内容是**当前这一句的整段暂定文字**，后续 partial 会整体替换。 |
| 首字延迟 | 首包到首个 partial 约 **0.84–1.50 s**（`delay=high`，VAD 与服务端解码开销；不同片段在 0.9 s 上下）。 |
| 前面的字是否会被改写 | 会。实测同一句里“再/在”被改过一次，标点也会在定稿时改变；最终 `completed` 可能与最后一条 partial 不同。 |
| 句子定稿事件 | `conversation.item.input_audio_transcription.completed`，字段 `transcript`；与 `input_audio_buffer.committed`、`conversation.item.done` 顺序出现。 |
| 断句由谁做 | 默认 `turn_detection.type=server_vad`，服务端发 `speech_started` / `speech_stopped` 自动分句（800 ms 静音）。可设为 `turn_detection: null` 关掉 VAD、由客户端 `input_audio_buffer.commit` 断句。我们选服务端 VAD，并在松手时发 `session.close` 强制定稿尾句。 |
| 手动分句的坑 | 对 14.35 s、中间有长停顿的片段，只在最后发一次 `commit`，最终只得到第一句，尾段没进 `completed`；发 `session.close` 能强制提交尾句，但已丢的中段没有补回。因此不用“整段最后 commit 一次”。短句手动 commit 正常。 |
| `enable_ddc`（语义顺滑） | 位置是 `extension.request.enable_ddc`。对含“嗯、那个、我们我们、这个这个”的片段：开 DDC 后第二句开头的“嗯，”被去掉，但第一句的“嗯，那个，”和“我们我们”“这个这个”仍在。**只能轻微去口语词，不能把整段话重写干净**；首字延迟没有明显增加（0.84 s 对 0.90 s，属噪声）。因为设计表要求“不整理”，本轮保持关闭。 |
| `transcription.delay` | `low/medium/high`；实测同一片段在 `high` 首 partial 约 0.9 s，`medium` 约 0.86 s，`low` 约 1.2 s（受句首轻声影响，量级相同）。选默认 `high`，准确率优先。 |
| 说：首包与并发 | 一次 `speech_text_buffer.commit` 送整句，首包约 **0.38–0.43 s**；同一条连接上若上一句 `response.done` 前再送下一句，后送的文字没有声音；改为逐句等 `response.done` 后，三句共 5.93 s 音频完整。 |
| 说：真实一次中途打断 | 官方 Key，首包后约 1.5 s 打断：此后没有音频块再交给播放（0 块）；服务端约 **43 ms** 后确认取消，`say()` 返回 false。停声在打断时即生效，迟到音频不播。 |
| 真实一次整句 | 12.24 s 含口语词片段：首个 partial 在首包后约 0.90 s；最终 `completed` 为“嗯，那个，我们今天讨论一下报销单的流程。嗯，就是说超过5000元还要财务复核，我们我们就把这个这个时间定下来吧。”——可见不整理时的真实上限。 |

## 不做什么

- 不让豆包作答，不把它的回答接进对话模型或工具。
- 不改「语音与朗读」链路的整段听写、整理、分句 TTS 行为。
- 不动 Android；实时开关只在桌面出现。
- 不引入新依赖。

## 笔迹批注

批注语音在实时语音设置下也走同一条豆包听写（整段录好后仍通过同一个 `DoubaoRealtime.listen` 送入、取定稿），不再走整段式 `BoundAudioGateway`；两种设置下都是“同一家服务、同一种听”，不会一半实时一半整段。

## 输入法定稿交付

```mermaid
stateDiagram-v2
  state "收到已提交的定稿" as Final
  state "整理中" as Writing
  state "交付整理稿" as Written
  state "交付原文" as Original
  state "直接对话" as Chat
  [*] --> Final
  Final --> Writing: IM01 输入法定稿
  Final --> Chat: IM02 普通对话
  Writing --> Written: IM03 整理成功
  Writing --> Original: IM04 失败或空白
  Written --> [*]
  Original --> [*]
  Chat --> [*]
```

检查整理调用次数、输出类型和最终文字。取消、未定稿和空录音不进入本流程，沿用录音提交测试。手机桌宠下滑松手的整理也走这同一段提示词和同一个模型调用入口，见[桌宠说话与截屏](../../../platform/android/pet-voice.md)。
