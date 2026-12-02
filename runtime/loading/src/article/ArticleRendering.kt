package com.mindtravel.reduction.runtime.loading.article

interface ArticleDocument {
    val name: String
    val text: String
}

class ArticleRenderSnapshot(
    val body: String,
    val media: Map<String, String>,
    val requireCurrent: () -> Unit
)

interface ArticleCards {
    fun requireShareable(name: String)
    fun openDocument(name: String): ArticleDocument?
    fun articleNames(): List<String>
    fun read(name: String): String?
    fun saveTemplate(name: String, markdown: String, purpose: String): Boolean
    fun snapshotForArticle(name: String, publicSource: (String) -> String): ArticleRenderSnapshot
}

interface ArticlePage {
    fun bundled(path: String): String
    fun templateProblem(): String?
    fun publicSource(source: String): String
    fun page(source: String, media: Map<String, String> = emptyMap()): String

    companion object {
        const val TEMPLATE_CARD = "文章模板/template.html"
        const val STYLE_CARD = "文章模板/article.css"
    }
}
