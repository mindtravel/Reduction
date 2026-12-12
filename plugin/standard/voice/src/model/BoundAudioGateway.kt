package com.mindtravel.reduction.plugin.standard.voice.model

import com.mindtravel.reduction.runtime.api.audio.AudioGateway
import com.mindtravel.reduction.runtime.config.AudioServiceBinding
import com.mindtravel.reduction.runtime.config.DoubaoAudioBinding
import com.mindtravel.reduction.runtime.http.ModelHttp
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

class BoundAudioGateway(
    private val binding: (String) -> AudioServiceBinding?,
    private val currentHandle: (String) -> String,
    legacyHttp: ModelHttp,
    private val doubaoBinding: () -> DoubaoAudioBinding? = { null },
    client: OkHttpClient = OkHttpClient.Builder().connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(180, TimeUnit.SECONDS).writeTimeout(120, TimeUnit.SECONDS).build()
) : AudioGateway {
    private val legacyHttp = legacyHttp.withoutRedirects()
    private val client = client.newBuilder().followRedirects(false).followSslRedirects(false).build()

    private fun requireCurrent(service: String, handle: String) {
        check(handle.isNotBlank() && currentHandle(service) == handle) { "语音服务配置已改变，请重试" }
    }

    override fun cacheScope(handle: String): String {
        requireCurrent("tts", handle)
        return handle
    }

    private fun <T> use(service: String, handle: String, send: (DeepSeekAudioApi, String) -> T): T {
        val bound = binding(service)
        check(bound != null && handle.isNotBlank() && bound.handle == handle) { "语音服务配置已改变，请重试" }
        val http = if (bound.legacy) legacyHttp else ModelHttp(client, bound.endpoint)
        val api = DeepSeekAudioApi(http) { requireCurrent(service, handle) }
        return send(api, bound.credential).also { requireCurrent(service, handle) }
    }

    private fun doubao(handle: String): Pair<DoubaoRealtimeAudio, DoubaoAudioBinding>? {
        val bound = doubaoBinding() ?: return null
        check(handle.isNotBlank() && bound.handle == handle) { "语音服务配置已改变，请重试" }
        return DoubaoRealtimeAudio(
            transcriptionEndpoint = bound.transcriptionEndpoint,
            dialogueEndpoint = bound.dialogueEndpoint,
            client = client
        ) to bound
    }

    override fun transcribe(apiKey: String, wav: ByteArray): String {
        doubao(apiKey)?.let { (api, bound) ->
            return api.transcribe(bound.credential, wav).also { requireCurrent("asr", apiKey) }
        }
        return use("asr", apiKey) { api, key -> api.transcribe(key, wav) }
    }

    override fun synthesize(apiKey: String, text: String, voice: String): ByteArray {
        doubao(apiKey)?.let { (api, bound) ->
            return api.synthesize(bound.credential, text, bound.voice).also { requireCurrent("tts", apiKey) }
        }
        return use("tts", apiKey) { api, key -> api.synthesize(key, text, voice) }
    }
}
