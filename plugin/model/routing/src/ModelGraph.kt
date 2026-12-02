package com.mindtravel.reduction.plugin.model.routing

import com.mindtravel.reduction.plugin.model.adapters.DeepSeekHttp

import com.mindtravel.reduction.runtime.api.audio.AudioGateway
import com.mindtravel.reduction.runtime.chat.model.ChatGateway
import com.mindtravel.reduction.plugin.standard.voice.model.DeepSeekAudioApi

/** The remote models: chat, search, speech recognition and synthesis. */
class ModelGraph(private val http: DeepSeekHttp = DeepSeekHttp(log = com.mindtravel.reduction.logging.diagnostics.Logs::add),
    binding: ((String) -> com.mindtravel.reduction.runtime.config.AudioServiceBinding?)? = null,
    currentHandle: (String) -> String = { "" }) {

    val chatGateway: ChatGateway = DeepSeekChatGateway(http)
    val audioGateway: AudioGateway = binding?.let { com.mindtravel.reduction.plugin.standard.voice.model.BoundAudioGateway(it, currentHandle, http) } ?: DeepSeekAudioApi(http)
}
