# GPT Realtime 会话契约测试

本目录交给 DeepSeek 实现。Windows 首版由 GPT Realtime 直接承担实时语音对话，工具进入现有宿主授权与记账边界。当前只有测试与合成事件，没有生产 GptRealtimeSession，也没有接通服务的声明。预期的首次结果是 compileTestKotlin 因缺类而 RED；禁止补测试内同名实现、反射绕行、Ignore、Assume 或假成功来改绿。

需求和 canonical RT 状态图见[实现需求](../../../../../docs/plugin/standard/voice/gpt-realtime.md)。本目录采用已存在的 PcmInput（16 kHz mono ShortArray）与 SpeechOutput（24 kHz mono PCM16LE）；只补协议会话所需的窄端口。Windows 装配层从外部注入现有工具授权、历史记录和原生设备适配器，voice 不依赖 runtime/assembly、ChatController、旧 Assistant 或第二条 TTS 管线。

## 待生产实现的明确接口

包名为 com.mindtravel.reduction.feature.voice.realtime，下面所有嵌套类型归生产 GptRealtimeSession 所有。这里只记录签名，不在 test 中定义占位类。

~~~kotlin
class GptRealtimeSession(
    config: Config,
    microphone: PcmInput,
    output: SpeechOutput,
    playbackClock: PlaybackClock,
    transport: TransportFactory,
    host: Host,
    diagnostics: DiagnosticSink,
    scope: CoroutineScope
) : AutoCloseable {
    val isReady: Boolean
    fun connect()
    fun beginTurn(turnId: String): Boolean
    fun finishTurn(turnId: String)
    fun cancelTurn(turnId: String)
    fun interrupt()
    override fun close()

    class Config(
        val apiKey: String, val model: String, val voice: String,
        val instructions: String, val tools: List<ToolDefinition>
    ) // Credential-bearing values must never appear in diagnostics or toString output.
    data class ToolDefinition(val name: String, val description: String,
                              val parameters: Map<String, Any?>)
    data class ConnectRequest(val url: String, val headers: Map<String, String>)
    interface TransportFactory {
        fun open(request: ConnectRequest, listener: Listener): Connection
    }
    interface Connection { fun sendText(text: String); fun close() }
    interface Listener {
        fun onOpen()
        fun onText(text: String)
        fun onFailure(error: Throwable)
        fun onClosed(code: Int, reason: String)
    }
    interface PlaybackClock { fun playedFrames(token: Long): Long? }
    interface Host {
        suspend fun executeAuthorized(call: ToolCall): ToolResult
        suspend fun onTurnFact(fact: TurnFact): Boolean
    }
    data class ToolCall(val callId: String, val name: String,
                        val arguments: Map<String, Any?>,
                        val responseId: String, val turnId: String)
    enum class ToolStatus { SUCCESS, DENIED, FAILED }
    data class ToolResult(val status: ToolStatus, val output: Map<String, Any?>)
    enum class FactKind {
        INPUT_COMMITTED, RESPONSE_COMPLETED, RESPONSE_CANCELLED,
        RESPONSE_FAILED, PLAYBACK_HEARD, TOOL_DENIED, SESSION_FAILED
    }
    data class TurnFact(val kind: FactKind, val turnId: String? = null,
                        val responseId: String? = null, val itemId: String? = null,
                        val callId: String? = null, val text: String? = null,
                        val message: String? = null)
    data class Diagnostic(val event: String, val message: String,
                          val attributes: Map<String, String> = emptyMap())
    interface DiagnosticSink { fun record(diagnostic: Diagnostic) }
}
~~~

Transport 是唯一接收与发送网络 JSON 字符串的边界。ToolDefinition.parameters、ToolCall.arguments 与 ToolResult.output 使用已解析的 JSON 值树：null、Boolean、Number、String、List、Map；不得把 JSONObject、完整 WebSocket 事件或未解析 arguments 字符串传给宿主业务。Wire 编码、事件身份和会话代次归真实生产控制器处理。

executeAuthorized 必须由现有授权执行器实现，在实际执行点复核当前授权；测试 fake 只是这个边界的可观察替身。onTurnFact 返回 true 表示既有宿主已经实际保存/记账，false 不能被当成成功发布；禁止只发 UI 通知就回 true。工具调用必须有有效的已提交 turn 与完整 completed response。重复 call_id 不再执行。

