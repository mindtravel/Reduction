package com.mindtravel.reduction.feature.chat.model

data class ReplyContent(val response: String, val speech: String?) {
    val speaks: Boolean get() = !speech.isNullOrBlank()
}
