package com.mindtravel.reduction.plugin.standard.voice.model

import com.mindtravel.reduction.runtime.api.ApiException
import com.mindtravel.reduction.logging.diagnostics.Logs
import com.mindtravel.reduction.runtime.api.audio.AudioGateway
import com.mindtravel.reduction.runtime.config.DeepSeekVoices
import com.mindtravel.reduction.runtime.http.DeepSeekHttp

import org.json.JSONObject

class DeepSeekAudioApi(private val http: DeepSeekHttp, private val beforeSend: () -> Unit = {}) : AudioGateway {

    override fun transcribe(apiKey: String, wav: ByteArray): String {
        val transcript = StringBuilder()
        for (part in asrWavParts(wav, ASR_REQUEST_SECONDS)) {
            val next = recognize(apiKey, part)
            if (next.isEmpty()) continue
            if (transcript.isNotEmpty() && transcript.last().code < 128 &&
                next.first().code < 128 && next.first().isLetterOrDigit()) transcript.append(' ')
            transcript.append(next)
        }
        return transcript.toString().ifBlank { throw ApiException("没有识别到文字") }
    }

    private fun recognize(apiKey: String, wav: ByteArray): String {
        beforeSend()
        val response = http.postMultipart(
            path = "/v1/tools/asr",
            apiKey = apiKey,
            fieldName = "file",
            fileName = "audio.wav",
            contentType = "audio/wav",
            bytes = wav
        )
        return (response.opt("text") as? String)?.trim() ?: throw ApiException("识别响应缺少文字字段")
    }

    private companion object { const val ASR_REQUEST_SECONDS = 120 }

    override fun synthesize(apiKey: String, text: String, voice: String): ByteArray {
        if (text.isBlank()) throw ApiException("没有可朗读的文本")
        val body = JSONObject().apply {
            put("text", text)
            put("voice_id", if (voice == DeepSeekVoices.TIDE) DeepSeekVoices.TIDE else DeepSeekVoices.STELLA)
            put("format", "pcm")
            put("filter_markdown", true)
        }
        Logs.add("TTS request chars=${text.length} voice=$voice")
        beforeSend()
        val bytes = http.postBytes("/v1/tools/tts", apiKey, body)
        Logs.add("TTS response bytes=${bytes.size}")
        return bytes
    }
}
