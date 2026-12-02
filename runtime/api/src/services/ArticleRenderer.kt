package com.mindtravel.reduction.services

import com.mindtravel.reduction.model.chat.ChatImage

data class ArticleRenderOutput(val text: String, val images: List<ChatImage>)

interface ArticleRenderer {
    val isConfigured: Boolean
    fun render(script: String, filename: String, page: ByteArray): ArticleRenderOutput
}
