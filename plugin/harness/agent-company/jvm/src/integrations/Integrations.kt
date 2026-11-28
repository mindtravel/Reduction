package com.mindtravel.reduction.desktop.integrations

import com.mindtravel.reduction.feature.chat.data.CardRepository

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
