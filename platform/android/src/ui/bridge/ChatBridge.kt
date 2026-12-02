package com.mindtravel.reduction.platform.android.ui.bridge

import com.mindtravel.reduction.plugin.standard.chat.conversation.Conversation

class ChatBridge(private val conversation: Conversation) {

    fun submitVoice(id: String, text: String, pictures: String) = conversation.submitVoice(id, text, pictures)

    fun submit(text: String) = conversation.submit(text)

    fun submit(text: String, picturesJson: String) = conversation.submitWithPictures(text, picturesJson)
}
