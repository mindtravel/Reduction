package com.mindtravel.reduction.app.desktophost.integrations

import com.mindtravel.reduction.plugin.standard.cards.CardRepository
import com.mindtravel.reduction.plugin.standard.cards.format.CardDocument
import com.mindtravel.reduction.plugin.tool.email.EmailTool
import com.mindtravel.reduction.plugin.tool.support.IntegrationConfig
import com.mindtravel.reduction.runtime.loading.tool.ProgramCards
import com.mindtravel.reduction.plugin.tool.wechat.WeChatTool
import com.mindtravel.reduction.plugin.tool.zhihu.ZhihuTool

/**
 * The three optional integrations together. Each has its own tool and its own card;
 * they share only the private configuration file and the HTTP identity.
 */
class Integrations(cards: CardRepository, config: IntegrationConfig) {
    private val programCards = ProgramCards { name, markdown, purpose ->
        cards.writeProgramCard(name, CardDocument.from(markdown), purpose)
    }
    val zhihu = ZhihuTool(config, programCards)
    val wechat = WeChatTool(config, programCards)
    val email = EmailTool(config, programCards)

    /** Writes all three cards, so each interface has an entry even before it is used. */
    fun writeCards() {
        zhihu.writeStartupCard()
        wechat.writeStartupCard()
        email.writeStartupCard()
    }
}
