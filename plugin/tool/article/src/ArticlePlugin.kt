package com.mindtravel.reduction.plugin.tool.article

import com.mindtravel.reduction.runtime.api.services.ArticleRenderer
import com.mindtravel.reduction.runtime.loading.article.ArticleCards
import com.mindtravel.reduction.runtime.loading.article.ArticlePage
import com.mindtravel.reduction.runtime.loading.plugin.PluginContext
import com.mindtravel.reduction.runtime.loading.plugin.ToolPlugin
import com.mindtravel.reduction.runtime.loading.tool.ChatTool

/** Registers the article renderer with any host that offers cards, a page builder and a computer. */
class ArticlePlugin : ToolPlugin {
    override val id = "article"
    override val tools = listOf("render_article")

    override fun tools(context: PluginContext): List<ChatTool> {
        val cards = context.find(ArticleCards::class.java) ?: return emptyList()
        val builder = context.find(ArticlePage::class.java) ?: return emptyList()
        val shell = context.find(ArticleRenderer::class.java) ?: return emptyList()
        return listOf(RenderArticleTool(cards, builder, shell, ::script))
    }

    private fun script(): String =
        javaClass.classLoader.getResourceAsStream(SCRIPT)?.use { String(it.readBytes(), Charsets.UTF_8) }
            ?: error("Missing bundled article render script: $SCRIPT")

    private companion object {
        const val SCRIPT = "harness/render-article.sh"
    }
}
