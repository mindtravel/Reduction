package com.mindtravel.reduction.plugin.tool.support

import org.json.JSONObject

/**
 * The desktop's single speech-provider choice, stored beside the other local API records.
 * The Doubao credential stays sealed here and is only handed out by [read].
 */
class VoiceService(
    val service: String,
    val doubaoVoice: String,
    val doubaoCredential: String,
    val revision: Long
) {
    val usesDoubao: Boolean get() = service == DOUBAO

    internal fun status() = JSONObject().put("ok", true).put("service", service)
        .put("revision", revision).put("doubaoVoice", doubaoVoice)
        .put("doubaoCredentialSet", doubaoCredential.isNotEmpty())

    internal fun update(input: JSONObject, values: JSONObject, seal: ((String) -> String)?) {
        val next = input.getString("service")
        require(next in setOf(SEPARATE, DOUBAO)) { "未知的语音服务" }
        val voice = input.optString("doubaoVoice").trim()
        require(voice.length <= MAX_VOICE_CHARS && voice.none(Char::isISOControl)) { "音色名称无效" }
        val action = input.getString("credentialAction")
        require(action in setOf("keep", "clear", "replace") && input.has("credential") == (action == "replace"))
        val secret = when (action) {
            "replace" -> (input.opt("credential") as? String)?.trim()?.takeIf {
                it.isNotEmpty() && it.length <= MAX_INTEGRATION_VALUE_CHARS && it.none(Char::isISOControl)
            } ?: error("豆包 API 密钥无效")
            "clear" -> ""
            else -> doubaoCredential
        }
        val record = JSONObject().put("service", next).put("revision", revision + 1)
        if (voice.isNotEmpty()) record.put("doubaoVoice", voice)
        if (secret.isNotEmpty()) record.put("sealedDoubaoCredential", requireNotNull(seal)(secret))
        values.put(KEY, record)
    }

    companion object {
        const val KEY = "voice-service.v1"
        const val SEPARATE = "separate"
        const val DOUBAO = "doubao"
        private const val MAX_VOICE_CHARS = 200

        fun read(values: JSONObject, open: ((String) -> String)?): VoiceService {
            val record = if (values.has(KEY)) values.getJSONObject(KEY) else null
            return VoiceService(
                service = record?.optString("service")?.takeIf { it == DOUBAO } ?: SEPARATE,
                doubaoVoice = record?.optString("doubaoVoice").orEmpty(),
                doubaoCredential = if (record?.has("sealedDoubaoCredential") == true)
                    requireNotNull(open)(record.getString("sealedDoubaoCredential")) else "",
                revision = record?.optLong("revision") ?: 0
            )
        }
    }
}
