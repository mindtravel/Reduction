package com.mindtravel.reduction.plugin.standard.chat.reply

data class ReplyContent(val response: String, val speech: String?) {
    val speaks: Boolean get() = !speech.isNullOrBlank()
}
