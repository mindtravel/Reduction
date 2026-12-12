# 豆包实时语音：只当耳朵、嘴和眼睛

你在语音设置里选「豆包」之后，按住说话、松手提交的操作和现在完全一样。区别只在两头：你说的话由豆包听写成文字，助手的回答由豆包念出来；你发图片时，豆包先把图看成一段文字。中间想问题、派工单、读写卡片的仍是现在的助手和执行者，模型设置、工单、多 Agent 一概不变。

```mermaid
flowchart LR
  M["你说话"] ==> A["豆包：听写"] ==> T["文字"] ==> S["助手（原样）"]
  S ==> R["回答文字"] ==> P["豆包：照着念"] ==> O["你听到"]
  I["你发图片"] -.-> V["豆包：看图成文"] -.-> T
```

状态：**桌面已接线（2026-12-12），手机和看图成文尚未实现**。下面的接口事实来自火山引擎文档、Mac 参考分支和 2026-12-11 的实测；带「待实测」的项仍要在真机上确认。

## 和 Mac 分支的区别

[Mac 参考分支](https://github.com/accestfromim/Reduction/tree/ref/macos)（`desktop/macos/RealtimeConnection.swift`）做的是整通电话：豆包自己听、自己想、自己答，助手和工单被绕开。这里只借它的连接方式，不借它的形态。

| | Mac 分支 | 这里 |
| --- | --- | --- |
| 谁回答 | 豆包的模型 | 现在的助手，不变 |
| 豆包做什么 | 听、想、说、看 | 只听写、照念、看图成文 |
| 工单与卡片 | 没有 | 不变 |
| 对话历史 | 豆包会话里 | 个人库，不变 |

## 接在哪里

现在的普通语音只经过一个窄口 [`AudioGateway`](../../../../runtime/api/src/audio/AudioGateway.kt)：

```kotlin
fun transcribe(apiKey: String, wav: ByteArray): String
fun synthesize(apiKey: String, text: String, voice: String): ByteArray
```

豆包作为这个接口的第二个实现接入，和 [`DeepSeekAudioApi`](../../../../plugin/standard/voice/src/model/DeepSeekAudioApi.kt) 并列，由 [`BoundAudioGateway`](../../../../plugin/standard/voice/src/model/BoundAudioGateway.kt) 按设置选择。对话、口播分句、播放、打断都在这个口子上游，不需要改。看图成文是同一个提供方上的第三个方法，由附件入口在提交前调用。

不走 [GPT Realtime](gpt-realtime.md) 那条 `RealtimeVoiceSession` 路：那条路是让远端模型直接作答，与本设计的目的相反。

## 豆包的三件事各用哪个事件

连接：WebSocket 文本帧，每帧一个 JSON，按顶层 `type` 区分；请求头 `X-Api-Key`；音频用 Base64 放在 JSON 里。输入 16 kHz PCM，20 ms 一包按实时节奏发送；输出 24 kHz，取 `pcm_s16le`。

| 事 | 做法 | 依据 |
| --- | --- | --- |
| 听写 | 连纯识别地址 `/api/v3/speech-to-text/realtime`；`session.create` 里 `type=transcription`，`audio.input.transcription.model=seed-asr-realtime-2.0`，不传 `turn_detection`；发 `input_audio_buffer.append`，松手时发 `input_audio_buffer.commit`；取 `conversation.item.input_audio_transcription.completed` 的 `transcript` | 实测 2026-12-11 |
| 照念 | 连 `/api/v3/duplex/realtime/dialogue`（模型 `1.2.6.1`）；收到 `session.created` 后发 `input_audio_mute.commit`，再发 `speech_text_buffer.commit` 带 `text`；收 `response.output_audio.delta`，到 `response.done` 结束 | 实测 2026-12-11 |
| 看图成文 | 连 `/api/v3/realtime`（模型 `1.3.0.0`），`session.create` 里声明 `extension.video`，发 `input_image_buffer.append`，再让它描述；取 `response.output_text.done` | Mac 分支；未实测 |
| 打断 | 发 `response.cancel`，收 `response.canceled` | 实测 |

听写和照念都有专用做法，**不需要靠提示词约束**。只有看图成文需要一句指令，它的初稿放在「提示词/草稿」由你定稿。

### 实测结论（2026-12-11，用你的 Key）

让它念“报销单由项目经理确认，超过五千元还要财务复核。”，再把这段语音送回去听写：

| 项 | 结果 |
| --- | --- |
| 照念 | `speech_text_buffer.commit` 出声，4.2 秒音频，首包 0.31 秒。文档写的 `speech_text_buffer.replacement.*` 在没有进行中的回答时**不出声**（它只用来替换模型正在说的话） |
| 照念是否逐字 | 是：纯识别听回来是“报销单由项目经理确认，超过5000元还要财务复核。” |
| 纯识别听写 | 正确，提交后 0.84 秒出结果；它不会作答 |
| 对话模型听写 | 提交后 0.54 秒出结果，但把“报销单”听成了“爆笑单”，并且已经开始自己作答（取消后没有音频漏出） |
| 字段名 | 对话模型的听写文字在 `text`；纯识别在 `transcript`；音频块在 `delta` |
| 上行保活 | 念稿时发 `input_audio_mute.commit` 即可，不必持续送静音帧 |

所以听写走纯识别地址（更准，而且根本不会作答），照念走对话地址。两件事各开一条连接。

## 状态

```mermaid
stateDiagram-v2
  direction LR
  state "未连接" as Idle
  state "已就绪" as Ready
  state "听写中" as Hearing
  state "念稿中" as Speaking
  state "已失败" as Failed
  [*] --> Idle
  Idle --> Ready: DB01 连接并收到 session.created
  Idle --> Failed: DB02 鉴权或网络失败
  Ready --> Hearing: DB03 开始上传录音
  Hearing --> Ready: DB04 提交并取得听写文字
  Hearing --> Ready: DB05 取消录音
  Ready --> Speaking: DB06 送入要念的文字
  Speaking --> Ready: DB07 念完
  Speaking --> Ready: DB08 被打断
  Hearing --> Failed: DB09 听写失败或超时
  Speaking --> Failed: DB11 合成失败或超时
  Failed --> Idle: DB10 关闭连接
```

| 边 | 能区分结果的证据 |
| --- | --- |
| DB01 | 夹具服务端收到一次 `session.create`，请求头带 `X-Api-Key`；网关返回就绪 |
| DB02 | 服务端回 401 或 `error`；`transcribe`/`synthesize` 抛出带原因的失败，日志里没有密钥 |
| DB03 | 服务端按顺序收到与录音字节一致的 `input_audio_buffer.append` |
| DB04 | 收到一次 `input_audio_buffer.commit`；`transcribe` 返回的文字等于 `…transcription.completed` 的文字；纯识别地址不会作答，因此不发送 `response.cancel`，也没有任何音频被交给播放 |
| DB05 | 没有 `commit`；`transcribe` 不返回文字；助手没有收到这一轮 |
| DB06 | 服务端先收到 `input_audio_mute.commit`，再收到 `speech_text_buffer.commit`，其文本逐字等于助手的口播文字 |
| DB07 | `synthesize` 在 `response.done` 之后返回，字节等于各 `response.output_audio.delta` 解码后的拼接（含 `response.output_audio.done` 之后、`response.done` 之前的块） |
| DB08 | 服务端收到 `response.cancel`；之后到达的音频块没有进入播放 |
| DB09 | 服务端回 `…transcription.failed` 或超时不答；调用方得到失败，界面显示普通语音同样的失败提示。合成失败走同一条失败处置，图中为避免重复编号记为 DB11 |
| DB10 | 服务端收到 `session.close`；套接字和读线程都已结束 |

## 设置

桌面版「设置 → 高级设置 → 语音」里先选「语音服务」，两项互斥：

- 「分开的识别与朗读」：显示「语音 API Key」「朗读音色」「语音识别地址」「语音朗读地址」。识别和朗读各用自己的地址与凭据。
- 「豆包实时语音」：只显示「豆包 API 密钥」和「音色」。听写和照念都走豆包，地址固定为火山引擎的实时地址。

未选中的一组收起，不参与下一次录音或朗读；已经保存的值仍留在原处，切回来即可继续使用。当前生效的是哪一项，看下拉框即可。

**这个事实只有一个主人。** 选择值保存在本机桌面配置 `integrations.json` 的 `voice-service.v1` 一项里，和豆包的密封密钥放在同一个文件；只有 `IntegrationConfig.voiceService()` 读它，只有 `/chief/voice-service-settings` 写它。界面只提交选择，不自己判断服务商。`Desktop` 用选择和豆包密钥、音色生成一个带作用域的句柄，`BoundAudioGateway` 在每次听写或朗读前重新读取：切换到豆包后，下一次调用立即走豆包；切回分开后，下一次调用立即回到原地址。

豆包密钥与现有 ASR/TTS 凭据同样待遇：只存本机，保存时密封，不进日志、不进设置 JSON 明文、不进音频缓存文件名。缓存句柄同时包含密钥与音色的摘要，改密钥或音色会自然换一个新的缓存作用域。

高级设置里原来的 `realtime`（OpenAI 整通电话）不是这一项：它保留为「OpenAI 实时语音连接（整通电话）」折叠项，并有自己的「语音对话模型」选择器，真实入口是桌面语音模型下拉框（`/capture/v2/realtime/models` 与 `/capture/v2/realtime/session`）。选豆包不会改动它。

手机端不显示「语音服务」，仍走原来的 ASR/TTS 链路。

### 语音服务选择

```mermaid
stateDiagram-v2
  direction LR
  state "分开的识别与朗读" as Separate
  state "豆包实时语音" as Doubao
  [*] --> Separate
  Separate --> Doubao: VS01 选择豆包
  Doubao --> Separate: VS02 选择分开
```

| 边 | 能区分结果的证据 |
| --- | --- |
| VS01 | 保存后读回 `service=doubao`；下一次听写和朗读各连一次豆包地址；分开组收起，已有地址与密钥仍在 |
| VS02 | 保存后读回 `service=separate`；下一次听写和朗读回到原 ASR/TTS 地址；豆包密钥仍在，切回豆包仍可用 |

## 实现顺序

1. 协议适配与夹具服务端：按上表事件做编解码，离线跑通 DB01–DB10。
2. `AudioGateway` 的豆包实现和设置项；真实联网只在你的机器上验：听写准确度、念稿延迟、打断是否干净。
3. 看图成文：先出指令草稿，定稿后接附件入口。

## 待实测

- 长段回答是否要分句送入，以及分句之间的停顿是否自然。
- 看图成文整条路（模型 `1.3.0.0`）。
- 真机麦克风下的听写准确度和你的听感。
