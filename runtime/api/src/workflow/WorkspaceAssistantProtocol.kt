package com.mindtravel.reduction.runtime.api.workflow

/** Shared workspace protocol. The identifier is retained for deployed paired devices. */
object WorkspaceAssistantProtocol {
    const val PROTOCOL = "superagent-assistant-v1"
    const val SEND_REQUEST = "send_request"
    const val READ_RESULT = "read_result"
}
