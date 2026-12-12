package com.mindtravel.reduction.plugin.standard.chat

import com.mindtravel.reduction.runtime.loading.plugin.StandardPlugin

/** The backend contribution of the chat standard component. */
class ChatPlugin : StandardPlugin {
    override val id = "chat"
    override val capabilities = setOf("conversation", "workspace-delivery")
}
