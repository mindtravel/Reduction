package com.mindtravel.reduction.app.desktophost.integrations

import com.mindtravel.reduction.plugin.standard.cards.CardRepository
import com.mindtravel.reduction.plugin.standard.cards.format.CardDocument
import com.mindtravel.reduction.plugin.tool.email.EmailTool
import com.mindtravel.reduction.plugin.tool.support.IntegrationConfig
import com.mindtravel.reduction.plugin.tool.wechat.WeChatTool
import com.mindtravel.reduction.plugin.tool.zhihu.ZhihuTool
import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.loading.plugin.PluginContext
import com.mindtravel.reduction.runtime.loading.plugin.PluginKind
import com.mindtravel.reduction.runtime.loading.plugin.Plugins
import com.mindtravel.reduction.runtime.loading.plugin.ToolPlugin
import com.mindtravel.reduction.runtime.loading.tool.ChatTool
import com.mindtravel.reduction.runtime.loading.tool.ProgramCards

/**
 * The three optional integrations together. Each has its own tool and its own card;
 * they share only the private configuration file and the HTTP identity.
 */
class Integrations(
    cards: CardRepository,
    private val config: IntegrationConfig,
    private val plugins: Plugins,
) {
    private val programCards = ProgramCards { name, markdown, purpose ->
        cards.writeProgramCard(name, CardDocument.from(markdown), purpose)
    }
    private fun tool(id: String): ChatTool {
        val plugin = requireNotNull(plugins.find(PluginKind.TOOL, id) as? ToolPlugin) { "缺少工具插件：$id" }
        val context = PluginContext(
            CancelSignal(),
            mapOf(
                IntegrationConfig::class.java to config,
                ProgramCards::class.java to programCards,
            ),
        )
        return requireNotNull(plugin.tools(context).singleOrNull()) { "工具插件 $id 未提供工具" }
    }

    private val zhihu = tool("zhihu")
    private val wechat = tool("wechat")
    private val email = tool("email")

    /** Writes all three cards, so each interface has an entry even before it is used. */
    fun writeCards() {
        (zhihu as ZhihuTool).writeStartupCard()
        (wechat as WeChatTool).writeStartupCard()
        (email as EmailTool).writeStartupCard()
    }
}
