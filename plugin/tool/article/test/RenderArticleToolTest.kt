package com.mindtravel.reduction.plugin.tool.article

import com.mindtravel.reduction.runtime.loading.article.ArticleCards
import org.junit.Assert.assertEquals
import org.junit.Test

class RenderArticleToolTest {
    private fun tool(cards: ArticleCards = FakeCards(), configured: Boolean = false) =
        RenderArticleTool(cards, FakePage(), FakeRenderer(configured), { "render script" })

    @Test
    fun renderRequiresACardName() {
        assertEquals("没有生效：render 要填 card", tool().execute("{}"))
    }

    @Test
    fun anUnknownCardIsNamedWithTheCardsThatDoExist() {
        val cards = FakeCards(mapOf("稿子" to "正文", "另一篇" to "正文"))
        assertEquals(
            "没有名为“没有”的卡片。现有卡片：稿子、另一篇",
            tool(cards).execute("{\"card\":\"没有\"}"),
        )
    }

    @Test
    fun anEmptyCardIsRejectedBeforeRendering() {
        assertEquals("没有生效：卡片“空”是空的", tool(FakeCards(mapOf("空" to "  "))).execute("{\"card\":\"空\"}"))
    }

    @Test
    fun anUnconfiguredComputerExplainsItCannotRender() {
        assertEquals("出不了图：没有连上电脑", tool(FakeCards(mapOf("稿子" to "正文"))).execute("{\"card\":\"稿子\"}"))
    }

    @Test
    fun describeNamesTheTemplateActionAndShowsTheTrimmedCardName() {
        val tool = tool()
        assertEquals("取出文章模板", tool.describe("{\"action\":\"template\"}"))
        assertEquals("出长图：稿子", tool.describe("{\"card\":\"  稿子  \"}"))
    }
}
