package com.mindtravel.reduction.plugin.model.routing

import com.mindtravel.reduction.runtime.http.DeepSeekHttp

import com.mindtravel.reduction.runtime.chat.model.ChatGateway

/** The remote chat models. Speech is assembled by the host, which may share [http] with it. */
class ModelGraph(val http: DeepSeekHttp = DeepSeekHttp(log = com.mindtravel.reduction.logging.diagnostics.Logs::add)) {
    val chatGateway: ChatGateway = DeepSeekChatGateway(http)
}
