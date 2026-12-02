package com.mindtravel.reduction.standard.chat.model

data class ReplyContent(val response: String, val speech: String?) {
    val speaks: Boolean get() = !speech.isNullOrBlank()
}
