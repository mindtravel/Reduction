package com.mindtravel.reduction.plugin.tool.article

import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.api.services.ArticleRenderer
import com.mindtravel.reduction.runtime.loading.article.ArticleCards
import com.mindtravel.reduction.runtime.loading.article.ArticlePage
import com.mindtravel.reduction.runtime.loading.plugin.PluginContext
import com.mindtravel.reduction.runtime.loading.plugin.PluginKind
import com.mindtravel.reduction.runtime.loading.plugin.Plugins
import com.mindtravel.reduction.runtime.loading.plugin.ToolPlugin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ArticlePluginTest {
    @Test
    fun articleIsDiscoveredAsAToolPlugin() {
        val plugin = Plugins.discover(javaClass.classLoader).find(PluginKind.TOOL, "article")
        assertNotNull(plugin)
        assertTrue(plugin is ArticlePlugin)
        assertEquals(PluginKind.TOOL, plugin!!.kind)
        assertEquals("article", plugin.id)
    }

    @Test
    fun itContributesNoToolsWithoutHostServices() {
        val plugin = Plugins.discover(javaClass.classLoader)
            .find(PluginKind.TOOL, "article") as ToolPlugin
        assertEquals(emptyList<String>(), plugin.tools(PluginContext(CancelSignal())).map { it.spec.name })
    }

    @Test
    fun itContributesTheRenderArticleToolWhenEveryServiceIsPresent() {
        val plugin = ArticlePlugin()
        val tools = plugin.tools(
            PluginContext(
                CancelSignal(),
                mapOf(
                    ArticleCards::class.java to FakeCards(),
                    ArticlePage::class.java to FakePage(),
                    ArticleRenderer::class.java to FakeRenderer(),
                ),
            ),
        )
        assertEquals(listOf("render_article"), tools.map { it.spec.name })
    }

    @Test
    fun itContributesNothingWhenOneServiceIsMissing() {
        val plugin = ArticlePlugin()
        val withoutRenderer = PluginContext(
            CancelSignal(),
            mapOf(
                ArticleCards::class.java to FakeCards(),
                ArticlePage::class.java to FakePage(),
            ),
        )
        assertEquals(emptyList<String>(), plugin.tools(withoutRenderer).map { it.spec.name })
    }
}
