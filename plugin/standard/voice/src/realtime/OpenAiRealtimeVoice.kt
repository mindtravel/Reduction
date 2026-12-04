package com.mindtravel.reduction.plugin.standard.voice.realtime

import com.mindtravel.reduction.runtime.api.audio.PcmInput
import com.mindtravel.reduction.runtime.api.audio.RealtimeModel
import com.mindtravel.reduction.runtime.api.audio.RealtimePlaybackClock
import com.mindtravel.reduction.runtime.api.audio.RealtimeVoiceBinding
import com.mindtravel.reduction.runtime.api.audio.SpeechOutput
import kotlinx.coroutines.CoroutineScope
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.util.concurrent.Executor

/** All session commands and dispatched network callbacks use the host's serial executor. */
class OpenAiRealtimeVoice(
    client: OkHttpClient,
    private val owner: Executor,
    private val microphone: PcmInput,
    private val output: SpeechOutput,
    private val playbackClock: RealtimePlaybackClock,
    private val host: GptRealtimeSession.Host,
    private val diagnostics: GptRealtimeSession.DiagnosticSink,
    private val scope: CoroutineScope
) {
    private val sockets = client.newBuilder().followRedirects(false).followSslRedirects(false).build()

    fun binding(modelId: String, displayName: String, configuration: (String?) -> GptRealtimeSession.Config) =
        RealtimeVoiceBinding(RealtimeModel("openai", modelId), displayName) { credential ->
            val config = configuration(credential)
            require(config.model == modelId && config.apiKey.isNotBlank()) { "Realtime binding is unavailable" }
            GptRealtimeSession(config, microphone, output, playbackClock, transport, host, diagnostics, scope)
        }

    private val transport = object : GptRealtimeSession.TransportFactory {
        override fun open(request: GptRealtimeSession.ConnectRequest, listener: GptRealtimeSession.Listener):
            GptRealtimeSession.Connection {
            val builder = Request.Builder().url(request.url)
            request.headers.forEach { (name, value) -> builder.header(name, value) }
            val socket = sockets.newWebSocket(builder.build(), object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) = owner.execute(listener::onOpen)
                override fun onMessage(webSocket: WebSocket, text: String) = owner.execute { listener.onText(text) }
                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) =
                    owner.execute { listener.onFailure(t) }
                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    webSocket.close(code, null)
                }
                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) =
                    owner.execute { listener.onClosed(code, reason) }
            })
            return object : GptRealtimeSession.Connection {
                override fun sendText(text: String) {
                    check(socket.send(text)) { "Realtime socket cannot accept audio or events" }
                }
                override fun close() = socket.cancel()
            }
        }
    }
}
