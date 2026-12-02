package com.mindtravel.reduction.plugin.tool.article

import com.mindtravel.reduction.runtime.api.model.ChatImage
import com.mindtravel.reduction.runtime.api.services.ArticleRenderOutput
import com.mindtravel.reduction.runtime.api.services.ArticleRenderer
import com.mindtravel.reduction.runtime.loading.article.ArticleCards
import com.mindtravel.reduction.runtime.loading.article.ArticleDocument
import com.mindtravel.reduction.runtime.loading.article.ArticlePage
import com.mindtravel.reduction.runtime.loading.article.ArticleRenderSnapshot

internal class FakeCards(private val documents: Map<String, String> = emptyMap()) : ArticleCards {
    override fun requireShareable(name: String) = Unit

    override fun openDocument(name: String): ArticleDocument? =
        documents[name]?.let { text ->
            object : ArticleDocument {
                override val name = name
                override val text = text
            }
        }

    override fun articleNames(): List<String> = documents.keys.toList()

    override fun read(name: String): String? = documents[name]

    override fun saveTemplate(name: String, markdown: String, purpose: String): Boolean = false

    override fun snapshotForArticle(name: String, publicSource: (String) -> String): ArticleRenderSnapshot =
        throw UnsupportedOperationException()
}

internal class FakePage : ArticlePage {
    override fun bundled(path: String): String = ""

    override fun templateProblem(): String? = null

    override fun publicSource(source: String): String = source

    override fun page(source: String, media: Map<String, String>): String = source
}

internal class FakeRenderer(
    private val configured: Boolean = true,
    private val answer: String = "",
    private val images: List<ChatImage> = emptyList(),
) : ArticleRenderer {
    override val isConfigured: Boolean get() = configured

    override fun render(script: String, filename: String, page: ByteArray): ArticleRenderOutput =
        ArticleRenderOutput(answer, images)
}
