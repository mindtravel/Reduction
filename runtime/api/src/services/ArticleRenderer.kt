package com.mindtravel.reduction.runtime.api.services

import com.mindtravel.reduction.runtime.api.model.ChatImage

data class ArticleRenderOutput(val text: String, val images: List<ChatImage>)

interface ArticleRenderer {
    val isConfigured: Boolean
    fun render(script: String, filename: String, page: ByteArray): ArticleRenderOutput
}
