package com.mindtravel.reduction.app.desktophost.integrations

import com.mindtravel.reduction.plugin.standard.cards.CardRepository
import com.mindtravel.reduction.plugin.tool.email.EmailTool
import com.mindtravel.reduction.plugin.tool.support.IntegrationConfig
import com.mindtravel.reduction.plugin.tool.wechat.WeChatTool
import com.mindtravel.reduction.plugin.tool.zhihu.ZhihuTool

/**
 * The three optional integrations together. Each has its own tool and its own card;
 * they share only the private configuration file and the HTTP identity.
 */
class Integrations(cards: CardRepository, config: IntegrationConfig) {
    val zhihu = ZhihuTool(config, cards)
    val wechat = WeChatTool(config, cards)
    val email = EmailTool(config, cards)

    /** Writes all three cards, so each interface has an entry even before it is used. */
    fun writeCards() {
        zhihu.writeStartupCard()
        wechat.writeStartupCard()
        email.writeStartupCard()
    }
}
