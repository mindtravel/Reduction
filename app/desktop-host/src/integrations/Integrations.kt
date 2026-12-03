package com.mindtravel.reduction.app.desktophost.integrations

import com.mindtravel.reduction.plugin.standard.cards.CardRepository
import com.mindtravel.reduction.plugin.standard.cards.format.CardDocument
import com.mindtravel.reduction.plugin.tool.support.IntegrationConfig
import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.loading.plugin.PluginContext
import com.mindtravel.reduction.runtime.loading.plugin.PluginHost
import com.mindtravel.reduction.runtime.loading.plugin.PluginKind
import com.mindtravel.reduction.runtime.loading.plugin.ToolPlugin
import com.mindtravel.reduction.runtime.loading.tool.ChatTool
import com.mindtravel.reduction.runtime.loading.tool.ProgramCards
import com.mindtravel.reduction.runtime.loading.tool.StartupCardWriter

/**
 * The three optional integrations together. Each has its own tool and its own card;
 * they share only the private configuration file and the HTTP identity.
 */
class Integrations(
    cards: CardRepository,
    private val config: IntegrationConfig,
    private val plugins: PluginHost,
) {
    private val programCards = ProgramCards { name, markdown, purpose ->
        cards.writeProgramCard(name, CardDocument.from(markdown), purpose)
    }
    private fun tool(id: String): ChatTool {
        val context = PluginContext(
            CancelSignal(),
            mapOf(
                IntegrationConfig::class.java to config,
                ProgramCards::class.java to programCards,
            ),
        )
        val plugin = plugins.create(PluginKind.TOOL, id, context) as ToolPlugin
        return requireNotNull(plugin.tools(context).singleOrNull()) { "工具插件 $id 未提供工具" }
    }

    private val zhihu = tool("zhihu")
    private val wechat = tool("wechat")
    private val email = tool("email")

    /** Writes all three cards, so each interface has an entry even before it is used. */
    fun writeCards() {
        for (tool in listOf(zhihu, wechat, email)) {
            (tool as? StartupCardWriter)?.writeStartupCard()
        }
    }
}
