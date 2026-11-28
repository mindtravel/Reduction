package com.mindtravel.reduction.ui.bridge

import com.mindtravel.reduction.feature.chat.ui.Conversation

class ChatBridge(private val conversation: Conversation) {

    fun submitVoice(id: String, text: String, pictures: String) = conversation.submitVoice(id, text, pictures)

    fun submit(text: String) = conversation.submit(text)

    fun submit(text: String, picturesJson: String) = conversation.submitWithPictures(text, picturesJson)
}
