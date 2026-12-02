package com.mindtravel.reduction.model.routing

import com.mindtravel.reduction.model.adapters.DeepSeekHttp

import com.mindtravel.reduction.core.audio.AudioGateway
import com.mindtravel.reduction.runtime.chat.model.ChatGateway
import com.mindtravel.reduction.standard.voice.model.DeepSeekAudioApi

/** The remote models: chat, search, speech recognition and synthesis. */
class ModelGraph(private val http: DeepSeekHttp = DeepSeekHttp(log = com.mindtravel.reduction.diagnostics.Logs::add),
    binding: ((String) -> com.mindtravel.reduction.core.settings.AudioServiceBinding?)? = null,
    currentHandle: (String) -> String = { "" }) {

    val chatGateway: ChatGateway = DeepSeekChatGateway(http)
    val audioGateway: AudioGateway = binding?.let { com.mindtravel.reduction.standard.voice.model.BoundAudioGateway(it, currentHandle, http) } ?: DeepSeekAudioApi(http)
}