PlaybackClock 读取指定 SpeechOutput token 的实际已播放帧，从该输出流开始累计，单位是 24 kHz 单声道时间帧，不能使用已接收/已写入字节或墙钟估算。控制器在清队列/stop 之前采集所需位置，按对应 item 起点计算 audio_end_ms。null 是证据不足：记录 playback_clock_unavailable，失败清理并关闭会话，不能伪造零位置或把整段视为已听见。

isReady 表示本会话当前允许开始输入；socket open 或 session.created 不足以 ready。只有同 epoch 的有效 session.updated 回显确认所需模型、格式与手动 turn_detection 配置后才开麦。正常 cancelTurn 清除未提交音频、释放采集，在 cleared 回执后回 Ready；interrupt 只停止当前响应，收到取消/截断确认后回 Ready，保留同一 socket 与上下文。close、异常、无法确认的停止才关闭全会话。已提交输入不假称删除，迟到结果不可变成新输入。

测试以注入的 CoroutineScope 调度所有会话工作。Unconfined 加同步 fake 使边界回调与立即完成的协程可确定地断言，不需要睡眠。生产不得另起绕过 scope 的线程执行测试看不到的控制逻辑。真实设备/网络适配器可有自己的 I/O 线程，其回调仍进入控制器的串行状态入口。

## 断言范围与运行

~~~sh
JAVA_HOME=/home/mindtravel/tools/jdk-17.0.2 ANDROID_HOME=/home/mindtravel/android-sdk \
  bash gradlew --offline :plugin:standard:voice:test \
  --tests com.mindtravel.reduction.feature.voice.realtime.GptRealtimeSessionContractTest
node --test dev/checks/plugin/standard/voice/realtime-assets.test.mjs
~~~

JUnit 直接构造待实现的生产 GptRealtimeSession。22 个用例断言：缺凭据无网络/开麦；配置回显前不开麦；错误回显拒绝；增量重采样；commit ACK 后只 create 一次；空输入/取消不 commit 且复用会话；拒绝未请求回答；音频立即到 sink；done 不等于 heard；收到 20 ms 而只播放 10 ms 的 truncate；未知播放位置失败关闭；旧 response/epoch 隔离；取消后的 arguments.done 不执行；完整工具经过授权一次并回填同 call_id；撤权与等待期间撤权；socket 失败释放；凭据脱敏；跨块重采样长度/相位；关闭后的晚到工具结果；保存回执失败不能成功。

所有成功提交夹具输入至少 100 ms：控制器从 1600 个 16 kHz 样本开始走完整 beginTurn → finishTurn → inputCommitted → response.create 后，fake 才发送 response.created。工具测试在这个初始化之后清空网络观察列表，因此其 response.create 计数仅表示工具结果引起的续答。取消中的短录音不被伪造成成功提交。重采样用例比较完整输入与不规则分块后的完整输出，包括 finish 时刷新；1600 输入帧应得到 2400 输出帧，不在每块重置相位。

wire-fixtures.json 是安全的合成事件目录，音频为静音，转写与工具文本是独立协议例子；不声称静音会得到这些回答。expires_at 是远期合成值，避免离线资产随着墙钟过期；不是服务端会话有效期声明。服务实际有效期仍由会话处理并遵守服务限制。

Node 测试只检查这些资产的字段、PCM 编码/时长、canonical 状态图与合成轨迹，并包含错误格式、旧 beta 事件、假播放位置、跳过提交确认和假播放完成的负对照。Node GREEN 不是生产行为 GREEN，不宣称覆盖全部 RT 边；JUnit RED 仍要原样保留。最终必须由实现后的真实控制器产生行为证据。

Windows 另需 DeepSeek 提供真实装配/设备 smoke：原麦克风路由、原生播放帧计数、停止后资源退出、真实授权撤销与历史保存、同 socket 连续两轮和打断后续说；真实连接必须使用用户自己的显式配置，不能把合成 fixtures 当成接通证据。端点、模型与 GA 参考见[实现需求中的协议约定](../../../../../docs/plugin/standard/voice/gpt-realtime.md)。
