package com.mindtravel.reduction.plugin.tool.search

import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.api.search.SearchResult
import com.mindtravel.reduction.runtime.loading.plugin.PluginContext
import com.mindtravel.reduction.runtime.loading.plugin.PluginKind
import com.mindtravel.reduction.runtime.loading.plugin.Plugins
import com.mindtravel.reduction.runtime.loading.plugin.ToolPlugin
import com.mindtravel.reduction.runtime.loading.tool.SearchToolService
import com.mindtravel.reduction.runtime.loading.tool.ToolReceipt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class SearchPluginTest {
    @Test
    fun searchIsDiscoveredAsAToolPlugin() {
        val plugin = Plugins.discover(javaClass.classLoader).find(PluginKind.TOOL, "search")
        assertNotNull(plugin)
        assertTrue(plugin is SearchPlugin)
    }

    @Test
    fun itContributesNoToolsWithoutASearchService() {
        val plugin = Plugins.discover(javaClass.classLoader)
            .find(PluginKind.TOOL, "search") as ToolPlugin
        val tools = plugin.tools(PluginContext(CancelSignal()))
        assertEquals(emptyList<String>(), tools.map { it.spec.name })
    }

    @Test
    fun aBlankQueryIsRejected() {
        val tool = WebSearchTool { emptyList() }
        assertThrows(IllegalArgumentException::class.java) {
            tool.execute("{\"query\":\"   \"}")
        }
    }

    @Test
    fun noResultsAreReportedAsNoResults() {
        val tool = WebSearchTool { emptyList() }
        val outcome = tool.executeWithOutcome("{\"query\":\"reduction\"}")
        assertEquals("没有找到相关结果", outcome.text)
        assertEquals("no_results", outcome.errorCode)
    }

    @Test
    fun twoResultsProduceTheExactSummaryText() {
        val tool = WebSearchTool {
            listOf(
                SearchResult("标题一", "https://a.example/1", "摘要一", "第一页的正文。\n第二段。"),
                SearchResult("标题二", "https://b.example/2", "摘要二"),
            )
        }
        val outcome = tool.executeWithOutcome("{\"query\":\"reduction\"}")
        // A result carries the page's own text when the provider read it, and says so when it did not.
        assertEquals(
            "网页搜索摘要\n" +
                "1. 标题一\n" +
                "https://a.example/1\n" +
                "摘要一\n" +
                "正文：\n第一页的正文。\n第二段。\n" +
                "\n" +
                "2. 标题二\n" +
                "https://b.example/2\n" +
                "摘要二\n" +
                "（没有读到正文）",
            outcome.text,
        )
    }

    @Test
    fun receiptsMatchTheSearchResults() {
        val tool = WebSearchTool {
            listOf(
                SearchResult("标题一", "https://a.example/1", "摘要一"),
                SearchResult("标题二", "https://b.example/2", "摘要二"),
            )
        }
        val outcome = tool.executeWithOutcome("{\"query\":\"reduction\"}")
        assertEquals(2, outcome.receipts.size)
        assertEquals(listOf("https://a.example/1", "https://b.example/2"), outcome.receipts.map { it.ref })
        assertEquals(
            listOf(
                ToolReceipt("search", "https://a.example/1"),
                ToolReceipt("search", "https://b.example/2"),
            ),
            outcome.receipts,
        )
    }

    @Test
    fun describeTrimsTheQuery() {
        val tool = WebSearchTool { emptyList() }
        assertEquals("搜索：abc", tool.describe("{\"query\":\"  abc  \"}"))
    }

    @Test
    fun itContributesWebSearchWhenASearchServiceIsPresent() {
        val plugin = SearchPlugin()
        val tools = plugin.tools(
            PluginContext(
                CancelSignal(),
                mapOf(SearchToolService::class.java to SearchToolService { emptyList() }),
            ),
        )
        assertEquals(listOf("web_search"), tools.map { it.spec.name })
    }

    @Test
    fun theContributedToolSearchesThroughTheServiceExactlyLikeTheDirectTool() {
        val queries = mutableListOf<String>()
        val results = listOf(
            SearchResult("标题一", "https://a.example/1", "摘要一"),
            SearchResult("标题二", "https://b.example/2", "摘要二"),
        )
        val service = SearchToolService { query ->
            queries += query
            results
        }
        val tool = SearchPlugin().tools(
            PluginContext(CancelSignal(), mapOf(SearchToolService::class.java to service)),
        ).single()
        val outcome = tool.executeWithOutcome("{\"query\":\"  reduction  \"}")
        assertEquals(listOf("reduction"), queries)
        val direct = WebSearchTool { results }.executeWithOutcome("{\"query\":\"  reduction  \"}")
        assertEquals(direct.text, outcome.text)
    }
}
